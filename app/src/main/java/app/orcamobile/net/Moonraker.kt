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
) {
    val ready: Boolean get() = klippy == "ready"
    val printing: Boolean get() = ready && job == "printing"
    val paused: Boolean get() = ready && job == "paused"
    val active: Boolean get() = printing || paused
}

/** What the printer knows of a G-code file it holds: the slicer's own figures, and the picture inside the file. */
class JobFile(val name: String, val estimate: Double?, val layers: Int?, val picture: ByteArray?)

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
 * (`MoonrakerPrinterAgent`): it asks, nothing more, apart from [pause], [resume] and [cancel].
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
        val chamber = chamberKey(all); val fan = fanKey(all)
        val asked = listOfNotNull("print_stats", "virtual_sdcard", "display_status", "extruder", "heater_bed", "gcode_move", chamber, fan)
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
        return PrinterStatus(
            name ?: "", klippy, "", state, job.optString("message").trim(), job.optString("filename"),
            progress?.toFloat()?.coerceIn(0f, 1f), job.optDouble("print_duration", 0.0), job.optDouble("total_duration", 0.0),
            layer, layers?.takeIf { it > 0 }, heat(st.optJSONObject("extruder")), heat(st.optJSONObject("heater_bed")), heat(st.optJSONObject(chamber ?: "")),
            fanNow?.toFloat()?.coerceIn(0f, 1f), st.optJSONObject("gcode_move")?.optDouble("speed_factor", Double.NaN)?.takeIf { !it.isNaN() }?.toFloat(),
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

    fun pause() { http.post("/printer/print/pause") }
    fun resume() { http.post("/printer/print/resume") }
    fun cancel() { http.post("/printer/print/cancel") }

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

    companion object {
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
