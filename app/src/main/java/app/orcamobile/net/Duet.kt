package app.orcamobile.net

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * A Duet board with RepRapFirmware 3, on its own (`rr_` requests) or with a Raspberry Pi (`/machine/` requests). Both
 * describe the printer in the same way, the "object model"; commands are G-code.
 *
 * A board on its own has little memory: it is asked for what changes all the time in one go, and for the rest of a part
 * only when the counter it keeps for that part has moved, the way its own web page does it.
 */
class Duet(cfg: HostConfig) : Printer(cfg) {
    override val can = setOf(Can.Heat, Can.Fan, Can.Speed, Can.Flow, Can.NozzleHeight, Can.Move, Can.Stop, Can.Macros, Can.Console, Can.HomeEach, Can.Push)
    override val afterStop = "The board has to be reset before the printer does anything again."
    private var connected = false
    private var alone = true
    private val known = HashMap<String, Any>()
    private val seen = HashMap<String, Int>()
    private var last: JSONObject? = null
    /** The file whose print was cancelled from here: the board itself soon forgets how it ended. */
    private var cancelled: String? = null

    /** Runs [ask] in a session, which the board drops after some seconds without a question. */
    private fun <T> session(ask: () -> T): T {
        if (!connected) connect()
        return try { ask() } catch (e: PrintHostException) {
            if (e.code != 401 && e.code != 403) throw e
            connect(); ask()
        }
    }
    private fun connect() { alone = http.duetSession() == null; connected = true; known.clear(); seen.clear() }

    private fun model(): JSONObject = session {
        if (!alone) JSONObject(http.get("/machine/model", quick = true))
        else {
            val live = try { JSONObject(http.get("/rr_model?flags=d99fn", quick = true)).getJSONObject("result") } catch (e: PrintHostException) {
                if (e.code == 404) throw PrintHostException("This board's firmware is too old for this page: it needs RepRapFirmware 3.", 404)
                throw e
            }
            val counts = live.optJSONObject("seqs") ?: JSONObject()
            for (part in PARTS) {
                val n = counts.optInt(part, 0)
                if (part in known && seen[part] == n) continue
                JSONObject(http.get("/rr_model?key=$part&flags=d99vn", quick = true)).opt("result")?.takeIf { it != JSONObject.NULL }?.let { known[part] = it; seen[part] = n }
            }
            for ((part, rest) in known) live.put(part, over(rest, live.opt(part)))
            live
        }
    }.also { last = it }

    override fun status(): PrinterStatus {
        val m = model()
        val state = m.optJSONObject("state") ?: JSONObject()
        val name = m.optJSONObject("network")?.text("name")?.ifBlank { null } ?: "Duet"
        fun not(health: String, s: Stopped, why: String = "") = PrinterStatus(name, health, why, "standby", "", "", null, 0.0, 0.0, null, null, null, null, null, null, null, stopped = s)
        val now = state.text("status")
        when (now) {
            "starting", "updating" -> return not("startup", Stopped(if (now == "starting") "The Duet is starting" else "The Duet's firmware is being updated", "This page shows the printer as soon as it is ready."))
            "halted" -> return not("shutdown", Stopped("The Duet has stopped", "Nothing can be printed until the board has been reset.", "Reset the board", "Resetting…"), "After an emergency stop or a fault the board stays halted.")
            "off" -> return not("off", Stopped("The printer's power is off", "The board answers, but its motors and heaters have no power."))
            "disconnected" -> return not("disconnected", Stopped("The Duet isn't connected", "The Raspberry Pi answers, but the board behind it doesn't."))
        }
        val job = m.optJSONObject("job") ?: JSONObject()
        val f = job.optJSONObject("file")
        val current = f?.text("fileName").orEmpty()
        val before = job.text("lastFileName")
        val doing = when (now) {
            "pausing", "paused" -> "paused"
            "processing", "resuming", "cancelling", "simulating" -> "printing"
            // it changes a tool or runs a macro: in the middle of a print, or on its own
            "changingTool", "busy" -> if (current.isNotEmpty()) "printing" else "standby"
            // a board on its own keeps the last file's name and not how it ended
            else -> if (before.isEmpty()) "standby" else if (job.optBoolean("lastFileCancelled")) "cancelled" else if (job.optBoolean("lastFileAborted")) "error"
                else if (job.has("lastFileCancelled")) "complete" else if (before == cancelled) "cancelled" else "ended"
        }
        val active = doing == "printing" || doing == "paused"
        if (active) cancelled = null
        val size = f?.num("size") ?: 0.0
        val heat = m.optJSONObject("heat") ?: JSONObject()
        val heaters = heat.optJSONArray("heaters") ?: JSONArray()
        fun heat(i: Int): Heat? = heaters.optJSONObject(i)?.let { h ->
            val t = when (h.text("state")) { "active" -> h.num("active"); "standby" -> h.num("standby"); else -> 0.0 } ?: 0.0
            h.num("current")?.takeIf { it > -200 && it < 1999 }?.let { Heat(it.toFloat(), t.toFloat().coerceAtLeast(0f)) }
        }
        val move = m.optJSONObject("move") ?: JSONObject()
        val axes = move.optJSONArray("axes")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()
        fun axis(letter: String) = axes.firstOrNull { it.text("letter") == letter }
        val tool = tool(m)
        val spent = job.num("duration") ?: job.num("lastDuration") ?: 0.0
        val left = job.optJSONObject("timesLeft")?.let { it.num("slicer") ?: it.num("file") ?: it.num("filament") }
        val asks = state.optJSONObject("messageBox")?.let { b -> listOf(b.text("title"), b.text("message")).filter { it.isNotBlank() }.joinToString(": ") }.orEmpty()
        val chamber = place(heat, "chamberHeater")
        return PrinterStatus(
            name, "ready", "", doing, asks.ifEmpty { state.text("displayMessage") }, short(if (active) current else before),
            if (active && size > 0) job.num("filePosition")?.div(size)?.toFloat()?.coerceIn(0f, 1f) else null, spent, spent + (job.num("pauseDuration") ?: 0.0),
            if (active) job.num("layer")?.toInt() else null, f?.num("numLayers")?.toInt()?.takeIf { it > 0 && active },
            tool?.optJSONArray("heaters")?.optInt(0, -1)?.takeIf { it >= 0 }?.let { heat(it) }, place(heat, "bedHeater")?.let { heat(it) }, chamber?.let { heat(it) },
            m.optJSONArray("fans")?.optJSONObject(fan(tool))?.num("requestedValue")?.toFloat()?.coerceIn(0f, 1f), move.num("speedFactor")?.toFloat(),
            tool?.optJSONArray("extruders")?.optInt(0, -1)?.takeIf { it >= 0 }?.let { move.optJSONArray("extruders")?.optJSONObject(it)?.num("factor")?.toFloat() },
            axis("Z")?.num("babystep")?.toFloat(), listOf("X", "Y", "Z").filter { axis(it)?.optBoolean("homed") == true }.joinToString("").lowercase(),
            listOf("X", "Y", "Z").map { (axis(it)?.num("userPosition") ?: axis(it)?.num("machinePosition"))?.toFloat() }.takeIf { null !in it }?.filterNotNull(),
            chamberHeats = chamber != null, left = left,
        )
    }

    /** The tool in use, or the first one while none is: its number is told along with it. */
    private fun tool(m: JSONObject): JSONObject? {
        val tools = m.optJSONArray("tools") ?: return null
        val all = (0 until tools.length()).mapNotNull { tools.optJSONObject(it) }
        val n = m.optJSONObject("state")?.optInt("currentTool", -1) ?: -1
        return all.firstOrNull { it.optInt("number", -2) == n } ?: all.firstOrNull()
    }
    private fun fan(tool: JSONObject?): Int = tool?.optJSONArray("fans")?.optInt(0, 0) ?: 0

    /** The heater of the first bed or chamber. Newer firmware lists them by bed, older ones in a row; -1 stands for none. */
    private fun place(heat: JSONObject, what: String): Int? =
        (heat.optJSONArray("${what}Mapping")?.optJSONArray(0)?.optInt(0, -1) ?: heat.optJSONArray("${what}s")?.optInt(0, -1))?.takeIf { it >= 0 }

    override fun limits(): HeatLimits {
        val m = last ?: model()
        val heat = m.optJSONObject("heat") ?: return CAUTIOUS
        // the board reports a fault when a heater goes past its limit: a target keeps clear of it
        fun top(i: Int?) = i?.takeIf { it >= 0 }?.let { heat.optJSONArray("heaters")?.optJSONObject(it)?.num("max") }?.takeIf { it > 0 }?.toInt()
        val nozzle = top(tool(m)?.optJSONArray("heaters")?.optInt(0, -1)); val bed = top(place(heat, "bedHeater"))
        if (nozzle == null && bed == null) return CAUTIOUS
        return HeatLimits((nozzle ?: 270) - 10, (bed ?: 105) - 5, top(place(heat, "chamberHeater"))?.minus(5))
    }

    override fun file(name: String): JobFile? = runCatching {
        session {
            val o = JSONObject(http.get(if (alone) "/rr_fileinfo?name=" + http.enc(ROOT + name) else "/machine/fileinfo/" + http.enc(ROOT + name) + "?readThumbnailContent=true", quick = true))
            val thumbs = o.optJSONArray("thumbnails") ?: JSONArray()
            // a phone can't show the "qoi" kind
            val best = (0 until thumbs.length()).mapNotNull { thumbs.optJSONObject(it) }.filter { it.text("format").lowercase() in setOf("png", "jpeg", "jpg") }.minByOrNull { kotlin.math.abs(it.optInt("width") - 300) }
            val picture = best?.let { t -> if (alone) thumbnail(name, t.optLong("offset")) else t.text("data").ifEmpty { null }?.let { Base64.decode(it, Base64.DEFAULT) } }
            JobFile(name, (o.num("printTime") ?: o.num("simulatedTime"))?.takeIf { it > 0 }, o.num("numLayers")?.toInt()?.takeIf { it > 0 }, picture?.takeIf { isPicture(it) })
        }
    }.getOrNull()

    /** A picture in a file, which the board hands out in small pieces of base64 text. */
    private fun thumbnail(name: String, from: Long): ByteArray? {
        val text = StringBuilder(); var at = from
        for (piece in 0 until 400) {
            val o = JSONObject(http.get("/rr_thumbnail?name=" + http.enc(ROOT + name) + "&offset=$at", quick = true))
            if (o.optInt("err", 0) != 0) return null
            text.append(o.text("data"))
            val next = o.optLong("next", 0)
            if (next <= at) return Base64.decode(text.toString(), Base64.DEFAULT)
            at = next
        }
        return null
    }

    // ---------------- commands ----------------
    /** Has the board run [lines] and looks at what it says to them: a refusal comes as text, not as an error of the request. */
    private fun gcode(lines: String): Unit = session {
        val said = if (alone) {
            http.get("/rr_gcode?gcode=" + http.enc(lines))
            Thread.sleep(300)
            runCatching { http.get("/rr_reply", quick = true) }.getOrDefault("")
        } else http.post("/machine/code", lines)
        said.lines().firstOrNull { it.trim().startsWith("Error", true) }?.let { throw PrintHostException("The printer says: " + it.trim().substringAfter(':').trim().replaceFirstChar { c -> c.uppercase() }) }
    }
    override fun pause() = gcode("M25")
    override fun resume() = gcode("M24")
    /** A Duet only cancels a print that is paused. */
    override fun cancel() {
        fun state() = model().optJSONObject("state")?.text("status")
        val file = model().optJSONObject("job")?.optJSONObject("file")?.text("fileName")
        if (state() !in setOf("paused", "idle")) {
            gcode("M25")
            val end = System.currentTimeMillis() + 60_000
            while (state() != "paused") {
                if (System.currentTimeMillis() > end) throw PrintHostException("The printer is still pausing. Cancel again once it has stopped.")
                Thread.sleep(1000)
            }
        }
        gcode("M0")
        cancelled = file
    }
    override fun setNozzle(degrees: Int) {
        val n = tool(last ?: model())?.optInt("number", 0) ?: 0
        gcode(if (degrees <= 0) "M568 P$n A0" else "M568 P$n S$degrees A2")
    }
    /** Zero would be a target like any other: a heater goes off with one no bed can have. */
    override fun setBed(degrees: Int) = gcode("M140 S" + if (degrees <= 0) "-273.1" else "$degrees")
    override fun setChamber(degrees: Int) = gcode("M141 S" + if (degrees <= 0) "-273.1" else "$degrees")
    override fun setFan(share: Float) = gcode("M106 P${fan(tool(last ?: model()))} S${String.format(Locale.US, "%.2f", share.coerceIn(0f, 1f))}")
    override fun setSpeed(percent: Int) = gcode("M220 S$percent")
    override fun setFlow(percent: Int) = gcode("M221 S$percent")
    override fun nudgeZ(mm: Float) = gcode("M290 S${plain(mm)}")
    override fun home() = gcode("G28")
    override fun move(axis: Char, mm: Float) = gcode("M120\nG91\nG1 ${axis.uppercaseChar()}${plain(mm)} F${if (axis == 'z') 600 else 6000}\nM121")
    override fun home(axes: String) = gcode("G28 " + axes.uppercase().toList().joinToString(" "))
    override fun push(mm: Float) = gcode("M120\nM83\nG1 E${plain(mm)} F300\nM121")
    override fun clearZ() = gcode("M290 R0 S0")
    override fun motorsOff() = gcode("M84")
    // the board is gone the moment it carries these out: no answer is the answer
    override fun emergencyStop() = last("M112")
    override fun recover() = last("M999")
    private fun last(line: String) { session { if (alone) http.get("/rr_gcode?gcode=$line", quick = true) else http.post("/machine/code?async=true", line) }; connected = false }

    override fun macros(): List<Macro> = list(MACROS) { true }.map { Macro(it.name.removeSuffix(".g"), "", it.name) }.sortedBy { it.name.lowercase() }
    /** What a macro takes is only in the macro itself, which is read when it is about to be run. */
    override val explains = true
    override fun explained(macro: Macro) = macro.copy(values = DuetMacro.values(read(MACROS + macro.path)))
    override fun run(macro: Macro, values: Map<String, String>) =
        gcode("M98 P\"${MACROS + macro.path}\"" + values.filterValues { it.isNotBlank() }.map { (name, given) -> " " + name + DuetMacro.written(given.trim()) }.joinToString(""))

    // ---------------- the camera ----------------
    /**
     * The board knows nothing of a camera: its web page keeps one in its own settings, a file on the board. An
     * address with "[HOSTNAME]" in it means the board.
     */
    override fun cameras(): List<Eye> {
        val o = try { JSONObject(read(PAGE)) } catch (e: PrintHostException) { if (e.code == 404) return emptyList() else throw e }
        val w = (o.optJSONObject("main") ?: o).optJSONObject("webcam") ?: return emptyList()
        val url = w.text("url").trim().replace("[HOSTNAME]", java.net.URL(http.hostAddress).host)
        if (url.isEmpty() || !w.optBoolean("enabled", true)) return emptyList()
        val flip = w.text("flip").lowercase()
        return listOf(PageEye(http.whole(url), w.optInt("updateInterval", 5000) > 0, w.optBoolean("embedded"), CameraTurn(flip == "x" || flip == "both", flip == "y" || flip == "both", w.optInt("rotation"))))
    }
    /** One address for both: it gives single pictures when the page is set to ask again and again ([single]), else an endless stream. */
    private inner class PageEye(private val url: String, private val single: Boolean, private val page: Boolean, override val turn: CameraTurn) : Eye("") {
        override val id get() = "$url $single $page $turn"
        override fun film(): Film? = if (page) Film(Film.Kind.Page, url) else null
        override fun snapshot(): ByteArray? {
            fun one() = http.bytes(url)?.takeIf { isPicture(it) }
            fun first(): ByteArray? { var got: ByteArray? = null; http.stream(url) { got = it; false }; return got?.takeIf { isPicture(it) } }
            return if (single) one() ?: first() else first() ?: one()
        }
        override fun stream(onFrame: (ByteArray) -> Boolean): Boolean = http.stream(url, onFrame)
    }

    /** A small text file on the board. */
    private fun read(path: String): String = session { http.get(if (alone) "/rr_download?name=" + http.enc(path) else "/machine/file/" + http.enc(path), quick = true) }

    // The board keeps no record of its console: this one is the app's own, for as long as the page is open.
    private val talk = ArrayList<ConsoleLine>()
    private fun note(text: String, sent: Boolean = false) = synchronized(talk) {
        for (l in text.lines().map { it.trim() }.filter { it.isNotEmpty() && it != "ok" }) talk.add(ConsoleLine(l,
            if (sent) ConsoleLine.Kind.Sent else if (l.startsWith("Error", true)) ConsoleLine.Kind.Error else ConsoleLine.Kind.Said, System.currentTimeMillis() / 1000.0))
        while (talk.size > 300) talk.removeAt(0)
    }
    override fun send(gcode: String) {
        note(gcode, sent = true)
        val line = gcode.trim()
        if (line.uppercase() in setOf("M112", "M999")) return last(line)
        session { if (alone) http.get("/rr_gcode?gcode=" + http.enc(line)) else note(http.post("/machine/code", line)) }
    }
    /** A board on its own hands out what it has said since it was last asked. */
    override fun console(): List<ConsoleLine> {
        session { if (alone) note(http.get("/rr_reply", quick = true)) }
        return synchronized(talk) { talk.toList() }
    }

    override fun files(): List<RemoteFile> = list(ROOT, ::isGcode).sortedByDescending { it.modified }

    private fun list(root: String, wanted: (String) -> Boolean): List<RemoteFile> = session {
        val out = ArrayList<RemoteFile>(); var folders = 0
        fun walk(folder: String, depth: Int) {
            if (folders++ >= 40) return
            var first = 0
            while (true) {
                val o = if (alone) JSONObject(http.get("/rr_filelist?dir=" + http.enc((root + folder).trimEnd('/')) + "&first=$first", quick = true)) else null
                if (o != null && o.optInt("err", 0) != 0) throw PrintHostException(if (o.optInt("err") == 1) "The Duet has no SD card it can read" else "The Duet has no folder $root")
                val a = o?.optJSONArray("files") ?: if (alone) JSONArray() else JSONArray(http.get("/machine/directory/" + http.enc((root + folder).trimEnd('/')), quick = true))
                for (i in 0 until a.length()) {
                    val f = a.optJSONObject(i) ?: continue
                    val name = f.text("name"); if (name.isEmpty() || name.startsWith(".")) continue
                    if (f.text("type") == "d") { if (depth < 4) walk("$folder$name/", depth + 1) }
                    else if (wanted(name)) out.add(RemoteFile(folder + name, f.optLong("size"), seconds(f.text("date"))))
                }
                val next = o?.optInt("next", 0) ?: 0
                if (next <= first) return
                first = next
            }
        }
        walk("", 0)
        out
    }
    override fun start(file: String) = gcode("M32 \"${ROOT + file}\"")
    override fun delete(file: String): Unit = session {
        if (!alone) http.delete("/machine/file/" + http.enc(ROOT + file))
        else if (JSONObject(http.get("/rr_delete?name=" + http.enc(ROOT + file))).optInt("err", 0) != 0) throw PrintHostException("The Duet didn't delete it. It may be printing this file.")
    }

    companion object {
        private const val ROOT = "0:/gcodes/"
        private const val MACROS = "0:/macros/"
        private const val PAGE = "0:/sys/dwc-settings.json"
        private val PARTS = listOf("heat", "move", "job", "fans", "tools", "network", "state")
        private fun short(file: String) = file.removePrefix("0:").removePrefix("/").removePrefix("gcodes/")
        /** The board's clock, without a time zone (a Raspberry Pi adds one, which is left out: both mean the printer's own time). */
        private fun seconds(date: String): Double = runCatching { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).parse(date.take(19))!!.time / 1000.0 }.getOrDefault(0.0)

        /** [live] laid over [rest]: what changes all the time over the whole of it. */
        internal fun over(rest: Any?, live: Any?): Any? = when {
            live == null -> rest
            rest is JSONObject && live is JSONObject -> JSONObject(rest.toString()).also { o -> for (k in live.keys()) o.put(k, over(rest.opt(k), live.opt(k))) }
            rest is JSONArray && live is JSONArray && live.length() <= rest.length() -> JSONArray().also { a -> for (i in 0 until rest.length()) a.put(if (i < live.length()) over(rest.opt(i), live.opt(i)) else rest.opt(i)) }
            else -> live
        }
    }
}
