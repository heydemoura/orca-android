package app.orcamobile.net

import org.json.JSONArray
import org.json.JSONObject

/** A heater or a sensor: what it reads, and what it is set to (null for a sensor, 0 for a heater that is off). */
data class Heat(val now: Float, val target: Float?) {
    val heating: Boolean get() = target != null && target > 0f
}

/** What a Klipper printer says it is doing: as much as it takes to keep an eye on a print from a phone. */
data class PrinterStatus(
    val name: String,
    /** Klipper itself: "ready", "startup", "shutdown", "error", "disconnected". */
    val klippy: String,
    val klippyMessage: String,
    /** The job: "standby", "printing", "paused", "complete", "cancelled", "error". */
    val job: String,
    val jobMessage: String,
    val file: String,
    /** 0..1, when the printer has a job to count through. */
    val progress: Float?,
    /** Seconds spent printing, and since the job began (heating and pauses included). */
    val printSeconds: Double,
    val totalSeconds: Double,
    val layer: Int?,
    val layers: Int?,
    val nozzle: Heat?,
    val bed: Heat?,
    val chamber: Heat?,
    /** The part cooling fan, 0..1. */
    val fan: Float?,
    /** The speed the print runs at against what was sliced: 1 = as sliced. */
    val speed: Float?,
    /** The plastic pushed out against what was sliced: 1 = as sliced. */
    val flow: Float? = null,
    /** How far the nozzle was moved up or down from where the printer thinks the bed is, mm. */
    val zOffset: Float? = null,
    /** The axes the printer knows the place of ("xyz" once homed), and where the head is. */
    val homed: String = "",
    val position: List<Float>? = null,
    /** The printer's light, on or off; null when it has none the app knows. */
    val light: Boolean? = null,
    /** The chamber has a heater of its own, not only a sensor or a fan. */
    val chamberHeats: Boolean = false,
) {
    val ready: Boolean get() = klippy == "ready"
    val printing: Boolean get() = ready && job == "printing"
    val paused: Boolean get() = ready && job == "paused"
    val active: Boolean get() = printing || paused
}

/** What the printer knows of a G-code file it holds: the slicer's own figures, and the picture inside the file. */
class JobFile(val name: String, val estimate: Double?, val layers: Int?, val picture: ByteArray?)

/** How hot the printer lets its nozzle and its bed get, as its own configuration says it. */
class HeatLimits(val nozzle: Int, val bed: Int, val chamber: Int?)

/** A G-code file on the printer. [name] is its path from the folder prints are kept in; [modified] in seconds. */
data class RemoteFile(val name: String, val size: Long, val modified: Double)

/** A spool in a printer's filament box: its place (the tool number it prints as, from 0), and what the printer knows of it. */
data class Spool(val place: Int, val label: String, val material: String, val color: Int?)

/** The spools a printer holds, as it reports them. [places] counts the box's places, empty ones included. */
class FilamentBox(val kind: String, val places: Int, val spools: List<Spool>) {
    fun at(place: Int): Spool? = spools.firstOrNull { it.place == place }

    /** What the printer calls a place: "1A" in a CFS (first box, first spool), a gate or a lane elsewhere. */
    fun label(place: Int): String = when (kind) {
        CFS -> "${place / 4 + 1}${'A' + place % 4}"
        HAPPY_HARE -> "Gate $place"
        else -> "Lane ${place + 1}"
    }

    companion object {
        const val CFS = "Creality CFS"
        const val HAPPY_HARE = "Happy Hare"
        const val LANES = "Filament lanes"
    }
}

/**
 * A Klipper printer as its Moonraker server shows it: what it is doing, the job's controls and the spools it
 * holds. This is the phone's share of what the desktop's Device tab does for such a printer
 * (`MoonrakerPrinterAgent`) and its web page. What changes something on the printer is under "commands".
 * Blocking; call off the main thread.
 */
class Moonraker(cfg: HostConfig) {
    private val http = PrintHost(cfg)
    /** What this printer has (asked once): its heaters, fans and boxes differ from machine to machine. */
    private var objects: Set<String>? = null
    private var name: String? = null
    private var camera: String? = null
    private var cameraSought = 0L

    val address: String = cfg.url.removePrefix("http://").removePrefix("https://").trimEnd('/')
    /** Where the printer's own web page usually is. */
    val webPage: String get() = http.hostAddress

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
    fun status(): PrinterStatus {
        val info = result("/server/info")
        val klippy = info.optString("klippy_state").ifBlank { "disconnected" }
        if (name == null) name = runCatching { result("/printer/info").optString("hostname") }.getOrNull()?.takeIf { it.isNotBlank() }
        if (klippy != "ready") {
            val why = runCatching { result("/printer/info").optString("state_message") }.getOrDefault("")
            return PrinterStatus(name ?: "", klippy, why.trim(), "standby", "", "", null, 0.0, 0.0, null, null, null, null, null, null, null)
        }
        val all = objects()
        val chamber = chamberKey(all); val fan = fanKey(all); val light = lightKey(all)
        val asked = listOfNotNull("print_stats", "virtual_sdcard", "display_status", "extruder", "heater_bed", "gcode_move", "toolhead", chamber, fan, light)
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
        return PrinterStatus(
            name ?: "", klippy, "", state, job.optString("message").trim(), job.optString("filename"),
            progress?.toFloat()?.coerceIn(0f, 1f), job.optDouble("print_duration", 0.0), job.optDouble("total_duration", 0.0),
            layer, layers?.takeIf { it > 0 }, heat(st.optJSONObject("extruder")), heat(st.optJSONObject("heater_bed")), heat(st.optJSONObject(chamber ?: "")),
            fanNow?.toFloat()?.coerceIn(0f, 1f), moves?.number("speed_factor"),
            moves?.number("extrude_factor"), moves?.optJSONArray("homing_origin")?.optDouble(2, Double.NaN)?.takeIf { !it.isNaN() }?.toFloat(),
            head?.optString("homed_axes").orEmpty(), moves?.optJSONArray("gcode_position")?.takeIf { it.length() >= 3 }?.let { a -> List(3) { a.optDouble(it, 0.0).toFloat() } },
            st.optJSONObject(light ?: "")?.number("value")?.let { it > 0f }, chamber?.startsWith("heater_generic ") == true,
        )
    }

    /** What the printer keeps about one of its G-code files, or null when it knows nothing of it. */
    fun file(name: String): JobFile? = runCatching {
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
    fun limits(): HeatLimits = limits ?: runCatching {
        val all = objects()
        val cfg = result("/printer/objects/query?configfile=settings").getJSONObject("status").getJSONObject("configfile").getJSONObject("settings")
        fun top(key: String?) = key?.let { cfg.optJSONObject(it.lowercase()) ?: cfg.optJSONObject(it) }?.optDouble("max_temp", Double.NaN)?.takeIf { !it.isNaN() && it > 0 }?.toInt()
        // Klipper stops the printer when a heater goes past its limit: a target keeps clear of it
        HeatLimits((top("extruder") ?: 270) - 10, (top("heater_bed") ?: 110) - 5, top(chamberKey(all)?.takeIf { it.startsWith("heater_generic ") })?.minus(5))
    }.getOrNull()?.also { limits = it } ?: HeatLimits(260, 100, null)

    // ---------------- commands: each changes something on the printer, and returns once it has been carried out ----------------
    fun pause() { http.post("/printer/print/pause") }
    fun resume() { http.post("/printer/print/resume") }
    fun cancel() { http.post("/printer/print/cancel") }

    private fun run(gcode: String) { http.post("/printer/gcode/script?script=" + http.enc(gcode)) }

    fun setNozzle(degrees: Int) = run("SET_HEATER_TEMPERATURE HEATER=extruder TARGET=$degrees")
    fun setBed(degrees: Int) = run("SET_HEATER_TEMPERATURE HEATER=heater_bed TARGET=$degrees")
    /** Only a chamber with a heater can be set; one that is merely measured can't. */
    fun setChamber(degrees: Int) { chamberKey(objects())?.takeIf { it.startsWith("heater_generic ") }?.let { run("SET_HEATER_TEMPERATURE HEATER=${it.substringAfter(' ')} TARGET=$degrees") } }
    /** Through M106, which every printer has or maps to the fans it really has. */
    fun setFan(share: Float) = run(if (share <= 0f) "M107" else "M106 S${(share * 255).toInt().coerceIn(1, 255)}")
    fun setSpeed(percent: Int) = run("M220 S$percent")
    fun setFlow(percent: Int) = run("M221 S$percent")
    /** Moves the nozzle nearer to the bed or away from it while it prints, by [mm]. */
    fun nudgeZ(mm: Float) = run("SET_GCODE_OFFSET Z_ADJUST=${plain(mm)} MOVE=1")
    fun setLight(on: Boolean) { lightKey(objects())?.let { run("SET_PIN PIN=${it.substringAfter(' ')} VALUE=${if (on) 1 else 0}") } }
    /** [axes] "" homes all of them. */
    fun home(axes: String = "") = run(("G28 " + axes.uppercase().toList().joinToString(" ")).trim())
    /** Moves the head by [mm] along one axis and leaves the printer's own state (absolute or relative, speed) as it was. */
    fun move(axis: Char, mm: Float) =
        run("SAVE_GCODE_STATE NAME=orca_mobile\nG91\nG1 ${axis.uppercaseChar()}${plain(mm)} F${if (axis == 'z') 600 else 6000}\nRESTORE_GCODE_STATE NAME=orca_mobile")
    fun motorsOff() = run("M84")
    /** Stops everything at once, heaters too. Klipper has to be restarted after it. */
    fun emergencyStop() { http.post("/printer/emergency_stop") }
    fun restartKlipper() { http.post("/printer/firmware_restart") }

    /** The G-code files on the printer, the newest first. */
    fun files(): List<RemoteFile> {
        val a = JSONObject(http.get("/server/files/list?root=gcodes", quick = true)).getJSONArray("result")
        return (0 until a.length()).map { a.getJSONObject(it) }
            .map { RemoteFile(it.optString("path").ifEmpty { it.optString("filename") }, it.optLong("size"), it.optDouble("modified", 0.0)) }
            .filter { it.name.isNotEmpty() && !it.name.startsWith(".") && !it.name.contains("/.") }.sortedByDescending { it.modified }
    }
    fun start(file: String) { http.post("/printer/print/start?filename=" + http.enc(file)) }
    fun delete(file: String) { http.delete("/server/files/gcodes/" + file.split('/').joinToString("/") { http.enc(it) }) }

    /**
     * The spools the printer holds, from whichever kind of box it has; null for a printer without one. The same
     * sources, in the same order, as the desktop's filament sync: lanes kept in Moonraker's database (AFC and
     * others), a Happy Hare unit, a Creality CFS.
     */
    fun filaments(): FilamentBox? {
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
                val material = CFS_MATERIALS[id] ?: named[id]?.takeIf { it.isNotBlank() } ?: continue
                // six digits of colour behind a leading zero
                val c = colours?.optString(slot).orEmpty().let { if (it.length == 7 && it[0] == '0') it.drop(1) else it }
                spools.add(Spool((tray - 1) * 4 + slot, "$tray${'A' + slot}", material, colour(c)))
            }
        }
        if (boxes == 0) null else FilamentBox(FilamentBox.CFS, boxes * 4, spools)
    }.getOrNull()

    /** Whether Moonraker knows of a camera on this printer. */
    fun hasCamera(): Boolean = runCatching {
        val cams = result("/server/webcams/list").optJSONArray("webcams") ?: return false
        (0 until cams.length()).any { cams.getJSONObject(it).let { c -> c.optBoolean("enabled", true) && c.optString("snapshot_url").isNotBlank() } }
    }.getOrDefault(false)

    /**
     * A picture from the printer's camera, or null when it has none that answers. Moonraker knows the camera's
     * address as the printer's web page uses it, which is seldom a whole address: the usual places are tried once
     * and the one that answers is kept.
     */
    fun snapshot(): ByteArray? {
        camera?.let { return http.bytes(it) }
        // looking for it asks several addresses that may each take their time not to answer: not at every picture
        val now = System.currentTimeMillis()
        if (cameraSought != 0L && now - cameraSought < 15_000) return null
        cameraSought = now
        val cams = runCatching { result("/server/webcams/list").optJSONArray("webcams") }.getOrNull() ?: return null
        val said = (0 until cams.length()).map { cams.getJSONObject(it) }.firstOrNull { it.optBoolean("enabled", true) && it.optString("snapshot_url").isNotBlank() }
            ?.optString("snapshot_url") ?: return null
        val tries = if (said.startsWith("http://") || said.startsWith("https://")) {
            // an address written for the printer itself ("http://127.0.0.1:8080/…") means the printer, seen from here
            val own = runCatching { java.net.URL(said) }.getOrNull()?.takeIf { it.host in setOf("localhost", "127.0.0.1", "0.0.0.0", "::1", "[::1]") }
            listOf(if (own == null) said else http.hostAddress + (if (own.port > 0) ":${own.port}" else "") + own.file)
        } else {
            val path = if (said.startsWith("/")) said else "/$said"
            // the web page's own port, those of Creality's K1 pages, and the camera server itself
            listOf(http.hostAddress + path, http.hostAddress + ":4408" + path, http.hostAddress + ":4409" + path, http.hostAddress + ":8080/?action=snapshot")
        }
        // a web page answering in the camera's place (a printer's own page does, for any address) is not a picture
        for (url in tries) http.bytes(url)?.takeIf { isPicture(it) }?.let { camera = url; return it }
        return null
    }

    /**
     * The camera as moving pictures: every frame goes to [onFrame] until it answers false. The camera servers of
     * Klipper printers that give single pictures ("action=snapshot") give the same ones as an endless stream. Returns
     * false when this one doesn't, for the caller to go on with single pictures. Call [snapshot] first: it finds the camera.
     */
    fun stream(onFrame: (ByteArray) -> Boolean): Boolean {
        val url = camera?.takeIf { it.contains("action=snapshot") }?.replace("action=snapshot", "action=stream") ?: return false
        return http.stream(url, onFrame)
    }

    companion object {
        private val LIGHT = Regex("(^|_)(led|light|lights|caselight|case_light|chamber_light)$", RegexOption.IGNORE_CASE)

        /** A length for a command: never in the "1.0E-2" form Klipper can't read. */
        private fun plain(mm: Float) = String.format(java.util.Locale.US, "%.3f", mm)

        /** Whether these bytes start like a JPEG, PNG, GIF, WebP or BMP file. */
        internal fun isPicture(b: ByteArray): Boolean {
            if (b.size < 16) return false
            fun at(i: Int) = b[i].toInt() and 0xFF
            return (at(0) == 0xFF && at(1) == 0xD8) || (at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47) ||
                (at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46) || (at(0) == 0x42 && at(1) == 0x4D) ||
                (at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 && at(8) == 0x57 && at(9) == 0x45)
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
