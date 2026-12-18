package app.orcamobile

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A project as the list of projects shows it: a plate with its models, filaments, printer and settings, kept under a
 * name. [files] are the names of the model files it uses in the app's store of them: nothing a project uses is
 * cleared away.
 */
data class ProjectInfo(
    val id: String, val name: String, val created: Long, val modified: Long,
    val models: Int, val printer: String, val filaments: Int, val files: Set<String>,
) {
    /** "2 models", for the lists. */
    val modelsText: String get() = when (models) { 0 -> "Empty plate"; 1 -> "1 model"; else -> "$models models" }
}

/**
 * The projects kept on the phone, one small JSON file each beside its picture. A project holds the same texts the
 * app keeps for the plate in use (see [KEYS]): opening one puts them back, and from then on every change to the plate
 * is written to it. The model files themselves stay in the store all plates share.
 */
class ProjectStore(private val dir: File) {
    init { dir.mkdirs() }

    private fun file(id: String) = File(dir, "$id.json")
    fun picture(id: String) = File(dir, "$id.png")

    /** Every project that can be read, newest change first. */
    fun list(): List<ProjectInfo> =
        (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).mapNotNull { f -> runCatching { info(JSONObject(f.readText())) }.getOrNull() }
            .sortedByDescending { it.modified }

    private fun info(o: JSONObject) = ProjectInfo(
        o.getString("id"), o.getString("name"), o.optLong("created"), o.optLong("modified"), o.optInt("models"), o.optString("printer"),
        o.optInt("filaments", 1), o.optJSONArray("files").strings().toSet())

    /** What a project holds, by [KEYS]; null when it is gone or can't be read. */
    fun state(id: String): Map<String, String>? = runCatching {
        val s = JSONObject(file(id).readText()).getJSONObject("state")
        s.keys().asSequence().associateWith { s.getString(it) }
    }.getOrNull()

    /** Written beside the file it replaces and then put in its place, so a project is never left half written. */
    fun write(p: ProjectInfo, state: Map<String, String>) {
        val o = JSONObject().put("v", 1).put("id", p.id).put("name", p.name).put("created", p.created).put("modified", p.modified)
            .put("models", p.models).put("printer", p.printer).put("filaments", p.filaments).put("files", JSONArray(p.files.sorted()))
            .put("state", JSONObject().apply { for (k in KEYS) state[k]?.let { put(k, it) } })
        val tmp = File(dir, "${p.id}.json.tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(file(p.id))) { tmp.copyTo(file(p.id), overwrite = true); tmp.delete() }
    }

    /** The project's picture as PNG bytes; null takes it away (an empty plate has none). */
    fun setPicture(id: String, png: ByteArray?) {
        val f = picture(id)
        if (png == null) { f.delete(); return }
        val tmp = File(dir, "$id.png.tmp")
        tmp.writeBytes(png)
        if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
    }

    fun copyPicture(from: String, to: String) { picture(from).takeIf { it.exists() }?.copyTo(picture(to), overwrite = true) }

    fun delete(id: String) { file(id).delete(); picture(id).delete() }

    companion object {
        /**
         * What makes a plate, as the app keeps it between runs: the printer and its edits, the process and its edits,
         * the plate type, the filaments with their colours and edits, the purge volumes typed in, the models and
         * where the prime tower stands. How the printer is reached and what the calibration tests found belong to
         * the phone, not to a project.
         */
        val KEYS = listOf("vendor", "printer", "process", "ovr_printer", "ovr_print", "ovr_project", "slots", "flush_edits", "plate", "tower", "filament")

        /** The files a saved plate (the text under "plate") is made of, by name. */
        fun filesOf(plate: String?): Set<String> {
            val a = runCatching { JSONArray(plate ?: "[]") }.getOrNull() ?: return emptySet()
            val out = HashSet<String>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val paths = o.optJSONArray("paths").strings().ifEmpty { listOfNotNull(o.optString("path").takeIf { it.isNotEmpty() }) }
                for (p in paths) out.add(File(p).name)
            }
            return out
        }

        /** A name as a file name: what a phone, a computer and a share sheet all take. */
        fun fileName(name: String) = name.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim('.', ' ').take(80).ifEmpty { "project" }

        /** How long ago [then] was, in a few words. */
        fun ago(then: Long, now: Long = System.currentTimeMillis()): String {
            val min = (now - then) / 60_000
            return when {
                min < 1 -> "just now"
                min < 60 -> "$min min ago"
                min < 24 * 60 -> "${min / 60} h ago"
                min < 48 * 60 -> "yesterday"
                min < 30 * 24 * 60 -> "${min / (24 * 60)} days ago"
                else -> java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.ENGLISH).format(java.util.Date(then))
            }
        }
    }
}
