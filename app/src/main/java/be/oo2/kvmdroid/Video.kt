package be.oo2.kvmdroid

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

fun hasHardwareHevc(): Boolean = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
    !info.isEncoder && info.isHardwareAccelerated &&
        info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
}

/**
 * Decodes the direct-stream messages (9-byte header + one Annex B access unit) onto a Surface.
 * Thread-safe: [feed] runs on the socket thread, codec callbacks on a private thread.
 */
class DirectDecoder(
    private val hevc: Boolean,
    private val onSize: (Int, Int) -> Unit,
    private val onFrame: () -> Unit,
) {
    private val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
    private val lock = Any()
    private val ps = ParamSets(hevc)
    private val thread = HandlerThread("decoder").apply { start() }
    private val handler = Handler(thread.looper)
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var signature = ""
    private val freeInputs = ArrayDeque<Int>()
    private val pending = ArrayDeque<ByteArray>()
    private var waitKey = false
    private var pts = 0L

    /** Hardware decoders first; a decoder that fails hands over to the next (some HEVC ones are flaky). */
    private val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
        .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }.map { it.name }
    private var choice = 0

    /** Drops the broken codec at once (it still holds the Surface) and rebuilds at the next keyframe. */
    private fun failedLocked() {
        if (choice < candidates.size - 1) choice++
        detachLocked()?.let(::release) // ponytail: release under the lock; called off the codec's callback thread or posted
    }

    fun setSurface(s: Surface?) {
        val old = synchronized(lock) { surface = s; detachLocked() }
        old?.let(::release)
    }

    fun feed(msg: ByteArray) {
        synchronized(lock) {
            val slice = ps.scan(msg, 9)
            if (!slice || !ps.complete) return
            val s = surface ?: return
            val key = msg[0] == 1.toByte()
            if (waitKey) { if (!key) return; waitKey = false }
            val sig = ps.signature()
            if (codec == null || sig != signature) {
                if (!key) return // a fresh decoder must start at a keyframe
                detachLocked()?.let(::release) // must let go of the Surface before the next codec connects
                codec = runCatching { create(s) }.onFailure { Log.w(TAG, "decoder create failed", it); failedLocked() }.getOrNull() ?: return
                signature = sig
            }
            // ponytail: bounded backlog; on overflow resync at the next keyframe instead of growing latency
            if (pending.size >= 8) { pending.clear(); waitKey = true; return }
            pending.addLast(msg.copyOfRange(9, msg.size))
            pumpLocked()
        }
    }

    fun close() {
        setSurface(null)
        thread.quitSafely()
    }

    private fun create(s: Surface): MediaCodec {
        val f = MediaFormat.createVideoFormat(mime, 1920, 1080) // real size comes from the in-band SPS
        ps.csd().forEachIndexed { i, b -> f.setByteBuffer("csd-$i", ByteBuffer.wrap(b)) }
        f.setInteger(MediaFormat.KEY_PRIORITY, 0)
        val c = candidates.getOrNull(choice)?.let(MediaCodec::createByCodecName) ?: MediaCodec.createDecoderByType(mime)
        if (Build.VERSION.SDK_INT >= 30 &&
            c.codecInfo.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        ) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                synchronized(lock) {
                    if (mc !== codec) return
                    freeInputs.addLast(index)
                    pumpLocked()
                }
            }

            override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                runCatching { mc.releaseOutputBuffer(index, true) }
                onFrame()
            }

            override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                Log.w(TAG, "decoder error", e)
                handler.post { synchronized(lock) { if (mc === codec) failedLocked() } } // not from inside the callback
            }

            override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                val w = if (format.containsKey("crop-right")) format.getInteger("crop-right") - format.getInteger("crop-left") + 1
                else format.getInteger(MediaFormat.KEY_WIDTH)
                val h = if (format.containsKey("crop-bottom")) format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
                else format.getInteger(MediaFormat.KEY_HEIGHT)
                onSize(w, h)
            }
        }, handler)
        try {
            c.configure(f, s, null, 0)
            c.start()
        } catch (e: Exception) {
            c.release()
            throw e
        }
        return c
    }

    private fun pumpLocked() {
        val c = codec ?: return
        while (freeInputs.isNotEmpty() && pending.isNotEmpty()) {
            val i = freeInputs.removeFirst()
            val au = pending.removeFirst()
            try {
                val buf = c.getInputBuffer(i) ?: continue
                buf.clear()
                buf.put(au)
                c.queueInputBuffer(i, 0, au.size, pts++ * 16_666, 0)
            } catch (e: Exception) {
                Log.w(TAG, "queue failed on ${c.name}", e)
                handler.post { synchronized(lock) { if (c === codec) failedLocked() } } // may be inside a callback
                return
            }
        }
    }

    private fun detachLocked(): MediaCodec? {
        val c = codec
        codec = null
        signature = ""
        freeInputs.clear()
        pending.clear()
        return c
    }

    private fun release(c: MediaCodec) {
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    private companion object { const val TAG = "DirectDecoder" }
}
