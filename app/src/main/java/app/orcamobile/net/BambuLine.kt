package app.orcamobile.net

import android.net.SSLCertificateSocketFactory
import android.net.ssl.SSLSockets
import android.os.Build
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * Whose certificate a Bambu Lab printer has shown. These printers sign theirs with an authority of the maker's own
 * that no phone knows, and newer models with others still, so it can't be looked up. Instead the certificate seen when
 * the printer first took the access code is remembered, and nothing but that one is given the code from then on.
 */
object BambuKeys {
    private var kept: SharedPreferences? = null
    fun init(ctx: Context) { if (kept == null) kept = ctx.applicationContext.getSharedPreferences("bambu_keys", Context.MODE_PRIVATE) }

    internal fun print(c: X509Certificate): String = MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString("") { "%02x".format(it) }
    /** Throws when another device than the one known answers at [host]. To be called before anything is said to it. */
    internal fun check(host: String, c: X509Certificate) {
        val known = kept?.getString(host, null) ?: return
        if (known != print(c)) throw PrintHostException("$host answers with another certificate than before. If the printer there was changed or updated, open the connection settings and press Test.")
    }
    internal fun remember(host: String, c: X509Certificate) { kept?.edit()?.putString(host, print(c))?.apply() }
    /** The next device to answer at [host] is taken for the printer: the user has asked for it. */
    internal fun forget(host: String) { kept?.edit()?.remove(host)?.apply() }

    /** One for all connections: the printer wants a file's connection to carry on the session of the one it was asked for on. */
    private val tls: SSLContext by lazy {
        @SuppressLint("CustomX509TrustManager") val any = object : X509TrustManager {
            @SuppressLint("TrustAllX509TrustManager") override fun checkClientTrusted(chain: Array<X509Certificate>, how: String) {}
            // judged by [check] as soon as the certificate is here, and before anything is sent
            @SuppressLint("TrustAllX509TrustManager") override fun checkServerTrusted(chain: Array<X509Certificate>, how: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(any), null) }
    }

    /** [plain] made secure and its certificate checked. [as]: the port whose session it carries on. */
    internal fun secure(plain: Socket, host: String, port: Int): SSLSocket {
        val s = tls.socketFactory.createSocket(plain, host, port, true) as SSLSocket
        try {
            // the servers in these printers and TLS 1.3 don't get on in every firmware
            s.enabledProtocols = arrayOf("TLSv1.2")
            // the file server knows a session it has to carry on only by its ticket, and Android doesn't ask for one by itself
            runCatching { if (Build.VERSION.SDK_INT >= 29) { if (SSLSockets.isSupportedSocket(s)) SSLSockets.setUseSessionTickets(s, true) } else @Suppress("DEPRECATION") (SSLCertificateSocketFactory.getDefault(0) as SSLCertificateSocketFactory).setUseSessionTickets(s, true) }
            s.startHandshake()
            check(host, certificate(s))
            return s
        } catch (e: Throwable) { runCatching { s.close() }; throw e }
    }
    internal fun certificate(s: SSLSocket) = s.session.peerCertificates[0] as X509Certificate

    internal fun open(host: String, port: Int): SSLSocket {
        val plain = Socket()
        try { plain.connect(InetSocketAddress(host, port), 6000); plain.soTimeout = 10_000; plain.tcpNoDelay = true } catch (e: Throwable) { runCatching { plain.close() }; throw e }
        return secure(plain, host, port)
    }
}

/**
 * The line a Bambu Lab printer talks on: MQTT, of which this is the little that is needed. The printer reports what
 * changes and this keeps the whole of it. One line for each printer, shared by whoever asks, since the smaller printers
 * don't bear many; it hangs up by itself when nobody has asked for a while.
 */
internal class BambuLine private constructor(private val host: String, private val code: String) {
    private var socket: SSLSocket? = null
    private val lock = Object()
    /** The printer's own number, which its topics are named after: its certificate is made out to it. */
    var serial = ""; private set
    private var state = JSONObject()
    private var whole = false
    private val replies = ArrayList<JSONObject>()
    private var number = 0
    @Volatile private var used = 0L
    private var sent = 0L

    /** Everything the printer has reported so far, a copy. Waits for its first report. */
    fun state(): JSONObject {
        open()
        val end = System.currentTimeMillis() + 10_000
        synchronized(lock) {
            while (!whole) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) throw PrintHostException("$host takes the access code but doesn't say how it is doing. Try again in a moment.")
                if (socket == null) throw PrintHostException("$host hung up. Try again in a moment.")
                lock.wait(left)
            }
            return JSONObject(state.toString())
        }
    }

    /** Hangs up at once, so the next question starts anew. */
    fun close() = synchronized(lock) { runCatching { socket?.close() }; socket = null; whole = false; lock.notifyAll() }

    private fun open() {
        used = System.currentTimeMillis()
        synchronized(lock) {
            if (socket != null) return
            val s = try { BambuKeys.open(host, 8883) } catch (e: IOException) { throw PrintHostException(unreachable(host, e)) }
            try {
                val cert = BambuKeys.certificate(s)
                serial = cert.subjectX500Principal.name.split(',').firstOrNull { it.trim().startsWith("CN=", true) }?.substringAfter('=')?.trim().orEmpty()
                if (!Regex("[0-9A-Za-z]{8,32}").matches(serial)) throw PrintHostException("$host answers, but not as a Bambu Lab printer.")
                val id = "orca-mobile-" + java.lang.Long.toHexString(System.nanoTime())
                write(s, 0x10, ByteArrayOutputStream().apply { text("MQTT"); write(4); write(0xC2); short(KEEP); text(id); text("bblp"); text(code) }.toByteArray())
                val answer = read(DataInputStream(s.inputStream)) ?: throw IOException("closed")
                if (answer.first shr 4 != 2 || answer.second.size < 2) throw PrintHostException("$host answers, but not as a Bambu Lab printer.")
                when (answer.second[1].toInt()) { 0 -> {}; 4, 5 -> throw PrintHostException(CODE, 401); else -> throw PrintHostException("The printer doesn't take another connection right now. Try again in a moment.") }
                BambuKeys.remember(host, cert)
                write(s, 0x82, ByteArrayOutputStream().apply { short(1); text("device/$serial/report"); write(0) }.toByteArray())
                socket = s; whole = false; state = JSONObject(); replies.clear()
            } catch (e: IOException) { runCatching { s.close() }; throw PrintHostException("$host hung up. Try again in a moment.") }
            catch (e: Throwable) { runCatching { s.close() }; throw e }
            thread(name = "bambu", isDaemon = true) { listen(s) }
            publish(JSONObject().put("pushing", JSONObject().put("sequence_id", "0").put("command", "pushall").put("version", 1).put("push_target", 1)))
        }
    }

    private fun publish(o: JSONObject) = synchronized(lock) {
        val s = socket ?: throw PrintHostException("$host hung up. Try again in a moment.")
        // Android writes "/" as "\/", which is right but not what every reader expects
        val text = o.toString().replace("\\/", "/")
        try { write(s, 0x32, ByteArrayOutputStream().apply { text("device/$serial/request"); short(++number and 0x7FFF or 1); write(text.toByteArray()) }.toByteArray()) }
        catch (e: IOException) { close(); throw PrintHostException("$host hung up. Try again in a moment.") }
    }

    /**
     * Tells the printer to do something and looks at what it says to it: a refusal comes as an answer. Some firmware
     * answers nothing, or not that it refuses. False when there was no answer: only what the printer does tells then.
     */
    fun order(kind: String, command: String, fill: JSONObject.() -> Unit = {}): Boolean {
        open()
        val seq = synchronized(lock) { replies.clear(); (++orders).toString() }
        publish(JSONObject().put(kind, JSONObject().put("sequence_id", seq).put("command", command).apply(fill)))
        val end = System.currentTimeMillis() + 4000
        synchronized(lock) {
            while (true) {
                replies.firstOrNull { it.optString("command") == command && it.optString("sequence_id") == seq }?.let { r ->
                    val why = r.text("reason")
                    if (r.text("result").startsWith("fail", true)) throw PrintHostException(if (why.contains("verify", true)) LOCKED else "The printer refused that" + (if (why.isBlank() || why.startsWith("fail", true)) "." else ": $why"))
                    return true
                }
                val left = end - System.currentTimeMillis()
                if (left <= 0 || socket == null) break
                lock.wait(left)
            }
            if (locked(state)) throw PrintHostException(LOCKED)
            return false
        }
    }

    // ---------------- the reading side ----------------
    private fun listen(s: SSLSocket) {
        try {
            s.soTimeout = 5000
            val inp = DataInputStream(s.inputStream.buffered())
            var heard = System.currentTimeMillis()
            while (true) {
                val p = read(inp)
                val now = System.currentTimeMillis()
                if (p != null) { heard = now; take(s, p.first, p.second) }
                if (now - used > IDLE || now - heard > 90_000) break
                if (now - sent > 15_000) synchronized(lock) { write(s, 0xC0, ByteArray(0)) }
            }
            synchronized(lock) { runCatching { write(s, 0xE0, ByteArray(0)) } }
        } catch (_: Exception) {
        } finally {
            runCatching { s.close() }
            synchronized(lock) { if (socket === s) { socket = null; whole = false }; lock.notifyAll() }
        }
    }

    private fun take(s: SSLSocket, head: Int, body: ByteArray) {
        if (head shr 4 != 3 || body.size < 2) return   // only what is published says anything
        var at = 2 + (body[0].toInt() and 0xFF shl 8 or (body[1].toInt() and 0xFF))
        if (head shr 1 and 3 == 1 && at + 2 <= body.size) { val id = body.copyOfRange(at, at + 2); synchronized(lock) { write(s, 0x40, id) } }
        if (head shr 1 and 3 > 0) at += 2
        if (at >= body.size) return
        val o = runCatching { JSONObject(String(body, at, body.size - at, Charsets.UTF_8)) }.getOrNull() ?: return
        synchronized(lock) {
            for (kind in o.keys()) {
                val m = o.optJSONObject(kind) ?: continue
                if (kind == "print" && m.optString("command", "push_status") == "push_status") { merge(state, m); if (state.has("gcode_state")) whole = true }
                else { replies.add(m); while (replies.size > 30) replies.removeAt(0) }
            }
            lock.notifyAll()
        }
    }

    /** A packet: its first byte and what is in it. Null when none came for a while. */
    private fun read(inp: DataInputStream): Pair<Int, ByteArray>? {
        val head = try { inp.read() } catch (e: SocketTimeoutException) { return null }
        if (head < 0) throw IOException("closed")
        val end = System.currentTimeMillis() + 20_000
        fun <T> patient(ask: () -> T): T { while (true) try { return ask() } catch (e: SocketTimeoutException) { if (System.currentTimeMillis() > end) throw IOException("cut off") } }
        var size = 0; var shift = 0
        do { val b = patient { inp.read() }; if (b < 0 || shift > 21) throw IOException("closed"); size = size or (b and 0x7F shl shift); shift += 7 } while (b and 0x80 != 0)
        if (size > 4 shl 20) throw IOException("too long")
        val body = ByteArray(size); var at = 0
        while (at < size) { val n = patient { inp.read(body, at, size - at) }; if (n < 0) throw IOException("closed"); at += n }
        return head to body
    }

    private fun write(s: SSLSocket, head: Int, body: ByteArray) {
        val out = ByteArrayOutputStream(body.size + 5)
        out.write(head)
        var n = body.size
        do { val b = n and 0x7F; n = n shr 7; out.write(if (n > 0) b or 0x80 else b) } while (n > 0)
        out.write(body)
        s.outputStream.write(out.toByteArray()); s.outputStream.flush()
        sent = System.currentTimeMillis()
    }
    private fun ByteArrayOutputStream.short(n: Int) { write(n shr 8 and 0xFF); write(n and 0xFF) }
    private fun ByteArrayOutputStream.text(t: String) { val b = t.toByteArray(); short(b.size); write(b) }

    companion object {
        private const val KEEP = 60
        /** How long the line is held for the next question. */
        private const val IDLE = 30_000L
        private var orders = 100
        private val lines = HashMap<String, BambuLine>()

        fun to(host: String, code: String): BambuLine = synchronized(lines) { lines.getOrPut("$host $code") { BambuLine(host, code) } }

        const val CODE = "The printer refused the access code. It is on the printer's screen, in its network settings, and changes when it is renewed there."
        const val LOCKED = "The printer takes orders only from Bambu's own apps now. In its network settings, turn on LAN Only Mode and then Developer Mode."

        /** The printer wants orders signed by the maker's own programs: it says so by a flag, or by a complaint once it had one without. */
        fun locked(state: JSONObject): Boolean {
            val abilities = runCatching { java.lang.Long.parseUnsignedLong(state.text("fun").removePrefix("0x"), 16) }.getOrNull()
            if (abilities != null && abilities and 0x20000000L != 0L) return true
            val hms = state.optJSONArray("hms") ?: return false
            return (0 until hms.length()).any { i -> hms.optJSONObject(i)?.let { it.optLong("attr") == 0x05000500L && it.optLong("code") == 0x00010007L } == true }
        }

        fun unreachable(host: String, e: IOException) = when (e) {
            is java.net.UnknownHostException -> "Can't find \"$host\" on the network. Try the printer's IP address."
            is javax.net.ssl.SSLException -> "$host answers, but not as a Bambu Lab printer."
            else -> "Can't reach $host. Is the printer on, and is this phone on the same Wi-Fi?"
        }

        /**
         * Lays what has changed over what is known. Lists are given whole, but for those of filament boxes and their
         * places: there each entry goes by its "id", and one with nothing else to say has become empty.
         */
        internal fun merge(into: JSONObject, news: JSONObject) {
            for (k in news.keys()) {
                val n = news.get(k); val was = into.opt(k)
                if (n is JSONObject && was is JSONObject) merge(was, n)
                else if (n is JSONArray && was is JSONArray && byId(n) && byId(was)) {
                    for (i in 0 until n.length()) {
                        val one = n.getJSONObject(i)
                        val at = (0 until was.length()).firstOrNull { was.getJSONObject(it).optString("id") == one.optString("id") }
                        if (at == null) was.put(one) else if (one.keys().asSequence().all { it == "id" || it == "state" }) was.put(at, one) else merge(was.getJSONObject(at), one)
                    }
                } else into.put(k, n)
            }
        }
        private fun byId(a: JSONArray) = a.length() > 0 && (0 until a.length()).all { a.optJSONObject(it)?.has("id") == true }
    }
}
