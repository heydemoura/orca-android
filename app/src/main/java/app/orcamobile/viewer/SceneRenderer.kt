package app.orcamobile.viewer

import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** What the renderer should draw. Swapped atomically from the UI thread. */
data class SceneObject(val id: Long, val vertexData: FloatArray, val x: Float, val y: Float, val rotZ: Float, val scale: Float, val selected: Boolean)

data class Toolpaths(
    /** xyz pairs for GL_LINES, 6 floats/segment, ordered by layer. */
    val segments: FloatArray,
    /** rgb per segment. */
    val colors: FloatArray,
    /** segment index where each layer ends (exclusive). */
    val layerEnds: IntArray,
    val layerZ: FloatArray,
)

class SceneRenderer : GLSurfaceView.Renderer {
    @Volatile var bedW = 220f
    @Volatile var bedD = 220f
    @Volatile var bedH = 250f
    @Volatile var objects: List<SceneObject> = emptyList()
    @Volatile var toolpaths: Toolpaths? = null
    @Volatile var maxLayer = Int.MAX_VALUE
    @Volatile var minLayer = 0
    @Volatile var showToolpaths = false
    @Volatile var darkTheme = true
    /** Bed origin in G-code coordinates; toolpaths are shifted by it so the bed corner sits at 0,0. */
    @Volatile var originX = 0f
    @Volatile var originY = 0f
    private var aspect = 0.6f

    // camera
    @Volatile var azimuth = -50f
    @Volatile var elevation = 35f
    @Volatile var distance = 420f
    @Volatile var targetX = 110f
    @Volatile var targetY = 110f
    @Volatile var targetZ = 10f

    private var meshProg = 0
    private var lineProg = 0
    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val vp = FloatArray(16)
    private var width = 1
    private var height = 1

    private val meshVbos = HashMap<Long, Pair<Int, Int>>() // id -> (vbo, vertexCount)
    private val meshSources = HashMap<Long, FloatArray>()
    private var pathVbo = 0
    private var pathColVbo = 0
    private var pathSource: Toolpaths? = null
    private var gridVbo = 0
    private var gridCount = 0
    private var gridKey = ""

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        meshProg = program(
            """#version 300 es
            layout(location=0) in vec3 aPos; layout(location=1) in vec3 aNrm;
            uniform mat4 uMvp; uniform mat4 uModel;
            out vec3 vN; out vec3 vW;
            void main(){ vec4 w = uModel*vec4(aPos,1.0); vW=w.xyz; vN=mat3(uModel)*aNrm; gl_Position=uMvp*vec4(aPos,1.0);} """,
            """#version 300 es
            precision mediump float; in vec3 vN; in vec3 vW; uniform vec3 uColor; out vec4 o;
            void main(){ vec3 n=normalize(vN); if(!gl_FrontFacing) n=-n;
              vec3 l1=normalize(vec3(0.4,-0.6,0.9)); vec3 l2=normalize(vec3(-0.6,0.5,0.3));
              float d=0.35+0.55*max(dot(n,l1),0.0)+0.2*max(dot(n,l2),0.0);
              o=vec4(uColor*d,1.0);} """
        )
        lineProg = program(
            """#version 300 es
            layout(location=0) in vec3 aPos; layout(location=1) in vec3 aCol; uniform mat4 uMvp; out vec3 vC;
            void main(){ vC=aCol; gl_Position=uMvp*vec4(aPos,1.0);} """,
            """#version 300 es
            precision mediump float; in vec3 vC; uniform float uAlpha; out vec4 o; void main(){ o=vec4(vC,uAlpha);} """
        )
        glEnable(GL_DEPTH_TEST)
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        meshVbos.clear(); meshSources.clear(); pathVbo = 0; pathColVbo = 0; pathSource = null; gridKey = ""
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = max(1, w); height = max(1, h)
        glViewport(0, 0, width, height)
        val first = aspect == 0.6f
        aspect = width.toFloat() / height
        if (first) fitBed()
    }

    fun fitBed() {
        targetX = bedW / 2; targetY = bedD / 2; targetZ = 0f
        // portrait phones need to back off so the whole plate fits horizontally
        distance = max(bedW, bedD) * (if (aspect < 1f) 1.35f / aspect.coerceAtLeast(0.4f) else 1.7f)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (darkTheme) glClearColor(0.075f, 0.085f, 0.095f, 1f) else glClearColor(0.93f, 0.94f, 0.95f, 1f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)

        val aspect = width.toFloat() / height
        Matrix.perspectiveM(proj, 0, 40f, aspect, 2f, 5000f)
        val el = Math.toRadians(elevation.toDouble()); val az = Math.toRadians(azimuth.toDouble())
        val ex = targetX + (distance * cos(el) * sin(az)).toFloat()
        val ey = targetY - (distance * cos(el) * cos(az)).toFloat()
        val ez = targetZ + (distance * sin(el)).toFloat()
        Matrix.setLookAtM(view, 0, ex, ey, ez, targetX, targetY, targetZ, 0f, 0f, 1f)
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0)

        drawGrid()
        if (showToolpaths) drawToolpaths() else drawMeshes()
    }

    private fun drawGrid() {
        val key = "$bedW/$bedD/$darkTheme"
        if (key != gridKey) {
            val v = ArrayList<Float>()
            val major = if (darkTheme) floatArrayOf(0.30f, 0.34f, 0.37f) else floatArrayOf(0.62f, 0.65f, 0.68f)
            val minor = if (darkTheme) floatArrayOf(0.18f, 0.2f, 0.22f) else floatArrayOf(0.8f, 0.82f, 0.84f)
            fun line(x0: Float, y0: Float, x1: Float, y1: Float, c: FloatArray) {
                v.addAll(listOf(x0, y0, 0f, c[0], c[1], c[2], x1, y1, 0f, c[0], c[1], c[2]))
            }
            var x = 0f
            while (x <= bedW + 0.01f) { line(x, 0f, x, bedD, if ((x.toInt() % 50) == 0) major else minor); x += 10f }
            var y = 0f
            while (y <= bedD + 0.01f) { line(0f, y, bedW, y, if ((y.toInt() % 50) == 0) major else minor); y += 10f }
            val edge = floatArrayOf(0f, 0.65f, 0.62f)
            line(0f, 0f, bedW, 0f, edge); line(bedW, 0f, bedW, bedD, edge); line(bedW, bedD, 0f, bedD, edge); line(0f, bedD, 0f, 0f, edge)
            val arr = v.toFloatArray()
            if (gridVbo == 0) gridVbo = genBuffer()
            glBindBuffer(GL_ARRAY_BUFFER, gridVbo)
            glBufferData(GL_ARRAY_BUFFER, arr.size * 4, fb(arr), GL_STATIC_DRAW)
            gridCount = arr.size / 6
            gridKey = key
        }
        // bed plate (slightly below grid)
        glUseProgram(lineProg)
        glUniformMatrix4fv(glGetUniformLocation(lineProg, "uMvp"), 1, false, vp, 0)
        glUniform1f(glGetUniformLocation(lineProg, "uAlpha"), 1f)
        glBindBuffer(GL_ARRAY_BUFFER, gridVbo)
        glEnableVertexAttribArray(0); glEnableVertexAttribArray(1)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
        glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
        glDrawArrays(GL_LINES, 0, gridCount)
    }

    private fun drawMeshes() {
        val objs = objects
        // upload new meshes / drop removed ones
        val live = objs.map { it.id }.toSet()
        meshVbos.keys.filter { it !in live }.forEach { id ->
            glDeleteBuffers(1, intArrayOf(meshVbos[id]!!.first), 0); meshVbos.remove(id); meshSources.remove(id)
        }
        glUseProgram(meshProg)
        val mvp = FloatArray(16); val model = FloatArray(16)
        for (o in objs) {
            if (meshSources[o.id] !== o.vertexData) {
                val vbo = meshVbos[o.id]?.first ?: genBuffer()
                glBindBuffer(GL_ARRAY_BUFFER, vbo)
                glBufferData(GL_ARRAY_BUFFER, o.vertexData.size * 4, fb(o.vertexData), GL_STATIC_DRAW)
                meshVbos[o.id] = vbo to o.vertexData.size / 6
                meshSources[o.id] = o.vertexData
            }
            val (vbo, count) = meshVbos[o.id]!!
            Matrix.setIdentityM(model, 0)
            Matrix.translateM(model, 0, o.x, o.y, 0f)
            Matrix.rotateM(model, 0, o.rotZ, 0f, 0f, 1f)
            Matrix.scaleM(model, 0, o.scale, o.scale, o.scale)
            Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
            glUniformMatrix4fv(glGetUniformLocation(meshProg, "uMvp"), 1, false, mvp, 0)
            glUniformMatrix4fv(glGetUniformLocation(meshProg, "uModel"), 1, false, model, 0)
            if (o.selected) glUniform3f(glGetUniformLocation(meshProg, "uColor"), 0.20f, 0.85f, 0.78f)
            else glUniform3f(glGetUniformLocation(meshProg, "uColor"), 0.78f, 0.80f, 0.82f)
            glBindBuffer(GL_ARRAY_BUFFER, vbo)
            glEnableVertexAttribArray(0); glEnableVertexAttribArray(1)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
            glDrawArrays(GL_TRIANGLES, 0, count)
        }
    }

    private fun drawToolpaths() {
        val tp = toolpaths ?: return
        if (pathSource !== tp) {
            if (pathVbo == 0) { pathVbo = genBuffer(); pathColVbo = genBuffer() }
            glBindBuffer(GL_ARRAY_BUFFER, pathVbo)
            glBufferData(GL_ARRAY_BUFFER, tp.segments.size * 4, fb(tp.segments), GL_STATIC_DRAW)
            // expand per-segment colours to per-vertex
            val c = FloatArray(tp.colors.size * 2)
            for (i in 0 until tp.colors.size / 3) {
                for (k in 0 until 3) { c[i * 6 + k] = tp.colors[i * 3 + k]; c[i * 6 + 3 + k] = tp.colors[i * 3 + k] }
            }
            glBindBuffer(GL_ARRAY_BUFFER, pathColVbo)
            glBufferData(GL_ARRAY_BUFFER, c.size * 4, fb(c), GL_STATIC_DRAW)
            pathSource = tp
        }
        if (tp.layerEnds.isEmpty()) return
        val hi = min(maxLayer, tp.layerEnds.size - 1)
        val lo = max(0, min(minLayer, hi))
        val start = if (lo == 0) 0 else tp.layerEnds[lo - 1]
        val end = tp.layerEnds[hi]
        glUseProgram(lineProg)
        val m = FloatArray(16); Matrix.setIdentityM(m, 0); Matrix.translateM(m, 0, -originX, -originY, 0f)
        val mvp = FloatArray(16); Matrix.multiplyMM(mvp, 0, vp, 0, m, 0)
        glUniformMatrix4fv(glGetUniformLocation(lineProg, "uMvp"), 1, false, mvp, 0)
        glUniform1f(glGetUniformLocation(lineProg, "uAlpha"), 1f)
        glLineWidth(2f)
        glBindBuffer(GL_ARRAY_BUFFER, pathVbo)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 12, 0)
        glBindBuffer(GL_ARRAY_BUFFER, pathColVbo)
        glEnableVertexAttribArray(1)
        glVertexAttribPointer(1, 3, GL_FLOAT, false, 12, 0)
        glDrawArrays(GL_LINES, start * 2, (end - start) * 2)
    }

    /** Ray-pick the object under a screen point; returns its id or null. Uses bounding cylinders. */
    fun pick(sx: Float, sy: Float, objs: List<Pair<Long, FloatArray>>): Long? {
        // unproject to the bed plane z=0 and a little above; test against XY footprint
        val inv = FloatArray(16)
        if (!Matrix.invertM(inv, 0, vp, 0)) return null
        val nx = 2f * sx / width - 1f; val ny = 1f - 2f * sy / height
        val near = FloatArray(4); val far = FloatArray(4)
        Matrix.multiplyMV(near, 0, inv, 0, floatArrayOf(nx, ny, -1f, 1f), 0)
        Matrix.multiplyMV(far, 0, inv, 0, floatArrayOf(nx, ny, 1f, 1f), 0)
        for (i in 0..2) { near[i] /= near[3]; far[i] /= far[3] }
        var best: Long? = null; var bestT = Float.MAX_VALUE
        for ((id, box) in objs) { // box = minx,miny,minz,maxx,maxy,maxz (world)
            val t = rayBox(near, far, box)
            if (t != null && t < bestT) { bestT = t; best = id }
        }
        return best
    }

    private fun rayBox(a: FloatArray, b: FloatArray, box: FloatArray): Float? {
        var t0 = 0f; var t1 = 1f
        for (i in 0..2) {
            val d = b[i] - a[i]
            if (kotlin.math.abs(d) < 1e-6f) { if (a[i] < box[i] || a[i] > box[i + 3]) return null; continue }
            var ta = (box[i] - a[i]) / d; var tb = (box[i + 3] - a[i]) / d
            if (ta > tb) { val s = ta; ta = tb; tb = s }
            t0 = max(t0, ta); t1 = min(t1, tb)
            if (t0 > t1) return null
        }
        return t0
    }

    private fun genBuffer(): Int { val a = IntArray(1); glGenBuffers(1, a, 0); return a[0] }

    private fun fb(a: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

    private fun program(vs: String, fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val s = glCreateShader(type); glShaderSource(s, src); glCompileShader(s)
            val ok = IntArray(1); glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw RuntimeException("shader: " + glGetShaderInfoLog(s))
            return s
        }
        val p = glCreateProgram()
        glAttachShader(p, sh(GL_VERTEX_SHADER, vs)); glAttachShader(p, sh(GL_FRAGMENT_SHADER, fs)); glLinkProgram(p)
        return p
    }
}
