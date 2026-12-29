package app.orcamobile

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** How something in a backup stands to what is on this phone. */
enum class Kept { New, Same, Differs }

/** A project out of a backup: what the list shows of it, and what it holds. */
class BackupProject(val info: ProjectInfo, val state: Map<String, String>, val kept: Kept)

/** One of the user's presets out of a backup, as Orca's own preset file. */
class BackupPreset(val type: String, val name: String, val data: JSONObject, val kept: Kept)

/** What a backup is about to be made of. [plate]: the plate on screen is no project yet and goes in as one. */
class BackupPlan(val projects: Int, val presets: Int, val fonts: Int, val bytes: Long, val plate: String?, val connection: Boolean)

/** A backup that was opened, until the user has said what to take from it. */
class BackupOffer(
    val file: File, val made: Long, val version: String, val projects: List<BackupProject>, val presets: List<BackupPreset>, val fonts: List<String>,
    val host: JSONObject?, val settings: JSONObject,
    /** Projects and presets the file lists but that can't be read. */
    val broken: Int,
)

/** What came of bringing a backup in. [left]: what stayed out, each with the reason. */
class BackupReport(val projects: List<String>, val renamed: List<Pair<String, String>>, val presets: Int, val connection: Boolean, val left: List<Pair<String, String>>)

class BadBackup(message: String) : Exception(message)

/**
 * The backup file: a zip with a note about itself first ([NOTE]), the projects as the app keeps them, each beside its
 * picture, the model files they use, the fonts the user brought in, and their presets as Orca's own files. Nothing in
 * it is tied to the phone it was made on: files are found by their names.
 */
object Backup {
    const val NOTE = "orca-mobile-backup.json"
    private const val VERSION = 1
    /** The texts in a backup are small; a file that claims otherwise isn't one. */
    private const val TEXT_LIMIT = 64L * 1024 * 1024
    private val ID = Regex("p[a-z0-9]{1,24}")
    val TYPES = listOf("printer", "filament", "print")

    // ---------------- writing ----------------
    /** Puts a backup together, entry by entry. [onBytes] is told how much of the files has been written, and may throw to stop it. */
    class Writer(out: OutputStream, private val onBytes: (Long) -> Unit) : AutoCloseable {
        // Java hands packed bytes on 512 at a time, which is most of the work with a big model. The level is the quick one,
        // and the same from beginning to end: a change of it between two files damages the second (found the hard way).
        private val zip = object : ZipOutputStream(out.buffered(1 shl 16)) { init { buf = ByteArray(1 shl 16); setLevel(1) } }
        private val names = HashSet<String>()
        private var written = 0L

        fun text(name: String, text: String) {
            if (!names.add(name)) return
            zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
        }

        fun file(name: String, file: File) {
            if (!names.add(name)) return
            zip.putNextEntry(ZipEntry(name).apply { time = file.lastModified() })
            file.inputStream().use { copy(it, zip) { n -> written += n; onBytes(written) } }
            zip.closeEntry()
        }

        override fun close() = zip.close()
        val count: Int get() = names.size
    }

    /** Reads a backup through to its end: whether all [count] files in it are there and undamaged. */
    fun whole(from: InputStream, count: Int, onBytes: () -> Unit): Boolean {
        val buffer = ByteArray(1 shl 16)
        var n = 0
        try {
            ZipInputStream(from.buffered(1 shl 16)).use { z -> while (z.nextEntry != null) { while (z.read(buffer) >= 0) onBytes(); n++ } }
        } catch (e: ZipException) { return false } catch (e: java.io.EOFException) { return false }
        return n == count
    }

    fun note(made: Long, version: String, open: String?, host: JSONObject?, settings: JSONObject): String =
        JSONObject().put("app", "Orca Mobile").put("v", VERSION).put("made", made).put("version", version).put("settings", settings)
            .apply { if (open != null) put("open", open); if (host != null) put("host", host) }.toString(2)

    /** All of [from], or null when it is longer than [limit]: the size a zip states for an entry needn't be true. */
    fun atMost(from: InputStream, limit: Long): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = from.read(buffer)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > limit) return null
            out.write(buffer, 0, n)
        }
    }

    fun copy(from: InputStream, to: OutputStream, onBytes: (Int) -> Unit) {
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = from.read(buffer)
            if (n < 0) break
            to.write(buffer, 0, n); onBytes(n)
        }
    }

    // ---------------- reading ----------------
    /** Whether [from] starts like a backup: its note is the first thing in it. */
    fun startsLikeOne(from: InputStream): Boolean = runCatching { ZipInputStream(from).nextEntry?.name == NOTE }.getOrDefault(false)

    /** Reads what a backup holds. [project] and [preset] say how each thing in it stands to what is on this phone. */
    fun read(file: File, project: (ProjectInfo, Map<String, String>) -> Kept, preset: (String, String, JSONObject) -> Kept): BackupOffer {
        val zip = try { ZipFile(file) } catch (e: ZipException) {
            throw BadBackup(if (file.inputStream().use { startsLikeOne(it) }) "This backup isn't complete: its end is missing. Copy it over once more." else "This isn't a backup made with Orca Mobile.")
        }
        zip.use { z ->
            fun text(e: ZipEntry): String {
                if (e.size > TEXT_LIMIT) throw BadBackup("This backup can't be read.")
                return z.getInputStream(e).use { atMost(it, TEXT_LIMIT) }?.toString(Charsets.UTF_8) ?: throw BadBackup("This backup can't be read.")
            }
            val note = z.getEntry(NOTE)?.let { runCatching { JSONObject(text(it)) }.getOrNull() } ?: throw BadBackup("This isn't a backup made with Orca Mobile.")
            if (note.optInt("v") > VERSION) throw BadBackup("This backup was made with a newer version of Orca Mobile (${note.optString("version")}). Update the app on this phone first.")
            val projects = ArrayList<BackupProject>(); val presets = ArrayList<BackupPreset>(); val fonts = ArrayList<String>()
            var broken = 0
            for (e in z.entries()) {
                val parts = e.name.split('/')
                if (e.isDirectory || parts.any { it.isEmpty() || it == ".." }) continue
                val last = parts.last()
                when {
                    parts.size == 2 && parts[0] == "projects" && last.endsWith(".json") -> runCatching { readProject(JSONObject(text(e))) }.getOrNull()
                        ?.let { (info, state) -> projects.add(BackupProject(info, state, project(info, state))) } ?: broken++
                    parts.size == 3 && parts[0] == "presets" && parts[1] in TYPES && last.endsWith(".json") -> runCatching {
                        val o = JSONObject(text(e)); val name = o.optString("name").ifEmpty { last.removeSuffix(".json") }
                        BackupPreset(parts[1], name, o, preset(parts[1], name, o))
                    }.getOrNull()?.let { presets.add(it) } ?: broken++
                    parts.size == 2 && parts[0] == "fonts" -> fonts.add(last)
                }
            }
            return BackupOffer(file, note.optLong("made"), note.optString("version"), projects.sortedByDescending { it.info.modified }, presets.sortedBy { it.name.lowercase() }, fonts,
                note.optJSONObject("host"), note.optJSONObject("settings")?.apply { note.optString("open").takeIf { it.isNotEmpty() }?.let { put("open", it) } } ?: JSONObject(), broken)
        }
    }

    /** A project's file, checked: one the app would stumble over when it is opened is not let in. */
    private fun readProject(o: JSONObject): Pair<ProjectInfo, Map<String, String>> {
        val id = o.getString("id"); val name = o.getString("name").trim()
        require(ID.matches(id) && name.isNotEmpty())
        val s = o.getJSONObject("state")
        val state = ProjectStore.KEYS.filter { s.has(it) }.associateWith { s.getString(it) }
        for (plate in listOf(state["plate"] ?: "[]") + ProjectStore.parkedPlates(state["plates"])) JSONArray(plate).let { a ->
            for (i in 0 until a.length()) a.getJSONObject(i).let { m -> m.getString("name"); m.getString("path"); m.getDouble("x"); m.getDouble("y") }
        }
        return ProjectInfo(id, name, o.optLong("created"), o.optLong("modified"), ProjectStore.modelCount(state), o.optString("printer"), o.optInt("filaments", 1),
            ProjectStore.filesOfState(state), ProjectStore.plateCount(state), Folders.saved(o)) to state
    }

    /**
     * Takes the file [entry] out of a backup into [dir] under [name], or under another when a different file has that
     * one. Returns the name it has there; null when the backup doesn't hold it, or holds it damaged.
     */
    fun take(zip: ZipFile, entry: String, dir: File, name: String, onBytes: (Int) -> Unit): String? {
        val e = zip.getEntry(entry) ?: return null
        var to = name; var n = 2
        while (File(dir, to).exists()) {
            if (File(dir, to).length() == e.size && crc(File(dir, to)) == e.crc) return to
            to = "${name.substringBeforeLast('.')}_${n++}.${name.substringAfterLast('.', "")}".trimEnd('.')
        }
        val part = File(dir, "$to.part")
        try {
            var size = 0L
            try { part.outputStream().use { o -> zip.getInputStream(e).use { copy(it, o) { n -> size += n; if (size > e.size) throw ZipException("longer than stated"); onBytes(n) } } } } catch (_: ZipException) { return null }
            if (part.length() != e.size || crc(part) != e.crc) return null
            if (!part.renameTo(File(dir, to))) throw java.io.IOException("not written")
        } finally { part.delete() }
        return to
    }

    private fun crc(f: File): Long = CRC32().also { c -> f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; c.update(b, 0, n) } } }.value

    // ---------------- comparing, and moving between phones ----------------
    private val PATH_KEYS = setOf("path", "paths", "file")

    /** [state] with the files it names looked for where [place] says: given the key ("path", "file", "font") and the path as saved. */
    fun relocated(state: Map<String, String>, place: (String, String) -> String): Map<String, String> {
        fun walk(v: Any?, key: String): Any? = when (v) {
            is JSONObject -> JSONObject().also { o -> for (k in v.keys()) o.put(k, walk(v.get(k), k)) }
            is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(walk(v.get(i), key)) }
            is String -> if (v.isNotEmpty() && (key in PATH_KEYS || key == "font")) place(key, v) else v
            else -> v
        }
        return state.mapValues { (k, text) ->
            when (k) {
                "plate" -> walk(JSONArray(text), "").toString()
                "plates" -> walk(JSONObject(text), "").toString()
                else -> text
            }
        }
    }

    /** One text for everything that says the same, whatever the order of its keys and the way its numbers are written. */
    private fun canonical(v: Any?): String = when (v) {
        is JSONObject -> v.keys().asSequence().sorted().joinToString(",", "{", "}") { "$it:" + canonical(v.get(it)) }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonical(v.get(it)) }
        is Number -> v.toDouble().toString()
        else -> v.toString()
    }

    /** What a project holds as one text: two that are alike hold the same, wherever their files are kept. */
    fun print(state: Map<String, String>): String = runCatching {
        relocated(state) { _, p -> File(p).name }.toSortedMap().entries.joinToString("\n") { (k, t) ->
            k + "=" + when { t.startsWith("[") -> canonical(JSONArray(t)); t.startsWith("{") -> canonical(JSONObject(t)); else -> t }
        }
    }.getOrElse { state.toSortedMap().toString() }

    /** What Orca writes about a preset file itself: it says nothing about the settings in it. */
    private val LABELS = setOf("version", "from", "is_custom_defined", "instantiation", "setting_id", "base_id", "user_id", "updated_time")

    /** What a preset sets as one text, without [except]. */
    fun print(preset: JSONObject, except: Set<String>): String =
        preset.keys().asSequence().filter { it !in LABELS && it !in except }.sorted().joinToString("\n") { it + "=" + canonical(preset.get(it)) }
}
