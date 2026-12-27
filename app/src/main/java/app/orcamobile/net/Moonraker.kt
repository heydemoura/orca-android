package app.orcamobile.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * A spool in a printer's filament box: its place (the tool number it prints as, from 0), and what the printer knows of it.
 * [unsure]: the printer can't say what the place holds, nor whether it holds anything.
 */
data class Spool(val place: Int, val label: String, val material: String, val color: Int?, val unsure: Boolean = false)

/** On a printer with two nozzles: the left or the right one, by the numbers Orca's filaments are shared out with. */
object Side {
    const val LEFT = 1
    const val RIGHT = 2
    /** A box behind a filament switch, which feeds whichever is asked for. */
    const val EITHER = 0
    fun name(side: Int?) = when (side) { LEFT -> "left"; RIGHT -> "right"; else -> "" }
}

/** What one nozzle holds: the filament from [place] of the box, null when there is none; [other] says it came from somewhere else, a holder beside the printer. [side] is null where there is only the one. */
data class Held(val side: Int?, val place: Int?, val other: Boolean) {
    val nozzle: String get() = if (side == null) "the nozzle" else "the ${Side.name(side)} nozzle"
}

/** A box whose filament can be put in the nozzle and taken out of it from here: what is in each nozzle now. [busy] while the printer is changing it. */
data class Feeding(val held: List<Held>, val busy: Boolean) {
    val two: Boolean get() = held.size > 1
    fun of(side: Int?): Held? = held.firstOrNull { it.side == side } ?: held.singleOrNull()
    fun holding(place: Int): Held? = held.firstOrNull { it.place == place }
}

/** The spools a printer holds, as it reports them. [places] counts the box's places, empty ones included. */
class FilamentBox(val kind: String, val places: Int, val spools: List<Spool>, private val labels: List<String>? = null, val feeding: Feeding? = null, /** The places it can feed from by itself. */ val fed: IntRange = 0 until places,
                  /** The nozzle each place feeds (see [Side]), on a printer with two. */ private val sides: List<Int?>? = null) {
    fun side(place: Int): Int? = sides?.getOrNull(place)

    fun at(place: Int): Spool? = spools.firstOrNull { it.place == place }

    /** What the printer calls a place: "1A" in a CFS (first box, first spool), a gate or a lane elsewhere. */
    fun label(place: Int): String = labels?.getOrNull(place) ?: when (kind) {
        CFS -> "${place / 4 + 1}${'A' + place % 4}"
        HAPPY_HARE -> "Gate $place"
        SPOOLMAN -> "The spool in use"
        else -> "Lane ${place + 1}"
    }

    companion object {
        const val CFS = "Creality CFS"
        const val HAPPY_HARE = "Happy Hare"
        const val LANES = "Filament lanes"
        const val SPOOLMAN = "Spoolman"
        const val AMS = "Bambu AMS"
    }
}

/**
 * A Klipper printer as its Moonraker server shows it: what it is doing, the job's controls and the spools it
 * holds. This is the phone's share of what the desktop's Device tab does for such a printer
 * (`MoonrakerPrinterAgent`) and its web page. What changes something on the printer is under "commands".
 * Blocking; call off the main thread.
 */
class Moonraker(cfg: HostConfig) : Printer(cfg) {
    override val can = Can.entries.toSet()
    /** What this printer has (asked once): its heaters, fans and boxes differ from machine to machine. */
    private var objects: Set<String>? = null
    private var name: String? = null

    /** On the usual port, not the one Moonraker listens on. */
    override val webPage: String get() = http.hostAddress

    private fun result(path: String): JSONObject = JSONObject(http.get(path, quick = true)).getJSONObject("result")

    private fun objects(): Set<String> = objects ?: runCatching {
        val a = result("/printer/objects/list").getJSONArray("objects")
        (0 until a.length()).map { a.getString(it) }.toSet()
    }.getOrNull()?.also { objects = it } ?: emptySet()

    private fun chamberKey(all: Set<String>): String? =
        all.firstOrNull { it.startsWith("heater_generic ") && it.contains("chamber", true) }
            ?: all.firstOrNull { it.startsWith("temperature_sensor ") && it.contains("chamber", true) }
            ?: all.firstOrNull { it.startsWith("temperature_fan ") && it.contains("chamber", true) }

    private fun fanKey(all: Set<String>): String? = if ("fan" in all) "fan" else all.firstOrNull { it == "output_pin fan0" } ?: all.firstOrNull { it.startsWith("fan_generic ") }

    private fun heat(o: JSONObject?): Heat? {
        val now = o?.optDouble("temperature", Double.NaN) ?: return null
        if (now.isNaN()) return null
        return Heat(now.toFloat(), o.optDouble("target", Double.NaN).takeIf { !it.isNaN() }?.toFloat())
    }

    private fun JSONObject.intOrNull(key: String): Int? = if (isNull(key)) null else optInt(key, -1).takeIf { it >= 0 }

    /** Throws [PrintHostException] when the printer can't be reached at all. */
    override fun status(): PrinterStatus {
        val info = result("/server/info")
        val klippy = info.optString("klippy_state").ifBlank { "disconnected" }
        if (name == null) name = runCatching { result("/printer/info").optString("hostname") }.getOrNull()?.takeIf { it.isNotBlank() }
        if (klippy != "ready") {
            // it comes back with the configuration it reads then
            settings = null; limits = null; objects = null
            val why = runCatching { result("/printer/info").optString("state_message") }.getOrDefault("")
            return PrinterStatus(name ?: "", klippy, why.trim(), "standby", "", "", null, 0.0, 0.0, null, null, null, null, null, null, null, stopped = Stopped(klippyWords(klippy),
                "Nothing can be printed until Klipper is ready again.", if (klippy == "shutdown" || klippy == "error") "Restart Klipper" else null, "Restarting…"))
        }
        val all = objects()
        val chamber = chamberKey(all); val fan = fanKey(all); val light = lightKey(all)
        val asked = listOfNotNull("print_stats", "virtual_sdcard", "display_status", "extruder", "heater_bed", "gcode_move", "toolhead", chamber, fan, light, PARAM.takeIf { fan == "output_pin fan0" && it in all })
        val st = result("/printer/objects/query?" + asked.joinToString("&") { http.enc(it) }).getJSONObject("status")
        val job = st.optJSONObject("print_stats") ?: JSONObject()
        val card = st.optJSONObject("virtual_sdcard") ?: JSONObject()
        val state = job.optString("state", "standby")
        // the file's share that has been read; a printer without a job reports the last one's
        val progress = card.optDouble("progress", Double.NaN).takeIf { !it.isNaN() }
            ?: st.optJSONObject("display_status")?.optDouble("progress", Double.NaN)?.takeIf { !it.isNaN() }
        // Klipper counts layers when the G-code tells it (SET_PRINT_STATS_INFO); Creality's firmware counts them itself
        val told = job.optJSONObject("info")
        var layer = told?.intOrNull("current_layer"); var layers = told?.intOrNull("total_layer")
        if (layers == null || layers <= 0) {
            layers = card.intOrNull("layer_count")?.takeIf { it > 0 }
            layer = if (layers != null) card.intOrNull("layer") else null
        }
        val fanNow = st.optJSONObject(fan ?: "")?.let { f -> listOf("speed", "value").map { f.optDouble(it, Double.NaN) }.firstOrNull { !it.isNaN() } }
        val moves = st.optJSONObject("gcode_move"); val head = st.optJSONObject("toolhead")
        fun JSONObject.number(key: String) = optDouble(key, Double.NaN).takeIf { !it.isNaN() }?.toFloat()
        // Creality's firmware words the job's own note as it words its errors: as data
        val note = KlipperSays.words(job.optString("message").trim().removePrefix("!!").trim())
        return PrinterStatus(
            name ?: "", klippy, "", state, note, job.optString("filename"),
            progress?.toFloat()?.coerceIn(0f, 1f), job.optDouble("print_duration", 0.0), job.optDouble("total_duration", 0.0),
            layer, layers?.takeIf { it > 0 }, heat(st.optJSONObject("extruder")), heat(st.optJSONObject("heater_bed")), heat(st.optJSONObject(chamber ?: "")),
            fanNow?.toFloat()?.coerceIn(0f, 1f)?.let { if (fan == "output_pin fan0") BenchText.fromPin(it, least(st.optJSONObject(PARAM), 0)) else it }, moves?.number("speed_factor"),
            moves?.number("extrude_factor"), moves?.optJSONArray("homing_origin")?.optDouble(2, Double.NaN)?.takeIf { !it.isNaN() }?.toFloat(),
            head?.optString("homed_axes").orEmpty(), moves?.optJSONArray("gcode_position")?.takeIf { it.length() >= 3 }?.let { a -> List(3) { a.optDouble(it, 0.0).toFloat() } },
            st.optJSONObject(light ?: "")?.number("value")?.let { it > 0f }, chamber?.startsWith("heater_generic ") == true,
            // what stopped a job is its note already: not said twice
            complaints = if (state == "paused" || state == "error") complaints(state + " " + job.optString("filename")).filter { !it.text.equals(note, ignoreCase = true) } else emptyList(),
        )
    }

    private var said: List<Complaint> = emptyList()
    private var saidOf = ""
    private var saidAt = 0L

    /**
     * What the printer complained of since the job began: a filament box that can't feed and the like, which Klipper
     * puts on its console and nowhere else. Read again every few seconds at most while the job is held up.
     */
    private fun complaints(job: String): List<Complaint> {
        val now = System.nanoTime()
        if (job == saidOf && now - saidAt < AGAIN) return said
        if (job != saidOf) said = emptyList()
        runCatching { KlipperSays.complaints(result("/server/gcode_store?count=400").optJSONArray("gcode_store")) }.onSuccess { said = it }
        saidOf = job; saidAt = now
        return said
    }

    private var resumeMacro: String? = null

    /**
     * Creality's firmware lifts the head when it pauses a print, notes by how much, and its RESUME lowers the head by
     * that much again from wherever it stands by then. When the print paused while it was still starting, or the head
     * was moved meanwhile, that ends below the bed: the printer refuses the move ("Move out of range") or, when it is
     * only a little way down, makes it. Reckoned as the printer's own macro does, and only for a printer whose macro
     * does it this way.
     */
    override fun cantResume(): String? = runCatching {
        val all = objects()
        if ("gcode_macro PRINTER_PARAM" !in all || "gcode_macro RESUME" !in all) return null
        val macro = resumeMacro ?: result("/printer/objects/query?configfile=settings").getJSONObject("status").getJSONObject("configfile").getJSONObject("settings")
            .optJSONObject("gcode_macro resume")?.text("gcode").orEmpty().also { resumeMacro = it }
        if (!LOWERS.containsMatchIn(macro)) return null
        val st = result("/printer/objects/query?" + listOf("gcode_macro PRINTER_PARAM", "gcode_move").joinToString("&") { http.enc(it) }).getJSONObject("status")
        // "|int" in the macro: the whole millimetres of the lift, of which the last two are left to the printer's own way back
        val lift = st.optJSONObject("gcode_macro PRINTER_PARAM")?.num("z_safe_pause")?.toInt() ?: return null
        if (lift <= 2) return null
        val moves = st.optJSONObject("gcode_move") ?: return null
        val z = (moves.optJSONArray("position") ?: moves.optJSONArray("gcode_position"))?.optDouble(2, Double.NaN)?.takeIf { !it.isNaN() } ?: return null
        val down = lift - 2
        val end = z - down
        if (end >= 0) return null
        fun mm(v: Double) = String.format(java.util.Locale.US, "%.1f", v)
        "To go on, the printer lowers the nozzle by $down mm: that is how far it lifted it when the print paused. But the nozzle now stands only " +
            "${mm(z)} mm above the bed, so the move would end ${mm(-end)} mm below it. " +
            "This happens when a print pauses while it is still starting, or when the head was moved during the pause."
    }.getOrNull()

    /** What the printer keeps about one of its G-code files, or null when it knows nothing of it. */
    override fun file(name: String): JobFile? = runCatching {
        val m = result("/server/files/metadata?filename=" + http.enc(name))
        // the picture nearest to what a phone shows it at; its path is given from the file's own folder
        val thumbs = m.optJSONArray("thumbnails") ?: JSONArray()
        val best = (0 until thumbs.length()).map { thumbs.getJSONObject(it) }.filter { it.optString("relative_path").isNotEmpty() }
            .minByOrNull { kotlin.math.abs(it.optInt("width") - 300) }
        val folder = name.substringBeforeLast('/', "")
        val picture = best?.let { t ->
            val path = (if (folder.isEmpty()) "" else "$folder/") + t.getString("relative_path")
            http.bytes("/server/files/gcodes/" + path.split('/').joinToString("/") { http.enc(it) })
        }
        JobFile(name, m.optDouble("estimated_time", Double.NaN).takeIf { !it.isNaN() && it > 0 }, m.optInt("layer_count", 0).takeIf { it > 0 }, picture)
    }.getOrNull()

    /** A pin the printer's configuration names after a light: Creality's is "LED", others are "caselight" and the like. */
    private fun lightKey(all: Set<String>): String? = all.firstOrNull { it.startsWith("output_pin ") && LIGHT.containsMatchIn(it.substringAfter(' ')) }

    private var limits: HeatLimits? = null

    /** What the heaters may be set to. Asked once: it only changes with the printer's configuration. */
    override fun limits(): HeatLimits = limits ?: runCatching {
        val all = objects()
        val cfg = result("/printer/objects/query?configfile=settings").getJSONObject("status").getJSONObject("configfile").getJSONObject("settings")
        fun top(key: String?) = key?.let { cfg.optJSONObject(it.lowercase()) ?: cfg.optJSONObject(it) }?.optDouble("max_temp", Double.NaN)?.takeIf { !it.isNaN() && it > 0 }?.toInt()
        // Klipper stops the printer when a heater goes past its limit: a target keeps clear of it
        HeatLimits((top("extruder") ?: 270) - 10, (top("heater_bed") ?: 110) - 5, top(chamberKey(all)?.takeIf { it.startsWith("heater_generic ") })?.minus(5))
    }.getOrNull()?.also { limits = it } ?: HeatLimits(260, 100, null)

    // ---------------- commands: each changes something on the printer, and returns once it has been carried out ----------------
    /** Those meant for people: a name with an underscore in front is one macro's helper for another, and the page has its own buttons for pausing and the like. */
    override fun macros(): List<Macro> {
        val names = objects().filter { it.startsWith("gcode_macro ") }.map { it.substringAfter(' ') }
            .filter { !it.startsWith("_") && !STANDARD.matches(it) }
        val told = if (names.isEmpty()) null else runCatching { result("/printer/objects/query?configfile=settings").getJSONObject("status").getJSONObject("configfile").getJSONObject("settings") }.getOrNull()
        // "G-Code macro" is what Klipper says for one whose author said nothing
        return names.map { n ->
            val own = told?.optJSONObject("gcode_macro " + n.lowercase())
            Macro(n, own?.text("description")?.takeIf { !it.equals("G-Code macro", true) }.orEmpty(), values = MacroText.values(own?.text("gcode").orEmpty()))
        }.sortedBy { it.name.lowercase() }
    }

    override fun history(): List<PastPrint> {
        val a = result("/server/history/list?limit=50&order=desc").optJSONArray("jobs") ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { j ->
            PastPrint(j.text("filename"), when (j.text("status")) {
                "completed" -> PastPrint.End.Finished; "cancelled" -> PastPrint.End.Cancelled; "in_progress" -> PastPrint.End.Running; else -> PastPrint.End.Failed
            }, j.num("start_time") ?: 0.0, j.num("print_duration") ?: 0.0, j.num("filament_used"))
        }
    }

    override fun pause() { http.post("/printer/print/pause") }
    override fun resume() { http.post("/printer/print/resume") }
    override fun cancel() { http.post("/printer/print/cancel") }

    private fun run(gcode: String) { http.post("/printer/gcode/script?script=" + http.enc(gcode)) }
    /** For what may take long: Klipper answers once it is done, and levelling a bed or a macro that heats takes minutes. */
    private fun runLong(gcode: String) {
        try { http.post("/printer/gcode/script?script=" + http.enc(gcode), LONG) } catch (e: PrintHostException) {
            // Moonraker only knows the address of commands once Klipper has spoken to it
            if (e.code == 404) throw PrintHostException("Klipper isn't running, so there is nothing to take that command.", 503)
            throw e
        }
    }

    override fun setNozzle(degrees: Int) = run("SET_HEATER_TEMPERATURE HEATER=extruder TARGET=$degrees")
    override fun setBed(degrees: Int) = run("SET_HEATER_TEMPERATURE HEATER=heater_bed TARGET=$degrees")
    /** Only a chamber with a heater can be set; one that is merely measured can't. */
    override fun setChamber(degrees: Int) { chamberKey(objects())?.takeIf { it.startsWith("heater_generic ") }?.let { run("SET_HEATER_TEMPERATURE HEATER=${it.substringAfter(' ')} TARGET=$degrees") } }
    /** Through M106, which every printer has or maps to the fans it really has. */
    override fun setFan(share: Float) = run(if (share <= 0f) "M107" else "M106 S${(share * 255).toInt().coerceIn(1, 255)}")
    override fun setSpeed(percent: Int) = run("M220 S$percent")
    override fun setFlow(percent: Int) = run("M221 S$percent")
    /** Moves the nozzle nearer to the bed or away from it while it prints, by [mm]. */
    override fun nudgeZ(mm: Float) = run("SET_GCODE_OFFSET Z_ADJUST=${plain(mm)} MOVE=1")
    override fun setLight(on: Boolean) { lightKey(objects())?.let { run("SET_PIN PIN=${it.substringAfter(' ')} VALUE=${if (on) 1 else 0}") } }
    override fun home() = run("G28")
    /** Moves the head by [mm] along one axis. */
    override fun move(axis: Char, mm: Float) = apart("G91\nG1 ${axis.uppercaseChar()}${plain(mm)} F${if (axis == 'z') 600 else 6000}")
    override fun motorsOff() = run("M84")
    /** Stops everything at once, heaters too. Klipper has to be restarted after it. */
    override fun emergencyStop() { http.post("/printer/emergency_stop") }
    override fun run(macro: Macro, values: Map<String, String>) = runLong(MacroText.command(macro.path, values))
    /** An emergency stop doesn't wait in line behind the command before it. */
    override fun send(gcode: String) = if (gcode.trim().equals("M112", true)) emergencyStop() else runLong(gcode.trim())

    override fun console(): List<ConsoleLine> {
        val a = result("/server/gcode_store?count=300").optJSONArray("gcode_store") ?: return emptyList()
        val out = ArrayList<ConsoleLine>(); var asked = false
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val time = o.num("time") ?: 0.0; val sent = o.text("type") == "command"
            val text = o.text("message").trim()
            if (sent) asked = text.equals("M105", true)
            // some printers say how hot they are every second: only told to who asked
            if (text.isEmpty() || (!sent && !asked && HEAT.containsMatchIn(text))) continue
            val bad = !sent && text.startsWith("!!")
            out.add(ConsoleLine(if (sent) text else text.lines().joinToString("\n") { it.removePrefix("//").removePrefix("!!").trim() }.trim(),
                if (sent) ConsoleLine.Kind.Sent else if (bad) ConsoleLine.Kind.Error else ConsoleLine.Kind.Said, time))
        }
        return out
    }

    override fun commands(): Map<String, String> {
        val o = result("/printer/gcode/help")
        return o.keys().asSequence().associateWith { o.text(it).takeIf { t -> !t.equals("G-Code macro", true) }.orEmpty() }
    }

    // ---------------- by hand, while nothing prints ----------------
    private var settings: JSONObject? = null

    /** The printer's configuration as Klipper reads it. Asked once: it only changes with a restart. */
    private fun settings(): JSONObject = settings ?: result("/printer/objects/query?configfile=settings").getJSONObject("status").getJSONObject("configfile").getJSONObject("settings").also { settings = it }

    /** The least one of Creality's fans turns with, of 255; 0 on other printers. */
    private fun least(param: JSONObject?, fan: Int): Float = param?.num("fan${fan}_min")?.toFloat()?.coerceIn(0f, 250f) ?: 0f

    /** Creality's fans are pins its M106 knows by number: P0 cools the part, P1 the chamber, P2 blows from the side. */
    private fun creality(all: Set<String>) = PARAM in all && "gcode_macro M106" in all && "output_pin fan0" in all

    override fun bench(): Bench {
        val all = objects(); val cfg = settings()
        val creality = creality(all)
        val pins = all.filter { it.startsWith("output_pin ") && it.contains("fan", true) }.sorted()
        val loose = all.filter { it.startsWith("fan_generic ") }.sorted()
        val alone = all.filter { it.startsWith("heater_fan ") || it.startsWith("controller_fan ") || it.startsWith("temperature_fan ") }.sorted()
        val straightens = if ("z_tilt" in all) "Z_TILT_ADJUST" else if ("quad_gantry_level" in all) "QUAD_GANTRY_LEVEL" else null
        val asked = (listOf("toolhead", "gcode_move", "extruder", "idle_timeout") + listOf("bed_mesh", "screws_tilt_adjust", "z_tilt", "quad_gantry_level", "fan", PARAM).filter { it in all } + pins + loose + alone)
        val st = result("/printer/objects/query?" + asked.joinToString("&") { http.enc(it) } + "&configfile=save_config_pending").getJSONObject("status")
        val head = st.optJSONObject("toolhead"); val mesh = st.optJSONObject("bed_mesh"); val param = st.optJSONObject(PARAM)
        fun share(key: String) = st.optJSONObject(key)?.let { it.num("speed") ?: it.num("value") }?.toFloat()?.coerceIn(0f, 1f)
        val fans = buildList {
            if ("fan" in all) add(Fan("fan", "Part fan", share("fan"), true))
            for (k in pins) {
                val n = if (creality) k.removePrefix("output_pin fan").toIntOrNull() else null
                if (n != null) {
                    val own = if (n == 1) alone.firstOrNull { it.startsWith("temperature_fan ") }?.let { st.optJSONObject(it)?.num("target") }?.let { "The printer also turns it on by itself above %.0f °C".format(it) } else null
                    add(Fan(k, when (n) { 0 -> "Part fan"; 1 -> "Chamber fan"; 2 -> "Side fan"; else -> "Fan $n" }, share(k)?.let { BenchText.fromPin(it, least(param, n)) }, true, own.orEmpty()))
                } else if (cfg.optJSONObject(k.lowercase())?.text("pwm").equals("true", true)) add(Fan(k, BenchText.name(k.substringAfter(' ')), share(k), true))
            }
            for (k in loose) add(Fan(k, BenchText.name(k.substringAfter(' ')), share(k), true))
            for (k in alone) {
                if (creality && k.startsWith("temperature_fan ")) continue
                add(Fan(k, BenchText.name(k.substringAfter(' ')), share(k), false, st.optJSONObject(k)?.num("target")?.let { "Turned by the printer, above %.0f °C".format(it) } ?: "Turned by the printer"))
            }
        }
        val used = Mesh.inUse(mesh); val kept = mesh?.optJSONObject("profiles")?.keys()?.asSequence()?.sorted()?.toList().orEmpty()
        return Bench(
            BenchText.list(head?.optJSONArray("position")), BenchText.list(head?.optJSONArray("axis_minimum")), BenchText.list(head?.optJSONArray("axis_maximum")),
            fans, st.optJSONObject("extruder")?.takeIf { it.has("can_extrude") }?.optBoolean("can_extrude"), BenchText.softFrom(cfg),
            used ?: kept.firstNotNullOfOrNull { Mesh.kept(mesh, it) }, kept,
            st.optJSONObject("idle_timeout")?.text("state") == "Printing", st.optJSONObject("configfile")?.optBoolean("save_config_pending") == true, BenchText.keeps(cfg),
            "bed_mesh" in all, BenchText.own(cfg), straightens,
            st.optJSONObject(if (straightens == "Z_TILT_ADJUST") "z_tilt" else "quad_gantry_level")?.optBoolean("applied") == true,
            "screws_tilt_adjust" in all, BenchText.screws(st.optJSONObject("screws_tilt_adjust"), cfg.optJSONObject("screws_tilt_adjust")),
        )
    }

    override fun home(axes: String) = runLong("G28 " + axes.uppercase().toList().joinToString(" "))
    /**
     * Moves that leave the printer's own state (absolute or relative, speed) as it was. A move that is refused ends
     * the lines there and then: the state is put back all the same, or the next print would begin with this one.
     */
    private fun apart(moves: String) {
        try { runLong("SAVE_GCODE_STATE NAME=orca_mobile\n$moves\nRESTORE_GCODE_STATE NAME=orca_mobile") } catch (e: PrintHostException) {
            if (e.code == 400) runCatching { run("RESTORE_GCODE_STATE NAME=orca_mobile") }
            throw e
        }
    }
    private fun height(): Float = result("/printer/objects/query?gcode_move=gcode_position").getJSONObject("status").getJSONObject("gcode_move").getJSONArray("gcode_position").getDouble(2).toFloat()
    override fun goTo(x: Float, y: Float) = apart("G90\n" + (if (height() < CLEAR) "G1 Z${plain(CLEAR)} F600\n" else "") + "G1 X${plain(x)} Y${plain(y)} F6000")
    override fun push(mm: Float) = apart("M83\nG1 E${plain(mm)} F300")
    override fun shiftZ(mm: Float) = run("SET_GCODE_OFFSET Z_ADJUST=${plain(mm)} MOVE=0")
    override fun clearZ() = run("SET_GCODE_OFFSET Z=0 MOVE=0")
    override fun heatersOff() = run("TURN_OFF_HEATERS")
    override fun setFan(fan: Fan, share: Float) {
        val all = objects(); val name = fan.id.substringAfter(' ')
        val n = if (creality(all)) fan.id.removePrefix("output_pin fan").toIntOrNull() else null
        val s = share.coerceIn(0f, 1f)
        when {
            n != null -> run(if (s <= 0f) "M107 P$n" else "M106 P$n S${(s * 255).toInt().coerceIn(1, 255)}")
            fan.id.startsWith("fan_generic ") -> run("SET_FAN_SPEED FAN=$name SPEED=${plain(s)}")
            fan.id.startsWith("output_pin ") -> run("SET_PIN PIN=$name VALUE=${plain(s * (settings().optJSONObject(fan.id.lowercase())?.num("scale")?.toFloat() ?: 1f))}")
            else -> setFan(s)
        }
    }

    /**
     * The nozzle is brought down on the plate the way a print would come to it: with the mesh in use and the offset
     * that is set. So what the height reads when the paper drags is what the offset is still wrong by.
     */
    override fun paperStart() {
        val all = objects()
        val mesh = if ("bed_mesh" in all) result("/printer/objects/query?bed_mesh=profile_name").getJSONObject("status").optJSONObject("bed_mesh")?.text("profile_name").orEmpty() else ""
        // Creality's prints begin at the zero of its finer homing, not at that of G28
        runLong("G28" + if ("gcode_macro ACCURATE_G28" in all) "\nACCURATE_G28" else "")
        // homing drops the mesh on some printers
        if (mesh.isNotEmpty() && !mesh.contains('"')) run("BED_MESH_PROFILE LOAD=\"$mesh\"")
        val head = result("/printer/objects/query?toolhead").getJSONObject("status").optJSONObject("toolhead")
        val a = BenchText.list(head?.optJSONArray("axis_minimum")); val b = BenchText.list(head?.optJSONArray("axis_maximum"))
        if (a == null || b == null) throw PrintHostException("The printer doesn't say how large it is, so the app can't find the middle of the plate")
        apart("G90\nG1 Z10 F600\nG1 X${plain((a[0] + b[0]) / 2)} Y${plain((a[1] + b[1]) / 2)} F6000\nG1 Z${plain(PAPER_START)} F600")
        run("M400")
    }

    override fun paperDone(): Float {
        runLong("M400")
        val off = height()
        // the state that is put back holds the offset too: that is changed after it
        apart("G91\nG1 Z10 F600")
        shiftZ(off)
        return result("/printer/objects/query?gcode_move=homing_origin").getJSONObject("status").getJSONObject("gcode_move").getJSONArray("homing_origin").getDouble(2).toFloat()
    }
    override fun paperStop() = apart("G91\nG1 Z10 F600")

    override fun keepZ() {
        when (BenchText.keeps(settings())) {
            Keeps.Probe -> run("Z_OFFSET_APPLY_PROBE")
            Keeps.Endstop -> run("Z_OFFSET_APPLY_ENDSTOP")
            Keeps.Nothing -> throw PrintHostException("This printer has no place to keep a Z offset")
        }
        keepConfig()
    }

    /** Klipper restarts on this, so the answer may never come: that isn't a failure. */
    override fun keepConfig() {
        try { run("SAVE_CONFIG") } catch (e: PrintHostException) { if (e.code != 503 && e.message?.contains("disconnect", true) != true) throw e }
        settings = null; limits = null
    }

    private fun homedFirst(): String {
        val axes = result("/printer/objects/query?toolhead=homed_axes").getJSONObject("status").optJSONObject("toolhead")?.text("homed_axes").orEmpty()
        return if ("xyz".all { it in axes }) "" else "G28\n"
    }

    override fun measureBed(bed: Int) {
        val own = BenchText.own(settings())
        // the printer's own way cleans the nozzle and homes by itself
        if (own != null) runLong("G29" + if (own.takesBed && bed > 0) " BED_TEMP=$bed" else "")
        else runLong((if (bed > 0) "M190 S$bed\n" else "") + "G28\nBED_MESH_CALIBRATE" + if (bed > 0) "\nM140 S0" else "")
    }
    override fun straighten() {
        val all = objects()
        runLong(homedFirst() + if ("z_tilt" in all) "Z_TILT_ADJUST\nG28 Z" else "QUAD_GANTRY_LEVEL\nG28 Z")
    }
    override fun measureScrews() = runLong(homedFirst() + "SCREWS_TILT_CALCULATE")
    override fun useMesh(name: String?) = run(if (name == null) "BED_MESH_CLEAR" else "BED_MESH_PROFILE LOAD=\"${name.replace("\"", "")}\"")

    // ---------------- Spoolman, which Moonraker speaks to ----------------
    override fun shelf(): SpoolShelf? = try {
        result("/server/spoolman/status").let { SpoolShelf(it.optBoolean("spoolman_connected"), it.num("spool_id")?.toInt()) }
    } catch (e: PrintHostException) { if (e.code == 404) null else throw e }

    override fun keptSpools(): List<KeptSpool> {
        val said = JSONObject(http.post("/server/spoolman/proxy", JSONObject().put("request_method", "GET").put("path", "/v1/spool").put("use_v2_response", true)))
        // an older Moonraker hands on Spoolman's answer as it is
        val a = said.optJSONArray("result") ?: said.optJSONObject("result")?.let { r ->
            r.optJSONObject("error")?.let { throw PrintHostException("Spoolman says: " + it.text("message").ifEmpty { "error " + it.optInt("status_code") }) }
            r.optJSONArray("response")
        } ?: throw PrintHostException("Spoolman's answer isn't understood")
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { !it.optBoolean("archived") }.map { o ->
            val f = o.optJSONObject("filament") ?: JSONObject()
            KeptSpool(o.optInt("id"), f.text("name").trim(), f.optJSONObject("vendor")?.text("name").orEmpty().trim(), f.text("material").trim(),
                colour(f.text("color_hex").ifEmpty { f.text("multi_color_hexes").substringBefore(',') }),
                o.num("remaining_weight"), o.num("initial_weight") ?: f.num("weight"), o.text("location").trim())
        }
    }

    /** Leaving the number out is how "none" is said. */
    override fun useSpool(id: Int?) { http.post("/server/spoolman/spool_id", JSONObject().apply { if (id != null) put("spool_id", id) }) }
    override fun recover() { http.post("/printer/firmware_restart") }

    /** The G-code files on the printer, the newest first. */
    override fun files(): List<RemoteFile> {
        val a = JSONObject(http.get("/server/files/list?root=gcodes", quick = true)).getJSONArray("result")
        return (0 until a.length()).map { a.getJSONObject(it) }
            .map { RemoteFile(it.optString("path").ifEmpty { it.optString("filename") }, it.optLong("size"), it.optDouble("modified", 0.0)) }
            .filter { it.name.isNotEmpty() && !it.name.startsWith(".") && !it.name.contains("/.") }.sortedByDescending { it.modified }
    }
    override fun start(file: String) { http.post("/printer/print/start?filename=" + http.enc(file)) }
    override fun delete(file: String) { http.delete("/server/files/gcodes/" + file.split('/').joinToString("/") { http.enc(it) }) }

    /**
     * The spools the printer holds, from whichever kind of box it has; null for a printer without one. The same
     * sources, in the same order, as the desktop's filament sync: lanes kept in Moonraker's database (AFC and
     * others), a Happy Hare unit, a Creality CFS.
     */
    override fun filaments(): FilamentBox? {
        val all = objects()
        // lanes that are all empty still say how many places there are, if nothing else has more to say
        val lanes = lanes()
        if (lanes != null && lanes.spools.isNotEmpty()) return lanes
        if ("mmu" in all) happyHare()?.let { return it }
        if ("box" in all) cfs()?.let { return it }
        return lanes
    }

    private fun lanes(): FilamentBox? = runCatching {
        val value = result("/server/database/item?namespace=lane_data").optJSONObject("value") ?: return null
        val spools = ArrayList<Spool>(); var top = -1
        for (key in value.keys()) {
            val lane = value.optJSONObject(key) ?: continue
            val n = lane.optString("lane").toIntOrNull() ?: continue
            if (n < 0) continue
            top = maxOf(top, n)
            val material = lane.optString("material").trim()
            if (material.isNotEmpty()) spools.add(Spool(n, "Lane ${n + 1}", material, colour(lane.optString("color"))))
        }
        if (top < 0) null else FilamentBox(FilamentBox.LANES, top + 1, spools.sortedBy { it.place })
    }.getOrNull()

    private fun happyHare(): FilamentBox? = runCatching {
        val mmu = result("/printer/objects/query?mmu").getJSONObject("status").optJSONObject("mmu") ?: return null
        val gates = mmu.optInt("num_gates", 0)
        if (gates <= 0) return null
        val status = mmu.optJSONArray("gate_status"); val material = mmu.optJSONArray("gate_material"); val colours = mmu.optJSONArray("gate_color")
        val spools = (0 until gates).mapNotNull { g ->
            // -1 unknown, 0 empty, 1 or 2 loaded
            if ((status?.optInt(g, 0) ?: 0) <= 0) return@mapNotNull null
            val m = material?.optString(g).orEmpty().trim()
            if (m.isEmpty()) null else Spool(g, "Gate $g", m, colour(colours?.optString(g).orEmpty()))
        }
        FilamentBox(FilamentBox.HAPPY_HARE, gates, spools)
    }.getOrNull()

    /** Creality's CFS, as its firmware shows it in a `box` object: up to four boxes (T1 to T4) of four spools (A to D). */
    private fun cfs(): FilamentBox? = runCatching {
        val box = result("/printer/objects/query?box").getJSONObject("status").optJSONObject("box") ?: return null
        // spools with a tag report ids beyond the plain ones; the firmware gives their material in `same_material`
        val named = HashMap<String, String>()
        box.optJSONArray("same_material")?.let { a ->
            for (i in 0 until a.length()) a.optJSONArray(i)?.let { e -> if (e.length() >= 4) named[e.optString(0)] = e.optString(3) }
        }
        val spools = ArrayList<Spool>(); var boxes = 0
        for (tray in 1..4) {
            val t = box.optJSONObject("T$tray") ?: continue
            if (t.optString("state") != "connect") continue
            boxes = tray
            val ids = t.optJSONArray("material_type"); val colours = t.optJSONArray("color_value")
            for (slot in 0 until 4) {
                val id = ids?.optString(slot).orEmpty()
                // "unknown": the box can't say what that place holds. A K1 Max said it of a place whose spool had run out
                // and was being loaded again; a box that isn't there says "-1" of all its places.
                val material = CFS_MATERIALS[id] ?: named[id]?.takeIf { it.isNotBlank() } ?: if (id.equals("unknown", true)) "" else continue
                // six digits of colour behind a leading zero
                val c = colours?.optString(slot).orEmpty().let { if (it.length == 7 && it[0] == '0') it.drop(1) else it }
                spools.add(Spool((tray - 1) * 4 + slot, "$tray${'A' + slot}", material, colour(c), unsure = material.isEmpty()))
            }
        }
        if (boxes == 0) null else FilamentBox(FilamentBox.CFS, boxes * 4, spools)
    }.getOrNull()

    /** Those in use, as they are set up in Mainsail or Fluidd. */
    override fun cameras(): List<Eye> {
        val cams = result("/server/webcams/list").optJSONArray("webcams") ?: return emptyList()
        return (0 until cams.length()).mapNotNull { cams.optJSONObject(it) }.filter { it.optBoolean("enabled", true) }.map {
            WebEye(http, it.text("name"), it.text("snapshot_url").ifBlank { null }, CameraTurn(it.optBoolean("flip_horizontal"), it.optBoolean("flip_vertical"), it.optInt("rotation")), it.text("service"), it.text("stream_url")) to it
        }.filter { (_, o) -> o.text("snapshot_url").isNotBlank() || (o.text("stream_url").isNotBlank() && Film.of(o.text("service"), "/") != null) }.map { it.first }
    }

    companion object {
        private const val LONG = 60 * 60 * 1000
        private const val PARAM = "gcode_macro PRINTER_PARAM"
        /** Lower than this the head isn't sent across the plate. */
        private const val CLEAR = 5f
        /** How long an answer about the job's complaints is good for, nanoseconds. */
        private const val AGAIN = 6_000_000_000L
        /** Creality's RESUME: "{% set z_resume_move = printer['gcode_macro PRINTER_PARAM'].z_safe_pause|int %} … G91 / G1 Z-{z_resume_move}". */
        private val LOWERS = Regex("z_safe_pause[\\s\\S]*?G1\\s+Z-\\{\\s*z_resume_move\\s*\\}")
        private val HEAT = Regex("^(ok\\s+)?(B|C|T\\d*):\\s*-?\\d")
        private val STANDARD = Regex("[GMT]\\d+(\\.\\d+)?|PAUSE|RESUME|CANCEL_PRINT", RegexOption.IGNORE_CASE)
        private val LIGHT = Regex("(^|_)(led|light|lights|caselight|case_light|chamber_light)$", RegexOption.IGNORE_CASE)

        private fun klippyWords(state: String) = when (state) {
            "startup" -> "Klipper is starting"
            "shutdown" -> "Klipper has shut down"
            "error" -> "Klipper reports an error"
            else -> "Klipper isn't running"
        }

        /** Creality's numbers for plain spools, as the desktop reads them (`CrealityCfs.cpp`). */
        private val CFS_MATERIALS = mapOf(
            "000001" to "PLA", "000002" to "ABS", "000003" to "PETG", "000004" to "TPU", "000005" to "ASA",
            "000006" to "PA", "000007" to "PC", "000008" to "PLA-CF", "000009" to "PETG-CF", "000010" to "PA-CF",
        )

        /** "#RRGGBB", "0xRRGGBB", "RRGGBB" or "RRGGBBAA" as a colour; null for anything else. */
        fun colour(text: String): Int? {
            val hex = text.trim().removePrefix("#").removePrefix("0x").removePrefix("0X").filter { it.isLetterOrDigit() }
            if (hex.length != 6 && hex.length != 8) return null
            return hex.take(6).toIntOrNull(16)?.let { it or 0xFF000000.toInt() }
        }
    }
}
