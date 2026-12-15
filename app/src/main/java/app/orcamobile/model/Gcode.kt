package app.orcamobile.model

import app.orcamobile.viewer.Toolpaths
import java.io.File
import kotlin.math.atan2
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

data class GcodeStats(
    val printTime: String? = null,
    val filamentGrams: String? = null,
    val filamentMm: String? = null,
    val layers: Int = 0,
    val sizeBytes: Long = 0,
)

data class FeatureType(val name: String, val color: Int)

object Gcode {
    /** Orca-like feature colours. */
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
    private const val OTHER = 0xFFCC9966.toInt()

    fun parse(file: File, maxSegments: Int = 4_000_000): Pair<Toolpaths, GcodeStats> {
        val seg = FloatArrayList(1 shl 16)
        val col = FloatArrayList(1 shl 16)
        val layerEnds = IntArrayList()
        val layerZ = FloatArrayList(256)
        var x = 0f; var y = 0f; var z = 0f; var e = 0f
        var absXYZ = true; var absE = true
        var color = OTHER
        var printTime: String? = null; var grams: String? = null; var mm: String? = null
        var lastLayerZ = -1f
        var segCount = 0
        fun cr() = ((color shr 16) and 0xff) / 255f
        fun cg() = ((color shr 8) and 0xff) / 255f
        fun cb() = (color and 0xff) / 255f
        fun newLayerIfNeeded() {
            if (z != lastLayerZ) {
                if (layerZ.size > 0) layerEnds.add(segCount)
                layerZ.add(z); lastLayerZ = z
            }
        }
        fun addSeg(x0: Float, y0: Float, z0: Float, x1: Float, y1: Float, z1: Float) {
            if (segCount >= maxSegments) return
            newLayerIfNeeded()
            seg.add(x0); seg.add(y0); seg.add(z0); seg.add(x1); seg.add(y1); seg.add(z1)
            col.add(cr()); col.add(cg()); col.add(cb())
            segCount++
        }

        file.bufferedReader().useLines { lines ->
            for (raw in lines) {
                if (raw.isEmpty()) continue
                if (raw[0] == ';') {
                    when {
                        raw.startsWith(";TYPE:") -> color = featureColors[raw.substring(6).trim()] ?: OTHER
                        raw.startsWith("; estimated printing time") -> printTime = raw.substringAfter("=").trim()
                        raw.startsWith("; total filament weight [g]") || raw.startsWith("; filament used [g]") -> grams = raw.substringAfter("=").trim()
                        raw.startsWith("; filament used [mm]") -> mm = raw.substringAfter("=").trim()
                        raw.startsWith("; model printing time") -> if (printTime == null) printTime = raw.substringAfter(":").substringBefore(";").trim()
                    }
                    continue
                }
                val line = raw.substringBefore(';').trim()
                if (line.isEmpty()) continue
                val sp = line.indexOf(' ')
                val cmd = if (sp < 0) line else line.substring(0, sp)
                when (cmd) {
                    "G0", "G1", "G2", "G3" -> {
                        var nx = x; var ny = y; var nz = z; var ne = e
                        var i = 0f; var j = 0f; var hasE = false
                        for (w in line.split(' ')) {
                            if (w.length < 2) continue
                            val v = w.substring(1).toFloatOrNull() ?: continue
                            when (w[0]) {
                                'X' -> nx = if (absXYZ) v else x + v
                                'Y' -> ny = if (absXYZ) v else y + v
                                'Z' -> nz = if (absXYZ) v else z + v
                                'E' -> { ne = if (absE) v else e + v; hasE = true }
                                'I' -> i = v
                                'J' -> j = v
                            }
                        }
                        val extruding = hasE && ne > e + 1e-6f
                        if (extruding) {
                            if (cmd == "G2" || cmd == "G3") {
                                val cx = x + i; val cy = y + j
                                val r = hypot(i, j)
                                val a0 = atan2(y - cy, x - cx); var a1 = atan2(ny - cy, nx - cx)
                                val cw = cmd == "G2"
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
                                a1 = 0f
                            } else addSeg(x, y, nz, nx, ny, nz)
                        }
                        x = nx; y = ny; z = nz; e = ne
                    }
                    "G90" -> { absXYZ = true; absE = true }
                    "G91" -> { absXYZ = false; absE = false }
                    "M82" -> absE = true
                    "M83" -> absE = false
                    "G92" -> for (w in line.split(' ')) if (w.startsWith("E")) e = w.substring(1).toFloatOrNull() ?: e
                }
            }
        }
        if (layerZ.size > 0) layerEnds.add(segCount)
        val tp = Toolpaths(seg.toArray(), col.toArray(), layerEnds.toArray(), layerZ.toArray())
        return tp to GcodeStats(printTime, grams, mm, layerZ.size, file.length())
    }
}

class FloatArrayList(cap: Int) {
    private var a = FloatArray(cap); var size = 0; private set
    fun add(v: Float) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = v }
    fun toArray() = a.copyOf(size)
}

class IntArrayList {
    private var a = IntArray(256); var size = 0; private set
    fun add(v: Int) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = v }
    fun toArray() = a.copyOf(size)
}
