package app.orcamobile.net

import app.orcamobile.Backup
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/**
 * The files on a Bambu Lab printer's card: FTP over TLS from the first byte, on port 990. Each file goes over a
 * connection of its own, which has to carry on the TLS session of this one; a printer that can't have it secured gets the
 * file in the clear (the access code never is).
 */
internal class BambuFiles(private val host: String, code: String) : Closeable {
    private val control: SSLSocket = try { BambuKeys.open(host, 990) } catch (e: IOException) { throw PrintHostException(if (e is SSLException) BUSY else BambuLine.unreachable(host, e)) }
    private val lines = control.inputStream.bufferedReader(Charsets.UTF_8)
    private val open: Boolean = synchronized(clear) { host in clear }

    init {
        try {
            control.soTimeout = 15_000
            if (answer().first != 220) throw PrintHostException(BUSY)
            say("USER bblp")
            if (say("PASS $code").first != 230) throw PrintHostException(BambuLine.CODE, 401)
            BambuKeys.remember(host, BambuKeys.certificate(control))
            say("PBSZ 0"); say(if (open) "PROT C" else "PROT P"); say("TYPE I")
        } catch (e: Throwable) { close(); throw e }
    }

    override fun close() { runCatching { control.close() } }

    private fun answer(): Pair<Int, String> {
        while (true) {
            val l = lines.readLine() ?: throw IOException("closed")
            // "226-…" goes on, "226 …" ends
            if (l.length >= 3 && l.take(3).all { it.isDigit() } && l.getOrElse(3) { ' ' } == ' ') return l.take(3).toInt() to l.drop(4)
        }
    }
    private fun say(line: String): Pair<Int, String> {
        control.outputStream.write((line.replace("\r", "").replace("\n", "") + "\r\n").toByteArray()); control.outputStream.flush()
        return answer()
    }

    /** Opens the connection a file or a list goes over, for [command]. */
    private fun data(command: String, from: Long = 0): Socket {
        val (ok, where) = say("PASV")
        val n = Regex("(\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)").find(where)?.groupValues?.drop(1)?.map { it.toInt() }
        if (ok != 227 || n == null) throw IOException("no way in")
        val plain = SamePort()
        try {
            // the address in the answer is the printer's own idea of it; the port is what counts
            plain.connect(InetSocketAddress(host, n[4] * 256 + n[5]), 8000); plain.soTimeout = 30_000
            if (from > 0) say("REST $from")
            val (said, words) = say(command)
            if (said !in 100..199) throw when (said) {
                550 -> PrintHostException("The printer has no such file.", 404)
                521, 522, 534 -> PrintHostException(BUSY)
                452, 552, 553 -> PrintHostException("The printer couldn't save the file. Is its card in, and is there room on it?")
                else -> PrintHostException("The printer says: $words")
            }
            return if (open) plain else try { BambuKeys.secure(plain, host, 990) } catch (e: IOException) { throw Unsecured(e) }
        } catch (e: Throwable) { runCatching { plain.close() }; throw e }
    }

    /** Android looks a TLS session up by the port of the socket under it, and the one to carry on was made on the other connection's. */
    private class SamePort : Socket() { override fun getPort() = if (isConnected) 990 else super.getPort() }

    /** The printer didn't manage to secure the connection for a file. */
    private class Unsecured(e: IOException) : IOException(e)

    fun put(file: File, path: String, onProgress: (Float) -> Unit) {
        val total = file.length().coerceAtLeast(1); var sent = 0L
        try { data("STOR $path").use { d ->
            val out = d.outputStream; val buf = ByteArray(32 * 1024)
            file.inputStream().use { inp -> while (true) { val n = inp.read(buf); if (n < 0) break; out.write(buf, 0, n); sent += n; onProgress((sent.toFloat() / total).coerceAtMost(0.999f)) } }
            out.flush()
        } } catch (e: Unsecured) { throw e } catch (e: IOException) { throw refused(e) }
        onProgress(1f)
        // The bigger printers take half a minute to say that the file is saved, and some call a file that is there whole a broken one.
        control.soTimeout = 90_000
        val said = try { answer().first } catch (e: IOException) { 0 }
        control.soTimeout = 15_000
        if (said !in 200..299 && runCatching { size(path) }.getOrDefault(-1) != file.length()) throw IOException("not whole")
    }

    /** What became of a connection that broke: some printers secure it and only then find that they won't have it. */
    private fun refused(e: IOException): IOException = if (!open && runCatching { answer().first }.getOrDefault(0) == 522) Unsecured(e) else e

    fun size(path: String): Long = say("SIZE $path").let { (code, words) -> if (code == 213) words.trim().toLongOrNull() ?: -1 else -1 }
    fun delete(path: String) { if (say("DELE $path").first !in 200..299) throw PrintHostException("The printer didn't delete it. It may be printing this file.") }

    /** What is in [folder], which ends in "/". Nothing when there is no such folder. */
    fun list(folder: String): List<RemoteFile> {
        val text = try { data("LIST $folder").use { d -> d.inputStream.text() ?: throw PrintHostException("The printer's answer is too long.") } } catch (e: PrintHostException) { return emptyList() } catch (e: Unsecured) { throw e } catch (e: IOException) { throw refused(e) }
        if (answer().first == 522 && !open) throw Unsecured(IOException("not the same session"))
        return text.lines().mapNotNull { l ->
            // "-rw-r--r--    1 0        0         1234 Dec 22 10:15 a name.gcode.3mf"
            val p = l.trim().split(Regex("\\s+"), 9)
            if (p.size < 9 || !p[0].startsWith("-")) null else RemoteFile((folder + p[8]).trimStart('/'), p[4].toLongOrNull() ?: 0, date(p[5], p[6], p[7]), folder + p[8])
        }
    }

    /** [length] bytes of a file from [from] on, or as many as there are. The rest is not waited for: this ends what can be done here. */
    private fun part(path: String, from: Long, length: Int): ByteArray {
        val out = ByteArrayOutputStream()
        data("RETR $path", from).use { d ->
            val buf = ByteArray(16 * 1024)
            while (out.size() < length) { val n = try { d.inputStream.read(buf, 0, minOf(buf.size, length - out.size())) } catch (e: SSLException) { -1 }; if (n < 0) break; out.write(buf, 0, n) }
        }
        answer()   // that it was sent, or that it was cut short
        return out.toByteArray()
    }

    /** A package on the printer, of which only the few entries that are asked for are fetched: the G-code in it can be huge. */
    inner class Zip(private val path: String) {
        private inner class Entry(val at: Long, val packed: Long, val how: Int)
        private val entries = HashMap<String, Entry>()
        val names: Set<String> get() = entries.keys

        init {
            val size = size(path)
            if (size < 22) throw PrintHostException("The printer has no such file.", 404)
            val from = maxOf(0L, size - TAIL)
            val tail = ByteBuffer.wrap(part(path, from, TAIL)).order(ByteOrder.LITTLE_ENDIAN)
            val end = (tail.limit() - 22 downTo 0).firstOrNull { tail.getInt(it) == 0x06054b50 } ?: throw PrintHostException("The file on the printer isn't whole.")
            var length = tail.getInt(end + 12).toLong() and 0xFFFFFFFFL; var start = tail.getInt(end + 16).toLong() and 0xFFFFFFFFL
            // the long form of the same, which Orca writes
            (end - 1 downTo 0).firstOrNull { it + 56 <= tail.limit() && tail.getInt(it) == 0x06064b50 }?.let { length = tail.getLong(it + 40); start = tail.getLong(it + 48) }
            if (length !in 1..(4L shl 20) || start < 0) throw PrintHostException("The file on the printer isn't whole.")
            val dir = (if (start >= from) ByteBuffer.wrap(tail.array(), (start - from).toInt(), length.toInt()).slice() else ByteBuffer.wrap(part(path, start, length.toInt()))).order(ByteOrder.LITTLE_ENDIAN)
            var p = 0
            while (p + 46 <= dir.limit() && dir.getInt(p) == 0x02014b50) {
                val n = dir.getShort(p + 28).toInt() and 0xFFFF; val extra = dir.getShort(p + 30).toInt() and 0xFFFF; val note = dir.getShort(p + 32).toInt() and 0xFFFF
                val name = ByteArray(n).also { for (i in 0 until n) it[i] = dir.get(p + 46 + i) }.toString(Charsets.UTF_8)
                var packed = dir.getInt(p + 20).toLong() and 0xFFFFFFFFL; var at = dir.getInt(p + 42).toLong() and 0xFFFFFFFFL
                val plain = dir.getInt(p + 24).toLong() and 0xFFFFFFFFL
                var x = p + 46 + n; val stop = x + extra
                while (x + 4 <= stop) {
                    val id = dir.getShort(x).toInt() and 0xFFFF; val l = dir.getShort(x + 2).toInt() and 0xFFFF
                    if (id == 1) { var q = x + 4; if (plain == LONG) q += 8; if (packed == LONG) { packed = dir.getLong(q); q += 8 }; if (at == LONG) at = dir.getLong(q) }
                    x += 4 + l
                }
                entries[name] = Entry(at, packed, dir.getShort(p + 10).toInt())
                p += 46 + n + extra + note
            }
        }

        fun read(name: String): ByteArray? {
            val e = entries[name]?.takeIf { it.packed in 1..(8L shl 20) } ?: return null
            // the entry's own header is a little longer than its line in the list
            val raw = part(path, e.at, 30 + name.length + 512 + e.packed.toInt())
            val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            if (raw.size < 30 || b.getInt(0) != 0x04034b50) return null
            val at = 30 + (b.getShort(26).toInt() and 0xFFFF) + (b.getShort(28).toInt() and 0xFFFF)
            if (at + e.packed > raw.size) return null
            val body: InputStream = raw.inputStream(at, e.packed.toInt())
            return if (e.how == 0) body.readBytes() else Backup.atMost(InflaterInputStream(body, Inflater(true)), MOST_TEXT)
        }
    }

    companion object {
        private const val TAIL = 66_000
        private const val LONG = 0xFFFFFFFFL
        private const val BUSY = "The printer doesn't open its card right now. Try again in a moment; if it stays that way, restart the printer."
        /** Printers whose file connections can't be secured. */
        private val clear = HashSet<String>()

        /** Runs [work] on a printer's files; once more without securing them when that is what failed. */
        fun <T> with(host: String, code: String, work: (BambuFiles) -> T): T = try { BambuFiles(host, code).use(work) } catch (e: Unsecured) {
            synchronized(clear) { clear.add(host) }
            // in the clear only for as long as that works: one hiccup mustn't decide it for good
            try { BambuFiles(host, code).use(work) } catch (e2: Exception) { synchronized(clear) { clear.remove(host) }; throw if (e2 is IOException) PrintHostException(BUSY) else e2 }
        }

        /** The dates of a list have no year when they are recent. The printers' clocks go by UTC. */
        internal fun date(month: String, day: String, time: String): Double = runCatching {
            val utc = TimeZone.getTimeZone("UTC")
            if (':' !in time) return SimpleDateFormat("MMM d yyyy", Locale.US).apply { timeZone = utc }.parse("$month $day $time")!!.time / 1000.0
            val year = Calendar.getInstance(utc).get(Calendar.YEAR)
            fun at(y: Int) = SimpleDateFormat("MMM d yyyy HH:mm", Locale.US).apply { timeZone = utc }.parse("$month $day $y $time")!!.time
            (at(year).takeIf { it < System.currentTimeMillis() + 86_400_000 } ?: at(year - 1)) / 1000.0
        }.getOrDefault(0.0)
    }
}
