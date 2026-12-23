package app.orcamobile

import org.json.JSONArray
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
    Cornering("cornering", "Cornering", "A tower whose corners are taken faster and faster, to find how fast this printer can turn and still keep them sharp"),
    ShaperFreq("shaper_freq", "Input shaping, frequency", "A tower printed at top speed with a rising frequency, to find the one that stops ripples after corners"),
    ShaperDamp("shaper_damp", "Input shaping, damping", "The same tower at the frequencies found, to find the damping that takes out what is left of the ripples"),
    Vfa("vfa", "Vertical fine artifacts", "A tower printed faster band by band, to find the speeds that leave ripples on walls"),
    ;

    /** These find a value of the printer, whichever filament they are printed with. */
    val ofPrinter get() = this == Cornering || shaper || this == Vfa
    /** The input shaping tests: only some firmwares know how. */
    val shaper get() = this == ShaperFreq || this == ShaperDamp
}

/** An input shaper as a printer is told of it. A frequency or a damping of 0 is the printer's own. */
data class Shaper(val type: String, val freqX: Double, val freqY: Double, val dampX: Double, val dampY: Double)

/** How the printer moves, as its profile has it (the `motion` of OrcaCore.calibInfo). */
class Motion(j: JSONObject) {
    val flavor: String = j.optString("flavor")
    val bbl = j.optBoolean("bbl")
    /** Corners go by a junction deviation (Marlin 2) rather than by jerk. */
    val jd = j.optBoolean("jd")
    val maxJerk = j.optDouble("maxJerk", 0.0)
    val maxJd = j.optDouble("maxJd", 0.0)
    val jerks = j.optInt("jerks", 1).coerceAtLeast(1)
    val jds = j.optInt("jds", 1).coerceAtLeast(1)
    /** The process's own jerk; 0 leaves corners to the printer. */
    val jerk = j.optDouble("jerk", 0.0)
    val emitLimits = j.optBoolean("emitLimits")
    val speed = j.optDouble("speed", 0.0)
    val accel = j.optDouble("accel", 0.0)
    /** The start G-code the way an edit is written: on one line, a new line as \\n. */
    val startGcode: String = j.optString("startGcode")

    val klipper get() = flavor == "klipper"
    val rrf get() = flavor == "reprapfirmware"
    /** Firmwares whose limits Orca writes at the top of the G-code. */
    val limitsWritten get() = flavor == "marlin" || flavor == "marlin2" || rrf
    val canShape get() = klipper || rrf || flavor == "marlin2"

    /** The shapers this firmware has, as the desktop offers them. "Default" keeps the type the printer is set to. */
    val shapers: List<String> get() = when (flavor) {
        "klipper" -> listOf("Default", "ZV", "MZV", "ZVD", "EI", "2HUMP_EI", "3HUMP_EI")
        "reprapfirmware" -> listOf("Default", "MZV", "ZVD", "ZVDD", "ZVDDD", "EI2", "EI3", "DAA")
        "marlin2" -> listOf("ZV")
        else -> listOf("Default")
    }

    /** The shaper the profile sets: Klipper takes it from a line of the start G-code, the others from the printer's settings. */
    val shaper: Shaper? = if (klipper) {
        startGcode.split("\\n").map { it.trim().substringBefore(';') }.lastOrNull { it.startsWith("SET_INPUT_SHAPER") }?.let { line ->
            fun of(key: String) = Regex("\\b$key=([A-Za-z0-9_.]+)").find(line)?.groupValues?.get(1)
            fun number(key: String) = of(key)?.toDoubleOrNull() ?: 0.0
            Shaper(of("SHAPER_TYPE") ?: "Default", number("SHAPER_FREQ_X"), number("SHAPER_FREQ_Y"), number("DAMPING_RATIO_X"), number("DAMPING_RATIO_Y"))
        }
    } else if (j.optBoolean("shaperOn") && j.optString("shaper") != "Disable")
        Shaper(j.optString("shaper"), j.optDouble("freqX", 0.0), j.optDouble("freqY", 0.0), j.optDouble("dampX", 0.0), j.optDouble("dampY", 0.0))
    else null
}

private fun JSONArray?.doubles(): List<Double> = if (this == null) emptyList() else List(length()) { optDouble(it, 0.0) }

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
    /** Pressure advance follows a table of flows and accelerations rather than one value. */
    val adaptive = j.optBoolean("adaptive")
    /** The plastic the pattern's lines take, in mm³ for every mm. */
    val paFlow = j.optDouble("paFlow", 0.0)
    /** What the process prints walls and infill at. */
    val speeds = j.optJSONArray("speeds").doubles()
    val accels = j.optJSONArray("accels").doubles()
    val retraction = j.optDouble("retraction", 0.0)
    val motion = Motion(j.optJSONObject("motion") ?: JSONObject())
}

/** The numbers a test is made with. A test reads the ones it has a use for. */
data class CalibValues(
    /** Flow rate: yolo | yolo_fine | pass1 | pass2. Pressure advance: tower | line | pattern. Cornering: jerk | jd, whichever the printer goes by. */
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
    /** Pressure advance pattern: one for each of [speeds] at each of [accels]. */
    val batch: Boolean = false, val speeds: List<Double> = emptyList(), val accels: List<Double> = emptyList(),
    /** Input shaping, cornering: 0 the ringing tower, 1 the fast tower, 2 the SCV tower (cornering). */
    val model: Int = 0,
    /** Input shaping: the kind of shaper, and the frequencies in Hz: a range of them, or the one each axis keeps while damping rises. */
    val shaper: String = "", val freqX: Double = 0.0, val freqXEnd: Double = 0.0, val freqY: Double = 0.0, val freqYEnd: Double = 0.0,
) {
    fun toJson(): JSONObject = JSONObject().put("method", method).put("start", start).put("end", end).put("step", step)
        .put("resize", resize).put("monotonic", monotonic).put("numbers", numbers).put("bowden", bowden)
        .put("model", model).put("shaper", shaper).put("freqX", freqX).put("freqXEnd", freqXEnd).put("freqY", freqY).put("freqYEnd", freqYEnd)
        .put("batch", batch).put("speeds", JSONArray(speeds.filter { it.isFinite() })).put("accels", JSONArray(accels.filter { it.isFinite() }))

    companion object {
        fun fromJson(j: JSONObject) = CalibValues(j.optString("method"), j.optDouble("start", 0.0), j.optDouble("end", 0.0), j.optDouble("step", 0.0),
            j.optBoolean("resize", true), j.optBoolean("monotonic"), j.optBoolean("numbers", true), j.optBoolean("bowden"),
            j.optBoolean("batch"), j.optJSONArray("speeds").doubles(), j.optJSONArray("accels").doubles(),
            j.optInt("model"), j.optString("shaper"), j.optDouble("freqX", 0.0), j.optDouble("freqXEnd", 0.0), j.optDouble("freqY", 0.0), j.optDouble("freqYEnd", 0.0))
    }
}

object Calib {
    class Method(val id: String, val label: String, val about: String)

    /** One pattern of a batch: the speed and acceleration it is drawn at, and the plastic that takes, in mm³/s. */
    class Pattern(val speed: Double, val accel: Double, val flow: Double) {
        fun toJson(): JSONObject = JSONObject().put("speed", speed).put("accel", accel).put("flow", flow)
        companion object {
            fun list(a: JSONArray?): List<Pattern> = if (a == null) emptyList() else List(a.length()) { a.getJSONObject(it).let { o -> Pattern(o.optDouble("speed"), o.optDouble("accel"), o.optDouble("flow")) } }
        }
    }

    /** A test as it was last sliced: what a result read off its print is worked out from. */
    class Record(
        val values: CalibValues, val slot: Int, val preset: String, val material: String,
        /** The flow ratio the test was sliced with: its tiles add to this one, whatever the filament says by now. */
        val flow: Double,
        /** How tall the test stands, and its layers: a height measured on the print is a share of this. */
        val height: Double, val layer: Double,
        /** The printer's preset, for the tests that are about the printer. */
        val printer: String = "",
        /** Pressure advance in a batch: its patterns, in the order they stand on the plate. */
        val patterns: List<Pattern> = emptyList(),
        /** Such a batch may take several plates of [perPlate] patterns each: the one sliced last, from 0, and all that were. */
        val part: Int = 0, val perPlate: Int = 0, val made: Set<Int> = emptySet(),
    ) {
        /** How many plates the batch takes. */
        val parts: Int get() = if (perPlate <= 0 || patterns.isEmpty()) 1 else (patterns.size + perPlate - 1) / perPlate

        /** Whether [v] sliced now, for a filament with [preset], would be more of the same batch: what is read off the two then goes into one table. */
        fun goesOn(v: CalibValues, preset: String, printer: String, f: CalibFacts) = parts > 1 && v.toJson().toString() == values.toJson().toString() &&
            preset == this.preset && printer == this.printer && f.type == material && f.layer == layer && kotlin.math.abs(f.flow - flow) < 1e-6

        fun sliced(parts: Set<Int>) = Record(values, slot, preset, material, flow, height, layer, printer, patterns, part, perPlate, parts)

        fun toJson(): JSONObject = JSONObject().put("values", values.toJson()).put("slot", slot).put("preset", preset).put("material", material)
            .put("flow", flow).put("height", height).put("layer", layer).put("printer", printer)
            .put("patterns", JSONArray(patterns.map { it.toJson() })).put("part", part).put("perPlate", perPlate).put("made", JSONArray(made))

        companion object {
            fun fromJson(j: JSONObject) = Record(CalibValues.fromJson(j.getJSONObject("values")), j.optInt("slot"), j.optString("preset"), j.optString("material"),
                j.optDouble("flow", 1.0), j.optDouble("height", 0.0), j.optDouble("layer", 0.2), j.optString("printer"), Pattern.list(j.optJSONArray("patterns")),
                j.optInt("part"), j.optInt("perPlate"), j.optJSONArray("made")?.let { a -> (0 until a.length()).map { a.optInt(it) }.toSet() }.orEmpty())
        }
    }

    /**
     * What a finished print says: [words] name the value, [edits] are the filament settings that hold it, [printer] and
     * [process] those of the other two where it isn't the filament's to hold; [said] is the note once they are in use.
     */
    class Result(val words: String, val edits: Map<String, String>, val said: String,
                 val printer: Map<String, String> = emptyMap(), val process: Map<String, String> = emptyMap())

    /** The ways a test can be run. A [belt] printer has one for pressure advance: Orca doesn't draw the other two on a belt yet. */
    fun methods(test: CalibTest, belt: Boolean = false): List<Method> = when (test) {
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
        ).let { if (belt) it.take(1) else it }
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
        CalibTest.Cornering -> if (f.motion.jd) CalibValues("jd", end = 0.25) else CalibValues("jerk", start = 1.0, end = 15.0)
        CalibTest.ShaperFreq -> CalibValues(start = 0.15, shaper = f.motion.shapers.first(), freqX = 15.0, freqXEnd = 110.0, freqY = 15.0, freqYEnd = 110.0)
        // the frequencies found before, where there are any
        CalibTest.ShaperDamp -> f.motion.shaper.let { on ->
            CalibValues(end = 0.4, shaper = on?.type?.takeIf { it in f.motion.shapers } ?: f.motion.shapers.first(),
                freqX = on?.freqX?.takeIf { it > 0 } ?: 30.0, freqY = (if (f.motion.rrf) on?.freqX else on?.freqY)?.takeIf { it > 0 } ?: 30.0)
        }
    }

    /** Whether values made for one firmware mean the same to the one the printer has now: its profile can be changed under them. */
    fun suits(test: CalibTest, v: CalibValues, f: CalibFacts): Boolean = suits(test, v, f.motion) && (!f.belt || test != CalibTest.Pa || v.method == "tower")

    fun suits(test: CalibTest, v: CalibValues, m: Motion): Boolean = when (test) {
        CalibTest.Cornering -> v.method == if (m.jd) "jd" else "jerk"
        CalibTest.ShaperFreq, CalibTest.ShaperDamp -> v.shaper in m.shapers && (!m.rrf || v.freqX == v.freqY && v.freqXEnd == v.freqYEnd)
        else -> true
    }

    /**
     * The speeds and accelerations a batch starts from: those the process prints with, as far as the filament melts, filled
     * up to three speeds, which is what Orca's guide asks for at each acceleration, and the gentlest and the hardest acceleration.
     */
    fun batchDefaults(v: CalibValues, f: CalibFacts): CalibValues {
        val melts = if (f.maxFlow > 0 && f.paFlow > 0) f.maxFlow / f.paFlow else Double.MAX_VALUE
        val most = minOf(melts, f.motion.speed.takeIf { it > 0 } ?: Double.MAX_VALUE)
        fun tidy(x: Double) = (if (x >= 50) floor(x / 5) * 5 else floor(x)).coerceAtLeast(1.0)
        val used = f.speeds.filter { it > 0 }.map { tidy(minOf(it, most)) }.distinct().sorted()
        val top = used.lastOrNull() ?: 100.0
        val speeds = if (used.size > 3) listOf(used.first(), used[used.size / 2], top) else (used + listOf(0.6, 0.3).map { tidy(top * it) }.filter { it !in used }.take(3 - used.size.coerceAtLeast(1)) + (if (used.isEmpty()) listOf(top) else emptyList())).sorted()
        val hard = f.accels.filter { it > 0 }.map { a -> if (f.motion.accel > 0) minOf(a, f.motion.accel) else a }.distinct().sorted()
        val accels = when { hard.isEmpty() -> listOf(1000.0, 3000.0); hard.size == 1 -> listOf(floor(hard[0] / 2), hard[0]); else -> listOf(hard.first(), hard.last()) }
        return v.copy(batch = true, speeds = speeds, accels = accels)
    }

    /** Whether the test is a batch: only the pattern comes in one. */
    fun batched(v: CalibValues) = v.batch && v.method == "pattern"

    /** The same values for another way of running the test: a range only changes where the two ways don't share one. */
    fun withMethod(test: CalibTest, v: CalibValues, method: String): CalibValues {
        if (test != CalibTest.Pa || (v.method == "pattern") == (method == "pattern")) return v.copy(method = method)
        return paRange(method, v.bowden).let { (a, b, c) -> v.copy(method = method, start = a, end = b, step = c) }
    }

    fun withExtruder(v: CalibValues, bowden: Boolean): CalibValues = paRange(v.method, bowden).let { (a, b, c) -> v.copy(start = a, end = b, step = c, bowden = bowden) }

    /** Why these values make no test, or null when they do. The engine checks the same. */
    fun problem(test: CalibTest, v: CalibValues, f: CalibFacts): String? {
        val jd = f.motion.jd
        val used = when (test) {
            CalibTest.Flow -> emptyList()
            CalibTest.Temp, CalibTest.Cornering -> listOf(v.start, v.end)
            CalibTest.ShaperFreq -> listOf(v.start, v.freqX, v.freqXEnd, v.freqY, v.freqYEnd)
            CalibTest.ShaperDamp -> listOf(v.start, v.end, v.freqX, v.freqY)
            else -> listOf(v.start, v.end, v.step)
        }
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
                !batched(v) -> null
                v.speeds.isEmpty() || v.accels.isEmpty() -> "A batch needs at least one speed and one acceleration."
                (v.speeds + v.accels).any { !it.isFinite() || it < 1 } -> "Speeds and accelerations are numbers of 1 or more, with commas between them."
                v.speeds.distinct().size < v.speeds.size || v.accels.distinct().size < v.accels.size -> "A speed or an acceleration is in the list twice."
                v.accels.min() <= v.speeds.max() -> "Accelerations have to be higher than the speeds. Are the two lists swapped?"
                f.motion.speed > 0 && v.speeds.max() > f.motion.speed -> "The printer's profile goes up to ${num(f.motion.speed, 0)} mm/s."
                f.motion.accel > 0 && v.accels.max() > f.motion.accel -> "The printer's profile goes up to ${num(f.motion.accel, 0)} mm/s²."
                v.speeds.size * v.accels.size > 100 -> "That is more than the 100 patterns a batch can have."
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
            CalibTest.Cornering -> when {
                v.start < 0 -> "The first value can't be below 0."
                v.end <= v.start -> "The last value has to be above the first."
                jd && v.end > 0.3 -> "Junction deviation goes up to 0.3 mm."
                !jd && v.end > 100 -> "Jerk goes up to 100 mm/s here."
                else -> null
            }
            CalibTest.ShaperFreq -> when {
                v.freqX < 0 || v.freqY < 0 -> "A frequency can't be below 0."
                v.freqXEnd > 500 || v.freqYEnd > 500 -> "Frequencies go up to 500 Hz."
                v.freqXEnd <= v.freqX || v.freqYEnd <= v.freqY -> "The last frequency has to be above the first."
                v.start < 0 || v.start >= 1 -> "The damping lies between 0 and 1."
                else -> null
            }
            CalibTest.ShaperDamp -> when {
                v.start < 0 || v.end > 1 -> "The damping lies between 0 and 1."
                v.end <= v.start -> "The last value has to be above the first."
                v.freqX <= 0 || v.freqY <= 0 -> "The frequency has to be above 0."
                v.freqX > 500 || v.freqY > 500 -> "Frequencies go up to 500 Hz."
                else -> null
            }
        }
    }

    /** Why this printer can't print the test at all, or null. */
    fun unsuited(test: CalibTest, f: CalibFacts): String? = when {
        test.shaper && f.motion.bbl -> "Bambu Lab printers measure this by themselves when they are calibrated."
        test.shaper && !f.motion.canShape -> "This needs a printer with Klipper, RepRapFirmware or Marlin 2 (2.1.2 or later). Its profile says \"${f.motion.flavor}\": if that is out of date, the G-code flavour can be changed under Printer."
        else -> null
    }

    /** What to know before printing a test, beyond what it is: these ask more of a printer than a normal print. */
    fun cautions(test: CalibTest, v: CalibValues, f: CalibFacts): List<String> = buildList {
        if (f.belt && test != CalibTest.Temp && test != CalibTest.Flow) add("On a belt it is printed leaning, so that it stands upright in the tilted layers, with a wedge of support under its base. Measure a height along the test, up from that base and not from the belt.")
        if (f.belt && test == CalibTest.Flow) add("On a belt the tiles are printed leaning, each on a wedge of support, so that their tops are layers of their own.")
        if (test == CalibTest.Pa && batched(v) && f.maxFlow > 0 && f.paFlow > 0) {
            val melts = f.maxFlow / f.paFlow
            v.speeds.filter { it > melts * 1.005 }.takeIf { it.isNotEmpty() }?.let { add("At ${it.joinToString(" and ") { x -> num(x, 0) }} mm/s the pattern takes more plastic than this filament melts (${num(f.maxFlow, 1)} mm³/s, which is ${num(floor(melts), 0)} mm/s here): it can't be read there.") }
            if (v.speeds.size < 2) add("With one speed the result is a single value. Two or more, and best three, give a table the printer's pressure advance follows.")
        }
        if (test != CalibTest.Cornering && !test.shaper) return@buildList
        val m = f.motion
        add("It prints as hard as the profile lets the printer go" + (if (m.speed > 0 && m.accel > 0) ": up to ${num(m.speed, 0)} mm/s and ${num(m.accel, 0)} mm/s²" else "") + ". Stay near it, and stop it if the printer loses its place.")
        if (test == CalibTest.Cornering && !m.jd && v.end > 20) add("Values above 20 mm/s may make the motors skip and the layers shift.")
        if (test == CalibTest.Cornering && m.jd && v.end > 0.25) add("Values above 0.25 mm may make the motors skip and the layers shift.")
        if (f.maxFlow > 0 && f.maxFlow < 10) add("This filament melts too slowly for the speed the test needs (${num(f.maxFlow, 1)} mm³/s). Use one that manages 10 mm³/s or more, best a glossy one that isn't see-through.")
        add("Restart the printer afterwards: until then it keeps the values the test ended with.")
    }

    /** How many values a test with a first, a last and a step prints. */
    private fun steps(v: CalibValues) = ((v.end - v.start) / v.step + 1e-6).let { if (it.isFinite()) floor(it).toInt() + 1 else 0 }

    /** How tall the test comes out, in mm: what [summary] says, and what a height is measured against where the engine didn't say. */
    fun height(test: CalibTest, v: CalibValues, f: CalibFacts): Double = when (test) {
        CalibTest.Temp -> if (f.belt) 10.0 * f.nozzle / 0.4 else (((v.start - v.end) / 5).roundToInt() + 1) * 10.0 * (if (v.resize) f.nozzle / 0.4 else 1.0)
        CalibTest.Pa -> if (v.method == "tower") ceil((v.end - v.start) / v.step - 1e-6) + 1 else 0.0
        CalibTest.Retraction -> 1.4 + (v.end - v.start) / v.step
        CalibTest.MaxFlow -> (v.end - v.start + 1) / v.step
        CalibTest.Vfa -> steps(v) * vfaBand(v, f)
        CalibTest.Flow -> 0.0
        CalibTest.Cornering, CalibTest.ShaperFreq, CalibTest.ShaperDamp -> TOWERS.getOrElse(v.model) { TOWERS[0] }.tall
    }

    /** The towers of the input shaping and cornering tests, as Orca has them: always the same size. */
    class Tower(val label: String, val tall: Double, val about: String)
    val TOWERS = listOf(
        Tower("Ringing tower", 60.0, "The one Orca recommends."),
        Tower("Fast tower", 60.0, "A smaller one, for printers whose ripples are easy to see."),
        Tower("SCV tower", 100.0, "One corner after another, made for this test."),
    )
    fun towers(test: CalibTest): List<Tower> = when { test.shaper -> TOWERS.take(2); test == CalibTest.Cornering -> TOWERS; else -> emptyList() }

    /** One speed of the VFA tower is a band this high: 25 layers when it is sized for the nozzle. */
    fun vfaBand(v: CalibValues, f: CalibFacts) = if (v.resize) 25 * f.nozzle / 2 else 5.0

    /** What will be printed, in a line. */
    fun summary(test: CalibTest, v: CalibValues, f: CalibFacts): String {
        val tall = num(height(test, v, f), 1)
        return when (test) {
            CalibTest.Temp -> "${((v.start - v.end) / 5).roundToInt() + 1} blocks, 5 °C apart. " + if (f.belt) "They lie one behind the other on the belt, $tall mm tall, the hottest first." else "The tower is $tall mm tall."
            CalibTest.Flow -> methods(test).firstOrNull { it.id == v.method }?.about.orEmpty()
            CalibTest.Pa -> when (v.method) {
                "tower" -> "${steps(v)} values, one for every millimetre. The tower is $tall mm tall."
                "line" -> "${minOf(steps(v), floor((f.bedD - 10) / 3.5).toInt().coerceAtLeast(1))} lines, each with its own value."
                else -> "${ceil((v.end - v.start) / v.step + 1 - 1e-6).toInt()} corners, each with its own value.".let {
                    if (!batched(v)) it else (v.speeds.size * v.accels.size).let { n -> if (n == 1) "One pattern of $it" else "$n patterns of $it" }
                }
            }
            CalibTest.Retraction -> "${steps(v)} lengths, one for every millimetre. The posts are $tall mm tall."
            CalibTest.MaxFlow -> "${num(v.step)} mm³/s faster with every millimetre. The wall is $tall mm tall."
            CalibTest.Vfa -> "${steps(v)} bands of ${num(vfaBand(v, f), 1)} mm, each ${num(v.step)} mm/s faster. The tower is $tall mm tall."
            CalibTest.Cornering -> "The value rises evenly from the plate to the top. The tower is $tall mm tall."
            CalibTest.ShaperFreq -> "The frequency rises evenly from the plate to the top. The tower is $tall mm tall."
            CalibTest.ShaperDamp -> "The damping rises evenly from the plate to the top. The tower is $tall mm tall."
        }
    }

    /** The test as the engine takes it; [slot] counts from 0. */
    fun request(test: CalibTest, v: CalibValues, slot: Int, part: Int = 0): JSONObject {
        val j = JSONObject().put("slot", slot + 1)
        when (test) {
            CalibTest.Temp -> j.put("test", "temp").put("start", v.start).put("end", v.end).put("resize", v.resize)
            CalibTest.Flow -> j.put("test", "flow").put("linear", v.method.startsWith("yolo")).put("pass", if (v.method == "yolo_fine" || v.method == "pass2") 2 else 1)
                .put("monotonic", v.monotonic)
            CalibTest.Pa -> j.put("test", "pa_${v.method}").put("start", v.start).put("end", v.end).put("step", v.step).put("numbers", v.numbers)
                .apply { if (batched(v)) put("speeds", JSONArray(v.speeds)).put("accels", JSONArray(v.accels)).put("part", part) }
            CalibTest.Retraction -> j.put("test", "retraction").put("start", v.start).put("end", v.end).put("step", v.step)
            CalibTest.MaxFlow -> j.put("test", "max_flow").put("start", v.start).put("end", v.end).put("step", v.step)
            CalibTest.Vfa -> j.put("test", "vfa").put("start", v.start).put("end", v.end).put("step", v.step).put("resize", v.resize)
            CalibTest.Cornering -> j.put("test", "cornering").put("start", v.start).put("end", v.end).put("model", v.model)
            CalibTest.ShaperFreq -> j.put("test", "shaper_freq").put("start", v.start).put("model", v.model).put("shaper", v.shaper)
                .put("freqX", v.freqX).put("freqEndX", v.freqXEnd).put("freqY", v.freqY).put("freqEndY", v.freqYEnd)
            CalibTest.ShaperDamp -> j.put("test", "shaper_damp").put("start", v.start).put("end", v.end).put("model", v.model).put("shaper", v.shaper)
                .put("freqX", v.freqX).put("freqY", v.freqY)
        }
        return j
    }

    /** A plain name for the G-code: printers show it, and it says which test with which range is on the plate. */
    fun fileName(test: CalibTest, v: CalibValues): String {
        val range = "${num(v.start)}-${num(v.end)}"
        return when (test) {
            CalibTest.Temp -> "temperature_tower_$range"
            CalibTest.Flow -> "flow_rate_" + when (v.method) { "yolo" -> "quick"; "yolo_fine" -> "quick_fine"; else -> v.method }
            CalibTest.Pa -> "pressure_advance_${v.method}${if (batched(v)) "_batch" else ""}_$range"
            CalibTest.Retraction -> "retraction_$range"
            CalibTest.MaxFlow -> "max_flow_$range"
            CalibTest.Vfa -> "vfa_$range"
            CalibTest.Cornering -> "cornering_$range"
            CalibTest.ShaperFreq -> "input_shaping_frequency_${v.shaper}_${num(minOf(v.freqX, v.freqY))}-${num(maxOf(v.freqXEnd, v.freqYEnd))}"
            CalibTest.ShaperDamp -> "input_shaping_damping_${v.shaper}_$range"
        } + ".gcode"
    }

    /** [name] for one plate of a batch that takes several. */
    fun partName(name: String, part: Int, parts: Int) = if (parts > 1) "${name.removeSuffix(".gcode")}_plate_${part + 1}_of_$parts.gcode" else name

    /** The values in a few words, to say which test a result belongs to. */
    fun range(test: CalibTest, v: CalibValues): String = when (test) {
        CalibTest.Temp -> "${num(v.start)} to ${num(v.end)} °C"
        CalibTest.Flow -> methods(test).firstOrNull { it.id == v.method }?.label.orEmpty()
        CalibTest.Pa -> "${methods(test).firstOrNull { it.id == v.method }?.label.orEmpty()}, ${num(v.start, 4)} to ${num(v.end, 4)}" +
            (if (batched(v)) " at ${v.speeds.joinToString(", ") { num(it, 0) }} mm/s and ${v.accels.joinToString(", ") { num(it, 0) }} mm/s²" else "")
        CalibTest.Retraction -> "${num(v.start)} to ${num(v.end)} mm"
        CalibTest.MaxFlow -> "${num(v.start)} to ${num(v.end)} mm³/s"
        CalibTest.Vfa -> "${num(v.start)} to ${num(v.end)} mm/s"
        CalibTest.Cornering -> "${num(v.start)} to ${num(v.end)}"
        CalibTest.ShaperFreq -> if (v.freqX == v.freqY && v.freqXEnd == v.freqYEnd) "${shaperName(v.shaper)}, ${num(v.freqX)} to ${num(v.freqXEnd)} Hz"
            else "${shaperName(v.shaper)}, X ${num(v.freqX)} to ${num(v.freqXEnd)} Hz, Y ${num(v.freqY)} to ${num(v.freqYEnd)} Hz"
        CalibTest.ShaperDamp -> "${shaperName(v.shaper)}, damping ${num(v.start)} to ${num(v.end)} at ${if (v.freqX == v.freqY) "${num(v.freqX)} Hz" else "X ${num(v.freqX)} and Y ${num(v.freqY)} Hz"}"
    }

    fun shaperName(type: String) = when (type) { "", "Default" -> "Printer's own type"; "2HUMP_EI" -> "2-hump EI"; "3HUMP_EI" -> "3-hump EI"; else -> type }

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

    /** What the reading is: "heights" for one on the X side and one on the Y side, "height" in mm up from the plate, "value" as printed beside the piece, "choice" one of [choices], or "" for a test that leaves no number. */
    fun reading(test: CalibTest, v: CalibValues): String = when (test) {
        CalibTest.Temp, CalibTest.Flow -> "choice"
        CalibTest.Pa -> if (v.method == "tower") "height" else "value"
        CalibTest.Retraction, CalibTest.MaxFlow, CalibTest.Cornering -> "height"
        CalibTest.ShaperFreq, CalibTest.ShaperDamp -> "heights"
        CalibTest.Vfa -> ""
    }

    /** What [reading] comes to for the filament called [name], or null when it is no reading of this test. */
    fun result(test: CalibTest, r: Record, reading: Double, name: String, adaptive: Boolean = false): Result? {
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
                Result(num(pa, 4), onePa(pa, adaptive), "$name has a pressure advance of ${num(pa, 4)} now.")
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
            CalibTest.Vfa, CalibTest.Cornering, CalibTest.ShaperFreq, CalibTest.ShaperDamp -> null
        }
    }

    /** One pressure advance for everything. A table that is in use would go before it, so it is switched off. */
    private fun onePa(pa: Double, adaptive: Boolean) = mapOf("enable_pressure_advance" to "1", "pressure_advance" to num(pa, 4)) + (if (adaptive) mapOf("adaptive_pressure_advance" to "0") else emptyMap())

    /**
     * What the values read off a batch come to, in the order of [Record.patterns]; NaN stands for one that wasn't read.
     * Orca's adaptive pressure advance takes a table of value, flow and acceleration, and works out what lies between: it
     * needs two flows at every acceleration it is told of. Null when nothing was read.
     */
    fun batchResult(r: Record, readings: List<Double>, name: String, adaptive: Boolean): Result? {
        val read = r.patterns.zip(readings).filter { (_, pa) -> !pa.isNaN() }
        if (read.isEmpty() || read.any { (_, pa) -> pa < 0 || pa >= 2 }) return null
        val middle = read.map { it.second }.average()
        val table = read.groupBy { it.first.accel }.filterValues { it.size > 1 }.toSortedMap().values.flatMap { row -> row.sortedBy { it.first.flow } }
        if (table.isEmpty()) return Result(num(middle, 4), onePa(middle, adaptive), "$name has a pressure advance of ${num(middle, 4)} now.")
        val lines = table.joinToString("\\n") { (p, pa) -> "${num(pa, 4)},${num(p.flow, 2)},${num(p.accel, 0)}" }
        return Result("these ${table.size} values", mapOf("enable_pressure_advance" to "1", "pressure_advance" to num(table.map { it.second }.average(), 4),
            "adaptive_pressure_advance" to "1", "adaptive_pressure_advance_model" to "\"$lines\""),
            "$name follows a table of ${table.size} pressure advance values now.")
    }

    /** What to know about the readings of a batch before they are used, or null. */
    fun batchRemark(r: Record, readings: List<Double>): String? {
        val read = r.patterns.zip(readings).filter { (_, pa) -> !pa.isNaN() }
        if (read.any { (_, pa) -> pa < 0 || pa >= 2 }) return "Pressure advance lies between 0 and 2."
        if (read.isEmpty()) return null
        val rows = read.groupBy { it.first.accel }.values
        val alone = rows.filter { it.size == 1 }
        return when {
            rows.all { it.size == 1 } -> if (read.size > 1) "A table needs two speeds read at the same acceleration. As it is, the result is the average of what was read." else null
            alone.isNotEmpty() -> "Only one speed was read at ${alone.joinToString(" and ") { num(it[0].first.accel, 0) }} mm/s²: it stays out of the table, which needs two."
            rows.any { row -> row.sortedBy { it.first.flow }.zipWithNext().any { (a, b) -> b.second > a.second + 1e-9 } } ->
                "The value usually falls as the flow rises, and here it goes up somewhere. Look at those patterns again, or use it as it is."
            else -> null
        }
    }

    /** The value a tower had at the height [at], where it rises evenly from [from] at the plate to [to] at the top. */
    private fun rising(r: Record, at: Double, from: Double, to: Double): Double? =
        if (at.isNaN() || at < 0 || r.height <= 0 || at > r.height + 0.5) null else from + (to - from) * (at / r.height).coerceAtMost(1.0)

    /**
     * What the heights read off an input shaping or cornering test come to on the printer [m] is about: [x] on the side
     * that shows the X axis and [y] on the other, or [x] alone where there is one height to read. Null when they lie
     * outside the test.
     */
    fun motionResult(test: CalibTest, r: Record, x: Double, y: Double, m: Motion): Result? {
        val v = r.values
        // firmwares that take these from the G-code only do where the profile's limits are written into it
        val written = if (m.limitsWritten && !m.emitLimits) mapOf("emit_machine_limits_to_gcode" to "1") else emptyMap()
        when (test) {
            CalibTest.Cornering -> {
                val value = rising(r, x, v.start, v.end) ?: return null
                fun all(n: Int, text: String) = List(n) { text }.joinToString(",")
                if (m.jd) {
                    val text = num(value, 3)
                    if (text == "0") return null
                    return Result("$text mm", emptyMap(), "The printer's junction deviation is limited to $text mm now.", written + ("machine_max_junction_deviation" to all(m.jds, text)))
                }
                val text = num(value, 1)
                if (text == "0") return null
                // the limit caps what the process asks for; where that asks for nothing, nothing would reach the printer
                val process = if (!m.limitsWritten && m.jerk <= 0) mapOf("default_jerk" to text) else emptyMap()
                return Result("$text mm/s", emptyMap(), "The printer's jerk is limited to $text mm/s now" + (if (process.isEmpty()) "." else ", and the process asks for it."),
                    written + all(m.jerks, text).let { mapOf("machine_max_jerk_x" to it, "machine_max_jerk_y" to it) }, process)
            }
            CalibTest.ShaperFreq, CalibTest.ShaperDamp -> {
                val freq = test == CalibTest.ShaperFreq
                val a = (if (freq) rising(r, x, v.freqX, v.freqXEnd) else rising(r, x, v.start, v.end)) ?: return null
                val b = if (m.rrf) a else (if (freq) rising(r, y, v.freqY, v.freqYEnd) else rising(r, y, v.start, v.end)) ?: return null
                if (freq && (a <= 0 || b <= 0)) return null
                val shaper = if (freq) Shaper(v.shaper, a, b, v.start, v.start) else Shaper(v.shaper, v.freqX, v.freqY, a, b)
                val d = if (freq) 1 else 3
                val unit = if (freq) " Hz" else ""
                val words = if (m.rrf) "${num(a, d)}$unit" else "X ${num(a, d)}, Y ${num(b, d)}$unit"
                return Result(words, emptyMap(), (if (freq) "Input shaping is set to $words now" else "Input shaping has a damping of $words now") +
                    (if (m.klipper) ", by a line in the printer's start G-code." else "."), written + shaping(shaper, m))
            }
            else -> return null
        }
    }

    /** The shaper a result of [motionResult] sets on the printer. */
    fun shaperOf(r: Result, m: Motion): Shaper? = if (m.klipper) r.printer["machine_start_gcode"]?.let { Motion(JSONObject().put("flavor", m.flavor).put("startGcode", it)).shaper }
        else r.printer["input_shaping_freq_x"]?.toDoubleOrNull()?.let { x -> Shaper(r.printer["input_shaping_type"].orEmpty(), x, r.printer["input_shaping_freq_y"]?.toDoubleOrNull() ?: x, 0.0, 0.0) }

    private const val OURS = "; from the input shaping test"

    /** The printer settings that make it use [s]. Orca has settings for it that Klipper isn't told of: there it is a command at the end of the start G-code. */
    fun shaping(s: Shaper, m: Motion): Map<String, String> {
        if (!m.klipper) return mapOf("input_shaping_emit" to "1", "input_shaping_type" to s.type.ifEmpty { "Default" },
            "input_shaping_freq_x" to num(s.freqX, 1), "input_shaping_freq_y" to num(s.freqY, 1), "input_shaping_damp_x" to num(s.dampX, 3), "input_shaping_damp_y" to num(s.dampY, 3))
        val line = buildString {
            append("SET_INPUT_SHAPER")
            if (s.type.isNotEmpty() && s.type != "Default") append(" SHAPER_TYPE=${s.type}")
            for ((axis, freq, damp) in listOf(Triple("X", s.freqX, s.dampX), Triple("Y", s.freqY, s.dampY))) {
                if (freq > 0) append(" SHAPER_FREQ_$axis=${num(freq, 1)}")
                if (damp > 0) append(" DAMPING_RATIO_$axis=${num(damp, 3)}")
            }
            append(" $OURS")
        }
        // the line an earlier result left goes; one the user wrote stays, and the last one is the one that counts
        val before = m.startGcode.split("\\n").filterNot { it.startsWith("SET_INPUT_SHAPER") && it.trimEnd().endsWith(OURS) }.dropLastWhile { it.isBlank() }
        return mapOf("machine_start_gcode" to (before + line).joinToString("\\n"))
    }
}
