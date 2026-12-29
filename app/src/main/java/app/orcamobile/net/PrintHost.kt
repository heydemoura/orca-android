package app.orcamobile.net

import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class HostType(val label: String, val hint: String) {
    Moonraker("Klipper (Moonraker)", "http://192.168.1.50"),
    OctoPrint("OctoPrint", "http://octopi.local"),
    PrusaLink("PrusaLink", "http://192.168.1.60"),
    Duet("Duet / RepRapFirmware", "http://192.168.1.70"),
    Bambu("Bambu Lab (local network)", "192.168.1.80"),
}

data class HostConfig(
    val type: HostType = HostType.Moonraker,
    val url: String = "",
    val apiKey: String = "",
    val password: String = "",
    /** PrusaLink only: with a name it is signed in with that and the password, not with the key. */
    val user: String = "",
) {
    val configured get() = url.isNotBlank()
    fun toJson(): JSONObject = JSONObject().put("type", type.name).put("url", url).put("apiKey", apiKey).put("password", password).put("user", user)

    companion object {
        fun fromJson(o: JSONObject?): HostConfig = if (o == null) HostConfig() else HostConfig(
            runCatching { HostType.valueOf(o.optString("type")) }.getOrDefault(HostType.Moonraker),
            o.optString("url"), o.optString("apiKey"), o.optString("password"), o.optString("user"),
        )
    }
}

/** The most text taken from a printer in one answer: whatever sits at that address must not be able to fill the phone's memory. */
internal const val MOST_TEXT = 16L shl 20

/** What an answer says, null when it is longer than [limit]. */
internal fun java.io.InputStream.text(limit: Long = MOST_TEXT): String? = use { app.orcamobile.Backup.atMost(it, limit)?.toString(Charsets.UTF_8) }

class PrintHostException(msg: String, val code: Int = 0) : Exception(msg)

/** Upload G-code to a networked printer and optionally start it. Blocking; call off the main thread. */
class PrintHost(private val cfg: HostConfig) {
    internal val base: String get() {
        var u = cfg.url.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        return u
    }

    /** Returns a human description of the printer on success. */
    fun test(): String = when (cfg.type) {
        HostType.OctoPrint -> {
            val o = JSONObject(get("/api/version"))
            "OctoPrint ${o.optString("server")} (API ${o.optString("api")})"
        }
        HostType.Moonraker -> {
            val o = JSONObject(get("/server/info")).getJSONObject("result")
            // a Moonraker installed without its git tags reports "?" as its version
            val version = o.optString("moonraker_version").takeIf { it.isNotBlank() && it != "?" }?.let { " $it" } ?: ""
            "Moonraker$version · Klippy ${o.optString("klippy_state")}"
        }
        HostType.PrusaLink -> {
            val o = JSONObject(get("/api/version"))
            // a server may tell its version to anyone: the password is tried on what it doesn't
            if (pass != null) get("/api/v1/status", quick = true)
            "PrusaLink ${o.optString("hostname", o.optString("server"))}"
        }
        HostType.Duet -> {
            val key = duetConnect()
            if (key == null) { runCatching { get("/rr_disconnect") }; "RepRapFirmware $duetBoard" } else "Duet (SBC mode)"
        }
        HostType.Bambu -> Bambu(cfg).test()
    }

    private var duetBoard = "board"

    /** Opens a session for [Duet], and keeps its key for the requests that follow. Null: a board on its own. */
    internal fun duetSession(): String? = duetConnect().also { session = it.orEmpty() }
    private var session = ""

    /**
     * Duet boards speak one of two APIs: standalone boards the rr_ one, boards with a Raspberry Pi (SBC mode) the
     * DuetSoftwareFramework REST one. Returns null for standalone, else the SBC session key (may be empty).
     */
    private fun duetConnect(): String? {
        val pw = enc(cfg.password.ifEmpty { "reprap" })
        try {
            val o = JSONObject(get("/rr_connect?password=$pw&time=" + enc(nowStamp())))
            if (o.optInt("err", 0) != 0) throw PrintHostException("The Duet refused the password")
            duetBoard = o.optString("boardType", "board")
            return null
        } catch (e: PrintHostException) {
            if (e.code != 404) throw e
        }
        return JSONObject(get("/machine/connect?password=$pw")).optString("sessionKey")
    }

    /** What the printer is doing, as far as it matters before a print is sent to it. */
    sealed interface State {
        data object Ready : State
        /** A print is running or paused; [progress] is 0..1 when the printer reports it. */
        data class Busy(val paused: Boolean, val progress: Float?) : State
        /** It answers, but can't print now: Klipper stopped, in error or still starting. */
        data class NotReady(val why: String) : State
    }

    /**
     * Asked before a print is started, so a printer that is in the middle of a job isn't sent another one.
     * Null when its answer isn't understood. Throws when it can't be reached.
     */
    fun state(): State? {
        return try {
            if (cfg.type != HostType.Moonraker) return Printer.of(cfg).status().let { st ->
                if (!st.ready) State.NotReady(st.stopped?.title ?: "it isn't ready") else if (st.active) State.Busy(st.paused, st.progress) else State.Ready
            }
            val klippy = JSONObject(get("/server/info", quick = true)).getJSONObject("result").optString("klippy_state")
            if (klippy != "ready") return State.NotReady("Klipper is ${klippy.ifBlank { "not running" }}")
            val status = JSONObject(get("/printer/objects/query?print_stats&virtual_sdcard", quick = true)).getJSONObject("result").getJSONObject("status")
            val progress = status.optJSONObject("virtual_sdcard")?.optDouble("progress", Double.NaN)?.takeIf { !it.isNaN() }?.toFloat()
            when (status.optJSONObject("print_stats")?.optString("state")) {
                "printing" -> State.Busy(false, progress)
                "paused" -> State.Busy(true, progress)
                else -> State.Ready // standby, complete, cancelled, error: a new print can start
            }
        } catch (e: org.json.JSONException) { null }
    }

    /** What became of an upload. [NotStarted]: the file is on the printer, but the printer did not begin printing it. */
    enum class Sent { Uploaded, Started, Queued, NotStarted }

    /**
     * Sends [file] to the printer. What goes wrong on the way is said in words a person can act on: the network's own
     * ("Connection reset", "ECONNREFUSED") tell them nothing. [bambu]: what a Bambu Lab printer has to be told to start it.
     */
    fun upload(file: File, remoteName: String, startPrint: Boolean, bambu: BambuJob? = null, onProgress: (Float) -> Unit): Sent {
        var leaving = false   // some of the file has left the phone
        try {
            return send(file, remoteName, startPrint, bambu) { p -> leaving = true; onProgress(p) }
        } catch (e: java.io.IOException) {
            val host = runCatching { URL(base).host }.getOrDefault(base)
            throw PrintHostException(when {
                e is java.net.UnknownHostException -> "Can't find \"$host\" on the network. Try the printer's IP address."
                e is javax.net.ssl.SSLException && cfg.type != HostType.Bambu -> "Secure connection to $host failed. Try http:// instead of https://."
                !leaving -> "Can't reach $host. Is the printer on, and is this phone on the same Wi-Fi?"
                e is java.net.SocketTimeoutException -> "$host stopped answering while the file was on its way. Send it again once the printer is back."
                else -> "The connection to $host was cut while the file was on its way. Send it again."
            })
        }
    }

    private fun send(file: File, remoteName: String, startPrint: Boolean, bambu: BambuJob?, onProgress: (Float) -> Unit): Sent {
        when (cfg.type) {
            HostType.OctoPrint -> multipart("/api/files/local", file, remoteName, mapOf("print" to startPrint.toString(), "select" to startPrint.toString()), onProgress)
            HostType.Moonraker -> {
                // Moonraker accepts the file even when Klipper can't print right now (busy, in error, still starting),
                // and says in its answer whether the print began or was put in its queue
                val answer = multipart("/server/files/upload", file, remoteName, mapOf("root" to "gcodes", "print" to startPrint.toString()), onProgress)
                if (startPrint) {
                    val o = runCatching { JSONObject(answer) }.getOrNull()?.let { it.optJSONObject("result") ?: it }
                    return when {
                        o == null || o.optBoolean("print_started") -> Sent.Started
                        o.optBoolean("print_queued") -> Sent.Queued
                        else -> Sent.NotStarted
                    }
                }
            }
            HostType.Bambu -> {
                val printer = Bambu(cfg)
                printer.upload(file, remoteName, onProgress)
                Bambu.noted(Bambu.hostOf(cfg), file)
                if (startPrint) return if (printer.print("/$remoteName", 1, bambu ?: throw PrintHostException("The file is on the printer. Start it on the printer's screen."))) Sent.Started else Sent.NotStarted
            }
            HostType.PrusaLink -> {
                val path = "/api/v1/files/${prusaStorage()}/" + enc(remoteName)
                // the printer may hang up in the middle of a file it won't take: what it wants to hear is asked for first
                introduce()
                signed {
                    val c = open(path, "PUT")
                    c.setRequestProperty("Content-Type", "text/x.gcode")
                    c.setRequestProperty("Overwrite", "?1")
                    if (startPrint) c.setRequestProperty("Print-After-Upload", "?1")
                    c.setFixedLengthStreamingMode(file.length())
                    c.doOutput = true
                    stream(file, c.outputStream, onProgress)
                    check(c)
                }
            }
            HostType.Duet -> {
                val key = duetConnect()
                val path = "0:/gcodes/$remoteName"
                if (key == null) {
                    val c = open("/rr_upload?name=" + enc(path) + "&time=" + enc(nowStamp()), "POST")
                    c.setRequestProperty("Content-Type", "application/octet-stream")
                    c.setFixedLengthStreamingMode(file.length())
                    c.doOutput = true
                    stream(file, c.outputStream, onProgress)
                    if (JSONObject(check(c)).optInt("err", 0) != 0) throw PrintHostException("The Duet didn't accept the file")
                    if (startPrint) get("/rr_gcode?gcode=" + enc("M32 \"$path\""))
                    runCatching { get("/rr_disconnect") }
                } else {
                    val c = open("/machine/file/gcodes/" + enc(remoteName), "PUT")
                    if (key.isNotEmpty()) c.setRequestProperty("X-Session-Key", key)
                    c.setRequestProperty("Content-Type", "application/octet-stream")
                    c.setFixedLengthStreamingMode(file.length())
                    c.doOutput = true
                    stream(file, c.outputStream, onProgress)
                    check(c)
                    if (startPrint) {
                        val g = open("/machine/code", "POST")
                        if (key.isNotEmpty()) g.setRequestProperty("X-Session-Key", key)
                        g.setRequestProperty("Content-Type", "text/plain")
                        g.doOutput = true
                        g.outputStream.use { it.write("M32 \"$path\"".toByteArray()) }
                        check(g)
                    }
                }
            }
        }
        return if (startPrint) Sent.Started else Sent.Uploaded
    }

    /**
     * Where a Prusa printer keeps its prints: the USB stick in most, a folder of its own on a Raspberry Pi. Without an
     * answer it is taken for the stick.
     */
    internal fun prusaStorage(): String {
        val a = try { JSONObject(get("/api/v1/storage", quick = true)).optJSONArray("storage_list") } catch (e: PrintHostException) { if (e.code == 404) null else throw e } catch (e: org.json.JSONException) { null } ?: return "usb"
        val all = (0 until a.length()).mapNotNull { a.optJSONObject(it) }
        val good = all.firstOrNull { it.optBoolean("available", true) && !it.optBoolean("read_only") }
        if (good == null && all.isNotEmpty()) throw PrintHostException("The printer has nowhere to put the file. Is its USB stick in?")
        return good?.optString("path")?.trim('/')?.ifEmpty { null } ?: "usb"
    }

    private fun multipart(path: String, file: File, name: String, fields: Map<String, String>, onProgress: (Float) -> Unit): String {
        val boundary = "----OrcaMobile" + System.nanoTime()
        val c = open(path, "POST")
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        val head = StringBuilder()
        for ((k, v) in fields) head.append("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
        head.append("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"${name.replace("\"", "")}\"\r\nContent-Type: application/octet-stream\r\n\r\n")
        val tail = "\r\n--$boundary--\r\n"
        val headBytes = head.toString().toByteArray(); val tailBytes = tail.toByteArray()
        c.setFixedLengthStreamingMode(headBytes.size + file.length() + tailBytes.size)
        c.doOutput = true
        val out = DataOutputStream(c.outputStream)
        out.write(headBytes)
        stream(file, out, onProgress, close = false)
        out.write(tailBytes); out.flush(); out.close()
        return check(c)
    }

    private fun stream(file: File, out: java.io.OutputStream, onProgress: (Float) -> Unit, close: Boolean = true) {
        val total = file.length().coerceAtLeast(1)
        var sent = 0L
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(buf); if (n < 0) break
                out.write(buf, 0, n); sent += n
                onProgress(sent.toFloat() / total)
            }
        }
        if (close) { out.flush(); out.close() }
    }

    private fun open(path: String, method: String, readTimeout: Int = 120000): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 8000
        c.readTimeout = readTimeout
        if (pass != null) pass.answer(method, c.url.file)?.let { c.setRequestProperty("Authorization", it) }
        else if (cfg.apiKey.isNotBlank()) c.setRequestProperty("X-Api-Key", cfg.apiKey.trim())
        if (session.isNotEmpty()) c.setRequestProperty("X-Session-Key", session)
        c.setRequestProperty("User-Agent", "OrcaMobile/0.1")
        return c
    }

    private val pass = if (cfg.type == HostType.PrusaLink && cfg.user.isNotBlank()) Digest(cfg.user.trim(), cfg.password) else null
    private fun learn(c: HttpURLConnection) = pass?.learn(c.headerFields.filterKeys { it.equals("WWW-Authenticate", true) }.values.flatten()) == true
    /** Has the server say what a signed request has to answer. */
    private fun introduce() {
        if (pass == null) return
        pass.forget()
        val c = open("/api/version", "GET", 8000)
        // a server that can't be reached is told about by the request that follows
        try { if (c.responseCode == 401) learn(c) } catch (e: java.io.IOException) { } finally { c.disconnect() }
    }
    /** What the server asks to be answered is good for some minutes only: a request refused for that is signed anew, once. */
    private fun <T> signed(ask: () -> T): T {
        if (pass == null) return ask()
        if (!pass.ready) introduce()
        return try { ask() } catch (e: PrintHostException) { if (e.code == 401 && pass.ready) ask() else throw e }
    }

    /** [quick]: a status question, which a printer answers at once or not at all. */
    internal fun get(path: String, quick: Boolean = false): String = signed { check(open(path, "GET", if (quick) 8000 else 120000)) }

    /** A command with nothing to send but its address. The printer answers once it has carried it out, which can take a while. */
    internal fun post(path: String, patience: Int = 120000): String = signed {
        val c = open(path, "POST", patience)
        c.setFixedLengthStreamingMode(0)
        c.doOutput = true
        c.outputStream.close()
        check(c)
    }

    /** The same with something to say: JSON, or plain G-code. */
    internal fun post(path: String, body: JSONObject): String = send(path, "POST", body.toString(), "application/json")
    internal fun post(path: String, text: String): String = send(path, "POST", text, "text/plain")
    internal fun put(path: String): String = send(path, "PUT", "", null)
    private fun send(path: String, method: String, body: String, type: String?): String = signed {
        val c = open(path, method)
        if (type != null) c.setRequestProperty("Content-Type", type)
        val bytes = body.toByteArray()
        c.setFixedLengthStreamingMode(bytes.size)
        c.doOutput = true
        c.outputStream.use { it.write(bytes) }
        check(c)
    }

    internal fun delete(path: String): String = signed { check(open(path, "DELETE", 20000)) }

    /**
     * Reads a camera's endless stream (`multipart/x-mixed-replace`), one JPEG after the other, until [onFrame]
     * answers false or the camera stops. False when there is no such stream at [address].
     */
    internal fun stream(address: String, onFrame: (ByteArray) -> Boolean): Boolean {
        val c = (URL(address).openConnection() as HttpURLConnection).also { it.connectTimeout = 4000; it.readTimeout = 8000 }
        var frames = 0
        try {
            if (c.responseCode !in 200..299 || c.contentType?.contains("multipart", true) != true) return false
            val inp = java.io.BufferedInputStream(c.inputStream, 64 * 1024)
            fun line(): String? {
                val b = StringBuilder()
                while (true) { val ch = inp.read(); if (ch < 0) return null; if (ch == '\n'.code) return b.toString().trimEnd('\r'); if (b.length < 512) b.append(ch.toChar()) }
            }
            while (true) {
                // a frame: its boundary, a few header lines with its length, an empty line, the picture
                var length = -1; var headers = 0
                while (true) {
                    val l = line() ?: return frames > 0
                    if (l.isEmpty()) { if (headers > 0) break else continue }
                    if (!l.startsWith("--")) headers++
                    if (l.startsWith("Content-Length", true)) length = l.substringAfter(':').trim().toIntOrNull() ?: -1
                }
                // a stream that doesn't say how long its pictures are is left to the single pictures
                if (length !in 1..(8 shl 20)) return frames > 0
                val frame = ByteArray(length); var at = 0
                while (at < length) { val n = inp.read(frame, at, length - at); if (n < 0) return frames > 0; at += n }
                frames++
                if (!onFrame(frame)) return true
            }
        } catch (e: java.io.IOException) { return frames > 0 }
        finally { c.disconnect() }
    }

    /** Whether anything but "not found" answers at [address], whatever it makes of being asked. */
    internal fun exists(address: String): Boolean = try {
        val c = (URL(address).openConnection() as HttpURLConnection).also { it.connectTimeout = 2500; it.readTimeout = 4000 }
        try { c.responseCode !in setOf(404, 502, 503) } finally { c.disconnect() }
    } catch (e: java.io.IOException) { false }

    /**
     * A small file as it is: a picture the printer keeps. [address] is a path on this printer, or a whole address.
     * Null when there is none there or it is larger than [limit].
     */
    internal fun bytes(address: String, limit: Int = 4 shl 20): ByteArray? = bytes(address, limit, again = pass != null)
    private fun bytes(address: String, limit: Int, again: Boolean): ByteArray? = try {
        val c = if (address.startsWith("http://") || address.startsWith("https://")) (URL(address).openConnection() as HttpURLConnection).also {
            it.connectTimeout = 4000; it.readTimeout = 8000
        } else open(address, "GET", 8000)
        try {
            // an endless stream is no picture
            if (again && c.responseCode == 401 && address.startsWith("/") && learn(c)) bytes(address, limit, again = false)
            else if (c.responseCode !in 200..299 || c.contentType?.startsWith("multipart", true) == true) null
            else c.inputStream.use { inp ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(32 * 1024)
                while (out.size() <= limit) { val n = inp.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                if (out.size() > limit) null else out.toByteArray()
            }
        } finally { c.disconnect() }
    } catch (e: Exception) { null }

    /** The printer's address without the port its API listens on: where its web page and its camera are looked for. */
    internal val hostAddress: String get() = URL(base).let { "${it.protocol}://${it.host}" }

    /** An address written for the printer itself ("http://127.0.0.1:8080/…"), which means the printer, seen from here. */
    internal fun own(address: String) = runCatching { URL(address) }.getOrNull()?.takeIf { it.host in setOf("localhost", "127.0.0.1", "0.0.0.0", "::1", "[::1]") }

    /** A whole address for a camera's as its settings have it; one without a host is on the printer's web page, wherever that is found to answer. */
    internal fun whole(said: String): String {
        if (said.startsWith("http://") || said.startsWith("https://"))
            return own(said)?.let { hostAddress + (if (it.port > 0) ":${it.port}" else "") + it.file } ?: said
        val path = if (said.startsWith("/")) said else "/$said"
        return listOf("", ":4408", ":4409").map { hostAddress + it + path }.let { all -> all.firstOrNull { exists(it) } ?: all[0] }
    }

    private fun check(c: HttpURLConnection): String {
        val code = try { c.responseCode } catch (e: Exception) {
            val host = c.url.host
            throw PrintHostException(when (e) {
                is java.net.UnknownHostException -> "Can't find \"$host\" on the network. Try the printer's IP address."
                is java.net.SocketTimeoutException, is java.net.ConnectException -> "Can't reach $host. Is the printer on, and is this phone on the same Wi-Fi?"
                is javax.net.ssl.SSLException -> "Secure connection to $host failed. Try http:// instead of https://."
                else -> e.message ?: "Can't reach the printer"
            })
        }
        val from = if (code in 200..299) c.inputStream else c.errorStream
        val body = if (from == null) "" else from.text() ?: run { c.disconnect(); throw PrintHostException("The printer's answer is too long.") }
        val told = code == 401 && learn(c)
        c.disconnect()
        if (code == 401 || code == 403) {
            // Moonraker also answers 403 when asked to replace the very file it is printing
            val said = runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull().orEmpty()
            if (code == 403 && (said.contains("loaded", true) || said.contains("in use", true)))
                throw PrintHostException("The printer is printing a file with this name, so it can't be replaced right now.", code)
            if (cfg.type == HostType.Duet) throw PrintHostException("The Duet refused the password", code)
            if (pass != null) throw PrintHostException(if (told || code == 403) "The printer refused the user name or the password" else "The printer doesn't take a user name and password. Try its API key.", code)
            throw PrintHostException(if (cfg.apiKey.isBlank()) "The printer asks for an API key" + (if (cfg.type == HostType.PrusaLink) ", or a user name and password" else "") else "The printer refused the API key", code)
        }
        if (code == 404) throw PrintHostException("That address answered, but not as ${cfg.type.label}. Check the connection type.", code)
        if (cfg.type == HostType.Moonraker && code >= 400) klipperSays(body)?.let { throw PrintHostException(it, code) }
        // OctoPrint says why in {"error": …}, PrusaLink in {"title": …, "text": …}
        if (code >= 400) runCatching { JSONObject(body) }.getOrNull()?.let { o -> listOf("error", "text", "title", "message").map { o.text(it) }.firstOrNull { it.isNotBlank() && !it.startsWith("{") } }
            ?.let { throw PrintHostException("The printer says: ${it.take(200)}", code) }
        if (code == 409) throw PrintHostException("The printer can't do that right now.", code)
        if (code !in 200..299) throw PrintHostException("The printer answered with an error ($code) ${body.take(160)}".trim(), code)
        return body
    }

    /** Why Klipper refused a command, in its own words ("Must home axis first"), out of the wrapping they come in. */
    private fun klipperSays(body: String): String? {
        val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
        // others only name the kind of answer ("Bad Request") and leave the reason at the end of what is meant for their authors
        val said = error?.text("message")?.trim().orEmpty().let { m ->
            if (m in PHRASES) error?.text("traceback").orEmpty().trim().lines().lastOrNull()?.takeIf { it.contains("Error: ") }?.substringAfter("Error: ")?.trim()?.ifEmpty { null } ?: m else m
        }
        // some versions put the answer of Klipper in there as it is: {'error': 'WebRequestError', 'message': 'Must home axis first'}
        val inner = Regex("['\"]message['\"]\\s*:\\s*(['\"])(.*?)\\1\\s*[,}]").find(said)?.groupValues?.get(2)
        // Creality's firmware answers with its error as data ({"code":"key243","msg":"Move out of range: …"}): said in words here
        return (inner ?: said).replace("\\n", " ").trim().removePrefix("!!").trim().takeIf { it.isNotEmpty() }?.let { "The printer says: " + KlipperSays.words(it) }
    }

    private val PHRASES = setOf("Bad Request", "Internal Server Error", "Service Unavailable", "Not Found")

    internal fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun nowStamp() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
}
