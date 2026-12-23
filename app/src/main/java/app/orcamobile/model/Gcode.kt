package app.orcamobile.model

import android.util.Log
import app.orcamobile.viewer.Toolpaths
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class GcodeStats(
    val printTime: String? = null,
    val filamentGrams: String? = null,
    val filamentMm: String? = null,
    val layers: Int = 0,
    val sizeBytes: Long = 0,
)

/**
 * A belt printer prints in tilted layers, and its G-code is in the coordinates of its axes: how far the belt has run and
 * how high up the tilted gantry the nozzle is. This takes them back to the plate the models were laid out on, as the
 * desktop's preview does (BeltTransformPipeline::build_gcode_back_transform). [m] is 3 rows of x, y, z and a shift.
 */
class BeltFrame(private val m: DoubleArray, /** What the layers are stacked along, on the plate. */ val up: FloatArray) {
    fun x(x: Float, y: Float, z: Float) = (m[0] * x + m[1] * y + m[2] * z + m[3]).toFloat()
    fun y(x: Float, y: Float, z: Float) = (m[4] * x + m[5] * y + m[6] * z + m[7]).toFloat()
    fun z(x: Float, y: Float, z: Float) = (m[8] * x + m[9] * y + m[10] * z + m[11]).toFloat()

    companion object {
        private const val EDGE = 256 * 1024

        /** Null for the G-code of any other printer. Orca writes the settings at the end of the file. */
        fun of(file: File): BeltFrame? = runCatching {
            java.io.RandomAccessFile(file, "r").use { f ->
                fun part(from: Long, size: Int) = ByteArray(size).let { b -> f.seek(from); f.readFully(b); String(b, Charsets.ISO_8859_1) }
                val size = min(EDGE.toLong(), f.length()).toInt()
                val said = HashMap<String, String>()
                part(f.length() - size, size).lineSequence().forEach { l -> if (l.startsWith("; ")) l.indexOf(" = ").let { if (it > 2) said[l.substring(2, it)] = l.substring(it + 3).trim() } }
                read(said)
            }
        }.getOrNull()

        fun read(said: Map<String, String>): BeltFrame? {
            if (said["belt_printer"] != "1") return null
            val about = said["belt_slice_rotation"]
            val turn = Math.toRadians(said["belt_slice_rotation_angle"]?.toDoubleOrNull() ?: return null)
            val tilt = if (said["belt_frame_tilt_decouple"] == "1") Math.toRadians(said["belt_frame_tilt_angle"]?.toDoubleOrNull() ?: 0.0) else turn
            // the axes of the machine to those of the plate: MachineFrameTransform, undone
            val s = sin(tilt); val leans = (about == "x" || about == "y") && abs(s) > 1e-4
            val k = if (leans) abs(s) else 1.0; val cot = if (leans) cos(tilt) / s else 0.0
            val frame = when {
                about == "x" -> arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, k, 0.0), doubleArrayOf(0.0, -cot * k, 1.0))
                about == "y" -> arrayOf(doubleArrayOf(k, 0.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(cot * k, 0.0, 1.0))
                else -> arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, 1.0))
            }
            // then which axis of the plate each of them is: "pos_y", "neg_y", or "rev_y", counted back from the far end
            val corners = said["printable_area"].orEmpty().split(',').mapNotNull { p -> p.split('x').mapNotNull { it.toDoubleOrNull() }.takeIf { it.size == 2 } }
            val far = doubleArrayOf(corners.maxOfOrNull { it[0] } ?: 0.0, corners.maxOfOrNull { it[1] } ?: 0.0, said["printable_height"]?.toDoubleOrNull() ?: 0.0)
            val m = DoubleArray(12); val given = BooleanArray(3)
            for (i in 0..2) {
                val way = said["gcode_remap_" + "xyz"[i]] ?: ("pos_" + "xyz"[i])
                val axis = "xyz".indexOf(way.last()); if (axis < 0 || given[axis]) return null
                given[axis] = true
                val sign = if (way.startsWith("pos")) 1.0 else -1.0
                for (c in 0..2) m[axis * 4 + c] = sign * frame[i][c]
                if (way.startsWith("rev")) m[axis * 4 + 3] = far[axis]
            }
            val up = when (about) {
                "x" -> floatArrayOf(0f, sin(turn).toFloat(), cos(turn).toFloat())
                "y" -> floatArrayOf(-sin(turn).toFloat(), 0f, cos(turn).toFloat())
                else -> floatArrayOf(0f, 0f, 1f)
            }
            return BeltFrame(m, up)
        }
    }
}

object Gcode {
    /** Orca's feature names and colours, in the order the legend shows them. */
    val featureColors: Map<String, Int> = linkedMapOf(
        "Outer wall" to 0xFFFF7F00.toInt(),
        "Inner wall" to 0xFFFFE64D.toInt(),
        "Overhang wall" to 0xFF0000FF.toInt(),
        "Sparse infill" to 0xFFB03029.toInt(),
        "Internal solid infill" to 0xFF9654CC.toInt(),
        "Top surface" to 0xFFF0473D.toInt(),
        "Bottom surface" to 0xFF6EA0FA.toInt(),
        "Bridge" to 0xFF4D80BA.toInt(),
        "Gap infill" to 0xFFFFFFFF.toInt(),
        "Skirt" to 0xFF00876E.toInt(),
        "Brim" to 0xFF00876E.toInt(),
        "Support" to 0xFF00FF00.toInt(),
        "Support interface" to 0xFF00D700.toInt(),
        "Support transition" to 0xFF004000.toInt(),
        "Prime tower" to 0xFFB3B3B3.toInt(),
        "Ironing" to 0xFFFF8C69.toInt(),
        "Custom" to 0xFF5ED194.toInt(),
    )

    /** What other slicers call the same features, so G-code made elsewhere is coloured too. */
    private val aliases = mapOf(
        "Internal Bridge" to "Bridge",
        // PrusaSlicer / SuperSlicer
        "External perimeter" to "Outer wall", "Perimeter" to "Inner wall", "Overhang perimeter" to "Overhang wall",
        "Internal infill" to "Sparse infill", "Solid infill" to "Internal solid infill", "Top solid infill" to "Top surface",
        "Bridge infill" to "Bridge", "Gap fill" to "Gap infill", "Skirt/Brim" to "Skirt",
        "Support material" to "Support", "Support material interface" to "Support interface", "Wipe tower" to "Prime tower",
        // Cura
        "WALL-OUTER" to "Outer wall", "WALL-INNER" to "Inner wall", "FILL" to "Sparse infill", "SKIN" to "Top surface",
        "SUPPORT" to "Support", "SUPPORT-INTERFACE" to "Support interface", "SKIRT" to "Skirt", "PRIME-TOWER" to "Prime tower",
    )
    private const val OTHER = 0xFFCC9966.toInt()
    /** What the printer's own G-code draws (a line to prime the nozzle, at the edge of the plate) is no part of the print. */
    private val CUSTOM = featureColors.getValue("Custom")

    private fun colorOf(feature: String): Int = featureColors[feature] ?: aliases[feature]?.let { featureColors[it] } ?: OTHER

    /** Moves that stay this close (mm) to a straight line are drawn as one segment. */
    private const val MERGE_TOLERANCE = 0.02f

    /**
     * Reads the extrusion moves of a G-code file into [Toolpaths]: one record per drawn segment with its feature
     * colour, the filament that printed it, line width and layer height, grouped by layer. Handles absolute/relative
     * modes, G2/G3 arcs and both of Orca's comment dialects (";TYPE:" and Bambu's "; FEATURE:").
     * [palette] gives the colour of each filament; without it the colours written in the file are used.
     */
    fun parse(file: File, maxSegments: Int = 2_000_000, palette: List<Int>? = null): Pair<Toolpaths, GcodeStats> {
        val t0 = System.nanoTime()
        val belt = BeltFrame.of(file)
        var moves = 0
        val maxBytes = maxSegments * Toolpaths.STRIDE
        var buf = ByteBuffer.allocateDirect(min(1 shl 20, maxBytes)).order(ByteOrder.nativeOrder())
        val layerEnds = IntArrayList()
        val layerZ = FloatArrayList(256)
        var x = 0f; var y = 0f; var z = 0f; var e = 0f
        var absXYZ = true; var absE = true
        var color = OTHER
        // the filament in use: "T1", or Orca's "; MANUAL_TOOL_CHANGE T1" when filaments are swapped by hand
        var tool = 0; var toolsSeen = 0L
        var fileColours: List<Int>? = null
        var width = 0.45f; var height = 0.2f; var heightKnown = false
        var printTime: String? = null; var grams: String? = null; var mm: String? = null
        var lastLayerZ = -1f
        var segCount = 0
        var truncated = false
        // Orca marks layers in comments (;LAYER_CHANGE or "; CHANGE_LAYER" on Bambu printers). When they exist they
        // decide the layers, so vase mode and Z hops don't split one; otherwise a layer starts when extrusion Z changes.
        var markers = false; var pendingLayer = false; var markerZ = Float.NaN
        var layerCountHint = 0
        fun value(line: String) = line.substringAfter(if (line.contains('=')) "=" else ":").trim()

        // The segment being built, A→B. Later moves extend it while every point passed stays within MERGE_TOLERANCE of
        // the line from A: [loX,loY]..[hiX,hiY] is the wedge of directions from A that still satisfies all of them.
        var has = false
        var ax = 0f; var ay = 0f; var az = 0f; var bx = 0f; var by = 0f; var bz = 0f
        var pc = 0; var pt = 0; var pw = 0f; var ph = 0f
        var loX = 0f; var loY = 0f; var hiX = 0f; var hiY = 0f; var reach = 0f; var mergeable = false
        // the box around the print itself
        val box = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)

        fun flush() {
            if (!has) return
            has = false
            if (belt != null) {
                // the points were kept as the printer counts them, in which a layer is level
                val x0 = ax; val y0 = ay; val z0 = az; val x1 = bx; val y1 = by; val z1 = bz
                ax = belt.x(x0, y0, z0); ay = belt.y(x0, y0, z0); az = belt.z(x0, y0, z0)
                bx = belt.x(x1, y1, z1); by = belt.y(x1, y1, z1); bz = belt.z(x1, y1, z1)
            }
            if (pc != CUSTOM) {
                box[0] = min(box[0], min(ax, bx)); box[1] = min(box[1], min(ay, by)); box[2] = min(box[2], min(az, bz))
                box[3] = max(box[3], max(ax, bx)); box[4] = max(box[4], max(ay, by)); box[5] = max(box[5], max(az, bz))
            }
            if (segCount >= maxSegments) { truncated = true; return }
            if (buf.remaining() < Toolpaths.STRIDE) {
                val bigger = ByteBuffer.allocateDirect(min(buf.capacity().toLong() * 2, maxBytes.toLong()).toInt()).order(ByteOrder.nativeOrder())
                buf.flip(); bigger.put(buf); buf = bigger
            }
            buf.putFloat(ax); buf.putFloat(ay); buf.putFloat(az); buf.putFloat(bx); buf.putFloat(by); buf.putFloat(bz)
            buf.put((pc shr 16).toByte()); buf.put((pc shr 8).toByte()); buf.put(pc.toByte()); buf.put(pt.toByte())
            buf.putShort((pw.coerceIn(0.05f, Toolpaths.MAX_SIZE) / Toolpaths.MAX_SIZE * 65535f).toInt().toShort())
            buf.putShort((ph.coerceIn(0.02f, Toolpaths.MAX_SIZE) / Toolpaths.MAX_SIZE * 65535f).toInt().toShort())
            segCount++
        }

        fun newLayerIfNeeded(zNow: Float) {
            if (markers) {
                if (pendingLayer || layerZ.size == 0) {
                    flush()
                    if (layerZ.size > 0) layerEnds.add(segCount)
                    layerZ.add(if (markerZ.isNaN()) zNow else markerZ); pendingLayer = false
                }
            } else if (lastLayerZ < 0f || abs(zNow - lastLayerZ) >= 0.03f) {
                flush()
                if (layerZ.size > 0) layerEnds.add(segCount)
                if (!heightKnown && lastLayerZ >= 0f && zNow - lastLayerZ in 0.03f..1.2f) height = zNow - lastLayerZ
                layerZ.add(zNow); lastLayerZ = zNow
            }
        }

        /** Narrows the wedge so that the point at ([vx],[vy]) from A, [d] away, stays within tolerance. */
        fun narrow(vx: Float, vy: Float, d: Float, first: Boolean) {
            val s = min(MERGE_TOLERANCE / d, 0.5f); val c = sqrt(1f - s * s)
            val ux = vx / d; val uy = vy / d
            val lx = ux * c + uy * s; val ly = -ux * s + uy * c // turned clockwise
            val hx = ux * c - uy * s; val hy = ux * s + uy * c  // turned anticlockwise
            if (first || loX * ly - loY * lx > 0f) { loX = lx; loY = ly }
            if (first || hx * hiY - hy * hiX > 0f) { hiX = hx; hiY = hy }
        }

        fun addSeg(x0: Float, y0: Float, z0: Float, x1: Float, y1: Float, z1: Float) {
            moves++
            newLayerIfNeeded(z1)
            if (has && mergeable && z0 == z1 && z1 == bz && pc == color && pt == tool && pw == width && ph == height &&
                abs(bx - x0) < 1e-4f && abs(by - y0) < 1e-4f) {
                val vx = x1 - ax; val vy = y1 - ay; val d = sqrt(vx * vx + vy * vy)
                if (d > reach && loX * vy - loY * vx >= 0f && vx * hiY - vy * hiX >= 0f) {
                    bx = x1; by = y1; reach = d; narrow(vx, vy, d, false); return
                }
            }
            flush()
            has = true; ax = x0; ay = y0; az = z0; bx = x1; by = y1; bz = z1; pc = color; pt = tool; pw = width; ph = height
            toolsSeen = toolsSeen or (1L shl tool)
            val vx = x1 - x0; val vy = y1 - y0; val d = sqrt(vx * vx + vy * vy)
            mergeable = z0 == z1 && d > 1e-5f
            if (mergeable) { reach = d; narrow(vx, vy, d, true) }
        }

        file.bufferedReader().useLines { lines ->
            for (raw in lines) {
                if (raw.isEmpty()) continue
                if (raw[0] == ';') {
                    when {
                        raw.startsWith(";TYPE:") -> color = colorOf(raw.substring(6).trim())
                        raw.startsWith("; FEATURE:") -> color = colorOf(raw.substring(10).trim())
                        raw.startsWith(";WIDTH:") -> raw.substring(7).trim().toFloatOrNull()?.let { if (it > 0f) width = it }
                        raw.startsWith("; LINE_WIDTH:") -> raw.substring(13).trim().toFloatOrNull()?.let { if (it > 0f) width = it }
                        raw.startsWith(";HEIGHT:") -> raw.substring(8).trim().toFloatOrNull()?.let { if (it > 0f) { height = it; heightKnown = true } }
                        raw.startsWith("; LAYER_HEIGHT:") -> raw.substring(15).trim().toFloatOrNull()?.let { if (it > 0f) { height = it; heightKnown = true } }
                        raw.startsWith(";LAYER_CHANGE") || raw.startsWith("; CHANGE_LAYER") -> {
                            flush()
                            if (!markers) { markers = true; layerEnds.clear(); layerZ.clear() } // start G-code moves join the first layer
                            pendingLayer = true; markerZ = Float.NaN
                        }
                        raw.startsWith(";Z:") -> markerZ = raw.substring(3).trim().toFloatOrNull() ?: Float.NaN
                        raw.startsWith("; Z_HEIGHT:") -> markerZ = raw.substring(11).trim().toFloatOrNull() ?: Float.NaN
                        raw.startsWith("; estimated printing time") -> printTime = value(raw)
                        raw.startsWith("; total estimated time") -> printTime = value(raw)
                        raw.startsWith("; model printing time") -> printTime = raw.substringAfter("total estimated time:", raw.substringAfter(":")).substringBefore(";").trim()
                        raw.startsWith("; total filament weight [g]") || raw.startsWith("; total filament used [g]") || raw.startsWith("; filament used [g]") -> grams = value(raw)
                        raw.startsWith("; total filament length [mm]") || raw.startsWith("; filament used [mm]") -> mm = value(raw)
                        raw.startsWith("; total layer number") || raw.startsWith("; total layers count") -> layerCountHint = value(raw).toIntOrNull() ?: 0
                        raw.startsWith("; MANUAL_TOOL_CHANGE T") -> raw.substring(22).trim().toIntOrNull()?.let { if (it in 0 until Toolpaths.MAX_TOOLS) tool = it }
                        raw.startsWith("; filament_colour =") -> fileColours = value(raw).split(';').map { c ->
                            runCatching { android.graphics.Color.parseColor(c.trim().take(7)) }.getOrDefault(OTHER)
                        }
                    }
                    continue
                }
                val semi = raw.indexOf(';')
                val line = (if (semi < 0) raw else raw.substring(0, semi)).trim()
                val n = line.length
                if (n < 2) continue
                val letter = line[0]
                if (letter == 'T') {
                    // a tool change, which names the hotend as well on printers with two nozzles ("T1 H-1"); Bambu's
                    // T255/T1000… housekeeping commands are not filaments
                    line.substring(1).substringBefore(' ').toIntOrNull()?.let { if (it in 0 until Toolpaths.MAX_TOOLS) tool = it }
                    continue
                }
                if (letter != 'G' && letter != 'M') continue
                // command number, e.g. the 1 of "G1"; anything else ("G92.1", "M204") is not ours
                var p = 1; var num = 0
                while (p < n && line[p] in '0'..'9' && p < 5) { num = num * 10 + (line[p] - '0'); p++ }
                if (p == 1 || (p < n && line[p] != ' ')) continue
                if (letter == 'M') {
                    if (num == 82) absE = true else if (num == 83) absE = false
                    continue
                }
                when (num) {
                    0, 1, 2, 3 -> {
                        var nx = x; var ny = y; var nz = z; var ne = e
                        var i = 0f; var j = 0f; var hasE = false
                        // hand-rolled word scan: this runs once per line of a file that can be hundreds of megabytes
                        while (p < n) {
                            while (p < n && line[p] == ' ') p++
                            if (p >= n) break
                            val word = line[p]
                            var q = p + 1
                            while (q < n && line[q] != ' ') q++
                            if (q > p + 1) {
                                val v = parseFloat(line, p + 1, q)
                                if (!v.isNaN()) when (word) {
                                    'X' -> nx = if (absXYZ) v else x + v
                                    'Y' -> ny = if (absXYZ) v else y + v
                                    'Z' -> nz = if (absXYZ) v else z + v
                                    'E' -> { ne = if (absE) v else e + v; hasE = true }
                                    'I' -> i = v
                                    'J' -> j = v
                                }
                            }
                            p = q
                        }
                        // only moves that lay plastic along the bed are drawn; retractions and Z moves are not
                        if (hasE && ne > e + 1e-6f && (nx != x || ny != y)) {
                            if (num >= 2) {
                                val cx = x + i; val cy = y + j
                                val r = hypot(i, j)
                                val a0 = atan2(y - cy, x - cx); val a1 = atan2(ny - cy, nx - cx)
                                val cw = num == 2
                                var da = a1 - a0
                                if (cw && da >= 0) da -= (2 * Math.PI).toFloat()
                                if (!cw && da <= 0) da += (2 * Math.PI).toFloat()
                                val steps = ceil(abs(da) * r / 1.0f).toInt().coerceIn(2, 64)
                                var px = x; var py = y
                                for (s in 1..steps) {
                                    val a = a0 + da * s / steps
                                    val qx = if (s == steps) nx else cx + r * cos(a)
                                    val qy = if (s == steps) ny else cy + r * sin(a)
                                    addSeg(px, py, nz, qx, qy, nz); px = qx; py = qy
                                }
                            } else addSeg(x, y, z, nx, ny, nz)
                        }
                        x = nx; y = ny; z = nz; e = ne
                    }
                    90 -> { absXYZ = true; absE = true }
                    91 -> { absXYZ = false; absE = false }
                    92 -> for (w in line.split(' ')) {
                        if (w.startsWith("E")) e = w.substring(1).toFloatOrNull() ?: e
                        // a belt has no end to count from: its start G-code says where the print begins
                        else if (belt != null && w.startsWith("Z")) z = w.substring(1).toFloatOrNull() ?: z
                    }
                }
            }
        }
        flush()
        if (layerZ.size > 0) layerEnds.add(segCount)
        buf.flip()
        val colours = palette ?: fileColours ?: emptyList()
        val tp = Toolpaths(buf, segCount, layerEnds.toArray(), layerZ.toArray(), truncated,
            toolMask = if (toolsSeen == 0L) 1L else toolsSeen, palette = IntArray(Toolpaths.MAX_TOOLS) { colours.getOrElse(it) { OTHER } },
            bounds = box.takeIf { it[3] >= it[0] }, up = belt?.up ?: floatArrayOf(0f, 0f, 1f))
        Log.i("OrcaCore", "preview: $moves extrusion moves -> $segCount segments, ${layerZ.size} layers, ${file.length() / 1024} KB in ${(System.nanoTime() - t0) / 1_000_000} ms" + if (truncated) " (truncated)" else "")
        return tp to GcodeStats(printTime, grams, mm, if (layerCountHint > 0) layerCountHint else layerZ.size, file.length())
    }

    /** Float.parseFloat on a slice without allocating the substring; NaN when it isn't a number. */
    private fun parseFloat(s: String, from: Int, to: Int): Float {
        var i = from
        var neg = false
        if (i < to && (s[i] == '-' || s[i] == '+')) { neg = s[i] == '-'; i++ }
        var whole = 0L; var frac = 0L; var fracDiv = 1L; var digits = 0
        while (i < to && s[i] in '0'..'9') { if (digits < 17) whole = whole * 10 + (s[i] - '0'); i++; digits++ }
        if (i < to && s[i] == '.') {
            i++
            while (i < to && s[i] in '0'..'9') { if (fracDiv < 1_000_000_000L) { frac = frac * 10 + (s[i] - '0'); fracDiv *= 10 }; i++; digits++ }
        }
        // exponents, over-long numbers and anything odd take the slow, exact path
        if (digits == 0 || digits > 17 || i != to) return s.substring(from, to).toFloatOrNull() ?: Float.NaN
        val v = (whole + frac.toDouble() / fracDiv).toFloat()
        return if (neg) -v else v
    }
}

class FloatArrayList(cap: Int) {
    private var a = FloatArray(cap); var size = 0; private set
    fun add(v: Float) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = v }
    fun clear() { size = 0 }
    fun toArray() = a.copyOf(size)
}

class IntArrayList {
    private var a = IntArray(256); var size = 0; private set
    fun add(v: Int) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = v }
    fun clear() { size = 0 }
    fun toArray() = a.copyOf(size)
}
