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
}

data class HostConfig(
    val type: HostType = HostType.Moonraker,
    val url: String = "",
    val apiKey: String = "",
    val password: String = "",
) {
    val configured get() = url.isNotBlank()
    fun toJson(): JSONObject = JSONObject().put("type", type.name).put("url", url).put("apiKey", apiKey).put("password", password)

    companion object {
        fun fromJson(o: JSONObject?): HostConfig = if (o == null) HostConfig() else HostConfig(
            runCatching { HostType.valueOf(o.optString("type")) }.getOrDefault(HostType.Moonraker),
            o.optString("url"), o.optString("apiKey"), o.optString("password"),
        )
    }
}

class PrintHostException(msg: String) : Exception(msg)

/** Upload G-code to a networked printer and optionally start it. Blocking; call off the main thread. */
class PrintHost(private val cfg: HostConfig) {
    private val base: String get() {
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
            "Moonraker ${o.optString("moonraker_version")} · Klippy ${o.optString("klippy_state")}"
        }
        HostType.PrusaLink -> {
            val o = JSONObject(get("/api/version"))
            "PrusaLink ${o.optString("hostname", o.optString("server"))}"
        }
        HostType.Duet -> {
            val o = JSONObject(get("/rr_connect?password=" + enc(cfg.password.ifEmpty { "reprap" }) + "&time=" + enc(nowStamp())))
            if (o.optInt("err", 0) != 0) throw PrintHostException("Duet refused the password")
            "RepRapFirmware ${o.optString("boardType", "board")}"
        }
    }

    fun upload(file: File, remoteName: String, startPrint: Boolean, onProgress: (Float) -> Unit) {
        when (cfg.type) {
            HostType.OctoPrint -> multipart("/api/files/local", file, remoteName, mapOf("print" to startPrint.toString(), "select" to startPrint.toString()), onProgress)
            HostType.Moonraker -> multipart("/server/files/upload", file, remoteName, mapOf("root" to "gcodes", "print" to startPrint.toString()), onProgress)
            HostType.PrusaLink -> {
                val c = open("/api/v1/files/usb/" + enc(remoteName).replace("+", "%20"), "PUT")
                c.setRequestProperty("Content-Type", "text/x.gcode")
                c.setRequestProperty("Overwrite", "?1")
                if (startPrint) c.setRequestProperty("Print-After-Upload", "?1")
                c.setFixedLengthStreamingMode(file.length())
                c.doOutput = true
                stream(file, c.outputStream, onProgress)
                check(c)
            }
            HostType.Duet -> {
                get("/rr_connect?password=" + enc(cfg.password.ifEmpty { "reprap" }) + "&time=" + enc(nowStamp()))
                val path = "0:/gcodes/$remoteName"
                val c = open("/rr_upload?name=" + enc(path) + "&time=" + enc(nowStamp()), "POST")
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.setFixedLengthStreamingMode(file.length())
                c.doOutput = true
                stream(file, c.outputStream, onProgress)
                val body = check(c)
                if (JSONObject(body).optInt("err", 0) != 0) throw PrintHostException("Duet upload failed")
                if (startPrint) get("/rr_gcode?gcode=" + enc("M32 \"$path\""))
            }
        }
    }

    private fun multipart(path: String, file: File, name: String, fields: Map<String, String>, onProgress: (Float) -> Unit) {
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
        check(c)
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

    private fun open(path: String, method: String): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 8000
        c.readTimeout = 120000
        if (cfg.apiKey.isNotBlank()) c.setRequestProperty("X-Api-Key", cfg.apiKey.trim())
        c.setRequestProperty("User-Agent", "OrcaMobile/0.1")
        return c
    }

    private fun get(path: String): String = check(open(path, "GET"))

    private fun check(c: HttpURLConnection): String {
        val code = try { c.responseCode } catch (e: Exception) { throw PrintHostException(e.message ?: "Can't reach the printer") }
        val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        c.disconnect()
        if (code == 401 || code == 403) throw PrintHostException("The printer refused the API key ($code)")
        if (code !in 200..299) throw PrintHostException("Printer answered HTTP $code ${body.take(160)}")
        return body
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun nowStamp() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
}
