package be.oo2.kvmdroid

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

// Pure protocol pieces (no Android imports) so they run in JVM unit tests.

/** HID reports sent on /api/ws. Pointer axes are 0…32767, buttons 1=left 2=right 4=middle. */
object Hid {
    const val MAX = 32767
    val HEARTBEAT = byteArrayOf(0)

    fun keyboard(keys: List<Int>, mods: Int): ByteArray {
        val b = ByteArray(9)
        b[0] = 1
        b[1] = mods.toByte()
        keys.take(6).forEachIndexed { i, k -> b[3 + i] = k.toByte() }
        return b
    }

    fun scale(v: Int) = v.coerceIn(0, MAX) * 65535 / MAX

    /** Input-router envelope, absolute browser pointer (20 bytes). */
    fun routerPointer(seq: Int, uptimeMs: Long, buttons: Int, x: Int, y: Int, wheel: Int): ByteArray =
        ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(3); put(1); put(2); put(3); put(0)
            putInt(seq)
            putInt(uptimeMs.toInt())
            put((buttons and 0x1F).toByte())
            putShort(scale(x).toShort())
            putShort(scale(y).toShort())
            putShort(wheel.coerceIn(-128, 127).toShort())
        }.array()

    /** [legacy] 7-byte report for firmware without /api/hid/pointer-mode. */
    fun legacyPointer(buttons: Int, x: Int, y: Int, wheel: Int): ByteArray {
        val lx = (x + 1).coerceIn(1, 32768)
        val ly = (y + 1).coerceIn(1, 32768)
        return byteArrayOf(
            2, (buttons and 0x1F).toByte(),
            (lx and 0xFF).toByte(), (lx shr 8).toByte(),
            (ly and 0xFF).toByte(), (ly shr 8).toByte(),
            wheel.coerceIn(-128, 127).toByte(),
        )
    }
}

/** Pressed usages + boot-protocol modifier byte. Returns true when the state changed. */
class KeyState {
    val keys = ArrayList<Int>()
    var mods = 0
        private set

    fun press(usage: Int): Boolean {
        if (usage in 0xE0..0xE7) {
            val m = mods or (1 shl (usage - 0xE0))
            return (m != mods).also { mods = m }
        }
        if (usage in keys) return false
        if (keys.size == 6) keys.removeAt(0)
        keys += usage
        return true
    }

    fun release(usage: Int): Boolean {
        if (usage in 0xE0..0xE7) {
            val m = mods and (1 shl (usage - 0xE0)).inv()
            return (m != mods).also { mods = m }
        }
        return keys.remove(usage)
    }

    fun clear(): Boolean {
        val changed = mods != 0 || keys.isNotEmpty()
        keys.clear(); mods = 0
        return changed
    }
}

/** Annex B helpers for the direct H.264/H.265 streams. */
object AnnexB {
    /** Payload ranges of the NAL units in [data] from [offset] (start codes and trailing zeros stripped). */
    fun nalUnits(data: ByteArray, offset: Int = 0): List<IntRange> {
        val starts = ArrayList<Int>()
        var i = offset
        while (i + 2 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                starts += i + 3; i += 3
            } else i++
        }
        return starts.mapIndexed { k, s ->
            var end = if (k + 1 < starts.size) starts[k + 1] - 3 else data.size
            while (end > s && data[end - 1] == 0.toByte()) end--
            s until end
        }.filter { !it.isEmpty() }
    }

    fun type(first: Byte, hevc: Boolean): Int =
        if (hevc) (first.toInt() shr 1) and 0x3F else first.toInt() and 0x1F

    fun isSlice(type: Int, hevc: Boolean) = if (hevc) type <= 21 else type == 1 || type == 5
    fun paramTypes(hevc: Boolean) = if (hevc) listOf(32, 33, 34) else listOf(7, 8)
}

/** Parameter sets seen in-band; [csd] is ready once every set for the codec arrived. */
class ParamSets(val hevc: Boolean) {
    private val sets = HashMap<Int, ByteArray>()

    /** Splits one access unit, records parameter sets, and reports whether it carries a slice. */
    fun scan(data: ByteArray, offset: Int): Boolean {
        var slice = false
        for (r in AnnexB.nalUnits(data, offset)) {
            val t = AnnexB.type(data[r.first], hevc)
            if (t in AnnexB.paramTypes(hevc)) sets[t] = data.copyOfRange(r.first, r.last + 1)
            if (AnnexB.isSlice(t, hevc)) slice = true
        }
        return slice
    }

    val complete get() = AnnexB.paramTypes(hevc).all { it in sets }

    /** H.264: [SPS, PPS]; H.265: [VPS+SPS+PPS]; each NAL prefixed with a start code. */
    fun csd(): List<ByteArray> {
        val withCode = AnnexB.paramTypes(hevc).map { byteArrayOf(0, 0, 0, 1) + sets.getValue(it) }
        return if (hevc) listOf(withCode.reduce { a, b -> a + b }) else withCode
    }

    /** Identity of the current configuration; a change means the decoder must be rebuilt. */
    fun signature(): String = AnnexB.paramTypes(hevc).joinToString("|") { sets[it]?.contentHashCode().toString() }
}

data class Box(val x: Float, val y: Float, val w: Float, val h: Float) {
    companion object { val FULL = Box(0f, 0f, 1f, 1f) }

    /** Same bars give within a sample column or two between frames; that is not a change. */
    fun near(o: Box?, eps: Float = 0.01f) = o != null &&
        abs(x - o.x) <= eps && abs(y - o.y) <= eps && abs(w - o.w) <= eps && abs(h - o.h) <= eps
}

/** Screen geometry and black-bar handling (design §5). */
object Geometry {
    fun videoRect(sw: Float, sh: Float, b: Box): Box {
        if (sw <= 0 || sh <= 0 || b.w <= 0 || b.h <= 0) return b
        val s = min(b.w / sw, b.h / sh)
        return Box(b.x + (b.w - sw * s) / 2, b.y + (b.h - sh * s) / 2, sw * s, sh * s)
    }

    /** Where to place the whole frame so its content part is aspect-fit in [bounds]. */
    fun frameRect(vw: Float, vh: Float, content: Box, bounds: Box): Box {
        val visible = videoRect(vw * content.w, vh * content.h, bounds)
        val w = visible.w / content.w
        val h = visible.h / content.h
        return Box(visible.x - content.x * w, visible.y - content.y * h, w, h)
    }

    fun normalized(px: Float, py: Float, r: Box, c: Box): Pair<Float, Float> = Pair(
        (((px - r.x) / r.w - c.x) / c.w).coerceIn(0f, 1f),
        (((py - r.y) / r.h - c.y) / c.h).coerceIn(0f, 1f),
    )

    fun absolute(px: Float, py: Float, r: Box, c: Box): Pair<Int, Int> {
        val (nx, ny) = normalized(px, py, r, c)
        return Pair((nx * Hid.MAX).roundToInt(), (ny * Hid.MAX).roundToInt())
    }

    /** Inverse of [absolute]: remote 0…32767 position back to view pixels. */
    fun toView(ax: Int, ay: Int, r: Box, c: Box): Pair<Float, Float> = Pair(
        r.x + (c.x + ax / Hid.MAX.toFloat() * c.w) * r.w,
        r.y + (c.y + ay / Hid.MAX.toFloat() * c.h) * r.h,
    )

    /** Keeps a zoomed frame from pulling its edges into the view; centers axes smaller than the view. */
    fun clampZoom(z: Box, view: Box): Box {
        fun axis(o: Float, len: Float, vlen: Float) = if (len > vlen) o.coerceIn(vlen - len, 0f) else (vlen - len) / 2
        return Box(axis(z.x, z.w, view.w), axis(z.y, z.h, view.h), z.w, z.h)
    }
}

/**
 * Finds centered black bars (pillar/letterbox). Tuning constants are the calibration knobs.
 * Returns null for "unknown" (screen asleep/rebooting): keep the current rect.
 */
object ContentDetector {
    var brightBackground = 40
    var tolerance = 12
    var barFraction = 0.88f
    var minBar = 0.05f
    var maxBar = 0.425f
    var maxAsymmetry = 0.02f

    fun detect(luma: IntArray, w: Int, h: Int): Box? {
        if (w <= 8 || h <= 8) return null
        val bg = (luma[2 * w + 2] + luma[2 * w + w - 3] + luma[(h - 3) * w + 2] + luma[(h - 3) * w + w - 3]) / 4
        if (bg >= brightBackground) return Box.FULL

        fun isBar(len: Int, at: (Int) -> Int): Boolean {
            var hits = 0
            for (k in 0 until 120) if (abs(at(k * (len - 1) / 119) - bg) <= tolerance) hits++
            return hits >= barFraction * 120
        }

        fun axisBar(count: Int, len: Int, at: (Int, Int) -> Int): Float? {
            var first = -1; var last = -1
            for (i in 0 until count) if (!isBar(len) { at(i, it) }) { if (first < 0) first = i; last = i }
            if (first < 0) return null
            val lead = first.toFloat() / count
            val trail = (count - 1 - last).toFloat() / count
            val plausible = lead in minBar..maxBar && trail in minBar..maxBar && abs(lead - trail) <= maxAsymmetry
            return if (plausible) min(lead, trail) else 0f
        }

        val left = axisBar(w, h) { x, y -> luma[y * w + x] } ?: return null
        val top = axisBar(h, w) { y, x -> luma[y * w + x] } ?: return null
        if (left == 0f && top == 0f) return Box.FULL
        return Box(left, top, 1 - 2 * left, 1 - 2 * top)
    }
}

/** Adopts a new content rect only after two consecutive detections agree. */
class ContentTracker {
    var current = Box.FULL
        private set
    private var candidate: Box? = null

    fun reset() { current = Box.FULL; candidate = null }

    fun update(r: Box?): Boolean {
        if (r == null) return false
        if (r.near(current)) { candidate = null; return false }
        if (r.near(candidate)) { current = r; candidate = null; return true }
        candidate = r
        return false
    }
}

/** HDMI/capture state from {"event":"video-status","data":"<n>"} on the video socket. */
enum class HdmiStatus(val code: Int) {
    Unknown(0), Normal(1), NoSignal(-1), EncoderError(-2), BufferFull(-3), ModeTaken(-4), CaptureDisabled(-5);

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: Unknown

        /** Returns the status if [text] is a video-status event, else null. */
        fun parse(text: String): HdmiStatus? = runCatching {
            val o = org.json.JSONObject(text)
            if (o.optString("event") != "video-status") return null
            of(o.getString("data").trim().toInt())
        }.getOrNull()
    }
}

/** Touch scroll: 20 px per notch, remainder kept, finger down → positive (up) notches. */
class NotchAccumulator(private val perNotch: Float) {
    private var rest = 0f
    fun reset() { rest = 0f }
    fun add(delta: Float): Int {
        rest += delta / perNotch
        val n = rest.toInt()
        rest -= n
        return n
    }
}
