package app.orcamobile.net

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

// What a printer that isn't printing can be asked and told by hand, beyond its status: where its head can go,
// its fans one by one, how its bed lies, and what it can do about it.

/** One of the printer's fans. [share] 0..1, null when it isn't known. One that isn't [settable] is turned by the printer; [note] says more about it. */
data class Fan(val id: String, val name: String, val share: Float?, val settable: Boolean, val note: String = "")

/**
 * The bed as the printer measured it: how much higher (+) or lower (-) it lies than the zero of the height, mm.
 * [probed] holds the measured points, rows from the front to the back, each from left to right; [smooth] the finer
 * grid the printer reckons between them, or the same points where it gives none.
 */
class Mesh(val name: String, val minX: Float, val minY: Float, val maxX: Float, val maxY: Float, val probed: List<List<Float>>, val smooth: List<List<Float>>, val inUse: Boolean) {
    class Spot(val col: Int, val row: Int, val x: Float, val y: Float, val z: Float)

    val rows get() = probed.size
    val cols get() = probed[0].size

    fun spot(col: Int, row: Int) = Spot(col, row, along(minX, maxX, col, cols), along(minY, maxY, row, rows), probed[row][col])
    private fun along(a: Float, b: Float, i: Int, n: Int) = if (n < 2) (a + b) / 2 else a + (b - a) * i / (n - 1)
    private val spots by lazy { (0 until rows).flatMap { r -> (0 until cols).map { c -> spot(c, r) } } }
    val highest: Spot by lazy { spots.maxBy { it.z } }
    val lowest: Spot by lazy { spots.minBy { it.z } }
    /** From the lowest point to the highest. */
    val range: Float get() = highest.z - lowest.z

    /** Where on the bed that is, for someone standing in front of the printer. */
    fun where(s: Spot): String {
        val fx = (s.x - minX) / (maxX - minX).coerceAtLeast(1f); val fy = (s.y - minY) / (maxY - minY).coerceAtLeast(1f)
        val side = if (fx < 0.34f) "left" else if (fx > 0.66f) "right" else ""
        val deep = if (fy < 0.34f) "front" else if (fy > 0.66f) "back" else ""
        return listOf(deep, side).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { "middle" }
    }

    companion object {
        /** A grid of numbers with every row as long as the others, or null. */
        fun grid(a: JSONArray?): List<List<Float>>? {
            if (a == null || a.length() == 0) return null
            val out = (0 until a.length()).map { r ->
                val row = a.optJSONArray(r) ?: return null
                (0 until row.length()).map { c -> row.optDouble(c, Double.NaN).toFloat().also { if (it.isNaN()) return null } }
            }
            return out.takeIf { it[0].isNotEmpty() && it.all { r -> r.size == it[0].size } }
        }

        /** The mesh in use, from Klipper's `bed_mesh`; null when none is. */
        fun inUse(o: JSONObject?): Mesh? {
            val probed = grid(o?.optJSONArray("probed_matrix")) ?: return null
            val a = o?.optJSONArray("mesh_min") ?: return null; val b = o.optJSONArray("mesh_max") ?: return null
            if (a.length() < 2 || b.length() < 2) return null
            return Mesh(o.text("profile_name"), a.optDouble(0).toFloat(), a.optDouble(1).toFloat(), b.optDouble(0).toFloat(), b.optDouble(1).toFloat(),
                probed, grid(o.optJSONArray("mesh_matrix")) ?: probed, true)
        }

        /** A mesh the printer keeps under [name] without using it. */
        fun kept(o: JSONObject?, name: String): Mesh? {
            val p = o?.optJSONObject("profiles")?.optJSONObject(name) ?: return null
            val probed = grid(p.optJSONArray("points")) ?: return null
            val m = p.optJSONObject("mesh_params") ?: return null
            fun n(k: String) = m.num(k)?.toFloat()
            return Mesh(name, n("min_x") ?: return null, n("min_y") ?: return null, n("max_x") ?: return null, n("max_y") ?: return null, probed, probed, false)
        }
    }
}

/** A screw the bed rests on, and how far it has to be turned: [turn] as Klipper writes it, "01:20" = one turn and 20 minutes of a clock's face. */
data class Screw(val name: String, val z: Float, val base: Boolean, val clockwise: Boolean, val turn: String) {
    val still: Boolean get() = base || turn == "00:00"
    val words: String get() {
        if (base) return "The others are measured against this one"
        if (still) return "Fine as it is"
        val full = turn.substringBefore(':').toIntOrNull() ?: 0; val minutes = turn.substringAfter(':').toIntOrNull() ?: 0
        val amount = listOfNotNull(if (full == 1) "1 turn" else if (full > 1) "$full turns" else null, "$minutes minutes".takeIf { minutes > 0 }).joinToString(" and ")
        return "$amount ${if (clockwise) "clockwise" else "anticlockwise"}"
    }
}

/** What keeps a height offset for good. */
enum class Keeps {
    /** It goes into the probe's own offset, in the printer's configuration. */ Probe,
    /** It goes into the place of the height's end stop, in the printer's configuration. */ Endstop,
    /** Nothing: the printer finds the bed with its nozzle, or has no place for it. Gone when the printer restarts. */ Nothing,
}

/** What a printer does of its own accord when it is told to measure the bed. */
data class OwnWay(val wipesAt: Int?, val saves: Boolean, val takesBed: Boolean, val coolsAfter: Boolean)

class Bench(
    /** Where the head stands, and how far it can go: X, Y, Z in mm. */
    val place: List<Float>?, val from: List<Float>?, val to: List<Float>?,
    val fans: List<Fan>,
    /** The nozzle is hot enough for filament to be pushed through; null when the printer doesn't say. */
    val soft: Boolean?, val softFrom: Int,
    val mesh: Mesh?, val meshes: List<String>,
    /** The printer is carrying something out, whoever asked for it. */
    val busy: Boolean,
    /** There is something in Klipper's memory that a restart would lose, and SAVE_CONFIG would keep. */
    val unsaved: Boolean,
    val keeps: Keeps,
    /** The bed can be measured point by point. */
    val measures: Boolean,
    val own: OwnWay?,
    /** Several motors carry the bed or the gantry and can be brought level: "Z_TILT_ADJUST", "QUAD_GANTRY_LEVEL". */
    val straightens: String?, val straight: Boolean,
    /** The bed's screws can be measured; what came of it the last time. */
    val hasScrews: Boolean, val screws: List<Screw>,
)

internal object BenchText {
    private val PROBES = listOf("probe", "bltouch", "smart_effector", "beacon", "cartographer", "scanner")

    fun keeps(settings: JSONObject): Keeps {
        val sections = settings.keys().asSequence().map { it.lowercase() }.toList()
        // Creality's nozzle probe takes the commands of a probe, but has no offset of its own to keep
        if (sections.any { it.startsWith("prtouch") }) return Keeps.Nothing
        if (sections.any { it.substringBefore(' ') in PROBES }) return Keeps.Probe
        val stop = settings.optJSONObject("stepper_z")?.text("endstop_pin").orEmpty()
        return if (stop.isNotEmpty() && !stop.contains("virtual_endstop")) Keeps.Endstop else Keeps.Nothing
    }

    /** A G29 of the printer's own that measures the bed: how Creality's printers clean the nozzle first and keep the result. */
    fun own(settings: JSONObject): OwnWay? {
        val g = settings.optJSONObject("gcode_macro g29") ?: settings.optJSONObject("gcode_macro G29") ?: return null
        val text = g.text("gcode")
        if (!text.contains("BED_MESH_CALIBRATE", true)) return null
        val wipes = text.contains("NOZZLE_CLEAR", true)
        val hot = settings.optJSONObject("custom_macro")?.num("default_extruder_temp")?.toInt()
        return OwnWay(if (wipes) hot ?: 0 else null, text.contains("SAVE_CONFIG", true), text.contains("BED_TEMP", true), text.contains("TURN_OFF_HEATERS", true))
    }

    fun screws(o: JSONObject?, names: JSONObject?): List<Screw> {
        val r = o?.optJSONObject("results") ?: return emptyList()
        return r.keys().asSequence().sorted().mapNotNull { k ->
            val s = r.optJSONObject(k) ?: return@mapNotNull null
            Screw(names?.text(k + "_name")?.ifEmpty { null } ?: k.replaceFirstChar { it.uppercase() }, s.num("z")?.toFloat() ?: 0f, s.optBoolean("is_base"), s.text("sign").equals("CW", true), s.text("adjust"))
        }.toList()
    }

    /** "nevermore_filter" as people write it. */
    fun name(raw: String): String = raw.replace('_', ' ').trim().replaceFirstChar { it.uppercase() }.let { if (it.contains("fan", true)) it else "$it fan" }

    /** Klipper refuses to push filament through a nozzle colder than this. */
    fun softFrom(settings: JSONObject): Int = settings.optJSONObject("extruder")?.num("min_extrude_temp")?.toInt() ?: 170

    fun list(a: JSONArray?): List<Float>? = a?.takeIf { it.length() >= 3 }?.let { l -> List(3) { l.optDouble(it, Double.NaN).toFloat() }.takeIf { it.none { v -> v.isNaN() } } }

    /** Creality's M106 starts a fan at the least it turns with, so half on the slider isn't half on the pin. */
    fun fromPin(value: Float, least: Float): Float = if (value <= 0f) 0f else ((value * 255 - least) / (255 - least)).coerceIn(0f, 1f).let { if (abs(it) < 0.004f) 0.01f else it }
}
