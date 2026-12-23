package app.orcamobile.viewer

import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * A mesh that keeps changing while it is on screen: the model being painted. The engine writes the vertices straight
 * into [data] (7 floats each: position, normal, colour number) and the renderer uploads from it, so nothing passes
 * through the Java heap. Writing and uploading both hold this object's lock; [floats] and [version] change with the
 * content, under that lock.
 */
class LiveMesh(capacity: Int) {
    val data: ByteBuffer = ByteBuffer.allocateDirect(capacity).order(ByteOrder.nativeOrder())
    var floats = 0
    var version = 0L
}

/** One model on the plate, as the renderer draws it. The list is swapped atomically from the UI thread. */
class SceneObject(
    val id: Long,
    val vertexData: FloatArray,
    /** Column-major 4×4 (OpenGL) model matrix. */
    val model: FloatArray,
    val selected: Boolean,
    val outside: Boolean = false,
    /**
     * The colour of the filament each group of the mesh prints with: r, g, b in 0..1, one triple per group. A
     * model in one part and one colour has a single group.
     */
    val palette: FloatArray = floatArrayOf(0.78f, 0.80f, 0.82f),
    /** Floats per vertex in [vertexData]: 6, or 7 when every vertex also carries its group number. */
    val stride: Int = 6,
    /** Row-major 3×3 taking mesh normals to the plate: the inverse transpose of the model matrix's linear part. */
    val normal: FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
    /** The transform mirrors the mesh, which turns its triangles inside out. */
    val mirrored: Boolean = false,
    /** minx, miny, minz, maxx, maxy, maxz on the plate; its corners are marked while the model is selected. */
    val box: FloatArray? = null,
    /** Drawn from this instead of [vertexData] when set; the colour numbers index [palette]. */
    val live: LiveMesh? = null,
)

/**
 * A volume of the selected model that isn't printed itself (a modifier, a cut-out, a support shape), drawn see-through
 * over the model so it shows wherever it sits, inside it too. [vertexData] is position + normal, 6 floats a vertex,
 * in the frame [model] places ([normal], [mirrored] as for a model); [color] is r, g, b in 0..1 and [alpha] how
 * much of it covers what is behind: the one being worked on stands out from the others.
 */
class SceneGhost(val id: Long, val vertexData: FloatArray, val model: FloatArray, val normal: FloatArray, val mirrored: Boolean, val color: FloatArray, val alpha: Float = 0.36f)

/** The prime tower as the plate shows it: a see-through block where the slicer will build it. [box] is minx, miny, 0, maxx, maxy, height. */
class SceneTower(val box: FloatArray, val brim: Float, val selected: Boolean)

/**
 * A plate of the view of all plates: its front left corner in renderer coordinates (the one on screen is at 0,0), and
 * its name, which lies on the ground before it. [target]: a model held over it would go there.
 */
class ScenePlate(val x: Float, val y: Float, val name: String, val current: Boolean, val target: Boolean = false)

/** A shape drawn on top of the models: its outline, [filled] or not. [loose]: the points are triangles by themselves, drawn without a line round them. */
class SceneMark(val points: FloatArray, val color: FloatArray, val filled: Boolean, val loose: Boolean = false)

/** Growable pos+colour vertex list for the few lines and faces drawn on top of the plate. */
private class Verts {
    var a = FloatArray(1536); var n = 0
    fun put(x: Float, y: Float, z: Float, c: FloatArray, shade: Float = 1f) {
        if (n + 6 > a.size) a = a.copyOf(a.size * 2)
        a[n++] = x; a[n++] = y; a[n++] = z; a[n++] = c[0] * shade; a[n++] = c[1] * shade; a[n++] = c[2] * shade
    }
    fun line(x0: Float, y0: Float, z0: Float, x1: Float, y1: Float, z1: Float, c: FloatArray) { put(x0, y0, z0, c); put(x1, y1, z1, c) }
    fun clear() { n = 0 }
}

/**
 * The extrusion moves of a sliced plate, laid out for the GPU: one [STRIDE]-byte record per drawn segment, ordered by
 * layer. A record is the start and end point (xyz floats in G-code millimetres, z being the top of the line), the
 * feature colour (RGB bytes) and the number of the filament that printed it (one byte), then the line width and layer
 * height as unsigned shorts where 65535 is [MAX_SIZE] mm.
 */
class Toolpaths(
    val data: ByteBuffer,
    val count: Int,
    /** Segment index where each layer ends (exclusive). */
    val layerEnds: IntArray,
    val layerZ: FloatArray,
    /** True when the file has more moves than the preview keeps. */
    val truncated: Boolean = false,
    /** Bit n is set when filament n prints something. */
    val toolMask: Long = 1L,
    /** Colour of each filament (ARGB), [MAX_TOOLS] entries. */
    val palette: IntArray = IntArray(MAX_TOOLS) { 0xFFCC9966.toInt() },
    /** The box around what is printed (minx, miny, minz, maxx, maxy, maxz in G-code coordinates), without the lines the start G-code draws; null when nothing is. */
    val bounds: FloatArray? = null,
    /** The way the layers are stacked: straight up, but for a belt printer, whose layers are tilted. */
    val up: FloatArray = floatArrayOf(0f, 0f, 1f),
) {
    /** How many different filaments print something. */
    val tools: Int get() = java.lang.Long.bitCount(toolMask)
    /** The numbers of the filaments that print something, in order. */
    val usedTools: List<Int> get() = (0 until MAX_TOOLS).filter { toolMask and (1L shl it) != 0L }

    companion object {
        const val STRIDE = 32
        const val MAX_SIZE = 4f
        const val MAX_TOOLS = 32
    }
}

/** Where the plate is seen from. One instance is shared by the plate and the preview, so both show the same view. */
class Camera {
    @Volatile var azimuth = SceneRenderer.DEFAULT_AZIMUTH
    @Volatile var elevation = SceneRenderer.DEFAULT_ELEVATION
    @Volatile var distance = 420f
    @Volatile var targetX = 110f
    @Volatile var targetY = 110f
    @Volatile var targetZ = 10f
    /** Width / height of the view the camera was last fitted to; 0 before the first fit. */
    @Volatile var aspect = 0f
    /** How far away it stood when it last took in the whole plate. */
    @Volatile var fitted = 0f
    /** As far away as it may go: more where many plates are in view. */
    @Volatile var limit = 3000f

    // What the view of all plates keeps between two pictures (Viewer3D). Its coordinates are those of the plate on screen.
    /** How many plates the camera was last fitted to, and which of them ([app.orcamobile.PlateTab.id]) stood at 0,0 then. */
    var plates = 1
    var origin = -1L
    /** Where it stood over all the plates, while the preview of one is on screen. */
    var overAll: FloatArray? = null

    /** Where it looks from, to come back to later with [restore]. */
    fun save() = floatArrayOf(azimuth, elevation, distance, targetX, targetY, targetZ, aspect)
    fun restore(v: FloatArray) {
        azimuth = v[0]; elevation = v[1]; distance = v[2]; targetX = v[3]; targetY = v[4]; targetZ = v[5]
        if (v[6] > 0f && aspect > 0f && v[6] != aspect) reshape(v[6], aspect)   // the phone was turned since
    }

    /** The view got another shape: what filled the narrower side of it still does. */
    fun reshape(from: Float, to: Float) { distance = (distance * min(from, 1f) / min(to, 1f)).coerceIn(SceneRenderer.MIN_DISTANCE, limit) }

    /**
     * Frames a box (minx, miny, minz, maxx, maxy, maxz in renderer coordinates) from where the camera stands now,
     * leaving room for what covers the bottom of the view. [room] is how much farther back than a tight fit it
     * stands: more of it where a sheet covers half the view.
     */
    fun frame(box: FloatArray, room: Float = 1.25f) {
        targetX = (box[0] + box[3]) / 2; targetY = (box[1] + box[4]) / 2; targetZ = (box[2] + box[5]) / 2
        val dx = box[3] - box[0]; val dy = box[4] - box[1]; val dz = box[5] - box[2]
        val r = sqrt(dx * dx + dy * dy + dz * dz) / 2
        val a = if (aspect > 0f) min(aspect, 1f) else 0.5625f
        val half = kotlin.math.atan(tan(Math.toRadians(SceneRenderer.FOV / 2.0)) * a)
        distance = (r / sin(half) * room).toFloat().coerceIn(SceneRenderer.MIN_DISTANCE, limit)
    }
}

class SceneRenderer(private val cam: Camera = Camera()) : GLSurfaceView.Renderer {
    companion object {
        const val FOV = 40f
        /** As close as the camera gets to what it looks at, in mm: near enough to paint a small detail. */
        const val MIN_DISTANCE = 8f
        /** What is beyond the cut is away; a face seen from behind through it is where the model is solid. */
        private const val SECTION = """if(dot(uClip.xyz,vW) > uClip.w) discard;
              if(dot(uClip.xyz,uClip.xyz) > 0.0 && gl_FrontFacing != (uFlip > 0.0)) { o=vec4(uSolid,1.0); return; }"""
        /** Stripes between two heights, with a line along each: what would be painted, told from what is. */
        private const val BAND = """if(uBand.y > uBand.x) {
              highp float px=max(fwidth(vW.z),1e-4); highp float to=min(abs(vW.z-uBand.x),abs(vW.z-uBand.y));
              if(to < px*1.3 && px > 2e-3 && px < 2.0) base=vec3(1.0); // (not on a level face, all of which is at one height)
              else if(vW.z > uBand.x-0.02 && vW.z < uBand.y+0.02 && fract((gl_FragCoord.x+gl_FragCoord.y)/22.0) < 0.6) base=uBandC; }"""
        const val DEFAULT_AZIMUTH = -35f
        const val DEFAULT_ELEVATION = 32f
        /** While the view is moving, a print is thinned out until its frame takes about this long. */
        const val MOVING_FRAME_MS = 45f
        const val MIN_MOVING_SEGMENTS = 20_000
        /** How far the name of a plate reaches out in front of it, as a part of its depth: less than the gap to the next one. */
        private const val NAME_DEPTH = 0.13f
        private val ONE_PLATE = listOf(ScenePlate(0f, 0f, "", true))

        /**
         * A filament colour as the 3D view shows it. A black spool on the dark plate, or a white one on the light
         * plate, is nudged just far enough from the background for its shape to stay readable.
         */
        fun displayColor(argb: Int, dark: Boolean): FloatArray {
            var r = ((argb shr 16) and 0xFF) / 255f; var g = ((argb shr 8) and 0xFF) / 255f; var b = (argb and 0xFF) / 255f
            val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
            if (dark && lum < 0.17f) { val k = 0.17f - lum; r += k; g += k; b += k }
            if (!dark && lum > 0.80f) { val k = lum - 0.80f; r -= k; g -= k; b -= k }
            return floatArrayOf(r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f))
        }

        /** The app's accent as the 3D view draws it: selection marks, and the part the filament tool points at. */
        fun accentColor(dark: Boolean) = if (dark) floatArrayOf(0.18f, 0.83f, 0.78f) else floatArrayOf(0.0f, 0.55f, 0.52f)
    }

    @Volatile var bedW = 220f
    @Volatile var bedD = 220f
    @Volatile var bedH = 250f
    @Volatile var objects: List<SceneObject> = emptyList()
    @Volatile var ghosts: List<SceneGhost> = emptyList()
    @Volatile var tower: SceneTower? = null
    /** All plates, when the view shows them all; empty: the one on screen alone. */
    @Volatile var plates: List<ScenePlate> = emptyList()
    /** No plate at all: the models alone, which fill this box (minx, miny, minz, maxx, maxy, maxz). */
    @Volatile var alone: FloatArray? = null
    /** On the plates beside the one on screen: their prime towers, and the footprints of models there was no memory for. */
    @Volatile var otherTowers: List<SceneTower> = emptyList()
    @Volatile var footprints: List<SceneMark> = emptyList()
    /** Four corners (x, y, z each, going round) of the cut plane to show on the plate, or null. */
    @Volatile var cutPlane: FloatArray? = null
    /** The models are cut open: what lies beyond the plane (nx, ny, nz, d: n·p > d) isn't drawn. Null: they are whole. */
    @Volatile var section: FloatArray? = null
    /** Two heights and a colour (r, g, b): what lies between them on the models is striped with it. */
    @Volatile var band: FloatArray? = null
    /** Closed outlines drawn over everything, also what is inside a model: the cut face and the connectors on it. */
    @Volatile var marks: List<SceneMark> = emptyList()
    @Volatile var toolpaths: Toolpaths? = null
    /** Colour the print by the filament that printed each line instead of by line type. */
    @Volatile var colorByTool = false
    @Volatile var maxLayer = Int.MAX_VALUE
    @Volatile var minLayer = 0
    @Volatile var showToolpaths = false
    @Volatile var darkTheme = true
    /** Moves the view centre up by this fraction of half the view height (0..1) when something covers the bottom. */
    @Volatile var centerShift = 0f
    /** Nothing lies over the view: the controls stand beside it. */
    @Volatile var uncovered = false
    /** Bed origin in G-code coordinates; toolpaths are shifted by it so the bed corner sits at 0,0. */
    @Volatile var originX = 0f
    @Volatile var originY = 0f

    var azimuth: Float get() = cam.azimuth; set(v) { cam.azimuth = v }
    var elevation: Float get() = cam.elevation; set(v) { cam.elevation = v }
    var distance: Float get() = cam.distance; set(v) { cam.distance = v }
    var targetX: Float get() = cam.targetX; set(v) { cam.targetX = v }
    var targetY: Float get() = cam.targetY; set(v) { cam.targetY = v }
    var targetZ: Float get() = cam.targetZ; set(v) { cam.targetZ = v }
    val farthest: Float get() = cam.limit

    private var meshProg = 0
    private var lineProg = 0
    private var plateProg = 0
    private var eyeX = 0f
    private var eyeY = 0f
    private var eyeZ = 0f
    private var overlayVbo = 0
    private var overlayBuf: FloatBuffer? = null
    private val faces = Verts()
    private val edges = Verts()
    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val vp = FloatArray(16)
    private val vpLock = Any()
    private var width = 1
    private var height = 1

    private val meshVbos = HashMap<Long, Pair<Int, Int>>() // id -> (vbo, vertexCount)
    private val meshSources = HashMap<Long, FloatArray>()
    private val liveSources = HashMap<Long, Pair<LiveMesh, Long>>() // id -> the live mesh in the vbo, and which version of it
    private val palTex = HashMap<Long, Int>() // id -> texture holding the group colours, one texel each
    private val palSources = HashMap<Long, FloatArray>()
    private var pathProg = 0
    private var pathVao = 0
    /** [meshProg] for a model that is cut open or shows a band: throwing pixels away costs every phone GPU, so only then. */
    private var openProg = 0
    private var pathVbo = 0
    private var pathSource: Toolpaths? = null
    /** A finger is moving the camera / the layer slider: big prints are then drawn thinned out so the view keeps up. */
    @Volatile var touching = false
    @Volatile var scrubbing = false
    /** Segments this device draws per millisecond, measured on its own frames; starts at a guess for a phone GPU. */
    private var segmentsPerMs = 6000f
    private var measured = false
    private var gridVbo = 0
    private var nameProg = 0
    private val nameTex = HashMap<String, Int>()
    private var gridKey = ""

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        fun meshProgram(open: Boolean) = program(
            """#version 300 es
            layout(location=0) in vec3 aPos; layout(location=1) in vec3 aNrm; layout(location=2) in float aGrp;
            uniform mat4 uMvp; uniform mat4 uModel; uniform mat3 uNormal; uniform vec3 uEye;
            uniform vec3 uColor; uniform float uUsePal; uniform sampler2D uPal;
            out vec3 vN; out vec3 vV; flat out vec3 vC; ${if (open) "out highp vec3 vW;" else ""}
            void main(){ vec4 w = uModel*vec4(aPos,1.0); ${if (open) "vW=w.xyz;" else ""} vV=normalize(uEye-w.xyz); vN=uNormal*aNrm;
              // a model in several parts or painted colours carries a group number per vertex; its colours are a row of texels
              vC = uUsePal > 0.5 ? texelFetch(uPal, ivec2(int(aGrp + 0.5), 0), 0).rgb : uColor;
              gl_Position=uMvp*vec4(aPos,1.0);} """,
            // uFlip is -1 for a mirrored model, whose outside faces arrive wound the other way round. uRim tints
            // the faces that turn away from the camera: a soft edge light on every model (a black filament would
            // vanish on the dark plate without it), and the accent colour on the selected one. The direction to the
            // camera comes from the vertex shader already normalised: distances in millimetres, squared, don't fit
            // the 16-bit floats that "mediump" means on many phones.
            """#version 300 es
            precision mediump float; in vec3 vN; in vec3 vV; flat in vec3 vC;
            uniform vec4 uRim; uniform float uFlip; uniform float uAlpha; out vec4 o;
            ${if (open) "in highp vec3 vW; uniform highp vec4 uClip; uniform highp vec2 uBand; uniform vec3 uBandC; uniform vec3 uSolid;" else ""}
            void main(){ vec3 n=normalize(vN); if(gl_FrontFacing != (uFlip > 0.0)) n=-n;
              ${if (open) SECTION else ""}
              vec3 l1=normalize(vec3(0.4,-0.6,0.9)); vec3 l2=normalize(vec3(-0.6,0.5,0.3));
              float d=0.35+0.55*max(dot(n,l1),0.0)+0.2*max(dot(n,l2),0.0);
              // a little light from below too: what hangs over is looked at from underneath when it is painted
              d+=0.22*max(dot(n,normalize(vec3(0.3,0.4,-0.85))),0.0);
              // the selection glow hugs the edges more tightly than the soft light on the others: a flat top seen
              // from above keeps the colour of its filament, which is what is being chosen while it is selected
              float f=pow(clamp(1.0-dot(n,normalize(vV)),0.0,1.0), uRim.a > 0.5 ? 3.5 : 2.0);
              vec3 base=vC; ${if (open) BAND else ""}
              o=vec4(mix(base*d,uRim.rgb,f*uRim.a),uAlpha);} """
        )
        meshProg = meshProgram(false)
        openProg = meshProgram(true)
        lineProg = program(
            """#version 300 es
            layout(location=0) in vec3 aPos; layout(location=1) in vec3 aCol; uniform mat4 uMvp; out vec3 vC;
            void main(){ vC=aCol; gl_Position=uMvp*vec4(aPos,1.0);} """,
            """#version 300 es
            precision mediump float; in vec3 vC; uniform float uAlpha; out vec4 o; void main(){ o=vec4(vC,uAlpha);} """
        )
        // The plate with its grid, drawn by the pixel: one line every 10 mm, a stronger one every 50, the edge in the
        // accent colour and the origin's two axes. Lines made this way are a pixel wide however near or far they are,
        // and smooth; and nothing but two triangles has to be clipped when the camera is down among them.
        plateProg = program(
            """#version 300 es
            layout(location=0) in vec3 aPos; uniform mat4 uMvp; out vec2 vP;
            void main(){ vP=aPos.xy; gl_Position=uMvp*vec4(aPos,1.0);} """,
            """#version 300 es
            precision highp float; in vec2 vP; out vec4 o;
            uniform vec2 uSize; uniform vec3 uPlate; uniform vec3 uMinor; uniform vec3 uMajor; uniform vec3 uEdge; uniform float uFill; uniform float uAxis;
            // how much of the pixel a line `width` pixels wide covers, `d` mm from its middle, a pixel being `w` mm
            float cover(float d, float w, float width){ return clamp(width*0.5+0.5-d/max(w,1e-6),0.0,1.0); }
            float grid(float step, vec2 w){
              vec2 d=abs(fract(vP/step-0.5)-0.5)*step;
              // lines that would crowd closer than a few pixels fade out instead of turning the plate grey
              vec2 show=clamp((step/max(w,vec2(1e-6))-4.0)/6.0,0.0,1.0);
              return max(cover(d.x,w.x,1.0)*show.x, cover(d.y,w.y,1.0)*show.y); }
            void main(){
              vec2 w=fwidth(vP);
              float minor=grid(10.0,w), major=grid(50.0,w);
              vec2 e=min(vP,uSize-vP);
              float edge=max(cover(e.x,w.x,2.0),cover(e.y,w.y,2.0));
              vec3 c=mix(mix(mix(uPlate,uMinor,minor),uMajor,major),uEdge,edge);
              float a=max(uFill,max(max(minor,major),edge));
              // origin axes: X red, Y green, like every slicer
              float ax=vP.x<uAxis ? cover(vP.y,w.y,5.0) : 0.0, ay=vP.y<uAxis ? cover(vP.x,w.x,5.0) : 0.0;
              c=mix(mix(c,vec3(0.95,0.30,0.28),ax),vec3(0.35,0.85,0.35),ay); a=max(a,max(ax,ay));
              if(a<0.02) discard;
              o=vec4(c,a);} """
        )
        // One extruded line = one instance, built here from its two end points. Its cross-section is a wall on the
        // camera's side and a low two-sided roof: the only faces a camera above the bed can see. The roof's slope keeps
        // lines that overlap (infill running into a wall) from fighting over the same depth. Seen close, normals are
        // rounded so a line reads as a bead of plastic; once a line is about a pixel wide each face is lit evenly,
        // which is what keeps top surfaces from shimmering.
        nameProg = program(
            """#version 300 es
            layout(location=0) in vec3 aPos; uniform mat4 uMvp; uniform vec2 uSize; out vec2 vT;
            void main(){ vec2 c=vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1)); vT=vec2(c.x, 1.0-c.y);
              gl_Position=uMvp*vec4(c*uSize, aPos.z*0.0, 1.0);} """,
            """#version 300 es
            precision mediump float; in vec2 vT; uniform sampler2D uTex; uniform vec3 uColor; out vec4 o;
            void main(){ float a=texture(uTex,vT).a; if(a<0.02) discard; o=vec4(uColor,a);} """
        )
        pathProg = program(
            """#version 300 es
            layout(location=0) in vec3 aA; layout(location=1) in vec3 aB; layout(location=2) in vec4 aCol; layout(location=3) in vec2 aSize;
            uniform mat4 uVp; uniform vec2 uOrigin; uniform vec3 uEye; uniform vec3 uUp; uniform float uPx;
            uniform vec3 uPal[32]; uniform float uByTool;
            out vec3 vN; flat out vec3 vF; flat out float vT; flat out vec3 vC;
            void main(){
              int corner = gl_VertexID / 2;
              bool atB = (gl_VertexID & 1) == 1;
              vec3 d = aB - aA; d -= uUp * dot(d, uUp); float len = length(d);
              vec3 dir = len > 1e-6 ? d / len : vec3(1.0, 0.0, 0.0);
              vec3 side = cross(uUp, dir);
              if (dot(side, uEye - aA) < 0.0) side = -side;
              float hw = aSize.x * 2.0; float h = aSize.y * 4.0;
              vec3 p = atB ? aB : aA;
              p += dir * (atB ? hw : -hw);
              vec3 n; vec3 f;
              if (corner == 0) { p += side * hw - uUp * h * 1.06; n = side; f = n; }
              else if (corner == 1) { p += side * hw - uUp * h * 0.3; n = side + uUp; f = side + uUp * 0.4; }
              else if (corner == 2) { n = uUp; f = n; }
              else { p -= side * hw + uUp * h * 0.3; n = uUp - side; f = uUp; }
              gl_Position = uVp * vec4(p.xy - uOrigin, p.z, 1.0);
              vN = n; vF = f; vC = uByTool > 0.5 ? uPal[clamp(int(aCol.a * 255.0 + 0.5), 0, 31)] : aCol.rgb;
              vT = clamp((hw * 2.0 * uPx / gl_Position.w - 1.0) * 0.5, 0.0, 1.0);} """,
            """#version 300 es
            precision mediump float; in vec3 vN; flat in vec3 vF; flat in float vT; flat in vec3 vC; out vec4 o;
            void main(){ vec3 n=normalize(mix(normalize(vF), normalize(vN), vT));
              vec3 l1=normalize(vec3(0.4,-0.6,0.9)); vec3 l2=normalize(vec3(-0.6,0.5,0.3));
              float d=0.40+0.50*max(dot(n,l1),0.0)+0.20*max(dot(n,l2),0.0);
              o=vec4(vC*d,1.0);} """
        )
        glEnable(GL_DEPTH_TEST)
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        meshVbos.clear(); meshSources.clear(); liveSources.clear(); palTex.clear(); palSources.clear(); pathVao = 0; pathVbo = 0; pathSource = null; gridVbo = 0; gridKey = ""; overlayVbo = 0; nameTex.clear()
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = max(1, w); height = max(1, h)
        glViewport(0, 0, width, height)
        val a = width.toFloat() / height
        val before = cam.aspect
        if (a == before) return
        cam.aspect = a
        // the first view, or the screen was turned: a plate seen whole still is, and what is looked at from close by stays in view
        if (before <= 0f || cam.distance == cam.fitted) fitBed() else cam.reshape(before, a)
    }

    /** Frame the whole plate: on a portrait phone the width is what limits how close the camera can get. */
    fun fitBed() {
        alone?.let { cam.frame(it); cam.fitted = distance; return }
        val r = ground()
        val bedW = r[2] - r[0]; val bedD = r[3] - r[1]
        targetX = (r[0] + r[2]) / 2; targetY = (r[1] + r[3]) / 2; targetZ = 0f
        val az = Math.toRadians(azimuth.toDouble()); val el = Math.toRadians(elevation.toDouble())
        val halfW = ((bedW * abs(cos(az)) + bedD * abs(sin(az))) / 2).toFloat()
        val halfH = ((bedW * abs(sin(az)) + bedD * abs(cos(az))) / 2 * sin(el)).toFloat()
        val t = tan(Math.toRadians(FOV / 2.0)).toFloat()
        // the vertical fit leaves room for the bars drawn over the top and bottom of the view
        val aspect = if (cam.aspect > 0f) cam.aspect else 0.5625f
        distance = max(halfW / (t * aspect) * 1.12f, halfH / t * if (uncovered) 1.5f else 2.2f)
        cam.limit = max(3000f, distance * 2f)
        cam.fitted = distance
    }

    /** The ground there is to see: the plate, or all of them with their names. minX, minY, maxX, maxY. */
    private fun ground(): FloatArray {
        alone?.let { return floatArrayOf(min(it[0], targetX), min(it[1], targetY), max(it[3], targetX), max(it[4], targetY)) }
        val all = plates
        if (all.size < 2) return floatArrayOf(0f, 0f, bedW, bedD)
        return floatArrayOf(all.minOf { it.x }, all.minOf { it.y } - bedD * NAME_DEPTH, all.maxOf { it.x } + bedW, all.maxOf { it.y } + bedD)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (darkTheme) glClearColor(0.075f, 0.085f, 0.095f, 1f) else glClearColor(0.93f, 0.94f, 0.95f, 1f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)

        val aspect = width.toFloat() / height
        // the depth range follows the camera: a fixed one wastes the precision that keeps stacked layers apart
        val g = ground()
        val reach = sqrt((g[2] - g[0]) * (g[2] - g[0]) + (g[3] - g[1]) * (g[3] - g[1])) + bedH
        Matrix.perspectiveM(proj, 0, FOV, aspect, (distance * 0.04f).coerceIn(1f, 50f), distance + reach * 2f + 500f)
        proj[9] = -centerShift // lens shift: moves the picture up without changing the perspective
        val el = Math.toRadians(elevation.toDouble()); val az = Math.toRadians(azimuth.toDouble())
        val ex = targetX + (distance * cos(el) * sin(az)).toFloat()
        val ey = targetY - (distance * cos(el) * cos(az)).toFloat()
        val ez = targetZ + (distance * sin(el)).toFloat()
        eyeX = ex; eyeY = ey; eyeZ = ez
        Matrix.setLookAtM(view, 0, ex, ey, ez, targetX, targetY, targetZ, 0f, 0f, 1f)
        synchronized(vpLock) { Matrix.multiplyMM(vp, 0, proj, 0, view, 0) }

        if (alone == null) drawGrid()
        if (showToolpaths) drawToolpaths() else { drawMeshes(); drawOverlays() }
    }

    private fun accent() = accentColor(darkTheme)

    private fun drawGrid() {
        val key = "$bedW/$bedD"
        if (key != gridKey) {
            // the plate itself: two triangles a hair under z=0 so models sitting on it don't flicker
            val zp = -0.2f
            val arr = floatArrayOf(0f, 0f, zp, bedW, 0f, zp, bedW, bedD, zp, 0f, 0f, zp, bedW, bedD, zp, 0f, bedD, zp)
            if (gridVbo == 0) gridVbo = genBuffer()
            glBindBuffer(GL_ARRAY_BUFFER, gridVbo)
            glBufferData(GL_ARRAY_BUFFER, arr.size * 4, fb(arr), GL_STATIC_DRAW)
            gridKey = key
        }
        val major = if (darkTheme) floatArrayOf(0.33f, 0.37f, 0.40f) else floatArrayOf(0.60f, 0.63f, 0.66f)
        val minor = if (darkTheme) floatArrayOf(0.20f, 0.225f, 0.245f) else floatArrayOf(0.80f, 0.82f, 0.84f)
        val plate = if (darkTheme) floatArrayOf(0.115f, 0.13f, 0.145f) else floatArrayOf(0.88f, 0.895f, 0.91f)
        val edge = accent()
        glUseProgram(plateProg)
        glUniform2f(glGetUniformLocation(plateProg, "uSize"), bedW, bedD)
        glUniform3f(glGetUniformLocation(plateProg, "uMinor"), minor[0], minor[1], minor[2])
        glUniform3f(glGetUniformLocation(plateProg, "uMajor"), major[0], major[1], major[2])
        // seen from underneath (a model being painted where it overhangs), the plate is glass: only its lines are drawn
        glUniform1f(glGetUniformLocation(plateProg, "uFill"), if (eyeZ >= 0f) 1f else 0f)
        glBindBuffer(GL_ARRAY_BUFFER, gridVbo)
        glEnableVertexAttribArray(0); glDisableVertexAttribArray(1)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 12, 0)
        val all = plates.ifEmpty { ONE_PLATE }
        val mvp = FloatArray(16)
        for (p in all) {
            Matrix.translateM(mvp, 0, vp, 0, p.x, p.y, 0f)
            glUniformMatrix4fv(glGetUniformLocation(plateProg, "uMvp"), 1, false, mvp, 0)
            // the one on screen has the accent round it and the marks of its axes; the one a held model would go to lights up
            val rim = if (p.current || p.target) edge else major
            glUniform3f(glGetUniformLocation(plateProg, "uEdge"), rim[0], rim[1], rim[2])
            val k = if (p.target) 0.22f else 0f
            glUniform3f(glGetUniformLocation(plateProg, "uPlate"), plate[0] + (edge[0] - plate[0]) * k, plate[1] + (edge[1] - plate[1]) * k, plate[2] + (edge[2] - plate[2]) * k)
            glUniform1f(glGetUniformLocation(plateProg, "uAxis"), if (p.current) min(bedW, bedD) * 0.12f else -1f)
            glDrawArrays(GL_TRIANGLES, 0, 6)
        }
        if (all.size > 1) drawNames(all)
    }

    /** The names of the plates, each lying on the ground before its plate. */
    private fun drawNames(all: List<ScenePlate>) {
        val high = bedD * NAME_DEPTH
        glUseProgram(nameProg)
        glUniform2f(glGetUniformLocation(nameProg, "uSize"), bedW, high)
        glUniform1i(glGetUniformLocation(nameProg, "uTex"), 0)
        glActiveTexture(GL_TEXTURE0)
        glBindBuffer(GL_ARRAY_BUFFER, gridVbo) // only for the attribute to have something: the corners come from the vertex number
        glDepthMask(false)
        val mvp = FloatArray(16)
        val ratio = bedW / high
        val live = HashSet<String>()
        for (p in all) {
            val key = "$ratio ${p.name}"
            live.add(key)
            val tex = nameTex.getOrPut(key) { nameTexture(p.name, ratio) }
            val c = if (p.current || p.target) accent() else if (darkTheme) floatArrayOf(0.70f, 0.74f, 0.78f) else floatArrayOf(0.32f, 0.36f, 0.40f)
            Matrix.translateM(mvp, 0, vp, 0, p.x, p.y - high, 0f)
            glUniformMatrix4fv(glGetUniformLocation(nameProg, "uMvp"), 1, false, mvp, 0)
            glUniform3f(glGetUniformLocation(nameProg, "uColor"), c[0], c[1], c[2])
            glBindTexture(GL_TEXTURE_2D, tex)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }
        glDepthMask(true)
        glBindTexture(GL_TEXTURE_2D, 0)
        nameTex.keys.filter { it !in live }.forEach { glDeleteTextures(1, intArrayOf(nameTex.remove(it)!!), 0) }
    }

    /** [name] as a picture [ratio] times as wide as it is high, cut short where it is too long. */
    private fun nameTexture(name: String, ratio: Float): Int {
        val h = 96; val w = (h * ratio).toInt().coerceIn(h, 2048)
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val paint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = -1; textSize = h * 0.62f; typeface = android.graphics.Typeface.DEFAULT_BOLD }
        val text = android.text.TextUtils.ellipsize(name, paint, w - 8f, android.text.TextUtils.TruncateAt.END).toString()
        android.graphics.Canvas(bmp).drawText(text, 4f, h * 0.68f, paint)
        val a = IntArray(1); glGenTextures(1, a, 0)
        glBindTexture(GL_TEXTURE_2D, a[0])
        android.opengl.GLUtils.texImage2D(GL_TEXTURE_2D, 0, bmp, 0)
        glGenerateMipmap(GL_TEXTURE_2D)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        bmp.recycle()
        return a[0]
    }

    private fun drawMeshes() {
        val objs = objects
        val shades = ghosts
        // upload new meshes / drop removed ones
        val live = objs.mapTo(HashSet()) { it.id }.also { ids -> shades.forEach { ids.add(it.id) } }
        meshVbos.keys.filter { it !in live }.forEach { id ->
            glDeleteBuffers(1, intArrayOf(meshVbos[id]!!.first), 0); meshVbos.remove(id); meshSources.remove(id); liveSources.remove(id)
        }
        palTex.keys.filter { it !in live }.forEach { id -> glDeleteTextures(1, intArrayOf(palTex[id]!!), 0); palTex.remove(id); palSources.remove(id) }
        val section = section; val band = band
        val prog = if (section != null || band != null) openProg else meshProg
        glUseProgram(prog)
        if (prog == openProg) {
            // a plane nothing lies beyond, and a band nothing lies in, for the one that isn't there
            val c = section ?: floatArrayOf(0f, 0f, 0f, 1f)
            glUniform4f(glGetUniformLocation(prog, "uClip"), c[0], c[1], c[2], c[3])
            val b = band ?: floatArrayOf(1f, 0f, 0f, 0f, 0f)
            glUniform2f(glGetUniformLocation(prog, "uBand"), b[0], b[1])
            glUniform3f(glGetUniformLocation(prog, "uBandC"), b[2], b[3], b[4])
            if (darkTheme) glUniform3f(glGetUniformLocation(prog, "uSolid"), 0.27f, 0.29f, 0.32f)
            else glUniform3f(glGetUniformLocation(prog, "uSolid"), 0.52f, 0.55f, 0.58f)
        }
        val mvp = FloatArray(16)
        val nrm = FloatArray(9)
        val accent = accent()
        glUniform3f(glGetUniformLocation(prog, "uEye"), eyeX, eyeY, eyeZ)
        glUniform1i(glGetUniformLocation(prog, "uPal"), 0)
        glUniform1f(glGetUniformLocation(prog, "uAlpha"), 1f)
        glActiveTexture(GL_TEXTURE0)
        for (o in objs) {
            val stride = if (o.stride == 7 || o.live != null) 7 else 6
            val lm = o.live
            if (lm != null) {
                // the engine may be writing the next picture into this very buffer: the lock keeps content and size together
                synchronized(lm) {
                    val seen = liveSources[o.id]
                    if (seen == null || seen.first !== lm || seen.second != lm.version) {
                        val vbo = meshVbos[o.id]?.first ?: genBuffer()
                        glBindBuffer(GL_ARRAY_BUFFER, vbo)
                        lm.data.position(0); lm.data.limit(lm.floats * 4)
                        glBufferData(GL_ARRAY_BUFFER, lm.floats * 4, lm.data, GL_DYNAMIC_DRAW)
                        lm.data.clear()
                        meshVbos[o.id] = vbo to lm.floats / 7
                        liveSources[o.id] = lm to lm.version
                        meshSources.remove(o.id) // the plain mesh is uploaded afresh once painting is over
                    }
                }
            } else if (meshSources[o.id] !== o.vertexData) {
                liveSources.remove(o.id)
                val vbo = meshVbos[o.id]?.first ?: genBuffer()
                glBindBuffer(GL_ARRAY_BUFFER, vbo)
                glBufferData(GL_ARRAY_BUFFER, o.vertexData.size * 4, fb(o.vertexData), GL_STATIC_DRAW)
                meshVbos[o.id] = vbo to o.vertexData.size / stride
                meshSources[o.id] = o.vertexData
            }
            val (vbo, count) = meshVbos[o.id]!!
            val model = o.model
            Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
            glUniformMatrix4fv(glGetUniformLocation(prog, "uMvp"), 1, false, mvp, 0)
            glUniformMatrix4fv(glGetUniformLocation(prog, "uModel"), 1, false, model, 0)
            for (r in 0..2) for (c in 0..2) nrm[c * 3 + r] = o.normal[r * 3 + c] // row-major → OpenGL's column-major
            glUniformMatrix3fv(glGetUniformLocation(prog, "uNormal"), 1, false, nrm, 0)
            glUniform1f(glGetUniformLocation(prog, "uFlip"), if (o.mirrored) -1f else 1f)
            // A model always shows the colours of its filaments, selected or not: that is what is being chosen when a
            // filament is picked for it. Selection is the accent glowing on its edges and the corner marks drawn
            // afterwards; a model that doesn't fit the plate turns red.
            val c = o.palette
            val grouped = stride == 7 && !o.outside && c.size >= 6
            if (o.outside) glUniform3f(glGetUniformLocation(prog, "uColor"), 0.92f, 0.33f, 0.30f)
            else glUniform3f(glGetUniformLocation(prog, "uColor"), c[0], c[1], c[2])
            glUniform1f(glGetUniformLocation(prog, "uUsePal"), if (grouped) 1f else 0f)
            if (grouped) {
                var tex = palTex[o.id]
                val fresh = tex == null
                if (tex == null) { val a = IntArray(1); glGenTextures(1, a, 0); tex = a[0]; palTex[o.id] = tex }
                glBindTexture(GL_TEXTURE_2D, tex)
                if (fresh) {
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                }
                if (fresh || palSources[o.id]?.contentEquals(c) != true) {
                    val n = c.size / 3
                    val px = ByteBuffer.allocateDirect(n * 4)
                    for (i in 0 until n) { for (k in 0..2) px.put((c[i * 3 + k] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()); px.put(255.toByte()) }
                    px.position(0)
                    glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, n, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, px)
                    palSources[o.id] = c
                }
            }
            // strong enough to read as "selected" on any colour, thin enough that the filament colour still shows
            if (o.selected) glUniform4f(glGetUniformLocation(prog, "uRim"), accent[0], accent[1], accent[2], 0.9f)
            else if (darkTheme) glUniform4f(glGetUniformLocation(prog, "uRim"), 0.80f, 0.85f, 0.90f, 0.22f)
            else glUniform4f(glGetUniformLocation(prog, "uRim"), 0.22f, 0.27f, 0.32f, 0.22f)
            glBindBuffer(GL_ARRAY_BUFFER, vbo)
            glEnableVertexAttribArray(0); glEnableVertexAttribArray(1)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, stride * 4, 0)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, stride * 4, 12)
            if (stride == 7) { glEnableVertexAttribArray(2); glVertexAttribPointer(2, 1, GL_FLOAT, false, stride * 4, 24) }
            else glDisableVertexAttribArray(2)
            glDrawArrays(GL_TRIANGLES, 0, count)
        }
        glDisableVertexAttribArray(2)
        glBindTexture(GL_TEXTURE_2D, 0)
        if (shades.isEmpty()) return
        // See-through and in front of everything: a modifier is most often inside its model. Neither tested against
        // the depth buffer nor written to it, so its own far side shows through its near side as well: the far
        // side is drawn first and the near side over it, or the order its triangles come in would show as stripes.
        glDisable(GL_DEPTH_TEST); glDepthMask(false)
        glEnable(GL_CULL_FACE)
        val alphaAt = glGetUniformLocation(prog, "uAlpha")
        glUniform1f(glGetUniformLocation(prog, "uUsePal"), 0f)
        glUniform4f(glGetUniformLocation(prog, "uRim"), 1f, 1f, 1f, 0.25f)
        for (g in shades) {
            if (meshSources[g.id] !== g.vertexData) {
                val vbo = meshVbos[g.id]?.first ?: genBuffer()
                glBindBuffer(GL_ARRAY_BUFFER, vbo)
                glBufferData(GL_ARRAY_BUFFER, g.vertexData.size * 4, fb(g.vertexData), GL_STATIC_DRAW)
                meshVbos[g.id] = vbo to g.vertexData.size / 6
                meshSources[g.id] = g.vertexData
            }
            val (vbo, count) = meshVbos[g.id]!!
            Matrix.multiplyMM(mvp, 0, vp, 0, g.model, 0)
            glUniformMatrix4fv(glGetUniformLocation(prog, "uMvp"), 1, false, mvp, 0)
            glUniformMatrix4fv(glGetUniformLocation(prog, "uModel"), 1, false, g.model, 0)
            for (r in 0..2) for (c in 0..2) nrm[c * 3 + r] = g.normal[r * 3 + c]
            glUniformMatrix3fv(glGetUniformLocation(prog, "uNormal"), 1, false, nrm, 0)
            glUniform1f(glGetUniformLocation(prog, "uFlip"), if (g.mirrored) -1f else 1f)
            glUniform3f(glGetUniformLocation(prog, "uColor"), g.color[0], g.color[1], g.color[2])
            glUniform1f(alphaAt, g.alpha)
            glBindBuffer(GL_ARRAY_BUFFER, vbo)
            glEnableVertexAttribArray(0); glEnableVertexAttribArray(1)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
            // a mirrored shape has its triangles wound the other way round: what faces the eye is then what GL calls the back
            glCullFace(if (g.mirrored) GL_BACK else GL_FRONT); glDrawArrays(GL_TRIANGLES, 0, count)
            glCullFace(if (g.mirrored) GL_FRONT else GL_BACK); glDrawArrays(GL_TRIANGLES, 0, count)
        }
        glDisable(GL_CULL_FACE); glCullFace(GL_BACK)
        glDepthMask(true); glEnable(GL_DEPTH_TEST)
    }

    /** What is drawn over the models: corner marks on the selected one, the prime tower, the cut plane. */
    private fun drawOverlays() {
        val accent = accent()
        faces.clear(); edges.clear()
        objects.firstOrNull { it.selected }?.box?.let { b ->
            // three short strokes at each corner of the model's box
            val lx = min((b[3] - b[0]) * 0.22f, 14f); val ly = min((b[4] - b[1]) * 0.22f, 14f); val lz = min((b[5] - b[2]) * 0.22f, 14f)
            for (ix in 0..1) for (iy in 0..1) for (iz in 0..1) {
                val x = b[ix * 3]; val y = b[1 + iy * 3]; val z = b[2 + iz * 3]
                edges.line(x, y, z, x + if (ix == 0) lx else -lx, y, z, accent)
                edges.line(x, y, z, x, y + if (iy == 0) ly else -ly, z, accent)
                edges.line(x, y, z, x, y, z + if (iz == 0) lz else -lz, accent)
            }
        }
        for (t in listOfNotNull(tower) + otherTowers) {
            val b = t.box
            val c = if (t.selected) accent else if (darkTheme) floatArrayOf(0.62f, 0.68f, 0.74f) else floatArrayOf(0.36f, 0.41f, 0.46f)
            val x0 = b[0]; val y0 = b[1]; val x1 = b[3]; val y1 = b[4]; val z1 = b[5]
            fun quad(ax: Float, ay: Float, az: Float, bx: Float, by: Float, bz: Float, cx: Float, cy: Float, cz: Float, dx: Float, dy: Float, dz: Float, shade: Float) {
                faces.put(ax, ay, az, c, shade); faces.put(bx, by, bz, c, shade); faces.put(cx, cy, cz, c, shade)
                faces.put(ax, ay, az, c, shade); faces.put(cx, cy, cz, c, shade); faces.put(dx, dy, dz, c, shade)
            }
            quad(x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, 1f)
            quad(x0, y0, 0f, x1, y0, 0f, x1, y0, z1, x0, y0, z1, 0.8f); quad(x0, y1, 0f, x1, y1, 0f, x1, y1, z1, x0, y1, z1, 0.8f)
            quad(x0, y0, 0f, x0, y1, 0f, x0, y1, z1, x0, y0, z1, 0.62f); quad(x1, y0, 0f, x1, y1, 0f, x1, y1, z1, x1, y0, z1, 0.62f)
            for (z in floatArrayOf(0.05f, z1)) {
                edges.line(x0, y0, z, x1, y0, z, c); edges.line(x1, y0, z, x1, y1, z, c); edges.line(x1, y1, z, x0, y1, z, c); edges.line(x0, y1, z, x0, y0, z, c)
            }
            edges.line(x0, y0, 0f, x0, y0, z1, c); edges.line(x1, y0, 0f, x1, y0, z1, c); edges.line(x1, y1, 0f, x1, y1, z1, c); edges.line(x0, y1, 0f, x0, y1, z1, c)
            if (t.brim > 0.5f) {
                // the brim it stands on
                val m = t.brim; val z = 0.05f
                edges.line(x0 - m, y0 - m, z, x1 + m, y0 - m, z, c); edges.line(x1 + m, y0 - m, z, x1 + m, y1 + m, z, c)
                edges.line(x1 + m, y1 + m, z, x0 - m, y1 + m, z, c); edges.line(x0 - m, y1 + m, z, x0 - m, y0 - m, z, c)
            }
        }
        cutPlane?.takeIf { it.size >= 9 }?.let { q ->
            val n = q.size / 3
            for (k in 1 until n - 1) for (i in intArrayOf(0, k, k + 1)) faces.put(q[i * 3], q[i * 3 + 1], q[i * 3 + 2], accent)
            for (i in 0 until n) { val j = (i + 1) % n; edges.line(q[i * 3], q[i * 3 + 1], q[i * 3 + 2], q[j * 3], q[j * 3 + 1], q[j * 3 + 2], accent) }
        }
        fun put(m: SceneMark) {
            val p = m.points; val n = p.size / 3
            if (m.loose) { for (k in 0 until n) faces.put(p[k * 3], p[k * 3 + 1], p[k * 3 + 2], m.color); return }
            for (i in 0 until n) {
                val j = (i + 1) % n
                edges.line(p[i * 3], p[i * 3 + 1], p[i * 3 + 2], p[j * 3], p[j * 3 + 1], p[j * 3 + 2], m.color)
                if (m.filled && i in 1 until n - 1) for (k in intArrayOf(0, i, j)) faces.put(p[k * 3], p[k * 3 + 1], p[k * 3 + 2], m.color)
            }
        }
        footprints.forEach(::put)
        drawLayer(false)
        val marks = marks
        if (marks.isEmpty()) return
        faces.clear(); edges.clear()
        marks.forEach(::put)
        glDisable(GL_DEPTH_TEST)
        drawLayer(true)
        glEnable(GL_DEPTH_TEST)
    }

    /** Draws what is in [faces] and [edges]: the faces see-through, the edges solid. */
    private fun drawLayer(strong: Boolean) {
        if (faces.n == 0 && edges.n == 0) return
        glUseProgram(lineProg)
        glUniformMatrix4fv(glGetUniformLocation(lineProg, "uMvp"), 1, false, vp, 0)
        if (overlayVbo == 0) overlayVbo = genBuffer()
        glBindBuffer(GL_ARRAY_BUFFER, overlayVbo)
        glEnableVertexAttribArray(0); glEnableVertexAttribArray(1)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
        glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
        fun upload(v: Verts) {
            var buf = overlayBuf
            if (buf == null || buf.capacity() < v.n) {
                buf = ByteBuffer.allocateDirect(max(v.n, 4096) * 4).order(ByteOrder.nativeOrder()).asFloatBuffer(); overlayBuf = buf
            }
            buf.clear(); buf.put(v.a, 0, v.n); buf.position(0)
            glBufferData(GL_ARRAY_BUFFER, v.n * 4, buf, GL_DYNAMIC_DRAW)
        }
        if (faces.n > 0) {
            // see-through, and not written to the depth buffer, so what is behind still shows
            upload(faces)
            glUniform1f(glGetUniformLocation(lineProg, "uAlpha"), if (strong) 0.65f else 0.3f)
            glDepthMask(false)
            glDrawArrays(GL_TRIANGLES, 0, faces.n / 6)
            glDepthMask(true)
        }
        if (edges.n > 0) {
            upload(edges)
            glUniform1f(glGetUniformLocation(lineProg, "uAlpha"), 1f)
            glLineWidth(if (strong) 3f else 2f)
            glDrawArrays(GL_LINES, 0, edges.n / 6)
            glLineWidth(1f)
        }
    }

    private fun drawToolpaths() {
        val tp = toolpaths
        if (pathSource !== tp) {
            if (pathVbo == 0) {
                pathVbo = genBuffer()
                val a = IntArray(1); glGenVertexArrays(1, a, 0); pathVao = a[0]
                glBindVertexArray(pathVao)
                for (i in 0..3) { glEnableVertexAttribArray(i); glVertexAttribDivisor(i, 1) }
                glBindVertexArray(0)
            }
            glBindBuffer(GL_ARRAY_BUFFER, pathVbo)
            if (tp == null) glBufferData(GL_ARRAY_BUFFER, 0, null, GL_STATIC_DRAW)
            else glBufferData(GL_ARRAY_BUFFER, tp.count * Toolpaths.STRIDE, tp.data.duplicate().position(0), GL_STATIC_DRAW)
            pathSource = tp
        }
        if (tp == null || tp.layerEnds.isEmpty()) return
        val hi = min(maxLayer, tp.layerEnds.size - 1)
        val lo = max(0, min(minLayer, hi))
        val start = if (lo == 0) 0 else tp.layerEnds[lo - 1]
        val end = tp.layerEnds[hi]
        if (end <= start) return
        // While the view is moving, a print too big to redraw in time is drawn from every n-th segment only; the
        // budget comes from how fast this device drew its previous frames, so it suits a slow phone and a fast one.
        val n = end - start
        val budget = max(MIN_MOVING_SEGMENTS, (segmentsPerMs * MOVING_FRAME_MS).toInt())
        val step = if ((touching || scrubbing) && n > budget) (n + budget - 1) / budget else 1
        val count = (n + step - 1) / step
        val stride = Toolpaths.STRIDE * step
        val off = start * Toolpaths.STRIDE
        glUseProgram(pathProg)
        glUniformMatrix4fv(glGetUniformLocation(pathProg, "uVp"), 1, false, vp, 0)
        glUniform2f(glGetUniformLocation(pathProg, "uOrigin"), originX, originY)
        glUniform3f(glGetUniformLocation(pathProg, "uEye"), eyeX + originX, eyeY + originY, eyeZ)
        glUniform3f(glGetUniformLocation(pathProg, "uUp"), tp.up[0], tp.up[1], tp.up[2])
        glUniform1f(glGetUniformLocation(pathProg, "uPx"), proj[5] * height * 0.5f)
        glUniform1f(glGetUniformLocation(pathProg, "uByTool"), if (colorByTool) 1f else 0f)
        if (colorByTool) {
            val pal = FloatArray(Toolpaths.MAX_TOOLS * 3)
            for (i in 0 until Toolpaths.MAX_TOOLS) displayColor(tp.palette[i], darkTheme).copyInto(pal, i * 3)
            glUniform3fv(glGetUniformLocation(pathProg, "uPal"), Toolpaths.MAX_TOOLS, pal, 0)
        }
        glBindVertexArray(pathVao)
        glBindBuffer(GL_ARRAY_BUFFER, pathVbo)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, stride, off)
        glVertexAttribPointer(1, 3, GL_FLOAT, false, stride, off + 12)
        glVertexAttribPointer(2, 4, GL_UNSIGNED_BYTE, true, stride, off + 24)
        glVertexAttribPointer(3, 2, GL_UNSIGNED_SHORT, true, stride, off + 28)
        val timed = count >= MIN_MOVING_SEGMENTS
        if (timed) glFinish()
        val t0 = System.nanoTime()
        glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 8, count)
        if (timed) {
            glFinish()
            val ms = (System.nanoTime() - t0) / 1e6f
            val rate = count / max(ms, 0.25f)
            segmentsPerMs = if (measured) segmentsPerMs * 0.6f + rate * 0.4f else rate
            measured = true
            if (ms > 250f) Log.d("OrcaCore", "slow preview frame: $count segments (every ${step}th) in ${ms.toInt()} ms")
        }
        glBindVertexArray(0)
    }

    /** World-space ray through a screen point: (near point, far point), or null before the first frame. */
    fun ray(sx: Float, sy: Float): Pair<FloatArray, FloatArray>? {
        val inv = FloatArray(16)
        val ok = synchronized(vpLock) { Matrix.invertM(inv, 0, vp, 0) }
        if (!ok) return null
        val nx = 2f * sx / width - 1f; val ny = 1f - 2f * sy / height
        val near = FloatArray(4); val far = FloatArray(4)
        Matrix.multiplyMV(near, 0, inv, 0, floatArrayOf(nx, ny, -1f, 1f), 0)
        Matrix.multiplyMV(far, 0, inv, 0, floatArrayOf(nx, ny, 1f, 1f), 0)
        for (i in 0..2) { near[i] /= near[3]; far[i] /= far[3] }
        return near to far
    }

    /** Where the ray through a screen point meets the level [z] above the plate, in renderer coordinates; null when it doesn't before the eye. */
    fun groundAt(sx: Float, sy: Float, z: Float): FloatArray? {
        val (near, far) = ray(sx, sy) ?: return null
        val d = far[2] - near[2]
        if (abs(d) < 1e-3f) return null
        val t = (z - near[2]) / d
        return if (t < 0f || t > 1f) null else floatArrayOf(near[0] + (far[0] - near[0]) * t, near[1] + (far[1] - near[1]) * t)
    }

    /** Pick the object whose bounding box (minx,miny,minz,maxx,maxy,maxz, world) the screen point hits first. */
    fun pick(sx: Float, sy: Float, objs: List<Pair<Long, FloatArray>>): Long? {
        val (near, far) = ray(sx, sy) ?: return null
        var best: Long? = null; var bestT = Float.MAX_VALUE
        for ((id, box) in objs) {
            val t = rayBox(near, far, box)
            if (t != null && t < bestT) { bestT = t; best = id }
        }
        return best
    }

    /** Where the segment a→b enters the box (minx, miny, minz, maxx, maxy, maxz), as a fraction of the way from a to b; null if it misses. */
    fun rayBox(a: FloatArray, b: FloatArray, box: FloatArray): Float? {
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
