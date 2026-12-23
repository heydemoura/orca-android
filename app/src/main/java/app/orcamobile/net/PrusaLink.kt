package app.orcamobile.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * A Prusa printer through PrusaLink, on the printer's own board (MK4, XL, MINI, Core One) or on a Raspberry Pi. PrusaLink
 * shows what the printer does and controls the job and the files; it lets nobody set a temperature or move the head.
 */
class PrusaLink(cfg: HostConfig) : Printer(cfg) {
    override val can = emptySet<Can>()
    private var name: String? = null
    /** The job the printer is on, by number: its name and pictures are asked for once. */
    private var job: JSONObject? = null
    private var jobId = -1

    override fun status(): PrinterStatus {
        val o = JSONObject(http.get("/api/v1/status", quick = true))
        if (name == null) name = runCatching { JSONObject(http.get("/api/v1/info", quick = true)).let { it.text("name").ifBlank { it.text("hostname") } } }.getOrNull()?.ifBlank { null }
        val p = o.getJSONObject("printer")
        val j = o.optJSONObject("job")
        val id = j?.optInt("id", -1) ?: -1
        // the status leaves the job out once it is over, the job's own address may still know it
        if (id >= 0 && (id != jobId || job == null)) { job = askJob(); jobId = id }
        val state = p.text("state")
        val doing = when (state) {
            "PRINTING" -> "printing"
            "PAUSED" -> "paused"
            "FINISHED" -> "complete"
            "STOPPED" -> "cancelled"
            "ERROR" -> "error"
            // it waits for someone: in the middle of a job that is a pause (a filament that ran out, a crash), else nothing a print hangs on
            "ATTENTION" -> if (j != null) "paused" else "standby"
            else -> "standby"
        }
        if (doing in setOf("complete", "cancelled", "error") && job == null) job = askJob()
        val said = p.optJSONObject("status_printer")?.takeIf { !it.optBoolean("ok", true) }?.text("message").orEmpty()
        val spent = j?.num("time_printing") ?: job?.num("time_printing") ?: 0.0
        fun heat(now: String, target: String) = p.num(now)?.let { Heat(it.toFloat(), (p.num(target) ?: 0.0).toFloat()) }
        val file = if (doing == "standby") "" else job?.optJSONObject("file")?.let { it.text("display_name").ifEmpty { it.text("name") } }.orEmpty()
        return PrinterStatus(
            name ?: "PrusaLink", "ready", "", doing,
            if (state == "ATTENTION") said.ifEmpty { "The printer needs attention. Its own screen says what for." } else if (state == "BUSY") "The printer is busy with something else than a print." else said,
            file, j?.num("progress")?.div(100)?.toFloat()?.coerceIn(0f, 1f), spent, spent, null, null,
            heat("temp_nozzle", "target_nozzle"), heat("temp_bed", "target_bed"), null,
            null, p.num("speed")?.div(100)?.toFloat(), p.num("flow")?.div(100)?.toFloat(), homed = null, left = j?.num("time_remaining"),
        )
    }

    /** Null when there is none: PrusaLink answers with nothing at all then. */
    private fun askJob(): JSONObject? = runCatching { http.get("/api/v1/job", quick = true).takeIf { it.isNotBlank() }?.let { JSONObject(it) } }.getOrNull()

    override fun file(name: String): JobFile? = runCatching {
        val current = job?.optJSONObject("file")?.takeIf { name == it.text("display_name") || name == it.text("name") }
        val o = current?.takeIf { it.has("refs") || it.has("meta") } ?: JSONObject(http.get("/api/v1/files/" + escaped(http, name.trimStart('/')), quick = true))
        val meta = o.optJSONObject("meta")
        val picture = o.optJSONObject("refs")?.text("thumbnail")?.takeIf { it.startsWith("/") }?.let { http.bytes(it) }?.takeIf { isPicture(it) }
        JobFile(name, (meta?.num("estimated_print_time") ?: meta?.num("print_time"))?.takeIf { it > 0 }, null, picture)
    }.getOrNull()

    /** The number of the job on the printer right now: a command meant for one job never reaches the next. */
    private fun current(): Int = JSONObject(http.get("/api/v1/status", quick = true)).optJSONObject("job")?.optInt("id", -1)?.takeIf { it >= 0 } ?: throw PrintHostException("There is no print to change: it is over")
    override fun pause() { http.put("/api/v1/job/${current()}/pause") }
    override fun resume() { http.put("/api/v1/job/${current()}/resume") }
    override fun cancel() { http.delete("/api/v1/job/${current()}") }

    override fun files(): List<RemoteFile> {
        val out = ArrayList<RemoteFile>()
        var folders = 0
        // a folder's answer names what is in it, not what is in the folders in it. A stick full of them is not read to its end.
        fun walk(path: String, shown: String, depth: Int) {
            if (folders++ >= 40) return
            val a = JSONObject(http.get("/api/v1/files/" + escaped(http, path), quick = true)).optJSONArray("children") ?: return
            for (i in 0 until a.length()) {
                val f = a.optJSONObject(i) ?: continue
                val short = f.text("name"); if (short.isEmpty() || short.startsWith(".")) continue
                val long = shown + f.text("display_name").ifEmpty { short }
                when (f.text("type")) {
                    "FOLDER" -> if (depth < 4) runCatching { walk("$path/$short", "$long/", depth + 1) }
                    "PRINT_FILE" -> out.add(RemoteFile(long, f.optLong("size"), f.num("m_timestamp") ?: 0.0, "$path/$short"))
                }
            }
        }
        walk(http.prusaStorage(), "", 0)
        return out.sortedByDescending { it.modified }
    }
    override fun start(file: String) { http.post("/api/v1/files/" + escaped(http, file)) }
    override fun delete(file: String) { http.delete("/api/v1/files/" + escaped(http, file)) }

    /** Those on a Raspberry Pi are listed; elsewhere there is one address, which may have a picture. */
    override fun cameras(): List<Eye> {
        val said = runCatching { http.get("/api/v1/cameras", quick = true).trim() }.getOrNull().orEmpty()
        val a = runCatching { if (said.startsWith("[")) JSONArray(said) else JSONObject(said).optJSONArray("camera_list") }.getOrNull() ?: JSONArray()
        val listed = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optBoolean("connected", true) && it.text("camera_id").isNotEmpty() }
            .map { Snap(it.optJSONObject("config")?.text("name").orEmpty(), "/api/v1/cameras/${http.enc(it.text("camera_id"))}/snap") }
        return listed.ifEmpty { listOf(Snap("", "/api/v1/cameras/snap")).filter { it.snapshot() != null } }
    }
    /** A camera at one of the printer's own addresses, which want the same key or password as the rest. */
    private inner class Snap(name: String, private val path: String) : Eye(name) {
        override val id get() = "$name\n$path"
        override fun snapshot(): ByteArray? = http.bytes(path)?.takeIf { isPicture(it) }
    }
}
