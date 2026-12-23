package app.orcamobile.net

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Where a Bambu Lab printer can take filament from. [tray] is the printer's own number for it, [label] what its screen calls it. */
data class Feed(val tray: Int, val label: String, val material: String, val color: Int?,
                /** The nozzle it feeds (see [Side]), on a printer with two; null when the printer doesn't say. */ val side: Int? = null) {
    /** Whether it can feed the nozzle a filament was sliced for. What isn't known is no reason against it. */
    fun reaches(nozzle: Int?) = side == null || side == Side.EITHER || nozzle == null || nozzle == side
    /** The holder beside the printer, not a filament box. */
    val holder: Boolean get() = tray in 254..255
}

/** What a sliced plate needs in one of its filaments: [slot] from 0. */
data class Need(val slot: Int, val material: String, val color: Int?, /** The nozzle it was sliced for (see [Side]), on a printer with two. */ val nozzle: Int? = null)

/** What a print is started with: the feed of each of the plate's filaments (null: not used), and what the printer does before it. */
data class BambuJob(val feeds: List<Feed?>, val level: Boolean = true, val flow: Boolean = true, val timelapse: Boolean = false)

/**
 * A Bambu Lab printer on the local network, without the maker's cloud: its reports and orders go over [BambuLine], its
 * files over [BambuFiles]. Written from what others have found out about these printers (OpenBambuAPI, the Home Assistant
 * integration, Bambuddy) and from what OrcaSlicer's own Device tab sends.
 */
class Bambu(cfg: HostConfig) : Printer(cfg) {
    override val can = setOf(Can.Heat, Can.Fan, Can.Speed, Can.Move)
    override val webPage: String? = null
    /** These printers know four ways to print, not a percentage. */
    override val paces = listOf("Silent" to 50, "Standard" to 100, "Sport" to 124, "Ludicrous" to 166)
    private val host = hostOf(cfg)
    private val code = cfg.password.trim()
    private val line = BambuLine.to(host, code)
    private var last = JSONObject()
    /** "P1S", once it has answered; null for one the app doesn't know by its number. */
    val model: String? get() = modelOf(line.serial)

    private fun ask(): JSONObject { if (code.isEmpty()) throw PrintHostException("Enter the printer's access code in the connection settings. It is on the printer's screen, in its network settings."); return line.state().also { last = it } }

    /** For the connection settings: whether everything needed for printing is in place, in a line. */
    internal fun test(): String {
        BambuKeys.forget(host); line.close()
        val s = ask()
        val name = modelOf(line.serial)?.let { "Bambu Lab $it" } ?: "Bambu Lab printer"
        if (BambuLine.locked(s)) throw PrintHostException("$name found. " + BambuLine.LOCKED)
        BambuFiles(host, code).close()
        return "$name · ${line.serial}"
    }

    override fun status(): PrinterStatus {
        val s = ask()
        val state = s.text("gcode_state").uppercase()
        val error = s.optLong("print_error")
        val job = when (state) {
            "PREPARE", "SLICING", "RUNNING" -> "printing"
            "PAUSE" -> "paused"
            "FINISH" -> "complete"
            // a print cancelled by hand has failed too, with an error that says so
            "FAILED" -> if (error in CANCELLED) "cancelled" else if (error != 0L) "error" else "ended"
            else -> "standby"
        }
        val active = job == "printing" || job == "paused"
        val stage = s.optInt("stg_cur", -1)
        val message = when {
            error != 0L && error !in CANCELLED -> "The printer reports error %04X-%04X. Its screen says what to do.".format(error shr 16 and 0xFFFF, error and 0xFFFF)
            active -> STAGES[stage].orEmpty()
            else -> ""
        }
        val device = s.optJSONObject("device")
        fun two(o: JSONObject?): Heat? = o?.optJSONObject("info")?.num("temp")?.toLong()?.let { Heat((it and 0xFFFF).toFloat(), (it shr 16 and 0xFFFF).toFloat()) }
        fun heat(now: String, target: String) = s.num(now)?.let { Heat(it.toFloat(), (s.num(target) ?: 0.0).toFloat()) }
        // printers without a sensor in the chamber say 5 degrees
        val chamber = two(device?.optJSONObject("ctc")) ?: s.num("chamber_temper")?.takeIf { it != 5.0 && it > 0 }?.let { Heat(it.toFloat(), null) }
        val began = s.num("gcode_start_time")?.takeIf { it > 1e9 }
        val spent = if (active && began != null) (System.currentTimeMillis() / 1000.0 - began).takeIf { it in 0.0..2_600_000.0 } ?: 0.0 else 0.0
        val running = state == "RUNNING" || state == "PAUSE"   // before that it still tells of the print before
        val home = s.optInt("home_flag")
        return PrinterStatus(
            modelOf(line.serial)?.let { "Bambu Lab $it" } ?: "Bambu Lab printer", "ready", "", job, message, jobName(s),
            if (running) s.num("mc_percent")?.div(100)?.toFloat()?.coerceIn(0f, 1f) else if (active) 0f else null, spent, spent,
            s.num("layer_num")?.toInt()?.takeIf { running && it > 0 }, s.num("total_layer_num")?.toInt()?.takeIf { it > 0 && running },
            heat("nozzle_temper", "nozzle_target_temper"), two(device?.optJSONObject("bed")) ?: heat("bed_temper", "bed_target_temper"), chamber,
            s.num("cooling_fan_speed")?.div(15)?.toFloat()?.coerceIn(0f, 1f), s.num("spd_mag")?.div(100)?.toFloat(),
            homed = "xyz".filterIndexed { i, _ -> home shr i and 1 == 1 }, light = light(s), left = if (running) s.num("mc_remaining_time")?.times(60) else null,
        )
    }

    private fun light(s: JSONObject): Boolean? = lamps(s).firstOrNull()?.let { it.text("mode") != "off" }
    private fun lamps(s: JSONObject) = s.optJSONArray("lights_report")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty().filter { it.text("node").startsWith("chamber_light") }

    override fun limits() = HeatLimits(300, 110, null, told = false)

    // ---------------- filaments ----------------
    /** Every place the printer can print from, those with nothing in them left out. The holder is always one: it can't tell whether a spool is on it. */
    fun feeds(): List<Feed> = feedsOf(ask())

    override fun filaments(): FilamentBox? {
        val s = ask()
        val named = places(s)
        val holder = feedsOf(s).filter { it.holder && it.material.isNotEmpty() }
        if (named.isEmpty() && holder.isEmpty()) return null
        val all = named + holder
        return FilamentBox(if (named.isEmpty()) "Spool holder" else FilamentBox.AMS, all.size, all.mapIndexedNotNull { i, f -> f.takeIf { it.material.isNotEmpty() }?.let { Spool(i, it.label, it.material, it.color) } }, all.map { it.label }, feeding(s, named), named.indices, all.map { it.side }.takeIf { twoNozzles(s) })
    }

    private fun feeding(s: JSONObject, named: List<Feed>): Feeding? {
        if (named.isEmpty()) return null
        fun held(side: Int?, tray: Int) = Held(side, named.indexOfFirst { it.tray == tray }.takeIf { it >= 0 }, if (side == null) tray == HOLDER else tray in 254..255)
        if (twoNozzles(s)) return Feeding(listOf(Side.LEFT, Side.RIGHT).map { side -> trayIn(s, side).let { if (it == null) Held(side, null, false) else held(side, it) } }, changing(s))
        val now = s.optJSONObject("ams")?.text("tray_now")?.toIntOrNull() ?: return null
        return Feeding(listOf(held(null, now)), changing(s))
    }
    private fun changing(s: JSONObject) = s.optInt("ams_status") shr 8 and 0xFF == 1 || s.optJSONObject("device")?.optJSONObject("extruder")?.optInt("state")?.let { it shr 19 and 1 == 1 } == true

    override fun loadFilament(place: Int, side: Int?) {
        val s = ask()
        val to = places(s).getOrNull(place)?.takeIf { it.material.isNotEmpty() } ?: throw PrintHostException("There is no filament in that place any more.")
        if (!twoNozzles(s)) return change(s, to.tray)
        val which = if (to.side == Side.EITHER) side else to.side
        change(s, to.tray, which ?: throw PrintHostException("The printer doesn't say which nozzle that box feeds. Load it on the printer's screen."), switched = to.side == Side.EITHER)
    }
    override fun unloadFilament(side: Int?) = ask().let { s -> change(s, NOTHING, side.takeIf { twoNozzles(s) }) }

    /**
     * What Orca's Device tab sends. The order is the same for both: the place to go to, or none. With two nozzles a box
     * feeds the one it is connected to, [side]; only behind a filament switch has the printer to be told which.
     */
    private fun change(s: JSONObject, to: Int, side: Int? = null, switched: Boolean = false) {
        if (s.text("gcode_state") in BUSY) throw PrintHostException("The printer is printing. Its filament can be changed when that is over.")
        if (changing(s)) throw PrintHostException("The printer is already changing its filament.")
        fun inside(at: JSONObject) = if (side != null) trayIn(at, side) ?: NOTHING else at.optJSONObject("ams")?.text("tray_now")?.toIntOrNull() ?: NOTHING
        val now = inside(s)
        if (to == now) return
        val load = to != NOTHING; val of = if (load) to else now
        fun box(tray: Int) = if (tray == HOLDER) 255 else if (tray >= 128) tray else tray / 4
        val old = heatOf(s, now); val new = if (load) heatOf(s, to) else null
        val told = line.order("print", "ams_change_filament") {
            put("curr_temp", if (!load) old ?: 210 else if (old != null && new != null) old else -1); put("tar_temp", if (!load) old ?: 210 else if (old != null && new != null) new else -1)
            put("ams_id", box(of)); put("target", if (load) to else 255); put("slot_id", if (!load) 255 else if (to >= 128) 0 else to % 4)
            if (load && switched) put("extruder_id", if (side == Side.LEFT) 1 else 0)
        }
        if (told) return
        // not every firmware answers: then it is what the printer does that counts
        val end = System.currentTimeMillis() + 6000
        while (true) {
            val after = ask()
            if (changing(after) || inside(after) == to) return
            if (System.currentTimeMillis() > end) throw PrintHostException("The printer didn't answer. Look at the printer itself, and try again.")
            Thread.sleep(700)
        }
    }

    /** The middle of what the spool in [tray] prints at, as the printer has it; null when it doesn't say. */
    private fun heatOf(s: JSONObject, tray: Int): Int? {
        val t = if (tray == HOLDER) s.optJSONObject("vt_tray") else {
            val boxes = s.optJSONObject("ams")?.optJSONArray("ams") ?: return null
            val box = (0 until boxes.length()).mapNotNull { boxes.optJSONObject(it) }.firstOrNull { it.optInt("id") == if (tray >= 128) tray else tray / 4 }?.optJSONArray("tray") ?: return null
            (0 until box.length()).mapNotNull { box.optJSONObject(it) }.firstOrNull { it.optInt("id") == if (tray >= 128) 0 else tray % 4 }
        } ?: return null
        val low = t.text("nozzle_temp_min").toIntOrNull() ?: return null; val high = t.text("nozzle_temp_max").toIntOrNull() ?: return null
        return ((low + high) / 2).takeIf { it in 150..320 }
    }

    // ---------------- printing ----------------
    /** Puts [file], a package, on the printer's card under [name]. */
    internal fun upload(file: File, name: String, onProgress: (Float) -> Unit) {
        if (code.isEmpty()) ask()
        BambuFiles.with(host, code) { it.put(file, "/$name", onProgress) }
    }

    /** Starts the package at [path]. True once the printer is at it; false when it said nothing against it and yet didn't begin. */
    internal fun print(path: String, plate: Int, job: BambuJob): Boolean {
        val s = ask()
        if (BambuLine.locked(s)) throw PrintHostException(BambuLine.LOCKED)
        if (s.text("gcode_state") in BUSY) throw PrintHostException("The printer is busy with another print.")
        val title = title(path); val two = twoNozzles(s)
        val used = job.feeds.filterNotNull()
        val (flat, pairs) = mapping(job.feeds, two)
        // the number tells one start from another: with the same as before the printer takes it for the print that is over
        val id = (System.currentTimeMillis() % 2_000_000_000L + 1).toString()
        line.order("print", "project_file") {
            put("param", "Metadata/plate_$plate.gcode"); put("url", "ftp://" + path.trimStart('/')); put("file", path.trimStart('/')); put("md5", ""); put("subtask_name", title)
            put("project_id", id); put("profile_id", "0"); put("subtask_id", id); put("task_id", id)
            put("bed_type", "auto"); put("bed_leveling", job.level); put("flow_cali", job.flow); put("vibration_cali", false); put("layer_inspect", true); put("timelapse", job.timelapse)
            put("use_ams", two || used.any { !it.holder }); put("ams_mapping", flat); put("ams_mapping2", pairs)
        }
        val end = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < end) {
            Thread.sleep(700)
            val now = ask()
            if (now.text("gcode_state") in BUSY) return true
            if (BambuLine.locked(now)) throw PrintHostException(BambuLine.LOCKED)
            val e = now.optLong("print_error")
            if (e != 0L && e != s.optLong("print_error")) throw PrintHostException("The file is on the printer, but it didn't begin: error %04X-%04X. Its screen says why.".format(e shr 16 and 0xFFFF, e and 0xFFFF))
        }
        return false
    }

    /** What is inside a package on the printer: enough to show it and to start it. */
    private class Inside(val plate: Int, val seconds: Double?, val needs: List<Need>, val picture: ByteArray?)
    private fun look(files: BambuFiles, path: String): Inside {
        val zip = files.Zip(path)
        val plate = zip.names.mapNotNull { Regex("Metadata/plate_(\\d+)\\.gcode").matchEntire(it)?.groupValues?.get(1)?.toInt() }.minOrNull()
            ?: throw PrintHostException("There is no sliced plate in this file: it is a project, to be opened and sliced first.")
        val said = zip.read("Metadata/slice_info.config")?.toString(Charsets.UTF_8).orEmpty()
        return Inside(plate, Regex("key=\"prediction\" value=\"(\\d+)\"").find(said)?.groupValues?.get(1)?.toDouble(), needsIn(said), zip.read("Metadata/plate_$plate.png")?.takeIf { isPicture(it) })
    }

    override fun start(file: String) {
        val feeds = feeds()
        val inside = BambuFiles.with(host, code) { look(it, file) }
        val chosen = match(inside.needs, feeds)
        inside.needs.firstOrNull { chosen[it.slot] == null }?.let { throw PrintHostException("This file prints with ${it.material.ifEmpty { "a filament" }}, and the printer has none loaded. Load it, or start the file on the printer's screen, where you can choose another.") }
        val job = BambuJob(List((inside.needs.maxOfOrNull { it.slot } ?: 0) + 1) { chosen[it] })
        if (!print(file, inside.plate, job)) throw PrintHostException("The printer didn't begin. Its screen may say why.")
    }

    /** [name] is a print's name, or the place of a file. */
    override fun file(name: String): JobFile? {
        val title = title(name)
        if (title.isEmpty()) return null
        synchronized(seen) { seen["$host $title"] }?.let { return JobFile(name, it.estimate, it.layers, it.picture) }
        return runCatching {
            BambuFiles.with(host, code) { files ->
                val path = (if (name.startsWith("/")) listOf(name) else listOf("/$title.gcode.3mf", "/$title.3mf", "/cache/$title.gcode.3mf", "/cache/$title.3mf")).firstOrNull { files.size(it) > 0 } ?: return@with null
                look(files, path).let { JobFile(name, it.seconds, null, it.picture) }
            }
        }.getOrNull()?.also { synchronized(seen) { seen["$host $title"] = it } }
    }

    override fun files(): List<RemoteFile> = BambuFiles.with(host, code) { f -> (f.list("/") + f.list("/cache/")).filter { it.name.endsWith(".3mf", true) }.sortedByDescending { it.modified } }
    override fun delete(file: String) = BambuFiles.with(host, code) { it.delete(file) }

    // ---------------- commands ----------------
    private fun gcode(lines: String) { line.order("print", "gcode_line") { put("param", lines + "\n") } }
    override fun pause() = tell("pause") { it == "PAUSE" || it !in BUSY }
    override fun resume() = tell("resume") { it != "PAUSE" }
    override fun cancel() = tell("stop") { it !in BUSY }
    /** An order that matters. Not every firmware answers each one, so without an answer it is what the printer does that counts. */
    private fun tell(command: String, done: (String) -> Boolean) {
        if (line.order("print", command) { put("param", "") }) return
        val end = System.currentTimeMillis() + 6000
        while (!done(ask().text("gcode_state"))) {
            if (System.currentTimeMillis() > end) throw PrintHostException("The printer didn't answer. Look at the printer itself, and try again.")
            Thread.sleep(700)
        }
    }
    override fun setNozzle(degrees: Int) = gcode("M104 S$degrees")
    override fun setBed(degrees: Int) = gcode("M140 S$degrees")
    override fun setFan(share: Float) = gcode("M106 P1 S${(share.coerceIn(0f, 1f) * 255).toInt()}")
    override fun setSpeed(percent: Int) { line.order("print", "print_speed") { put("param", (paces.indexOfFirst { it.second == percent }.coerceAtLeast(0) + 1).toString()) } }
    override fun setLight(on: Boolean) {
        for (lamp in lamps(last).map { it.text("node") }.ifEmpty { listOf("chamber_light") }) line.order("system", "ledctrl") {
            put("led_node", lamp); put("led_mode", if (on) "on" else "off"); put("led_on_time", 500); put("led_off_time", 500); put("loop_times", 0); put("interval_time", 0)
        }
    }
    override fun home() = gcode("G28")
    // with the soft stops on for as long as it takes, and the printer's own way of moving put back after it
    override fun move(axis: Char, mm: Float) = gcode("M211 S\nM211 X1 Y1 Z1\nM1002 push_ref_mode\nG91\nG1 ${axis.uppercaseChar()}${plain(mm)} F${if (axis == 'z') 900 else 3000}\nM1002 pop_ref_mode\nM211 R")
    override fun motorsOff() = gcode("M84")

    // ---------------- the camera ----------------
    /** The smaller printers send single pictures over a connection of their own. The bigger ones send video of a kind Android can't play from them. */
    override fun cameras(): List<Eye> {
        val cam = (last.takeIf { it.has("gcode_state") } ?: ask()).optJSONObject("ipcam") ?: return emptyList()
        return if (cam.has("rtsp_url") || cam.text("ipcam_dev") == "0") emptyList() else listOf(eye).filter { it.snapshot() != null }
    }
    private val eye = object : Eye("") {
        override fun snapshot(): ByteArray? { var got: ByteArray? = null; stream { got = it; false }; return got }
        override fun stream(onFrame: (ByteArray) -> Boolean) = watch(onFrame)
    }
    private fun watch(onFrame: (ByteArray) -> Boolean): Boolean {
        var frames = 0
        try {
            BambuKeys.open(host, 6000).use { s ->
                val hello = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN).putInt(0x40).putInt(0x3000).putInt(0).putInt(0)
                hello.position(16); hello.put("bblp".toByteArray()); hello.position(48); hello.put(code.toByteArray().copyOf(32))
                s.outputStream.write(hello.array()); s.outputStream.flush()
                val inp = DataInputStream(s.inputStream.buffered())
                val head = ByteArray(16)
                while (true) {
                    inp.readFully(head)
                    val size = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                    if (size !in 1..(8 shl 20)) return frames > 0
                    val frame = ByteArray(size); inp.readFully(frame)
                    if (!isPicture(frame)) continue
                    frames++
                    if (!onFrame(frame)) return true
                }
            }
        } catch (e: IOException) { return frames > 0 } catch (e: PrintHostException) { return frames > 0 }
        @Suppress("UNREACHABLE_CODE") return true
    }

    companion object {
        /** The printer's own numbers for the holder beside it, and for no filament at all. */
        private const val HOLDER = 254
        private const val NOTHING = 255
        private val BUSY = setOf("PREPARE", "SLICING", "RUNNING", "PAUSE")
        /** The errors that mean someone ended the print. */
        private val CANCELLED = setOf(0x0300400CL, 0x0500400EL)
        /** What the printer is at when it isn't laying down plastic, or why it waits. The numbers are Orca's (`get_stage_string`). */
        private val STAGES = mapOf(
            1 to "Levelling the bed.", 2 to "Heating the bed.", 4 to "Changing the filament.", 6 to "The filament has run out.", 7 to "Heating the nozzle.", 8 to "Calibrating the flow.", 9 to "Scanning the bed.",
            10 to "Looking over the first layer.", 11 to "Checking the build plate.", 13 to "Finding its zero points.", 14 to "Cleaning the nozzle.", 17 to "The front cover came off.", 19 to "Calibrating the flow.",
            20 to "The nozzle's temperature isn't right.", 21 to "The bed's temperature isn't right.", 22 to "Unloading the filament.", 24 to "Loading the filament.", 26 to "The filament box doesn't answer.",
            27 to "The fan on the nozzle's cold side is too slow.", 28 to "The chamber's temperature isn't right.", 29 to "Cooling the chamber.", 30 to "Paused by the G-code.", 32 to "There is plastic around the nozzle.",
            33 to "The filament cutter is stuck.", 34 to "Something is wrong with the first layer.", 35 to "The nozzle is clogged.",
        )
        /** What a serial number begins with, by model. */
        private val MODELS = mapOf("00M" to "X1 Carbon", "00W" to "X1", "03W" to "X1E", "01S" to "P1P", "01P" to "P1S", "030" to "A1 mini", "039" to "A1", "22E" to "P2S", "093" to "H2S", "094" to "H2D", "239" to "H2D Pro", "31B" to "H2C")
        internal fun modelOf(serial: String) = MODELS[serial.take(3).uppercase()]

        /** Names and pictures of files already asked for, or sent from here. */
        private val seen = HashMap<String, JobFile>()

        internal fun hostOf(cfg: HostConfig) = cfg.url.trim().removePrefix("http://").removePrefix("https://").substringBefore('/').substringBefore(':')

        /** What the printer calls a print made from [file]. */
        fun title(file: String): String { var n = file.substringAfterLast('/'); for (end in listOf(".3mf", ".gcode")) if (n.endsWith(end, true)) n = n.dropLast(end.length); return n }
        private fun jobName(s: JSONObject): String = s.text("subtask_name").ifEmpty { s.text("gcode_file").takeUnless { it.contains("Metadata/plate_") }.orEmpty() }.let { title(it) }

        private fun tint(hex: String): Int? = hex.trimStart('#').takeIf { it.length == 6 || (it.length == 8 && !it.endsWith("00")) }?.take(6)?.toIntOrNull(16)?.or(0xFF000000.toInt())

        /** The places of the filament boxes, empty ones (with no material) included, in the order the printer numbers them. */
        /** The printer has two nozzles, each with its own feeds. */
        internal fun twoNozzles(s: JSONObject) = (s.optJSONObject("device")?.optJSONObject("extruder")?.optJSONArray("info")?.length() ?: 0) > 1

        /** The number of the feed whose filament is in one of two nozzles, null when it is empty. The printer counts them from the right. */
        internal fun trayIn(s: JSONObject, side: Int): Int? {
            val all = s.optJSONObject("device")?.optJSONObject("extruder")?.optJSONArray("info") ?: return null
            val one = (0 until all.length()).mapNotNull { all.optJSONObject(it) }.firstOrNull { it.optInt("id", -1) == if (side == Side.LEFT) 1 else 0 } ?: return null
            if (one.optInt("info") shr 1 and 1 == 0) return null
            val at = one.optInt("snow", -1); val box = at shr 8 and 0xFF
            return if (at < 0) null else if (box >= 128) box else box * 4 + (at and 0xFF)
        }

        /** The nozzle a box is connected to, as it says itself (DevFilaSystemParser::ParseV1_0). */
        private fun sideOf(box: JSONObject): Int? {
            val said = box.text("info").toLongOrNull(16) ?: return null
            return when ((said shr 8 and 0xF).toInt()) {
                0 -> Side.RIGHT
                1 -> Side.LEFT
                // behind a filament switch, once that has been set up at the printer
                0xE -> if ((said shr 24 and 0xF) in 0..1) Side.EITHER else null
                else -> null
            }
        }

        internal fun places(s: JSONObject): List<Feed> {
            val two = twoNozzles(s); val switch = s.text("aux").toLongOrNull(16)?.let { it shr 29 and 1 == 1L } == true
            val ams = s.optJSONObject("ams") ?: return emptyList()
            val boxes = ams.optJSONArray("ams") ?: return emptyList()
            val exists = ams.text("tray_exist_bits").toLongOrNull(16)
            val out = ArrayList<Feed>()
            for (b in (0 until boxes.length()).mapNotNull { boxes.optJSONObject(it) }.sortedBy { it.optInt("id") }) {
                val id = b.optInt("id")
                val trays = b.optJSONArray("tray") ?: continue
                val side = if (two) sideOf(b).takeIf { it != Side.EITHER || switch } else null
                for (t in (0 until trays.length()).mapNotNull { trays.optJSONObject(it) }.sortedBy { it.optInt("id") }) {
                    val slot = t.optInt("id")
                    // a box for one spool, a heated one, counts from 128 on
                    val single = id >= 128
                    val loaded = single || exists == null || exists shr (id * 4 + slot) and 1L == 1L
                    out.add(Feed(if (single) id else id * 4 + slot, if (single) "HT-${'A' + (id - 128)}" else "${'A' + id}${slot + 1}", if (loaded) t.text("tray_type") else "", if (loaded) tint(t.text("tray_color")) else null, side))
                }
            }
            return out
        }

        internal fun feedsOf(s: JSONObject): List<Feed> {
            val beside = s.optJSONArray("vir_slot")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }?.takeIf { it.isNotEmpty() } ?: listOfNotNull(s.optJSONObject("vt_tray"))
            val holders = beside.map { t -> Feed(if (beside.size > 1) t.optInt("id", 254) else 254, if (beside.size < 2) "Spool holder" else if (t.optInt("id") == 254) "Left spool holder" else "Right spool holder", t.text("tray_type"), tint(t.text("tray_color")), if (beside.size < 2) null else if (t.optInt("id") == 254) Side.LEFT else Side.RIGHT) }
            return places(s).filter { it.material.isNotEmpty() } + holders.ifEmpty { listOf(Feed(254, "Spool holder", "", null)) }
        }

        /** How far two colours are apart; one that isn't known is as far as it gets. */
        private fun apart(a: Int?, b: Int?): Int {
            if (a == null || b == null) return 200_000
            return listOf(16, 8, 0).sumOf { k -> val d = (a shr k and 0xFF) - (b shr k and 0xFF); d * d }
        }

        /**
         * The feed for each filament a plate needs, by its slot: of its material and the nearest colour, and not the one
         * another filament already has while there is a choice. The holder comes in where no box has it, and stands for
         * anything when the printer has no box, as it often isn't told what is on it. With two nozzles only what feeds the
         * nozzle the filament was sliced for comes into question.
         */
        fun match(needs: List<Need>, feeds: List<Feed>): Map<Int, Feed> {
            val out = HashMap<Int, Feed>()
            val boxed = feeds.any { !it.holder }
            for (n in needs) {
                val fit = feeds.filter { it.reaches(n.nozzle) && it.material.equals(n.material, true) }
                val pick = fit.minByOrNull { apart(it.color, n.color) + (if (it in out.values) 1_000_000 else 0) + (if (it.holder) 500_000 else 0) } ?: feeds.firstOrNull { it.holder && !boxed && it.material.isEmpty() && it.reaches(n.nozzle) }
                if (pick != null) out[n.slot] = pick
            }
            return out
        }

        /**
         * The feeds as the printer wants them, one for each filament of the plate in the plate's own order: in one list by
         * number alone, where the holder is "none", and in another by box and place, where it has a number.
         */
        internal fun mapping(feeds: List<Feed?>, twoNozzles: Boolean): Pair<JSONArray, JSONArray> {
            val flat = JSONArray(); val pairs = JSONArray()
            for (f in feeds) {
                flat.put(if (f == null || f.holder) -1 else f.tray)
                val (box, place) = when {
                    f == null -> 255 to 255
                    f.holder -> (if (twoNozzles) f.tray else 255) to 0
                    f.tray >= 128 -> f.tray to 0
                    else -> f.tray / 4 to f.tray % 4
                }
                pairs.put(JSONObject().put("ams_id", box).put("slot_id", place))
            }
            return flat to pairs
        }

        /** The filaments in a package's own list (`slice_info.config`), those of its first plate. */
        internal fun needsIn(said: String): List<Need> {
            val plate = said.substringBefore("</plate>")
            val nozzles = Regex("key=\"filament_maps\" value=\"([^\"]*)\"").find(plate)?.groupValues?.get(1).orEmpty().split(' ', ',').mapNotNull { it.toIntOrNull() }
            return Regex("<filament ([^>]*)>").findAll(plate).mapNotNull { m ->
                fun of(key: String) = Regex("\\b$key=\"([^\"]*)\"").find(m.groupValues[1])?.groupValues?.get(1).orEmpty()
                of("id").toIntOrNull()?.let { Need(it - 1, of("type"), tint(of("color")), nozzles.getOrNull(it - 1)?.takeIf { n -> n == Side.LEFT || n == Side.RIGHT }) }
            }.toList()
        }

        // ---------------- the package ----------------
        /** Where the engine leaves what it knows of a sliced plate for such a printer, beside its G-code. */
        fun shellOf(gcode: File) = File(gcode.path + ".shell")

        /**
         * The plate as these printers take it: what the engine wrote about it, with the G-code put in and its checksum. Made
         * when it is first needed. Null when [gcode] wasn't sliced for a Bambu Lab printer.
         */
        fun pack(gcode: File): File? {
            val shell = shellOf(gcode)
            if (!shell.exists() || !gcode.exists()) return null
            val out = File(gcode.path + ".3mf")
            if (out.exists() && out.lastModified() >= gcode.lastModified()) return out
            val part = File(out.path + ".part")
            try {
                ZipFile(shell).use { from ->
                    ZipOutputStream(part.outputStream().buffered(256 * 1024)).use { to ->
                        val sum = MessageDigest.getInstance("MD5"); var sums: String? = null
                        for (e in from.entries()) {
                            when {
                                e.isDirectory -> continue
                                e.name.endsWith(".gcode.md5") -> { sums = e.name; continue }
                                e.name.endsWith(".gcode") -> {
                                    to.putNextEntry(ZipEntry(e.name))
                                    val buf = ByteArray(128 * 1024)
                                    gcode.inputStream().use { inp -> while (true) { val n = inp.read(buf); if (n < 0) break; sum.update(buf, 0, n); to.write(buf, 0, n) } }
                                }
                                else -> { to.putNextEntry(ZipEntry(e.name)); from.getInputStream(e).use { it.copyTo(to) } }
                            }
                            to.closeEntry()
                        }
                        sums?.let { to.putNextEntry(ZipEntry(it)); to.write(sum.digest().joinToString("") { b -> "%02X".format(b) }.toByteArray()); to.closeEntry() }
                    }
                }
                if (!part.renameTo(out)) throw IOException("couldn't be saved")
                return out
            } finally { part.delete() }
        }

        /** Keeps the picture of a package that was sent, so it needn't be fetched back. */
        internal fun noted(host: String, file: File) {
            runCatching { ZipFile(file).use { z ->
                fun read(name: String) = z.getEntry(name)?.let { e -> z.getInputStream(e).use { it.readBytes() } }
                val said = read("Metadata/slice_info.config")?.toString(Charsets.UTF_8).orEmpty()
                JobFile(title(file.name), Regex("key=\"prediction\" value=\"(\\d+)\"").find(said)?.groupValues?.get(1)?.toDouble(), null, read("Metadata/plate_1.png"))
            } }.getOrNull()?.let { synchronized(seen) { seen["$host ${it.name}"] = it } }
        }
    }
}
