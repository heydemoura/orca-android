package app.orcamobile

import org.json.JSONObject
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The desktop's Calibration menu: prints that find the values a filament prints best with. The engine builds a test
 * out of a handful of numbers (see `plan_calibration` in orcacore.cpp); what is here is everything around that: which
 * numbers a test starts from, whether they make a test, and what a result read off the finished print comes to.
 */
enum class CalibTest(val id: String, val title: String, val about: String) {
    Temp("temp", "Temperature", "A tower printed colder block by block, to find the heat this filament prints best at"),
    Flow("flow", "Flow rate", "Tiles printed with a little more and a little less plastic, to find the amount that leaves a smooth top"),
    Pa("pa", "Pressure advance", "Corners and line ends printed with rising values, to find the one that keeps them sharp"),
    Retraction("retraction", "Retraction", "Two posts with a longer pull-back at every millimetre, to find where the strings stop"),
    MaxFlow("max_flow", "Max volumetric speed", "A wall printed faster and faster, to find how much of this filament the nozzle can melt"),
    Vfa("vfa", "Vertical fine artifacts", "A tower printed faster band by band, to find the speeds that leave ripples on walls"),
}

/** What the engine says about the printer and the filament a test is for (see OrcaCore.calibInfo). */
class CalibFacts(j: JSONObject) {
    val nozzle = j.optDouble("nozzle", 0.4).takeIf { it > 0 } ?: 0.4
    val layer = j.optDouble("layer", 0.2)
    val belt = j.optBoolean("belt")
    val bowden = j.optBoolean("bowden")
    val bedD = j.optDouble("bedD", 220.0)
    val bedH = j.optDouble("bedH", 250.0)
    /** The material, as Orca names it: "PLA", "PETG", "PA-CF"… */
    val type: String = j.optString("type")
    val temp = j.optInt("temp")
    val tempLow = j.optInt("tempLow")
    val tempHigh = j.optInt("tempHigh")
    val flow = j.optDouble("flow", 1.0).takeIf { it > 0 } ?: 1.0
    val maxFlow = j.optDouble("maxFlow", 0.0)
    val pa = j.optDouble("pa", 0.0)
    val paOn = j.optBoolean("paOn")
    val retraction = j.optDouble("retraction", 0.0)
}

/** The numbers a test is made with. A test reads the ones it has a use for. */
data class CalibValues(
    /** Flow rate: yolo | yolo_fine | pass1 | pass2. Pressure advance: tower | line | pattern. */
    val method: String = "",
    val start: Double = 0.0, val end: Double = 0.0, val step: Double = 0.0,
    /** Temperature, VFA: the model and its layers sized for the nozzle rather than drawn for a 0.4 mm one. */
    val resize: Boolean = true,
    /** Flow rate: the tiles' tops in straight lines rather than in a spiral. */
    val monotonic: Boolean = false,
    /** Pressure advance lines: the values written beside them. */
    val numbers: Boolean = true,
    /** Pressure advance: the range is the one for a Bowden extruder. */
    val bowden: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("method", method).put("start", start).put("end", end).put("step", step)
        .put("resize", resize).put("monotonic", monotonic).put("numbers", numbers).put("bowden", bowden)

    companion object {
        fun fromJson(j: JSONObject) = CalibValues(j.optString("method"), j.optDouble("start", 0.0), j.optDouble("end", 0.0), j.optDouble("step", 0.0),
            j.optBoolean("resize", true), j.optBoolean("monotonic"), j.optBoolean("numbers", true), j.optBoolean("bowden"))
    }
}

object Calib {
    class Method(val id: String, val label: String, val about: String)

    /** A test as it was last sliced: what a result read off its print is worked out from. */
    class Record(
        val values: CalibValues, val slot: Int, val preset: String, val material: String,
        /** The flow ratio the test was sliced with: its tiles add to this one, whatever the filament says by now. */
        val flow: Double,
        /** How tall the test stands, and its layers: a height measured on the print is a share of this. */
        val height: Double, val layer: Double,
    ) {
        fun toJson(): JSONObject = JSONObject().put("values", values.toJson()).put("slot", slot).put("preset", preset).put("material", material)
            .put("flow", flow).put("height", height).put("layer", layer)

        companion object {
            fun fromJson(j: JSONObject) = Record(CalibValues.fromJson(j.getJSONObject("values")), j.optInt("slot"), j.optString("preset"), j.optString("material"),
                j.optDouble("flow", 1.0), j.optDouble("height", 0.0), j.optDouble("layer", 0.2))
        }
    }

    /** What a finished print says: [words] name the value, [edits] are the filament settings that hold it, [said] is the note once they are in use. */
    class Result(val words: String, val edits: Map<String, String>, val said: String)

    fun methods(test: CalibTest): List<Method> = when (test) {
        CalibTest.Flow -> listOf(
            Method("yolo", "Quick", "One print of 11 tiles, from 0.05 under to 0.05 over the flow ratio in use. The one Orca recommends."),
            Method("yolo_fine", "Quick, fine", "One print of 16 tiles in steps of 0.005, for a flow ratio that is nearly right already."),
            Method("pass1", "Pass 1", "The first of two prints: 9 tiles, from 20 % under to 20 % over the flow ratio in use."),
            Method("pass2", "Pass 2", "The second print, once the result of pass 1 is in use: 10 tiles, from 9 % under up to the ratio itself."),
        )
        CalibTest.Pa -> listOf(
            Method("tower", "Tower", "A hollow tower whose value rises with every millimetre. The longest print of the three, and the one that works on any printer."),
            Method("line", "Lines", "One layer of lines, each with its own value. Quick, on a plate the first layer sticks to well."),
            Method("pattern", "Pattern", "A row of corners a few layers high, each with its own value. Quick, and the easiest to tell apart."),
        )
        else -> emptyList()
    }

    /** A number as people write it: no more decimals than it has. */
    fun num(v: Double, decimals: Int = 3): String {
        val s = String.format(Locale.US, "%.${decimals}f", v)
        return if (s.contains('.')) s.trimEnd('0').trimEnd('.').let { if (it == "-0") "0" else it } else s
    }

    /** The temperatures Orca tests a material between; other materials get the range their preset recommends. */
    private fun tempRange(f: CalibFacts): Pair<Double, Double> {
        val t = f.type.uppercase(Locale.US)
        return when {
            t.startsWith("PLA") -> 230.0 to 190.0
            t.startsWith("ABS") || t.startsWith("ASA") -> 270.0 to 230.0
            t.startsWith("PETG") -> 250.0 to 230.0
            t.startsWith("PCTG") -> 280.0 to 240.0
            t.startsWith("TPU") -> 240.0 to 210.0
            t.startsWith("PET-CF") || (t.startsWith("PA") && t.contains("CF")) -> 320.0 to 280.0
            else -> {
                var hot = if (f.tempHigh > 0) floor(f.tempHigh / 5.0) * 5 else 230.0
                var cold = if (f.tempLow > 0) ceil(f.tempLow / 5.0) * 5 else hot - 40
                hot = hot.coerceIn(160.0, 500.0)
                cold = cold.coerceIn(155.0, hot - 5).coerceAtLeast(hot - 40)
                hot to cold
            }
        }
    }

    /** The range a pressure advance test starts from, which is ten times wider with the long filament path of a Bowden extruder. */
    private fun paRange(method: String, bowden: Boolean): Triple<Double, Double, Double> =
        if (method == "pattern") Triple(0.0, if (bowden) 1.0 else 0.08, if (bowden) 0.05 else 0.005)
        else Triple(0.0, if (bowden) 1.0 else 0.1, if (bowden) 0.02 else 0.002)

    /** What a test starts from: the desktop's own values. */
    fun defaults(test: CalibTest, f: CalibFacts, method: String = "", bowden: Boolean = f.bowden): CalibValues = when (test) {
        CalibTest.Temp -> tempRange(f).let { (hot, cold) -> CalibValues(start = hot, end = cold, step = 5.0) }
        CalibTest.Flow -> CalibValues(method = method.ifEmpty { "yolo" })
        CalibTest.Pa -> method.ifEmpty { "tower" }.let { m -> paRange(m, bowden).let { (a, b, c) -> CalibValues(m, a, b, c, bowden = bowden) } }
        CalibTest.Retraction -> CalibValues(start = 0.0, end = 2.0, step = 0.1)
        CalibTest.MaxFlow -> CalibValues(start = 5.0, end = 20.0, step = 0.5)
        CalibTest.Vfa -> CalibValues(start = 40.0, end = 200.0, step = 10.0)
    }

    /** The same values for another way of running the test: a range only changes where the two ways don't share one. */
    fun withMethod(test: CalibTest, v: CalibValues, method: String): CalibValues {
        if (test != CalibTest.Pa || (v.method == "pattern") == (method == "pattern")) return v.copy(method = method)
        return paRange(method, v.bowden).let { (a, b, c) -> v.copy(method = method, start = a, end = b, step = c) }
    }

    fun withExtruder(v: CalibValues, bowden: Boolean): CalibValues = paRange(v.method, bowden).let { (a, b, c) -> v.copy(start = a, end = b, step = c, bowden = bowden) }

    /** Why these values make no test, or null when they do. The engine checks the same. */
    fun problem(test: CalibTest, v: CalibValues): String? {
        val used = when (test) { CalibTest.Flow -> emptyList(); CalibTest.Temp -> listOf(v.start, v.end); else -> listOf(v.start, v.end, v.step) }
        if (used.any { it.isNaN() || it.isInfinite() }) return "Every value needs a number."
        return when (test) {
            CalibTest.Temp -> when {
                v.start > 500 -> "The tower goes up to 500 °C."
                v.end < 155 -> "The tower goes down to 155 °C."
                v.start < v.end + 5 -> "The tower prints from hot to cold: the first temperature has to be at least 5 °C above the last."
                else -> null
            }
            CalibTest.Flow -> null
            CalibTest.Pa -> when {
                v.start < 0 -> "The first value can't be below 0."
                v.step < 0.001 -> "The step has to be 0.001 or more."
                v.end < v.start + v.step -> "The last value has to be at least one step above the first."
                else -> null
            }
            CalibTest.Retraction -> when {
                v.start < 0 -> "The first length can't be below 0."
                v.step <= 0 -> "The step has to be above 0."
                v.end < v.start + v.step -> "The last length has to be at least one step above the first."
                else -> null
            }
            CalibTest.MaxFlow -> when {
                v.start <= 0 -> "The first speed has to be above 0."
                v.step <= 0 -> "The step has to be above 0."
                v.end < v.start + v.step -> "The last speed has to be at least one step above the first."
                else -> null
            }
            CalibTest.Vfa -> when {
                v.start <= 10 -> "The first speed has to be above 10 mm/s."
                v.step <= 0 -> "The step has to be above 0."
                v.end < v.start + v.step -> "The last speed has to be at least one step above the first."
                else -> null
            }
        }
    }

    /** How many values a test with a first, a last and a step prints. */
    private fun steps(v: CalibValues) = ((v.end - v.start) / v.step + 1e-6).let { if (it.isFinite()) floor(it).toInt() + 1 else 0 }

    /** How tall the test comes out, in mm: what [summary] says, and what a height is measured against where the engine didn't say. */
    fun height(test: CalibTest, v: CalibValues, f: CalibFacts): Double = when (test) {
        CalibTest.Temp -> (((v.start - v.end) / 5).roundToInt() + 1) * 10.0 * (if (v.resize) f.nozzle / 0.4 else 1.0)
        CalibTest.Pa -> if (v.method == "tower") ceil((v.end - v.start) / v.step - 1e-6) + 1 else 0.0
        CalibTest.Retraction -> 1.4 + (v.end - v.start) / v.step
        CalibTest.MaxFlow -> (v.end - v.start + 1) / v.step
        CalibTest.Vfa -> steps(v) * vfaBand(v, f)
        CalibTest.Flow -> 0.0
    }

    /** One speed of the VFA tower is a band this high: 25 layers when it is sized for the nozzle. */
    fun vfaBand(v: CalibValues, f: CalibFacts) = if (v.resize) 25 * f.nozzle / 2 else 5.0

    /** What will be printed, in a line. */
    fun summary(test: CalibTest, v: CalibValues, f: CalibFacts): String {
        val tall = num(height(test, v, f), 1)
        return when (test) {
            CalibTest.Temp -> "${((v.start - v.end) / 5).roundToInt() + 1} blocks, 5 °C apart. The tower is $tall mm tall."
            CalibTest.Flow -> methods(test).firstOrNull { it.id == v.method }?.about.orEmpty()
            CalibTest.Pa -> when (v.method) {
                "tower" -> "${steps(v)} values, one for every millimetre. The tower is $tall mm tall."
                "line" -> "${minOf(steps(v), floor((f.bedD - 10) / 3.5).toInt().coerceAtLeast(1))} lines, each with its own value."
                else -> "${ceil((v.end - v.start) / v.step + 1 - 1e-6).toInt()} corners, each with its own value."
            }
            CalibTest.Retraction -> "${steps(v)} lengths, one for every millimetre. The posts are $tall mm tall."
            CalibTest.MaxFlow -> "${num(v.step)} mm³/s faster with every millimetre. The wall is $tall mm tall."
            CalibTest.Vfa -> "${steps(v)} bands of ${num(vfaBand(v, f), 1)} mm, each ${num(v.step)} mm/s faster. The tower is $tall mm tall."
        }
    }

    /** The test as the engine takes it; [slot] counts from 0. */
    fun request(test: CalibTest, v: CalibValues, slot: Int): JSONObject {
        val j = JSONObject().put("slot", slot + 1)
        when (test) {
            CalibTest.Temp -> j.put("test", "temp").put("start", v.start).put("end", v.end).put("resize", v.resize)
            CalibTest.Flow -> j.put("test", "flow").put("linear", v.method.startsWith("yolo")).put("pass", if (v.method == "yolo_fine" || v.method == "pass2") 2 else 1)
                .put("monotonic", v.monotonic)
            CalibTest.Pa -> j.put("test", "pa_${v.method}").put("start", v.start).put("end", v.end).put("step", v.step).put("numbers", v.numbers)
            CalibTest.Retraction -> j.put("test", "retraction").put("start", v.start).put("end", v.end).put("step", v.step)
            CalibTest.MaxFlow -> j.put("test", "max_flow").put("start", v.start).put("end", v.end).put("step", v.step)
            CalibTest.Vfa -> j.put("test", "vfa").put("start", v.start).put("end", v.end).put("step", v.step).put("resize", v.resize)
        }
        return j
    }

    /** A plain name for the G-code: printers show it, and it says which test with which range is on the plate. */
    fun fileName(test: CalibTest, v: CalibValues): String {
        val range = "${num(v.start)}-${num(v.end)}"
        return when (test) {
            CalibTest.Temp -> "temperature_tower_$range"
            CalibTest.Flow -> "flow_rate_" + when (v.method) { "yolo" -> "quick"; "yolo_fine" -> "quick_fine"; else -> v.method }
            CalibTest.Pa -> "pressure_advance_${v.method}_$range"
            CalibTest.Retraction -> "retraction_$range"
            CalibTest.MaxFlow -> "max_flow_$range"
            CalibTest.Vfa -> "vfa_$range"
        } + ".gcode"
    }

    /** The values in a few words, to say which test a result belongs to. */
    fun range(test: CalibTest, v: CalibValues): String = when (test) {
        CalibTest.Temp -> "${num(v.start)} to ${num(v.end)} °C"
        CalibTest.Flow -> methods(test).firstOrNull { it.id == v.method }?.label.orEmpty()
        CalibTest.Pa -> "${methods(test).firstOrNull { it.id == v.method }?.label.orEmpty()}, ${num(v.start, 4)} to ${num(v.end, 4)}"
        CalibTest.Retraction -> "${num(v.start)} to ${num(v.end)} mm"
        CalibTest.MaxFlow -> "${num(v.start)} to ${num(v.end)} mm³/s"
        CalibTest.Vfa -> "${num(v.start)} to ${num(v.end)} mm/s"
    }

    /**
     * The tests that are read by picking one of the printed pieces: what is written on each, and what it stands for.
     * Empty for the tests that are read with a ruler or off a number.
     */
    fun choices(test: CalibTest, r: Record): List<Pair<String, Double>> {
        fun signed(x: Double, decimals: Int) = (if (x > 1e-9) "+" else if (x < -1e-9) "−" else "") + num(kotlin.math.abs(x), decimals)
        return when (test) {
            CalibTest.Temp -> (0..((r.values.start - r.values.end) / 5).roundToInt().coerceAtLeast(0)).map { i -> (r.values.start - 5 * i).let { num(it, 0) to it } }
            CalibTest.Flow -> when (r.values.method) {
                "yolo" -> (-5..5).map { it / 100.0 }.map { signed(it, 2) to it }
                "yolo_fine" -> (-8..7).map { it * 0.005 }.map { signed(it, 3) to it }
                "pass1" -> (-4..4).map { it * 5.0 }.map { signed(it, 0) to it }
                else -> (-9..0).map { it.toDouble() }.map { signed(it, 0) to it }
            }
            else -> emptyList()
        }
    }

    /** What the reading is: "height" in mm up from the plate, "value" as printed beside the piece, "choice" one of [choices], or "" for a test that leaves no number. */
    fun reading(test: CalibTest, v: CalibValues): String = when (test) {
        CalibTest.Temp, CalibTest.Flow -> "choice"
        CalibTest.Pa -> if (v.method == "tower") "height" else "value"
        CalibTest.Retraction, CalibTest.MaxFlow -> "height"
        CalibTest.Vfa -> ""
    }

    /** What [reading] comes to for the filament called [name], or null when it is no reading of this test. */
    fun result(test: CalibTest, r: Record, reading: Double, name: String): Result? {
        val v = r.values
        if (reading.isNaN()) return null
        return when (test) {
            CalibTest.Temp -> {
                val t = reading.roundToInt()
                Result("$t °C", mapOf("nozzle_temperature" to "$t"), "$name prints at $t °C now. Its first layer keeps the temperature it had.")
            }
            CalibTest.Flow -> {
                // the quick tiles add to the ratio, the two passes change it by a percentage
                val ratio = if (v.method.startsWith("yolo")) r.flow + reading else r.flow * (100 + reading) / 100
                if (ratio <= 0) return null
                Result(num(ratio), mapOf("filament_flow_ratio" to num(ratio)), "$name has a flow ratio of ${num(ratio)} now.")
            }
            CalibTest.Pa -> {
                val pa = if (v.method != "tower") reading else {
                    // the tower's values are bands of equal height (GCode::interpolate_value_across_layers)
                    if (r.height <= r.layer || reading < 0 || reading > r.height + 0.5) return null
                    val bands = ((v.end - v.start) / v.step).roundToInt() + 1
                    val band = floor((reading - r.layer) / (r.height - r.layer) * bands).toInt().coerceIn(0, bands - 1)
                    v.start + band * v.step
                }
                if (pa < 0 || pa > 2) return null
                Result(num(pa, 4), mapOf("enable_pressure_advance" to "1", "pressure_advance" to num(pa, 4)), "$name has a pressure advance of ${num(pa, 4)} now.")
            }
            CalibTest.Retraction -> {
                if (reading < 0 || reading > r.height + 0.5) return null
                val length = (v.start + floor((reading - 0.4).coerceAtLeast(0.0)) * v.step).coerceAtMost(v.end)
                Result("${num(length, 2)} mm", mapOf("filament_retraction_length" to num(length, 2)), "$name retracts ${num(length, 2)} mm now.")
            }
            CalibTest.MaxFlow -> {
                if (reading <= 0 || reading > r.height + 0.5) return null
                val speed = v.start + reading * v.step
                Result("${num(speed, 1)} mm³/s", mapOf("filament_max_volumetric_speed" to num(speed, 1)), "$name melts up to ${num(speed, 1)} mm³/s now.")
            }
            CalibTest.Vfa -> null
        }
    }
}
