package app.orcamobile.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * A printer behind an OctoPrint server. OctoPrint passes commands on but doesn't know what the printer made of them:
 * it can't say whether the axes are homed, how fast the fan turns or which speed is set. What was set from here is
 * shown until a print starts or ends; otherwise the page says it isn't known.
 */
class OctoPrint(cfg: HostConfig) : Printer(cfg) {
    override val can = setOf(Can.Heat, Can.Fan, Can.Speed, Can.Flow, Can.Move, Can.Stop, Can.Console, Can.HomeEach, Can.Push)
    override val speeds = 50..200
    override val flows = 75..125
    override val guesses = true
    override val afterStop = "The printer has to be reset or switched off and on, and connected to OctoPrint again, before it does anything."
    private var fan: Float? = null
    private var fanSet = 0L
    private var running = false
    private var speed: Float? = null
    private var flow: Float? = null
    private var settings: JSONObject? = null

    /** The name the server was given and its cameras. A key that may not read the settings leaves both unknown. */
    private fun settings(): JSONObject = settings ?: (runCatching { JSONObject(http.get("/api/settings", quick = true)) }.getOrNull() ?: JSONObject()).also { settings = it }

    override fun status(): PrinterStatus {
        val name = settings().optJSONObject("appearance")?.text("name")?.ifBlank { null } ?: "OctoPrint"
        fun stopped(why: String) = PrinterStatus(name, "shutdown", why, "standby", "", "", null, 0.0, 0.0, null, null, null, null, null, null, null,
            stopped = Stopped("OctoPrint has no printer", "Nothing can be printed until OctoPrint is connected to the printer again.", "Connect the printer", "Connecting…"))
        val o = try { JSONObject(http.get("/api/printer", quick = true)) } catch (e: PrintHostException) {
            if (e.code != 409) throw e
            // OctoPrint runs, the printer behind it is off, unplugged or gave up
            val c = runCatching { JSONObject(http.get("/api/connection", quick = true)).getJSONObject("current").text("state") }.getOrDefault("")
            if (c.startsWith("Opening") || c.startsWith("Detecting") || c.startsWith("Connecting"))
                return stopped("").copy(health = "startup", stopped = Stopped("OctoPrint is connecting to the printer", "This page shows the printer as soon as it answers."))
            val why = runCatching { JSONObject(http.get("/api/job", quick = true)).text("error") }.getOrDefault("")
            return stopped(why.ifBlank { if (c.isBlank() || c == "Closed" || c == "Offline") "The printer is off or not connected to OctoPrint." else c })
        }
        val state = o.optJSONObject("state") ?: JSONObject()
        val flags = state.optJSONObject("flags") ?: JSONObject()
        if (flags.optBoolean("closedOrError") || flags.optBoolean("error")) return stopped(state.text("text"))
        val j = JSONObject(http.get("/api/job", quick = true))
        val job = j.optJSONObject("job") ?: JSONObject(); val p = j.optJSONObject("progress") ?: JSONObject()
        val file = job.optJSONObject("file")?.let { it.text("path").ifEmpty { it.text("name") } }.orEmpty()
        val done = p.num("completion")?.div(100)
        val doing = when {
            flags.optBoolean("paused") || flags.optBoolean("pausing") -> "paused"
            flags.optBoolean("printing") || flags.optBoolean("cancelling") || flags.optBoolean("resuming") || flags.optBoolean("finishing") -> "printing"
            file.isNotEmpty() && done != null && done >= 0.9999 -> "complete"
            else -> "standby"
        }
        // a print sets these as it goes, the fan from layer to layer: what was set from here is soon no longer true
        val runs = doing == "printing" || doing == "paused"
        if (runs != running) { running = runs; fan = null; speed = null; flow = null }
        if (runs && System.currentTimeMillis() - fanSet > 10_000) fan = null
        val t = o.optJSONObject("temperature") ?: JSONObject()
        fun heat(key: String): Heat? = t.optJSONObject(key)?.let { h -> h.num("actual")?.let { Heat(it.toFloat(), (h.num("target") ?: 0.0).toFloat()) } }
        val chamber = t.optJSONObject("chamber")
        val spent = p.num("printTime") ?: 0.0
        return PrinterStatus(
            name, "ready", "", doing, if (flags.optBoolean("cancelling")) "Cancelling" else if (flags.optBoolean("pausing")) "Pausing" else "", file, done?.toFloat()?.coerceIn(0f, 1f), spent, spent,
            null, null, heat("tool0"), heat("bed"), heat("chamber")?.let { if (chamber?.num("target") == null) it.copy(target = null) else it },
            fan, speed, flow, homed = null, chamberHeats = chamber?.num("target") != null, left = p.num("printTimeLeft"),
        )
    }

    override fun file(name: String): JobFile? = runCatching {
        val o = JSONObject(http.get("/api/files/local/" + escaped(http, name), quick = true))
        // pictures come from a plugin before OctoPrint 2; either way the address is one on this server
        val picture = (o.text("thumbnail").ifEmpty { o.optJSONObject("refs")?.text("thumbnail").orEmpty() }).takeIf { it.isNotEmpty() }
            ?.let { a -> http.bytes(own(a)) }?.takeIf { isPicture(it) }
        JobFile(name, o.optJSONObject("gcodeAnalysis")?.num("estimatedPrintTime")?.takeIf { it > 0 }, null, picture)
    }.getOrNull()

    /** An address on this server as a path, so that the key goes with it; the server's own idea of its name may not work from here. */
    private fun own(address: String): String =
        if (address.startsWith("http://") || address.startsWith("https://")) runCatching { java.net.URL(address).file }.getOrDefault("/") else "/" + address.trimStart('/')

    override fun pause() = job("pause", "pause")
    override fun resume() = job("pause", "resume")
    override fun cancel() = job("cancel")
    private fun job(command: String, action: String? = null) { http.post("/api/job", JSONObject().put("command", command).apply { if (action != null) put("action", action) }) }

    override fun files(): List<RemoteFile> {
        val out = ArrayList<RemoteFile>()
        fun walk(a: JSONArray?) {
            for (i in 0 until (a?.length() ?: 0)) {
                val f = a!!.optJSONObject(i) ?: continue
                if (f.text("type") == "folder") walk(f.optJSONArray("children"))
                else if (f.text("type") == "machinecode") f.text("path").ifEmpty { f.text("name") }.takeIf { it.isNotEmpty() }?.let { out.add(RemoteFile(it, f.optLong("size"), f.num("date") ?: 0.0)) }
            }
        }
        val o = JSONObject(http.get("/api/files/local?recursive=true"))
        walk(o.optJSONArray("files") ?: o.optJSONObject("local")?.optJSONArray("files"))
        return out.sortedByDescending { it.modified }
    }
    override fun start(file: String) { http.post("/api/files/local/" + escaped(http, file), JSONObject().put("command", "select").put("print", true)) }
    override fun delete(file: String) { http.delete("/api/files/local/" + escaped(http, file)) }

    override fun setNozzle(degrees: Int) { http.post("/api/printer/tool", JSONObject().put("command", "target").put("targets", JSONObject().put("tool0", degrees))) }
    override fun setBed(degrees: Int) { http.post("/api/printer/bed", JSONObject().put("command", "target").put("target", degrees)) }
    override fun setChamber(degrees: Int) { http.post("/api/printer/chamber", JSONObject().put("command", "target").put("target", degrees)) }
    override fun setFan(share: Float) { gcode(if (share <= 0f) "M107" else "M106 S${(share * 255).toInt().coerceIn(1, 255)}"); fan = share; fanSet = System.currentTimeMillis() }
    override fun setSpeed(percent: Int) { http.post("/api/printer/printhead", JSONObject().put("command", "feedrate").put("factor", percent)); speed = percent / 100f }
    override fun setFlow(percent: Int) { http.post("/api/printer/tool", JSONObject().put("command", "flowrate").put("factor", percent)); flow = percent / 100f }
    override fun home() { http.post("/api/printer/printhead", JSONObject().put("command", "home").put("axes", JSONArray(listOf("x", "y", "z")))) }
    override fun home(axes: String) { http.post("/api/printer/printhead", JSONObject().put("command", "home").put("axes", JSONArray(axes.lowercase().map { it.toString() }))) }
    override fun push(mm: Float) { http.post("/api/printer/tool", JSONObject().put("command", "extrude").put("amount", plain(mm).toDouble())) }
    override fun move(axis: Char, mm: Float) { http.post("/api/printer/printhead", JSONObject().put("command", "jog").put(axis.lowercase(), plain(mm).toDouble())) }
    override fun motorsOff() = gcode("M84")
    override fun emergencyStop() = gcode("M112")
    /** With the port and speed OctoPrint has saved. */
    override fun recover() { http.post("/api/connection", JSONObject().put("command", "connect")) }
    private val talk = OctoTalk(http)
    override fun console(): List<ConsoleLine> = talk.lines()
    override fun send(gcode: String) { talk.typed(gcode.trim()); gcode(gcode.trim()) }
    private fun gcode(line: String) { http.post("/api/printer/command", JSONObject().put("command", line)) }

    /** Newer servers list their cameras, older ones know a single one. */
    override fun cameras(): List<Eye> {
        val w = settings().optJSONObject("webcam") ?: return emptyList()
        if (!w.optBoolean("webcamEnabled", true)) return emptyList()
        fun eye(name: String, mounted: JSONObject, stream: String, snapshot: String): Eye? {
            // OctoPrint mirrors first and then turns to the left, the other way round from here
            val h = mounted.optBoolean("flipH"); val v = mounted.optBoolean("flipV")
            val turn = if (mounted.optBoolean("rotate90")) CameraTurn(v, h, 270) else CameraTurn(h, v)
            // the stream's address is the one meant for browsers; the snapshot's is often one only the server itself can use
            val single = if (stream.contains("action=stream")) stream.replace("action=stream", "action=snapshot") else snapshot.ifBlank { null }
            // OctoPrint writes camera-streamer's address as "webrtc://…", and knows a HLS list by its ending
            return when {
                stream.startsWith("webrtc://") || stream.startsWith("webrtcs://") -> WebEye(http, name, single, turn, "webrtc-camerastreamer", stream.replaceFirst("webrtc", "http"))
                stream.substringBefore('?').endsWith(".m3u8", true) -> WebEye(http, name, single, turn, "hlsstream", stream)
                single != null -> WebEye(http, name, single, turn)
                else -> null
            }
        }
        val all = w.optJSONArray("webcams")
        val first = w.text("defaultWebcam")
        val listed = (0 until (all?.length() ?: 0)).mapNotNull { all?.optJSONObject(it) }.sortedBy { it.text("name") != first }
            .mapNotNull { c -> c.optJSONObject("compat")?.let { eye(c.text("displayName").ifBlank { c.text("name") }, c, it.text("stream"), it.text("snapshot")) } }
        return listed.ifEmpty { listOfNotNull(eye("", w, w.text("streamUrl"), w.text("snapshotUrl"))) }
    }
}
