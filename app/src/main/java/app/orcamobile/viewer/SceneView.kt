package app.orcamobile.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import kotlin.math.cos
import kotlin.math.sin

/**
 * Picks the surface format: 24-bit depth (layers are 0.2 mm apart on a bed hundreds of millimetres wide) and 4×
 * multisampling (extrusion lines are thinner than a pixel when the whole plate is in view), stepping down to what the
 * device has.
 */
private class SceneConfigChooser : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        for ((depth, samples) in listOf(24 to 4, 24 to 0, 16 to 4, 16 to 0)) {
            val spec = intArrayOf(
                EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, depth,
                EGL10.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT
                EGL10.EGL_SAMPLE_BUFFERS, if (samples > 0) 1 else 0,
                EGL10.EGL_SAMPLES, samples,
                EGL10.EGL_NONE,
            )
            val found = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            if (egl.eglChooseConfig(display, spec, found, 1, count) && count[0] > 0) return found[0]!!
        }
        throw IllegalStateException("This device has no OpenGL ES 3 display format")
    }
}

@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class SceneView(context: Context, val renderer: SceneRenderer) : GLSurfaceView(context) {
    var onTap: ((Float, Float) -> Unit)? = null
    /** Called while dragging a selected object with one finger after a long-press. Delta in bed mm. */
    var onDragObject: ((Float, Float) -> Unit)? = null
    /** Where the finger is on the view while it drags an object; called before [onDragObject], and with nothing (NaN) when a second finger ends the drag. */
    var onDragAt: ((Float, Float) -> Unit)? = null
    var onLongPress: ((Float, Float) -> Boolean)? = null
    var onDragEnd: (() -> Unit)? = null

    /**
     * Painting on a model. A finger that lands where [onPaintStart] says yes paints: its path comes through
     * [onPaintPoint] (the last argument is true for the first point of a stroke) and ends with [onPaintEnd], whose
     * argument is true when the finger never left the spot it landed on (a tap). Any other touch moves the view as
     * usual. Nothing is painted until the finger has moved or lifted, so the two fingers of a pinch landing one after
     * the other don't leave a dot.
     */
    var onPaintStart: ((Float, Float) -> Boolean)? = null
    var onPaintPoint: ((Float, Float, Boolean) -> Unit)? = null
    var onPaintEnd: ((Boolean) -> Unit)? = null
    /** Double tap: back to the default view of the plate unless this takes over. */
    var onResetView: (() -> Unit)? = null
    /**
     * Working close up on one model rather than looking over the plate. Two fingers slide the picture the way it lies
     * on the screen, up and down included, instead of along the bed; and one finger can turn the view until it looks
     * at the model from underneath, where overhangs are.
     */
    var screenPan = false

    private var lastX = 0f
    private var lastY = 0f
    private var lastSpanX = 0f
    private var lastSpanY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var multi = false
    private var draggingObject = false
    private var painting = false
    private var paintMoved = false
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    private companion object {
        /** How long a finger must have been down before what it does can be a brush stroke (ms). */
        const val PAINT_HOLD_MS = 80L
    }

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(SceneConfigChooser())
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            renderer.distance = (renderer.distance / d.scaleFactor).coerceIn(SceneRenderer.MIN_DISTANCE, renderer.farthest)
            requestRender(); return true
        }
    }).apply { isQuickScaleEnabled = false } // double-tap means "reset the view" here, not "start zooming"

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean { onTap?.invoke(e.x, e.y); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val reset = onResetView
            if (reset != null) reset() else { renderer.azimuth = SceneRenderer.DEFAULT_AZIMUTH; renderer.elevation = SceneRenderer.DEFAULT_ELEVATION; renderer.fitBed() }
            requestRender(); return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (onLongPress?.invoke(e.x, e.y) == true) {
                draggingObject = true
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scale.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = e.x; downY = e.y; paintMoved = false
            painting = onPaintStart?.invoke(e.x, e.y) == true
            // the tap detector sits this touch out: whatever it remembers of the last one must not turn into a tap
            if (painting) MotionEvent.obtain(e).let { c -> c.action = MotionEvent.ACTION_CANCEL; gestures.onTouchEvent(c); c.recycle() }
        }
        if (painting) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y; multi = false; draggingObject = false }
                MotionEvent.ACTION_MOVE -> {
                    // A stroke starts once the finger has gone somewhere, and not in the first instant of a touch: the
                    // two fingers of a pinch seldom land together, and the first of them must not leave a mark.
                    if (!paintMoved && kotlin.math.hypot(e.x - downX, e.y - downY) > touchSlop && e.eventTime - e.downTime >= PAINT_HOLD_MS) {
                        paintMoved = true; onPaintPoint?.invoke(downX, downY, true)
                    }
                    if (paintMoved) {
                        // the points between two frames too: a quick stroke stays a smooth line
                        for (h in 0 until e.historySize) onPaintPoint?.invoke(e.getHistoricalX(h), e.getHistoricalY(h), false)
                        onPaintPoint?.invoke(e.x, e.y, false)
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // a second finger: this is a pinch or a pan from here on
                    if (paintMoved) onPaintEnd?.invoke(false)
                    painting = false; multi = true; focus(e); renderer.touching = true
                }
                MotionEvent.ACTION_UP -> {
                    if (!paintMoved) {
                        onPaintPoint?.invoke(downX, downY, true)
                        // a flick that was over before a stroke could start is a stroke all the same
                        if (kotlin.math.hypot(e.x - downX, e.y - downY) > touchSlop) { paintMoved = true; onPaintPoint?.invoke(e.x, e.y, false) }
                    }
                    onPaintEnd?.invoke(!paintMoved)
                    painting = false
                }
                MotionEvent.ACTION_CANCEL -> { if (paintMoved) onPaintEnd?.invoke(false); painting = false }
            }
            return true
        }
        gestures.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y; multi = false; draggingObject = false; renderer.touching = true }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (draggingObject) { onDragAt?.invoke(Float.NaN, Float.NaN); onDragEnd?.invoke() }
                multi = true; draggingObject = false; focus(e)
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) {
                    val fx = (e.getX(0) + e.getX(1)) / 2; val fy = (e.getY(0) + e.getY(1)) / 2
                    pan(fx - lastFocusX, fy - lastFocusY)
                    lastFocusX = fx; lastFocusY = fy
                } else if (!multi) {
                    val dx = e.x - lastX; val dy = e.y - lastY
                    if (draggingObject) {
                        onDragAt?.invoke(e.x, e.y)
                        val (mx, my) = screenToBedDelta(dx, dy)
                        onDragObject?.invoke(mx, my)
                    } else {
                        renderer.azimuth += dx * 0.35f
                        renderer.elevation = (renderer.elevation + dy * 0.3f).coerceIn(if (screenPan) -85f else -5f, 89f)
                    }
                    lastX = e.x; lastY = e.y
                }
                requestRender()
            }
            MotionEvent.ACTION_POINTER_UP -> { lastX = e.x; lastY = e.y }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingObject) { if (e.actionMasked == MotionEvent.ACTION_CANCEL) onDragAt?.invoke(Float.NaN, Float.NaN); onDragEnd?.invoke() }
                draggingObject = false
                renderer.touching = false; requestRender() // back to full detail
            }
        }
        return true
    }

    private fun focus(e: MotionEvent) {
        lastFocusX = (e.getX(0) + e.getX(1)) / 2; lastFocusY = (e.getY(0) + e.getY(1)) / 2
    }

    private fun screenToBedDelta(dx: Float, dy: Float): Pair<Float, Float> {
        val k = renderer.distance / height.coerceAtLeast(1) * 0.75f
        val az = Math.toRadians(renderer.azimuth.toDouble())
        // screen right = (cos az, sin az), screen up(on bed) = (-sin az, cos az)
        val rx = cos(az).toFloat(); val ry = sin(az).toFloat()
        val mx = (dx * rx + dy * ry) * k
        val my = (dx * ry - dy * rx) * k
        return mx to my
    }

    private fun pan(dx: Float, dy: Float) {
        if (screenPan) {
            // along the camera's own right and up: right = (cos az, sin az, 0), up = (-sin el sin az, sin el cos az, cos el)
            val k = renderer.distance / height.coerceAtLeast(1) * 0.75f
            val az = Math.toRadians(renderer.azimuth.toDouble()); val el = Math.toRadians(renderer.elevation.toDouble())
            val se = sin(el).toFloat(); val ce = cos(el).toFloat(); val sa = sin(az).toFloat(); val ca = cos(az).toFloat()
            renderer.targetX += (-dx * ca - dy * se * sa) * k
            renderer.targetY += (-dx * sa + dy * se * ca) * k
            renderer.targetZ += dy * ce * k
            return
        }
        val (mx, my) = screenToBedDelta(dx, dy)
        renderer.targetX -= mx; renderer.targetY -= my
    }
}
