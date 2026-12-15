package app.orcamobile.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import kotlin.math.cos
import kotlin.math.sin

@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class SceneView(context: Context, val renderer: SceneRenderer) : GLSurfaceView(context) {
    var onTap: ((Float, Float) -> Unit)? = null
    /** Called while dragging a selected object with one finger after a long-press. Delta in bed mm. */
    var onDragObject: ((Float, Float) -> Unit)? = null
    var onLongPress: ((Float, Float) -> Boolean)? = null

    private var lastX = 0f
    private var lastY = 0f
    private var lastSpanX = 0f
    private var lastSpanY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var multi = false
    private var draggingObject = false

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 16, 4)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            renderer.distance = (renderer.distance / d.scaleFactor).coerceIn(30f, 3000f)
            requestRender(); return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean { onTap?.invoke(e.x, e.y); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean { renderer.fitBed(); renderer.azimuth = -50f; renderer.elevation = 35f; requestRender(); return true }
        override fun onLongPress(e: MotionEvent) {
            if (onLongPress?.invoke(e.x, e.y) == true) {
                draggingObject = true
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scale.onTouchEvent(e)
        gestures.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y; multi = false; draggingObject = false }
            MotionEvent.ACTION_POINTER_DOWN -> { multi = true; draggingObject = false; focus(e) }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) {
                    val fx = (e.getX(0) + e.getX(1)) / 2; val fy = (e.getY(0) + e.getY(1)) / 2
                    pan(fx - lastFocusX, fy - lastFocusY)
                    lastFocusX = fx; lastFocusY = fy
                } else if (!multi) {
                    val dx = e.x - lastX; val dy = e.y - lastY
                    if (draggingObject) {
                        val (mx, my) = screenToBedDelta(dx, dy)
                        onDragObject?.invoke(mx, my)
                    } else {
                        renderer.azimuth += dx * 0.35f
                        renderer.elevation = (renderer.elevation + dy * 0.3f).coerceIn(-5f, 89f)
                    }
                    lastX = e.x; lastY = e.y
                }
                requestRender()
            }
            MotionEvent.ACTION_POINTER_UP -> { lastX = e.x; lastY = e.y }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { draggingObject = false }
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
        val (mx, my) = screenToBedDelta(dx, dy)
        renderer.targetX -= mx; renderer.targetY -= my
    }
}
