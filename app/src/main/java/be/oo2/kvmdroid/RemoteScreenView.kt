package be.oo2.kvmdroid

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import android.widget.ImageView
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Shows the remote screen (MediaCodec SurfaceView or WebRTC renderer) at the content-aware
 * frame rect and turns touches, mouse, keys and IME text into HID input (design §5–§6).
 */
@SuppressLint("ViewConstructor")
class RemoteScreenView(ctx: Context, private val session: KvmSession) : FrameLayout(ctx) {
    private val dp = resources.displayMetrics.density
    private val direct = SurfaceView(ctx)
    private val rtcView = SurfaceViewRenderer(ctx)
    /** Last frame, shown over the (black) surfaces while reconnecting so the picture doesn't blink. */
    private val still = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_XY; visibility = GONE }
    private var snap: Bitmap? = null
    private var rtcInit = false
    private var track: VideoTrack? = null
    private val main = Handler(Looper.getMainLooper())

    var trackpad = false
        set(v) { field = v; invalidate() }
    var onZoomChanged: (Boolean) -> Unit = {}
    var stickyMods: () -> Int = { 0 }
    var consumeSticky: () -> Unit = {}
    var onVideoSize: (Int, Int) -> Unit = { _, _ -> }
    var live = false
        set(v) { field = v; still.visibility = if (v || snap == null) GONE else VISIBLE }

    private var videoW = 0
    private var videoH = 0
    private val content = ContentTracker()
    private var zoom: Box? = null
        set(v) { val was = field != null; field = v; if (was != (v != null)) onZoomChanged(v != null) }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        keepScreenOn = true
        setBackgroundColor(Color.BLACK)
        addView(direct)
        addView(rtcView)
        addView(still)
        rtcView.visibility = GONE
        direct.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = session.setSurface(h.surface)
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) = session.setSurface(null)
        })
    }

    // ---- video --------------------------------------------------------------------------------

    fun setVideoSize(w: Int, h: Int) {
        if (w == videoW && h == videoH) return
        videoW = w; videoH = h
        onVideoSize(w, h)
        zoom = null
        requestLayout()
    }

    fun setRtcTrack(t: VideoTrack?) {
        if (t === track) return
        track?.let { runCatching { it.removeSink(rtcView) } }
        track = t
        if (t != null) {
            if (!rtcInit) {
                rtcView.init(RtcSession.egl.eglBaseContext, object : RendererCommon.RendererEvents {
                    override fun onFirstFrameRendered() {}
                    override fun onFrameResolutionChanged(w: Int, h: Int, rotation: Int) {
                        main.post { if (rotation % 180 == 0) setVideoSize(w, h) else setVideoSize(h, w) }
                    }
                })
                rtcView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                rtcInit = true
            }
            t.addSink(rtcView)
        }
        rtcView.visibility = if (t != null) VISIBLE else GONE
        direct.visibility = if (t != null) GONE else VISIBLE
    }

    private val bounds get() = Box(0f, 0f, width.toFloat(), height.toFloat())
    private fun fit() = Geometry.frameRect(videoW.toFloat(), videoH.toFloat(), content.current, bounds)
    private fun frame() = zoom ?: fit()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        val f = frame()
        for (c in listOf(direct, rtcView, still)) c.measure(
            MeasureSpec.makeMeasureSpec(f.w.roundToInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(f.h.roundToInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val f = frame()
        for (c in listOf(direct, rtcView, still)) c.layout(f.x.roundToInt(), f.y.roundToInt(), (f.x + f.w).roundToInt(), (f.y + f.h).roundToInt())
    }

    /** Rotation / IME resize: keep the zoom factor and the point at the centre of the view. */
    private var sizedW = 0; private var sizedH = 0

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w <= 0 || h <= 0) return // hidden in the background: keep the zoom for when it comes back
        val pw = sizedW; val ph = sizedH
        sizedW = w; sizedH = h
        val z = zoom ?: return
        if (pw <= 0 || ph <= 0 || videoW <= 0) { zoom = null; return }
        val old = Geometry.frameRect(videoW.toFloat(), videoH.toFloat(), content.current, Box(0f, 0f, pw.toFloat(), ph.toFloat()))
        val k = z.w / old.w
        val cx = (pw / 2f - z.x) / z.w; val cy = (ph / 2f - z.y) / z.h
        val f = fit()
        val nw = f.w * k; val nh = f.h * k
        zoom = Geometry.clampZoom(Box(w / 2f - cx * nw, h / 2f - cy * nh, nw, nh), bounds)
    }

    // Black-bar detection: sample the displayed frame at most once a second.
    private val detect = object : Runnable {
        override fun run() {
            main.postDelayed(this, 1000)
            val target: SurfaceView = if (track != null) rtcView else direct
            if (!live || videoW <= 0 || !target.holder.surface.isValid) return // a reconnecting surface is black
            val w = minOf(videoW, 1024)
            val h = (videoH.toLong() * w / videoW).toInt().coerceAtLeast(9)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            PixelCopy.request(target, bmp, { result ->
                if (result == PixelCopy.SUCCESS) {
                    val px = IntArray(w * h)
                    bmp.getPixels(px, 0, w, 0, 0, w, h)
                    // max(R,G,B), not one channel: pure red/blue content must not read as a black bar
                    for (i in px.indices) { val c = px[i]; px[i] = maxOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF) }
                    if (content.update(ContentDetector.detect(px, w, h))) { zoom = null; requestLayout() }
                    still.setImageBitmap(bmp)
                    snap?.recycle()
                    snap = bmp
                } else bmp.recycle()
            }, main)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        main.postDelayed(detect, 1000)
        requestFocus()
    }

    override fun onDetachedFromWindow() {
        main.removeCallbacksAndMessages(null)
        setRtcTrack(null)
        if (rtcInit) rtcView.release()
        rtcInit = false
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) session.releaseAll()
    }

    // ---- zoom ---------------------------------------------------------------------------------

    fun resetZoom() { zoom = null; requestLayout() }

    private fun zoomBy(factor: Float, fx: Float, fy: Float) {
        val cur = frame()
        val fitW = fit().w
        val k = (cur.w * factor).coerceIn(fitW, fitW * 6) / cur.w
        val next = Box(fx - (fx - cur.x) * k, fy - (fy - cur.y) * k, cur.w * k, cur.h * k)
        zoom = if (next.w <= fitW + 0.5f) null else Geometry.clampZoom(next, bounds)
        requestLayout()
    }

    private fun pan(dx: Float, dy: Float) {
        val z = zoom ?: return
        zoom = Geometry.clampZoom(Box(z.x + dx, z.y + dy, z.w, z.h), bounds)
        requestLayout()
    }

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (three) return true
            if (abs(d.currentSpan - twoSpan) > 16 * dp) pinching = true
            if (pinching && videoW > 0) zoomBy(d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    // ---- touch --------------------------------------------------------------------------------

    private enum class T { Idle, Undecided, Scrolling, Dragging, Pointer, Move, Ignore }

    private var state = T.Idle
    private var startX = 0f; private var startY = 0f
    private var lastX = 0f; private var lastY = 0f
    private var lastT = 0L
    private var downT = 0L
    private var moved = false
    private var pendingTap: Runnable? = null
    private var tapX = 0f; private var tapY = 0f
    private val touchScroll = NotchAccumulator(20 * dp)
    private val wheelScroll = NotchAccumulator(1f)
    private var velocity = 0f
    private var momentum: Runnable? = null
    private var twoDownT = 0L
    private var twoMoved = false
    private var twoSpan = 0f
    private var pinching = false
    private var twoStartX = 0f; private var twoStartY = 0f
    private var focusX = 0f; private var focusY = 0f
    private var pendingRight: Runnable? = null
    private var three = false // three-finger drag: wheel scroll until every finger lifts
    private var threeY = Float.NaN

    private fun abs(x: Float, y: Float) = Geometry.absolute(x, y, frame(), content.current)
    private fun dist(x: Float, y: Float, x0: Float, y0: Float) = hypot(x - x0, y - y0)
    private fun haptic() = performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)

    private fun isMouse(e: MotionEvent) =
        e.isFromSource(InputDevice.SOURCE_MOUSE) || e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE

    private fun mouseButtons(e: MotionEvent): Int {
        var b = 0
        if (e.buttonState and MotionEvent.BUTTON_PRIMARY != 0) b = b or 1
        if (e.buttonState and MotionEvent.BUTTON_SECONDARY != 0) b = b or 2
        if (e.buttonState and MotionEvent.BUTTON_TERTIARY != 0) b = b or 4
        return b
    }

    private fun click(ax: Int, ay: Int, mask: Int = 1) {
        session.buttons(mask, ax, ay)
        session.buttons(0, ax, ay)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (isMouse(e)) return mouse(e)
        scaler.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> down(e)
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount >= 3) threeDown(e) else twoDown(e)
            MotionEvent.ACTION_MOVE -> when {
                three -> threeMove(e)
                e.pointerCount >= 2 -> twoMove(e)
                else -> oneMove(e)
            }
            MotionEvent.ACTION_POINTER_UP -> if (three) threeY = Float.NaN else twoUp(e)
            MotionEvent.ACTION_UP -> up(e)
            MotionEvent.ACTION_CANCEL -> { releaseHeld(); state = T.Idle }
        }
        return true
    }

    private fun down(e: MotionEvent) {
        stopMomentum()
        requestFocus()
        startX = e.x; startY = e.y; lastX = e.x; lastY = e.y; lastT = e.eventTime; downT = e.eventTime
        moved = false
        three = false
        val tap = pendingTap
        if (tap != null && dist(e.x, e.y, tapX, tapY) < 44 * dp) {
            // Second touch on a pending tap: drag (or double-click if it doesn't move).
            removeCallbacks(tap); pendingTap = null
            state = T.Dragging
            haptic()
            if (trackpad) session.buttons(1) else abs(e.x, e.y).let { (x, y) -> session.buttons(1, x, y) }
            return
        }
        state = if (trackpad) T.Move else T.Undecided
    }

    private fun oneMove(e: MotionEvent) {
        val dx = e.x - lastX; val dy = e.y - lastY
        if (dist(e.x, e.y, startX, startY) > 10 * dp) moved = true
        when (state) {
            T.Undecided -> if (moved) {
                state = T.Scrolling
                abs(startX, startY).let { (x, y) -> session.move(x, y) } // scroll what is under the finger
                touchScroll.reset(); velocity = 0f
                scroll(e.y - startY, e.eventTime)
            }
            T.Scrolling -> scroll(dy, e.eventTime)
            T.Dragging -> if (trackpad) nudge(dx, dy) else abs(e.x, e.y).let { (x, y) -> session.move(x, y) }
            T.Move -> nudge(dx, dy)
            else -> {}
        }
        lastX = e.x; lastY = e.y; lastT = e.eventTime
    }

    private fun scroll(dy: Float, t: Long) {
        val dt = (t - lastT) / 1000f
        if (dt > 0) velocity = 0.7f * velocity + 0.3f * (dy / dt)
        session.wheel(touchScroll.add(dy))
    }

    /** Trackpad mode: relative cursor movement; zoomed views follow the cursor. */
    private fun nudge(dx: Float, dy: Float) {
        val f = frame(); val c = content.current
        val nx = (session.pointerX + dx / (f.w * c.w) * Hid.MAX).roundToInt().coerceIn(0, Hid.MAX)
        val ny = (session.pointerY + dy / (f.h * c.h) * Hid.MAX).roundToInt().coerceIn(0, Hid.MAX)
        session.move(nx, ny)
        zoom?.let {
            val (vx, vy) = Geometry.toView(nx, ny, it, c)
            val m = 48 * dp
            val px = if (vx < m) m - vx else if (vx > width - m) width - m - vx else 0f
            val py = if (vy < m) m - vy else if (vy > height - m) height - m - vy else 0f
            if (px != 0f || py != 0f) pan(px, py)
        }
        invalidate()
    }

    private fun up(e: MotionEvent) {
        if (three) { three = false; state = T.Idle; startMomentum(); return }
        val quick = e.eventTime - downT < 300
        when (state) {
            T.Undecided, T.Move -> if (!moved && (state == T.Undecided || e.eventTime - downT < 250)) {
                val (ax, ay) = if (trackpad) session.pointerX to session.pointerY else abs(startX, startY)
                tapX = startX; tapY = startY
                val r = Runnable { pendingTap = null; click(ax, ay); haptic() }
                pendingTap = r
                postDelayed(r, 250)
            }
            T.Scrolling -> startMomentum()
            T.Dragging -> {
                session.buttons(0)
                if (!moved && quick) click(session.pointerX, session.pointerY)
            }
            else -> {}
        }
        state = T.Idle
    }

    private fun releaseHeld() {
        if (state == T.Dragging || state == T.Pointer) session.buttons(0)
    }

    private fun twoDown(e: MotionEvent) {
        if (e.pointerCount != 2) return
        releaseHeld()
        stopMomentum()
        state = T.Ignore
        twoDownT = e.eventTime
        twoMoved = false
        pinching = false
        focus(e)
        twoStartX = focusX; twoStartY = focusY
        twoSpan = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
        touchScroll.reset()
    }

    private fun focus(e: MotionEvent) {
        focusX = (e.getX(0) + e.getX(1)) / 2; focusY = (e.getY(0) + e.getY(1)) / 2
    }

    private fun twoMove(e: MotionEvent) {
        val ox = focusX; val oy = focusY
        focus(e)
        val dx = focusX - ox; val dy = focusY - oy
        if (pinching || hypot(focusX - twoStartX, focusY - twoStartY) > 10 * dp) twoMoved = true
        // Touch mode: two fingers pan the zoomed view. Trackpad mode: two fingers scroll (unless pinching).
        if (!trackpad) pan(dx, dy) else if (!pinching) session.wheel(touchScroll.add(dy))
    }

    private fun twoUp(e: MotionEvent) {
        if (e.pointerCount != 2) return
        if (!twoMoved && e.eventTime - twoDownT < 300) {
            val fx = focusX; val fy = focusY
            val prior = pendingRight
            if (prior != null) {
                removeCallbacks(prior); pendingRight = null
                if (zoom != null) resetZoom() else if (videoW > 0) zoomBy(2.5f, fx, fy)
            } else {
                val (ax, ay) = if (trackpad) session.pointerX to session.pointerY else abs(fx, fy)
                val r = Runnable { pendingRight = null; click(ax, ay, 2); haptic() }
                pendingRight = r
                postDelayed(r, 300) // wait for a possible two-finger double-tap (zoom)
            }
        }
        state = T.Ignore
    }

    private fun threeDown(e: MotionEvent) {
        if (!three) {
            three = true
            pendingRight?.let(::removeCallbacks); pendingRight = null
            pinching = false
            if (!trackpad) {
                val cx = (0 until e.pointerCount).sumOf { e.getX(it).toDouble() }.toFloat() / e.pointerCount
                abs(cx, centroidY(e)).let { (x, y) -> session.move(x, y) } // scroll what is under the fingers
            }
            touchScroll.reset(); velocity = 0f
        }
        threeY = Float.NaN // finger count changed: re-anchor so the centroid jump isn't a scroll
    }

    private fun centroidY(e: MotionEvent) = (0 until e.pointerCount).sumOf { e.getY(it).toDouble() }.toFloat() / e.pointerCount

    private fun threeMove(e: MotionEvent) {
        val y = centroidY(e)
        if (!threeY.isNaN()) scroll(y - threeY, e.eventTime)
        threeY = y; lastT = e.eventTime
    }

    private fun startMomentum() {
        val max = 2500 * dp
        var v = velocity.coerceIn(-max, max)
        if (abs(v) <= 250 * dp) return
        var last = System.nanoTime()
        val r = object : Runnable {
            override fun run() {
                val now = System.nanoTime()
                val dt = (now - last) / 1e9f
                last = now
                v *= 0.94f.pow(dt * 60)
                session.wheel(touchScroll.add(v * dt))
                if (abs(v) < 60 * dp) momentum = null else postOnAnimation(this)
            }
        }
        momentum = r
        postOnAnimation(r)
    }

    private fun stopMomentum() { momentum?.let(::removeCallbacks); momentum = null }

    // ---- mouse / hover / wheel ----------------------------------------------------------------

    private var mouseMask = 0

    private fun mouse(e: MotionEvent): Boolean {
        val (x, y) = abs(e.x, e.y)
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            session.wheel(wheelScroll.add(e.getAxisValue(MotionEvent.AXIS_VSCROLL))) // already one unit per detent
            return true
        }
        val b = when (e.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 0
            MotionEvent.ACTION_DOWN -> mouseButtons(e).takeIf { it != 0 } ?: 1
            else -> mouseButtons(e)
        }
        if (b != mouseMask) { mouseMask = b; session.buttons(b, x, y) } else session.move(x, y)
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            when (e.actionMasked) {
                MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_SCROLL,
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> return mouse(e)
            }
        }
        return super.onGenericMotionEvent(e)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!trackpad || videoW <= 0) return
        val (x, y) = Geometry.toView(session.pointerX, session.pointerY, frame(), content.current)
        canvas.drawCircle(x, y, 9 * dp, cursorFill)
        canvas.drawCircle(x, y, 9 * dp, cursorStroke)
    }

    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x5538BDF8 }
    private val cursorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2 * dp }

    // ---- keyboard -----------------------------------------------------------------------------

    /** Hardware keys (routed here from the Activity). Returns false for keys the phone keeps. */
    /** Physical keys go straight to the remote, before the IME can turn Ctrl+C into a bare "c". */
    override fun dispatchKeyEventPreIme(e: KeyEvent) = handleKey(e) || super.dispatchKeyEventPreIme(e)

    fun handleKey(e: KeyEvent): Boolean {
        if (KeyMap.isLocal(e.keyCode)) return false
        val usage = KeyMap.usage(e)?.let { if (session.device.value.mac) KeyMap.swapCtrlCmd(it) else it } ?: return false
        when (e.action) {
            KeyEvent.ACTION_DOWN -> when {
                e.repeatCount > 0 -> {} // the remote OS auto-repeats
                stickyMods() != 0 && usage !in 0xE0..0xE7 -> tapKey(usage) // sticky ⌘/Ctrl from the extra-keys bar
                else -> session.keyDown(usage)
            }
            KeyEvent.ACTION_UP -> session.keyUp(usage)
        }
        return true
    }

    private fun typeText(text: CharSequence) {
        if (text.isEmpty()) return
        session.type(text.toString(), stickyMods())
        consumeSticky()
    }

    private fun tapKey(usage: Int) {
        session.tap(usage, stickyMods())
        consumeSticky()
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(out: EditorInfo): InputConnection {
        out.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        out.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                typeText(text)
                editable?.clear()
                return true
            }

            // ponytail: composing IMEs are committed when composition finishes
            override fun finishComposingText(): Boolean {
                val t = editable?.toString().orEmpty()
                super.finishComposingText()
                typeText(t)
                editable?.clear()
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtMost(64)) { tapKey(0x2A) }
                repeat(afterLength.coerceAtMost(64)) { tapKey(0x4C) }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) KeyMap.usage(event)?.let(::tapKey)
                return true
            }
        }
    }
}

/** Hide-keyboard helper shared with the toolbar. */
fun View.showIme(show: Boolean) {
    val imm = context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
    if (show) { requestFocus(); imm.showSoftInput(this, 0) } else imm.hideSoftInputFromWindow(windowToken, 0)
}
