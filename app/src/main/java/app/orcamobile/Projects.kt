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
    val models: Int, val printer: String, val filaments: Int, val files: Set<String>, val plates: Int = 1,
    /** The folder it is kept in, as a path (see [Folders]); blank: none. A folder is there as long as a project is in it, or in a folder in it. */
    val folder: String = "",
) {
    /** "2 models", "5 models on 2 plates": for the lists. */
    val modelsText: String get() = ProjectStore.modelsText(models, plates)
}

/** Where projects are kept: "Kitchen/Hooks" is the folder Hooks in the folder Kitchen. A slash in a name itself is written "∕". */
object Folders {
    /** How deep they go: more isn't found again on a phone. */
    const val DEEPEST = 6

    fun name(path: String) = path.substringAfterLast('/')
    fun parent(path: String) = path.substringBeforeLast('/', "")
    fun join(parent: String, name: String) = if (parent.isEmpty()) name else if (name.isEmpty()) parent else "$parent/$name"
    fun depth(path: String) = if (path.isEmpty()) 0 else path.count { it == '/' } + 1
    /** Whether [path] is [folder] or in it, however deep. */
    fun within(path: String, folder: String) = folder.isEmpty() || path == folder || path.startsWith("$folder/")
    /** One name as it was typed. */
    fun typed(name: String) = name.replace('/', '∕').trim().take(60).trim()
    fun clean(path: String) = path.split('/').map { it.trim().take(60).trim() }.filter { it.isNotEmpty() }.take(DEEPEST).joinToString("/")
    fun label(path: String) = path.replace("/", " › ")
    /** Every folder that [paths] are in, those that only hold folders too; each is followed by what is in it. */
    fun all(paths: Collection<String>): List<String> =
        paths.flatMapTo(HashSet()) { p -> generateSequence(p) { parent(it) }.takeWhile { it.isNotEmpty() }.toList() }
            .sortedBy { p -> p.split('/').joinToString("\u0001") { it.lowercase() + "\u0002" + it } }
    /** Where a project's file says it is. Before 0.43 folders weren't in one another, and a slash was only a slash. */
    fun saved(o: JSONObject): String = o.optString("folder").let { if (o.optInt("v", 1) < 2) typed(it) else clean(it) }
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
        o.optInt("filaments", 1), o.optJSONArray("files").strings().toSet(), o.optInt("plates", 1).coerceAtLeast(1), Folders.saved(o))

    /** What a project holds, by [KEYS]; null when it is gone or can't be read. */
    fun state(id: String): Map<String, String>? = runCatching {
        val s = JSONObject(file(id).readText()).getJSONObject("state")
        s.keys().asSequence().associateWith { s.getString(it) }
    }.getOrNull()

    /** Written beside the file it replaces and then put in its place, so a project is never left half written. */
    fun write(p: ProjectInfo, state: Map<String, String>) {
        val tmp = File(dir, "${p.id}.json.tmp")
        tmp.writeText(text(p, state))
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
        /** A project as its file has it, on the phone and in a backup. */
        fun text(p: ProjectInfo, state: Map<String, String>): String = JSONObject().put("v", 2).put("id", p.id).put("name", p.name).put("created", p.created).put("modified", p.modified)
            .put("models", p.models).put("plates", p.plates).put("folder", p.folder).put("printer", p.printer).put("filaments", p.filaments).put("files", JSONArray(p.files.sorted()))
            .put("state", JSONObject().apply { for (k in KEYS) state[k]?.let { put(k, it) } }).toString()

        /**
         * What makes a plate, as the app keeps it between runs: the printer and its edits, the process and its edits,
         * the plate type, the filaments with their colours and edits, the purge volumes typed in, the models and
         * where the prime tower stands, and the other plates when there are several ("plates": the one on screen is
         * under "plate" and "tower", as when there was only one). How the printer is reached and what the
         * calibration tests found belong to the phone, not to a project.
         */
        val KEYS = listOf("vendor", "printer", "process", "ovr_printer", "ovr_print", "ovr_project", "slots", "flush_edits", "plate", "tower", "filament", "plates")

        /** The files a saved plate (the text under "plate") is made of, by name. */
        fun filesOf(plate: String?): Set<String> {
            val a = runCatching { JSONArray(plate ?: "[]") }.getOrNull() ?: return emptySet()
            val out = HashSet<String>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val paths = o.optJSONArray("paths").strings().ifEmpty { listOfNotNull(o.optString("path").takeIf { it.isNotEmpty() }) }
                for (p in paths) out.add(File(p).name)
                // the text and drawings on it have files of their own
                o.optJSONArray("shapes")?.let { sh -> for (k in 0 until sh.length()) sh.optJSONObject(k)?.let { one ->
                    (listOf(one.optString("file")) + one.optJSONObject("skin")?.optJSONArray("paths").strings() + listOf(one, one.optJSONObject("skin")).flatMap { h -> h?.optJSONArray("inks").let { a -> (0 until (a?.length() ?: 0)).map { a!!.optJSONObject(it)?.optString("file").orEmpty() } } }).forEach { if (it.isNotEmpty()) out.add(File(it).name) }
                } }
            }
            return out
        }

        /** The plates that are not on screen, out of the text under "plates": the models of each, as saved. */
        fun parkedPlates(plates: String?): List<String> {
            val list = runCatching { JSONObject(plates ?: return emptyList()).optJSONArray("list") }.getOrNull() ?: return emptyList()
            return (0 until list.length()).mapNotNull { i -> list.optJSONObject(i)?.optJSONArray("objects")?.toString() }
        }

        /** A saved state in which a preset of the user's bears its new name; null when it doesn't name that preset. */
        fun renamedPreset(state: Map<String, String>, type: String, from: String, to: String): Map<String, String>? {
            val out = HashMap(state)
            when (type) {
                "printer" -> if (state["printer"] == from) out["printer"] = to
                "filament" -> {
                    if (state["filament"] == from) out["filament"] = to
                    val a = runCatching { JSONArray(state["slots"] ?: "[]") }.getOrNull()
                    var found = false
                    if (a != null) for (i in 0 until a.length()) a.optJSONObject(i)?.let { if (it.optString("preset") == from) { it.put("preset", to); found = true } }
                    if (found) out["slots"] = a.toString()
                }
                else -> if (state["process"] == from) out["process"] = to
            }
            return out.takeIf { it != state }
        }

        /** How many plates a saved state has. */
        fun plateCount(state: Map<String, String>): Int =
            runCatching { JSONObject(state["plates"] ?: return 1).optJSONArray("list")?.length() }.getOrNull()?.coerceAtLeast(1) ?: 1

        /** How many models a saved state has, on all of its plates. */
        fun modelCount(state: Map<String, String>): Int =
            (listOf(state["plate"]) + parkedPlates(state["plates"])).sumOf { p -> runCatching { JSONArray(p ?: "[]").length() }.getOrDefault(0) }

        /** Every model file a saved state uses, on all of its plates. */
        fun filesOfState(state: Map<String, String>): Set<String> =
            filesOf(state["plate"]) + parkedPlates(state["plates"]).flatMap { filesOf(it) }

        fun modelsText(models: Int, plates: Int) = when {
            plates > 1 -> (if (models == 1) "1 model" else "$models models") + " on $plates plates"
            models == 0 -> "Empty plate"
            models == 1 -> "1 model"
            else -> "$models models"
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
