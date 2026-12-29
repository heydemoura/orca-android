package app.orcamobile

import android.content.Intent
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Build
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.orcamobile.core.OrcaCore
import app.orcamobile.model.Gcode
import app.orcamobile.model.GcodeStats
import app.orcamobile.model.HeightRange
import app.orcamobile.model.LayerRecipe
import app.orcamobile.model.Mat3
import app.orcamobile.model.Mesh
import app.orcamobile.model.ART_SINK
import app.orcamobile.model.Art
import app.orcamobile.model.Ink
import app.orcamobile.model.MadeShape
import app.orcamobile.model.Skin
import app.orcamobile.model.Stance
import app.orcamobile.model.HeldPart
import app.orcamobile.model.PartHold
import app.orcamobile.model.ModelExtra
import app.orcamobile.model.ModelPart
import app.orcamobile.model.NO_TRIANGLES
import app.orcamobile.model.PlacedObject
import app.orcamobile.model.Span
import app.orcamobile.net.FilamentBox
import app.orcamobile.ui.grams
import app.orcamobile.net.HostConfig
import app.orcamobile.net.Bambu
import app.orcamobile.net.BambuJob
import app.orcamobile.net.BambuKeys
import app.orcamobile.net.HostType
import app.orcamobile.net.Need
import app.orcamobile.net.Printer
import app.orcamobile.net.Moonraker
import app.orcamobile.net.PrintHost
import app.orcamobile.net.Spool
import app.orcamobile.viewer.Camera
import app.orcamobile.viewer.SceneRenderer
import app.orcamobile.viewer.LiveMesh
import app.orcamobile.viewer.Toolpaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.roundToInt

data class PrinterModel(val vendor: String, val model: String, val name: String, val nozzles: List<String>, val presets: List<String>)
data class Bed(val w: Float, val d: Float, val h: Float, val originX: Float = 0f, val originY: Float = 0f,
    /** A belt that carries the print away: a model may be longer than it. */
    val endless: Boolean = false)

/** One filament loaded on the printer: an Orca preset, the colour of the spool, and the user's edits to the preset. */
class FilamentSlot(preset: String, color: Int, edits: Map<String, String> = emptyMap()) {
    var preset by mutableStateOf(preset)
    /** Opaque ARGB. */
    var color by mutableStateOf(color)
    val overrides = mutableStateMapOf<String, String>().apply { putAll(edits) }
}

/** The prime tower of a multi-filament plate: [x],[y] is its front-left corner in bed coordinates, the brim goes around it. */
data class Tower(val x: Float, val y: Float, val w: Float, val d: Float, val brim: Float, val h: Float) {
    /** minX, minY, maxX, maxY including the brim. */
    fun footprint() = floatArrayOf(x - brim, y - brim, x + w + brim, y + d + brim)
}

/**
 * One plate of a project. The plate on screen has its models in [AppState.objects]; every other one is parked as the
 * text it is saved as ([objects]: what the app keeps under "plate" for the one on screen) with where its prime tower
 * stands ([tower], "x,y"), and is read by the engine again when it is shown. [name] is blank until the user gives one.
 * [settings] is what it prints with in place of the project's settings ([KEYS]); a [locked] one keeps its layout.
 */
data class PlateTab(val id: Long, val name: String, val objects: String = "[]", val tower: String? = null,
                    val settings: Map<String, String> = emptyMap(), val locked: Boolean = false) {
    /** Nothing about it needs to be kept but its models. */
    val plain: Boolean get() = name.isBlank() && settings.isEmpty() && !locked

    private val list: List<JSONObject> by lazy { runCatching { JSONArray(objects).let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } }.getOrDefault(emptyList()) }
    /** How many models are parked on it. */
    val count: Int get() = list.size
    /** The model files it uses, by name. */
    val files: Set<String> by lazy { ProjectStore.filesOf(objects) }
    /** Where its models stand (minX, minY, maxX, maxY of each); null when that isn't known of every one. */
    val boxes: List<FloatArray>? by lazy {
        list.map { o -> o.optJSONArray("box")?.takeIf { it.length() == 4 && !o.optBoolean("place") }?.let { b -> FloatArray(4) { b.optDouble(it, 0.0).toFloat() } } ?: return@lazy null }
    }
    /** The filament slot (from 1) each of its models prints with. */
    val ownSlots: List<Int> by lazy { list.map { it.optInt("filament", 1) } }
    /** The filament slots (from 1) each of its models names: its own, its parts' and its painted colours'. */
    val slotsNamed: List<Set<Int>> by lazy {
        list.map { o ->
            fun ints(key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.optInt(it) } } ?: emptyList()
            // raised text and drawings, and the colours of one
            fun list(a: JSONArray?) = a?.let { (0 until it.length()).mapNotNull { k -> a.optJSONObject(k) } } ?: emptyList()
            val raised = list(o.optJSONArray("shapes")).filter { it.optString("kind") == "part" && it.optBoolean("use", true) }
            val named = (raised + raised.flatMap { list(it.optJSONArray("inks")) }).map { it.optJSONObject("config")?.optString("extruder")?.toIntOrNull() ?: 0 }
            (ints("parts") + ints("paint") + named + o.optInt("filament", 1)).filterTo(HashSet()) { it > 0 }
        }
    }

    companion object {
        const val BED = "curr_bed_type"; const val ORDER = "print_sequence"; const val SPIRAL = "spiral_mode"
        const val FIRST = "first_layer_print_sequence"; const val OTHERS = "other_layers_print_sequence"; const val OTHERS_COUNT = "other_layers_print_sequence_nums"
        const val NOZZLE_MODE = "filament_map_mode"; const val NOZZLES = "filament_map"; const val BY_HAND = "Manual"
        /** The settings a plate can have of its own: those the desktop's plate settings have too (PLATE_KEYS in orcacore.cpp). */
        val KEYS = listOf(BED, ORDER, SPIRAL, FIRST, OTHERS, OTHERS_COUNT, NOZZLE_MODE, NOZZLES)
        /** What a project or a file says a plate has of its own. */
        fun settingsIn(o: JSONObject?): Map<String, String> {
            if (o == null) return emptyMap()
            val m = KEYS.filter { o.optString(it).isNotEmpty() }.associateWith { o.optString(it) }
            // a 0 where an order belongs is how Orca writes that there is none
            return m - setOfNotNull(FIRST.takeIf { firstIn(m) == null }) - (if (othersIn(m).isEmpty()) setOf(OTHERS, OTHERS_COUNT) else emptySet()) -
                // the nozzles a file names only count where they were chosen: Orca writes down what it found by itself, too
                (if (nozzlesIn(m) == null) setOf(NOZZLE_MODE, NOZZLES) else emptySet())
        }

        /** The nozzle (from 1) of every filament, when they were chosen by hand. */
        fun nozzlesIn(m: Map<String, String>): List<Int>? = if (m[NOZZLE_MODE] != BY_HAND) null else numbers(m[NOZZLES]).takeIf { it.isNotEmpty() && it.all { n -> n > 0 } }

        private fun numbers(text: String?) = text?.split(',')?.mapNotNull { it.trim().toIntOrNull() } ?: emptyList()
        fun firstIn(m: Map<String, String>): List<Int>? = numbers(m[FIRST]).takeIf { it.isNotEmpty() && it.all { n -> n > 0 } }
        /** Orca keeps the ranges in one row of numbers: first layer, last layer, then every filament, and the same for the next one. */
        fun othersIn(m: Map<String, String>): List<LayerOrder> {
            val all = numbers(m[OTHERS]); val n = m[OTHERS_COUNT]?.toIntOrNull() ?: return emptyList()
            if (n < 1 || all.size % n != 0 || all.size / n < 3) return emptyList()
            return all.chunked(all.size / n).map { LayerOrder(it[0].coerceAtLeast(2), it[1], it.drop(2).filter { f -> f > 0 }) }
        }
        fun written(first: List<Int>?, others: List<LayerOrder>): Map<String, String?> = mapOf(
            FIRST to first?.joinToString(","),
            OTHERS to others.takeIf { it.isNotEmpty() }?.joinToString(",") { o -> (listOf(o.from, o.to.coerceAtLeast(o.from)) + o.order).joinToString(",") },
            OTHERS_COUNT to others.takeIf { it.isNotEmpty() }?.size?.toString())
        /** [order] with every one of [count] filaments in it once: those it doesn't name come last. */
        fun complete(order: List<Int>, count: Int) = order.filter { it in 1..count }.distinct().let { it + ((1..count) - it.toSet()) }
    }

    /** The order the filaments (from 1) are used in on the first layer, when it has one of its own. */
    val firstOrder: List<Int>? get() = firstIn(settings)
    /** The orders for the layers after it; where two ranges overlap, the later one counts. */
    val otherOrders: List<LayerOrder> get() = othersIn(settings)
    /** The nozzle (from 1) each filament prints with on a printer with two; null: Orca shares them out. */
    val nozzles: List<Int>? get() = nozzlesIn(settings)
    fun withNozzles(of: List<Int>?): Map<String, String> = settings - setOf(NOZZLE_MODE, NOZZLES) + (if (of.isNullOrEmpty()) emptyMap() else mapOf(NOZZLE_MODE to BY_HAND, NOZZLES to of.joinToString(",")))
    /** [settings] for a printer with [count] filaments: Orca wants every one of them in an order, and to have a nozzle. */
    fun settingsFor(count: Int): Map<String, String> = copy(settings = withNozzles(nozzles?.let { of -> List(count) { of.getOrElse(it) { 1 } } })).let { p ->
        p.withOrders(firstOrder?.let { complete(it, count) }, otherOrders.map { it.copy(order = complete(it.order, count)) })
    }
    fun withOrders(first: List<Int>?, others: List<LayerOrder>): Map<String, String> {
        val m = LinkedHashMap(settings)
        for ((k, v) in written(first, others)) if (v == null) m.remove(k) else m[k] = v
        return m
    }
}

/** The filaments (from 1) in the order they are used on the layers [from]..[to], counted from 1; [LAST] stands for the top of the print, as in Orca. */
data class LayerOrder(val from: Int, val to: Int, val order: List<Int>) { companion object { const val LAST = Int.MAX_VALUE - 1 } }

/** One plate sliced, kept until the plate or a setting changes: its G-code file and what Orca said about it. */
class PlateResult(val file: File, val stats: GcodeStats, val usage: List<FilamentUse>, val toolChanges: Int, val warnings: List<String>) {
    /** Where the file was sent, as the preview says it; null while it is only here. */
    var sent by mutableStateOf<String?>(null)
}

/** Every plate being sliced one after the other, or sent: the [at]-th (from 1) of [of], called [name]. */
class Batch(val at: Int, val of: Int, val name: String)

/** What one filament slot uses in a sliced plate: all of it, and the volume that went into the prime tower and into purging. */
data class FilamentUse(val slot: Int, val grams: Double, val meters: Double, val mm3: Double, val towerMm3: Double, val flushMm3: Double,
                       /** The nozzle (from 1) it was printed with, on a printer with two; else 0. */ val nozzle: Int = 0) {
    val used get() = grams > 0.0 || meters > 0.0
    /** Grams that don't end up in the models. */
    val wasteGrams get() = if (mm3 > 0.0) grams * ((towerMm3 + flushMm3) / mm3).coerceIn(0.0, 1.0) else 0.0
}

/** The cut being set up on model [of]; [at] null is the middle. */
class CutPose(val of: Long) {
    var axis by mutableIntStateOf(2)
    var at by mutableStateOf<Float?>(null)
    var tilt by mutableFloatStateOf(0f)
    var turn by mutableFloatStateOf(0f)
    var keepLow by mutableStateOf(true)
    var keepHigh by mutableStateOf(true)
    var flip by mutableStateOf(false)
}

/** What a printer preset can say about how the printer is reached: never part of what is shared. */
private val SECRET_KEYS = setOf("printhost_apikey", "printhost_password")
private val CONNECTION_KEYS = SECRET_KEYS + setOf("print_host", "print_host_webui", "printhost_cafile", "printhost_user", "printhost_port")

enum class Screen { Plate, Preview, Device, Assembly }
/** The orders the list of projects can be in. */
enum class ProjectSort(val label: String) { Changed("Last changed"), Name("Name"), Created("Newest"), Printer("Printer") }

/**
 * One of the user's presets, saved here or brought in: of what [type], what it is built on ([parent]; blank: nothing, it was
 * made from scratch), and the [printers] it names as those it was made for. [known]: what it is built on is there.
 */
data class OwnPreset(val type: String, val name: String, val parent: String, val vendor: String, val known: Boolean,
                     val printers: List<String>, val settings: Int, val changed: Long)

enum class Sheet { None, Plates, Presets, Printer, Filament, Process, Object, ModelSettings, Shape, Art, Connection, Setup, Calibration, Projects, Backup, About, Sliced }
/** A refusal from Orca's checks. [kind] "mixed_temps" is the one the app can lift on request; "reach" is something its nozzle can't get to. */
/** [title] where the dialog should not say that Orca refused the plate: a job that was cut short, for one. */
class SliceProblem(val message: String, val kind: String, val title: String? = null)

/**
 * What taking the printer's spools would do to one filament of the plate. [place] is the printer's place and the
 * plate's slot alike. [kind]: "kept" (the slot's preset is that material already), "picked" ([preset] is another
 * one), "none" (nothing prints that material here) or "empty" (no spool there). [have] is the slot's own material.
 */
class SpoolPlan(val place: Int, val spool: Spool?, val preset: String, val kind: String, val have: String)

/** The spools a printer holds and what using them on the plate would come to, until the user has decided. */
class SpoolOffer(val box: FilamentBox, val plan: List<SpoolPlan>)

/** A printer preset of the user's own. [vendor] is whose profiles it is built on, empty for one made from scratch. */
data class UserPrinter(val name: String, val parent: String, val vendor: String)
/** A preset that came in from a file; [vendor] is whose presets it is built on (empty: any printer's). */
data class ImportedPreset(val type: String, val name: String, val vendor: String)
/** What an import of preset files did: what came in, and what didn't with the reason for each. */
class ImportReport(val imported: List<ImportedPreset>, val skipped: List<Pair<String, String>>)

/**
 * What the models of a file bring along besides their shapes: [settings] of them have settings of their own (theirs
 * or their parts'), there are [modifiers] modifiers and [others] other volumes that aren't printed (negative parts,
 * support blockers and enforcers, seam shapes), [ranges] of them have height ranges and [drawn] layer heights drawn by hand. All of that comes with the
 * models, except the layer heights of [profiles] of them: they can't be used when several models are read as one.
 */
data class FileOwn(val settings: Int = 0, val modifiers: Int = 0, val others: Int = 0, val ranges: Int = 0, val profiles: Int = 0, val drawn: Int = 0) {
    val any: Boolean get() = settings + modifiers + others + ranges + drawn > 0

    /** What came along, in words: "settings of its own, 2 modifiers and a height range". [models]: how many models the file put on the plate. */
    fun words(models: Int): String {
        fun n(count: Int, one: String, many: String) = if (count == 1) one else "$count $many"
        val list = listOfNotNull(
            if (settings == 0) null else if (models == 1) "settings of its own" else if (settings == 1) "settings of its own on 1 model" else "settings of their own on $settings models",
            if (modifiers > 0) n(modifiers, "a modifier", "modifiers") else null,
            if (others > 0) n(others, "a cut-out or support shape", "cut-outs or support shapes") else null,
            if (ranges == 0) null else if (models == 1) "height ranges" else n(ranges, "height ranges on 1 model", "models with height ranges"),
            if (drawn == 0) null else if (models == 1) "layer heights drawn by hand" else n(drawn, "layer heights drawn by hand on 1 model", "models with layer heights drawn by hand"))
        return if (list.size < 2) list.joinToString("") else list.dropLast(1).joinToString(", ") + " and " + list.last()
    }
}

/** Where settings of a model's own sit: on the model itself, on one of its parts, modifiers or height ranges (by their place in its lists). */
sealed interface OwnTarget {
    data object Model : OwnTarget
    data class Part(val index: Int) : OwnTarget
    data class Extra(val index: Int) : OwnTarget
    data class Range(val index: Int) : OwnTarget
}

/**
 * One preset a 3MF project was saved with and what stands in for it on the printer in use: [name] is the project's,
 * [preset] the one here, [kind] how near that comes ("same": the project's own or the one it was built on, "kin": its
 * namesake for this printer, "near": the closest there is, "none": nothing nearer than what is in use), [edits] what
 * the project's author had changed, to go on top of [preset].
 */
class ProjectPart(val name: String, val preset: String, val kind: String, val edits: Map<String, String>)
/** A filament of a project: [slot] is where it sits on this plate, [type] and [color] what the project printed it with. */
class ProjectFilament(val slot: Int, val type: String, val color: Int, val part: ProjectPart) {
    /** Said when the project prints it in a material this printer has no preset for: nothing can stand in then. */
    val noPreset get() = if (part.kind == "none" && type.isNotBlank()) "Filament ${slot + 1} is $type in the project. No $type preset suits this printer, so its material stays as it is." else null
}
/**
 * The settings a 3MF project was saved with, worked out for the printer in use (see projectPlan in orcacore.cpp).
 * [colours]: the file comes in several colours, so the slots take the project's. [bedType]: the build plate it asks
 * for, when that is another than the one in use and the printer is of the same model. What stays behind:
 * [leftGcode] custom G-code the author changed, [leftUnknown] settings this Orca doesn't have, [leftPrinter] settings
 * of the printer. [own] is what its models brought along of their own, over [models] models.
 */
class ProjectOffer(
    val file: String, val madeFor: String, val sameModel: Boolean, val nozzle: Double, val ownNozzle: Double,
    val process: ProjectPart, val filaments: List<ProjectFilament>, val colours: Boolean, val bedType: String?,
    val leftGcode: Int, val leftUnknown: Int, val leftPrinter: Int, val own: FileOwn, val models: Int,
)

enum class ObjectTab(val label: String) { Move("Move"), Rotate("Rotate"), Scale("Scale"), Cut("Cut"), Layers("Layers"), Filament("Filament") }

/** What is set on a shape made in the app, in the order it is made: what it is, how big, where, and which way it is turned. */
enum class ShapeTab(val label: String) { Form("Form"), Size("Size"), Place("Place"), Turn("Turn") }

/** What text or a drawing is to be: raised on a model, cut into it, or a model of its own. */
enum class ArtUse(val label: String, val kind: String) { Raised("Raised", "part"), Engraved("Engraved", "negative"), Alone("On its own", "") }

/**
 * Text or a drawing as the sheet for it has it. [on]: the model it goes on, if any; [edit]: which of that model's shapes
 * it changes, or -1 for a new one. A drawing has its [svg] file and no text. [height] and [depth] are in mm.
 */
data class ArtDraft(
    val on: Long?, val use: ArtUse, val text: String = "", val svg: File? = null, val name: String = "", val font: String = "", val gap: Float = 0f,
    val align: Int = 1, val bold: Boolean = false, val height: Float = 10f, val depth: Float = 1f, val edit: Int = -1, val wrap: Boolean = false,
    /** The colours of a drawing in several, whether each is to have a filament of its own, and those that are left out. */
    val inks: List<Int> = emptyList(), val coloured: Boolean = false, val leave: Set<Int> = emptySet(),
)

/** How many of the backups it made by itself the app keeps. */
const val AUTO_KEPT = 5

/** A project from the desktop that was opened while there are models here: beside them or in their place is for the person to say. */
class ProjectFile(val file: File, val name: String)

/** A drawing in several colours that was opened to become a model: in one piece or in its colours is for the person to say. */
class DrawingOffer(val file: File, val name: String, val inks: List<Int>)

/** Text or a drawing that is made and waits for a tap on the model that says where it goes; [index]: the one that moves there, or -1. */
class ArtToPlace(val on: Long, val art: Art, val kind: String, val height: Float, val depth: Float, val index: Int = -1)

/** A font on the phone, or one the person brought in. */
class Font(val path: String, val name: String)

/**
 * A cut being set up in the object sheet: the plane the 3D view shows. [pos] is measured from the low side of the object, in
 * the middle of it. With [near] the camera closes in on it. [tilt] leans the plane, in degrees, about a line across the
 * cut face; [turn] is where that line points: 0 along the first axis after the cut axis, 90 along the second.
 */
data class CutPlan(val axis: Int, val pos: Float, val near: Boolean = false, val tilt: Float = 0f, val turn: Float = 0f) {
    /** The two directions of the cut face and the one square to it, in rows. Level, they are the axes themselves. */
    val frame: DoubleArray by lazy {
        val f = DoubleArray(9); for (i in 0..2) f[i * 3 + (axis + 1 + i) % 3] = 1.0
        if (tilt != 0f) {
            val a = Math.toRadians(tilt.toDouble()); val b = Math.toRadians(turn.toDouble())
            val k = DoubleArray(3) { cos(b) * f[it] + sin(b) * f[3 + it] }
            for (r in 0..2) {
                val v = DoubleArray(3) { f[r * 3 + it] }
                val along = k[0] * v[0] + k[1] * v[1] + k[2] * v[2]
                for (i in 0..2) f[r * 3 + i] = v[i] * cos(a) + (k[(i + 1) % 3] * v[(i + 2) % 3] - k[(i + 2) % 3] * v[(i + 1) % 3]) * sin(a) + k[i] * along * (1 - cos(a))
            }
        }
        f
    }

    /** The place on [o] the plane goes through whatever its tilt, from the middle of the model. */
    fun pivot(o: PlacedObject) = DoubleArray(3) { if (it == axis) (o.rb[it] + pos).toDouble() else (o.rb[it] + o.rb[it + 3]) / 2.0 }

    /** How far from the middle of the model [o] the plane is, square to it. */
    fun level(o: PlacedObject): Double { val p = pivot(o); return frame[6] * p[0] + frame[7] * p[1] + frame[8] * p[2] }

    /** On which sides of the cut some of [shape], a shape on [o], is: the low one, the high one. [more]: how far each piece reaches into the other. */
    fun sides(o: PlacedObject, shape: MadeShape, more: Float = 0f): Pair<Boolean, Boolean> {
        val at = shape.looks.place(o.xf); val half = shape.looks.reach(o.xf)
        val far = (0..2).sumOf { frame[6 + it] * at[it] } - level(o); val wide = (0..2).sumOf { abs(frame[6 + it]) * half[it] } + more
        return (far < wide) to (far > -wide)
    }

    /** Places on the cut face of the one mean something on that of the other. */
    fun faces(c: CutPlan) = axis == c.axis && tilt == c.tilt && turn == c.turn
}

/** How the two pieces of a cut find each other: pegs on one and holes in the other, holes in both and loose dowels, pegs that click in, or a tongue that slides into a slot. */
enum class JointKind(val label: String, val id: String) { Pegs("Pegs", "plug"), Dowels("Dowels", "dowel"), Snaps("Snaps", "snap"), Dovetail("Dovetail", "dovetail") }
enum class JointShape(val label: String, val id: String, val sides: Int) { Round("Round", "round", 48), Square("Square", "square", 4), Hexagon("Hexagon", "hexagon", 6) }

/**
 * The connectors asked for on a cut. [size] is their width across the flats, [depth] how far they go into a piece, [gap] the
 * room on every side of them. Dovetails lie side by side, [size] wide at the cut face, [shift] mm from being in the middle of it; they
 * run along the second direction of the face, or the first with [across], and get narrower on the way by [narrow] degrees on either
 * side (less than 0: wider). [own]: where the person put them (u, v of the cut face), or null to have [count] placed.
 */
data class JointPlan(
    val kind: JointKind, val size: Float, val depth: Float, val shape: JointShape = JointShape.Round, val taper: Boolean = false,
    val gap: Float = 0.15f, val count: Int = 2, val own: List<Pair<Float, Float>>? = null,
    val across: Boolean = false, val shift: Float = 0f, val narrow: Float = 0f,
    /** Size and depth are the app's own first guess, which may be made smaller until there is room. */
    val guess: Boolean = false,
)

/** What the engine found for a [plan] on a [cut]: where the connectors go, which of them fit there, and the outline of the cut face. */
class JointSpots(val of: Long, val cut: CutPlan, val plan: JointPlan, val at: List<Pair<Float, Float>>, val fits: List<Boolean>, val face: List<FloatArray>) {
    /** Half as wide as the tongue of a dovetail is at its top. */
    private val flare get() = plan.size / 2 + plan.depth / sqrt(3f)

    /** The outline of connector [i] on the cut face, as u, v pairs; of a dovetail, how much of the face it takes at its widest. */
    fun outline(i: Int): FloatArray {
        if (plan.kind == JointKind.Dovetail) {
            val along = if (plan.across) 0 else 1
            val a = face.minOfOrNull { r -> (along until r.size step 2).minOf { r[it] } } ?: 0f
            val b = face.maxOfOrNull { r -> (along until r.size step 2).maxOf { r[it] } } ?: 0f
            val c = if (plan.across) at[i].second else at[i].first
            val slope = tan(plan.narrow * PI.toFloat() / 180) * (b - a) / 2
            val p = max(0f, flare + slope); val q = max(0f, flare - slope)
            return if (plan.across) floatArrayOf(a, c - p, b, c - q, b, c + q, a, c + p) else floatArrayOf(c - p, a, c + p, a, c + q, b, c - q, b)
        }
        val n = if (plan.kind == JointKind.Snaps) 48 else plan.shape.sides
        val r = plan.size / 2 / cos(PI / n)
        return FloatArray(n * 2) { k -> val a = 2 * PI * (k / 2 + 0.5) / n; (if (k % 2 == 0) at[i].first + r * cos(a) else at[i].second + r * sin(a)).toFloat() }
    }
}

/** What can be painted on a model, in the engine's order. */
enum class PaintKind(val label: String) { Colour("Colour"), Supports("Supports"), Seam("Seam"), Fuzzy("Fuzzy skin") }
enum class PaintTool(val label: String) { Brush("Brush"), Fill("Fill"), Height("Height") }

/**
 * A look inside a model: cut across the direction [nx], [ny], [nz] (towards who looks at it, on the plate), with
 * the part of it nearer than [depth] away: 0 is where the model begins on that side, 1 where it ends.
 */
data class PaintSection(val nx: Float, val ny: Float, val nz: Float, val depth: Float)

/** A model being painted, as the paint screen shows it. The paint itself is in the engine until it is saved. */
class PaintSession(val objectId: Long, kind: PaintKind, colour: Int) {
    var kind by mutableStateOf(kind)
    var tool by mutableStateOf(PaintTool.Brush)
    /**
     * What the finger leaves, for each kind: 0 rubs out. For colours it is a filament slot + 1; for supports and
     * the seam 1 puts them there and 2 keeps them away; for fuzzy skin it is 1.
     */
    val marks = mutableStateListOf(colour, 1, 1, 1)
    val mark: Int get() = marks[kind.ordinal]
    /** Brush radius in mm on the model. */
    var radius by mutableStateOf(2f)
    /** The brush is a flat disc, which stays on what faces the finger, instead of a ball that goes round edges. */
    var flat by mutableStateOf(false)
    /** The height tool paints between these two heights above the plate, in mm. */
    var from by mutableStateOf(0f)
    var to by mutableStateOf(0f)
    /** The model is cut open to paint inside it; null while it is whole. */
    var section by mutableStateOf<PaintSection?>(null)
    /** How sharp an edge stops a fill, in degrees; 90 = none does. */
    var angle by mutableStateOf(30f)
    /** How much of the screen the tools cover from below (0..1): the model is shown in what they leave. */
    var cover by mutableStateOf(0.4f)
    /** One finger turns the view even when it lands on the model. */
    var moveView by mutableStateOf(false)
    var undo by mutableStateOf(0)
    var redo by mutableStateOf(0)
    /** Something was painted or rubbed out since the model was opened. */
    var changed by mutableStateOf(false)
    /** Which kinds have something painted, by [PaintKind.ordinal]. */
    var has by mutableStateOf(List(PaintKind.entries.size) { false })
    var triangles by mutableStateOf(0)
    /** The model as the engine last drew it; null until the first picture is in. */
    var mesh by mutableStateOf<LiveMesh?>(null)
    /** Goes up with every new picture, so the view redraws even when it is drawn into the same buffer. */
    var frame by mutableStateOf(0)
}

class AppState(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("orca", Context.MODE_PRIVATE)
    private val dataDir = File(app.filesDir, "orca").apply { mkdirs() }
    private val modelsDir = File(app.filesDir, "models").apply { mkdirs() }
    private val outDir = File(app.cacheDir, "gcode").apply { mkdirs() }

    /**
     * Every call into libslic3r runs on this one thread. Desktop Orca slices on a 4 MB-stack thread; coroutine
     * pool threads only get ~1 MB, which deep geometry recursion can overflow.
     */
    private val engine = Executors.newSingleThreadExecutor { r -> Thread(null, r, "orca-engine", 32L * 1024 * 1024) }.asCoroutineDispatcher()

    var coreStatus by mutableStateOf("Loading the Orca engine…")
    var coreReady by mutableStateOf(false)
    var screen by mutableStateOf(Screen.Plate)
    var sheet by mutableStateOf(Sheet.None)
    var toast by mutableStateOf<String?>(null)
    /** The message that [toast] is while it has an "Undo" beside it, and what that does. */
    var toastUndo: Pair<String, () -> Unit>? = null

    // presets
    var vendors = mutableStateListOf<String>()
    var printerVendor by mutableStateOf(prefs.getString("vendor", "") ?: "")
    var printerPreset by mutableStateOf(prefs.getString("printer", "") ?: "")
    var processPreset by mutableStateOf(prefs.getString("process", "") ?: "")
    var filaments = mutableStateListOf<String>()
    var processes = mutableStateListOf<String>()
    /** The presets among [filaments] and [processes] that are the user's own: saved here, or brought in from the desktop. */
    var ownFilaments by mutableStateOf<Set<String>>(emptySet())
        private set
    var ownProcesses by mutableStateOf<Set<String>>(emptySet())
        private set
    /** The printer preset in use is one of the user's own, built on [printerParent]. */
    var printerOwn by mutableStateOf(false)
        private set
    var printerParent by mutableStateOf("")
        private set
    /** Goes up whenever what a preset holds may have changed under the same name, so open editors read it again. */
    var presetRev by mutableStateOf(0)
        private set
    /** What the last import of preset files did, until it has been read. */
    var importReport by mutableStateOf<ImportReport?>(null)
    /** The settings of the project just opened, until the user has said whether to use them. */
    var projectOffer by mutableStateOf<ProjectOffer?>(null)

    /** The filaments loaded on the printer, in slot order. Never empty. Objects point at a slot by index. */
    val slots = mutableStateListOf<FilamentSlot>()
    /** The slot the filament sheet is showing and editing. */
    var activeSlot by mutableStateOf(0)
    val filamentPreset: String get() = slots.getOrNull(activeSlot)?.preset ?: ""

    /** The build volume in use: the printer profile's, unless the user edited the bed size. */
    var bed by mutableStateOf(Bed(220f, 220f, 250f))
    private var presetBed = Bed(220f, 220f, 250f)

    /** User edits on top of the selected presets, by preset type. "filament" is the slot being edited. Persisted. */
    inner class Overrides {
        val fixed = mapOf(
            "printer" to mutableStateMapOf<String, String>(),
            "print" to mutableStateMapOf<String, String>(),
            "project" to mutableStateMapOf<String, String>(),
        )
        operator fun get(type: String): SnapshotStateMap<String, String>? = if (type == "filament") slots.getOrNull(activeSlot)?.overrides else fixed[type]
    }
    val overrides = Overrides()

    /** Build plate the printer profile defaults to (Orca's `curr_bed_type` names, e.g. "Textured PEI Plate"). */
    var defaultBedType by mutableStateOf("High Temp Plate")
    /** True when the printer has per-plate bed temperatures worth choosing between. */
    var multiBed by mutableStateOf(false)
    var isBbl by mutableStateOf(false)
    /** The model the printer's profile is for, with its maker: "Bambu Lab P1S". */
    var printerModel by mutableStateOf("")
    /** Nozzles (tools) of the printer profile, and whether several filaments share one of them. */
    var nozzles by mutableStateOf(1)
    var sharedNozzle by mutableStateOf(true)
    /** What the Orca profile says the printer talks (`host_type`) and its firmware flavour. */
    var profileHostType by mutableStateOf("")
    var gcodeFlavor by mutableStateOf("")
    val bedType: String get() = overrides["project"]!!["curr_bed_type"] ?: defaultBedType

    // plate
    val objects = mutableStateListOf<PlacedObject>()
    var selectedId by mutableStateOf<Long?>(null)
    var objectTab by mutableStateOf(ObjectTab.Move)
    /** When on, the next tap on the selected model lays the tapped face on the bed. */
    var layFlatMode by mutableStateOf(false)
    var artDraft by mutableStateOf<ArtDraft?>(null)
    var artToPlace by mutableStateOf<ArtToPlace?>(null)
    /** The cut plane to show on the selected object while the cut tool is open. */
    var cutPlan by mutableStateOf<CutPlan?>(null)
    /** Where the cut tool stands while it is open, see [CutPose]. */
    var cutPose: CutPose? = null
    var jointPlan by mutableStateOf<JointPlan?>(null)
    var jointSpots by mutableStateOf<JointSpots?>(null)
    /** Where the sheet of the selected model's own settings opens: on the model, or straight at one of its parts, modifiers or ranges. */
    var ownStart by mutableStateOf<OwnTarget>(OwnTarget.Model)
        private set
    /** The shape made in the app that is being sized and placed while its sheet is open: its place among the selected model's extras. */
    var shapeIndex by mutableStateOf(-1)
        private set
    var shapeTab by mutableStateOf(ShapeTab.Size)
    /** Whether a finger on the shape moves it up and down; otherwise it slides it over the plate. */
    var shapeLifts by mutableStateOf(false)
    /** What the filament tool is pointing at on the selected model, lit up in the 3D view: a part, or a painted colour. */
    var focusPart by mutableStateOf<Int?>(null)
    var focusPaint by mutableStateOf<Int?>(null)
    /** The model being painted on, while the paint screen is open. */
    var paint by mutableStateOf<PaintSession?>(null)
        private set
    /** Several files picked at once, waiting for the answer to "separate models, or the parts of one?". */
    var pendingFiles by mutableStateOf<List<Uri>>(emptyList())
    var pendingProject by mutableStateOf<ProjectFile?>(null)
    /** A drawing that comes in several colours, while the app asks what to make of it. */
    var pendingDrawing by mutableStateOf<DrawingOffer?>(null)
    /** Where the prime tower goes, or null when this plate prints none. */
    var tower by mutableStateOf<Tower?>(null)
    /** The plates of the project, in their order; never empty. The one at [plateAt] is on screen, the others are parked. */
    val plates = mutableStateListOf<PlateTab>()
    /** The plates beside the one on screen, by [PlateTab.id], as far as they are read: see [loadAround]. */
    val around = mutableStateMapOf<Long, Around>()
    var plateAt by mutableStateOf(0)
        private set
    private var nextPlateId = 1L
    /** The plate the G-code at hand was sliced from, while nothing has changed since; null when it is a test's, a file's or out of date. */
    private var resultPlate: Long? = null
    /** The plates sliced since they or the settings last changed, by [PlateTab.id]. The one at hand (in the preview) is one of them. */
    val results = mutableStateMapOf<Long, PlateResult>()
    /** All plates are being sliced ([sliceAll]): which one it is at. */
    var slicingAll by mutableStateOf<Batch?>(null)
        private set
    private var stopAll = false
    /** The sliced plates are being sent ([sendAll]): which one it is at. */
    var sendingAll by mutableStateOf<Batch?>(null)
        private set
    /** Why Orca wouldn't slice a plate when all of them were asked for, by [PlateTab.id]. */
    val refusals = mutableStateMapOf<Long, String>()
    /** The prime tower was tapped: the plate toolbar is about it until something else is. */
    var towerSelected by mutableStateOf(false)
    /** Purge volume in mm³ for every filament pair (row = from, column = to), as Orca works it out from the colours. */
    var flush by mutableStateOf<List<Float>>(emptyList())
    /** Slots something prints with according to Orca: the models' own, and those the settings give to supports or to a kind of line. */
    var settingSlots by mutableStateOf<Set<Int>>(emptySet())
    /** Purge volumes the user typed over Orca's own, by [flushKey]. */
    val flushEdits = mutableStateMapOf<Int, Float>()
    /** Which page of the process sheet to open on ("supports", "fuzzy", "multi"), or null for its front page. */
    var processPage by mutableStateOf<String?>(null)
    var busy by mutableStateOf<String?>(null)
    private var nextId = 1L
    private var infoJob: Job? = null

    /** Android was asked whether notifications may be shown (the progress and the end of a slice); it is asked once. */
    var askedNotifications: Boolean
        get() = prefs.getBoolean("asked_notifications", false)
        set(v) { prefs.edit().putBoolean("asked_notifications", v).apply() }

    // slicing
    var slicing by mutableStateOf(false)
    var sliceProgress by mutableStateOf(0)
    /** Stop was asked for; the engine lets go once the step it is in has finished. */
    var sliceStopping by mutableStateOf(false)
    /** While the engine works a slice can be stopped; once the G-code is written there is nothing left to stop. */
    var sliceStoppable by mutableStateOf(true)
    var sliceMessage by mutableStateOf("")
    var gcodeFile by mutableStateOf<File?>(null)
    var toolpaths by mutableStateOf<Toolpaths?>(null)
    /** The 3D view point, kept here so the plate and the preview look at the scene from the same place. */
    val camera = Camera()
    /** That of the assembly view. */
    val assemblyCamera = Camera()
    var stats by mutableStateOf<GcodeStats?>(null)
    /** Per-slot use of the last slice (empty for a G-code file opened from elsewhere). */
    var usage by mutableStateOf<List<FilamentUse>>(emptyList())
    var toolChanges by mutableStateOf(0)
    /** Preview colours: by line type, or by the filament that printed each line. */
    var colorByFilament by mutableStateOf(false)
    var sliceWarnings = mutableStateListOf<String>()
    var dirtySinceSlice by mutableStateOf(true)
    /** Something Orca's own checks refused to slice, shown until dismissed. */
    var sliceProblem by mutableStateOf<SliceProblem?>(null)
    /**
     * The desktop's "Remove mixed temperature restriction" preference: filaments whose nozzle temperatures don't
     * suit each other may print together, and Orca only warns.
     */
    var mixTemps by mutableStateOf(prefs.getBoolean("mix_temps", false))
        private set
    fun allowMixedTemps(on: Boolean) { mixTemps = on; prefs.edit().putBoolean("mix_temps", on).apply(); markDirty() }

    // calibration tests
    /** The test whose page the calibration sheet shows ([CalibTest.id]), or null for the list of them. */
    var calibPage by mutableStateOf<String?>(null)
    /** The filament slot the tests are for. */
    var calibSlot by mutableStateOf(0)
    /** The values on each test's page while the app runs, by test (and material, where the range is the material's). */
    val calibForms = mutableStateMapOf<String, CalibValues>()
    /** The values read off a batch of patterns so far, by the pattern's place: filled in one by one, with the page closed in between. */
    val calibReadings = mutableStateMapOf<Int, Double>()

    /** Notes down what was read off pattern [i]: the plates of a batch take days to print, so it outlives the app. */
    fun readPattern(i: Int, value: Double) { if (value.isNaN()) calibReadings.remove(i) else calibReadings[i] = value; keepReadings() }
    fun forgetReadings() { calibReadings.clear(); keepReadings() }
    private fun keepReadings() = prefs.edit().putString("calib_readings", JSONObject().apply { for ((i, x) in calibReadings) if (x.isFinite()) put("$i", x) }.toString()).apply()

    /** Each test as it was last sliced, by [CalibTest.id]: what its result is worked out from. Persisted. */
    val calibRecords = mutableStateMapOf<String, Calib.Record>()
    /** The test the G-code in the preview is, or null when that is the plate's or a file's. */
    var calibSliced by mutableStateOf<String?>(null)
        private set

    // network
    var host by mutableStateOf(HostConfig.fromJson(prefs.getString("host", null)?.let { JSONObject(it) }))
    var uploading by mutableStateOf(false)
    var uploadProgress by mutableStateOf(0f)
    /** What a Bambu Lab printer was last asked to do before a print. */
    var bambuOptions: BambuJob
        get() = prefs.getString("bambu_options", null)?.let { runCatching { JSONObject(it) }.getOrNull() }.let { o -> BambuJob(emptyList(), o?.optBoolean("level", true) ?: true, o?.optBoolean("flow", true) ?: true, o?.optBoolean("timelapse") ?: false) }
        set(v) { prefs.edit().putString("bambu_options", JSONObject().put("level", v.level).put("flow", v.flow).put("timelapse", v.timelapse).toString()).apply() }
    /** What happened to the current G-code file, e.g. "Sent to http://… · printing". Cleared by a new slice. */
    var sendStatus by mutableStateOf<String?>(null)
    /** There is a printer to show on its page. */
    val canWatch: Boolean get() = host.configured
    /** The printer in use is one that can be asked about its spools: a Klipper printer, or one by Bambu Lab. */
    val asksSpools: Boolean get() = host.configured && (host.type == HostType.Moonraker || host.type == HostType.Bambu)
    /** The screen the printer page was opened from, which Back leads to. */
    private var deviceBack = Screen.Plate
    /** The printer's spools, shown with what taking them would change until the user has said yes or no. */
    var spoolOffer by mutableStateOf<SpoolOffer?>(null)
    /** True while the printer is being asked what it holds. */
    var spoolAsking by mutableStateOf(false)
        private set
    /** The filament preset the user last chose for each material ("PLA" to its name). */
    private val materialPresets = HashMap<String, String>().apply {
        prefs.getString("material_presets", null)?.let { saved -> runCatching { val o = JSONObject(saved); o.keys().forEach { put(it, o.getString(it)) } } }
    }

    // projects
    private val store = ProjectStore(File(app.filesDir, "projects"))
    /** The projects kept on this phone, the one changed last first. */
    val projects = mutableStateListOf<ProjectInfo>()
    /** The project the plate belongs to: every change is written to it. Null for a plate that isn't saved as one. */
    var projectId by mutableStateOf<String?>(null)
        private set
    val project: ProjectInfo? get() = projectId?.let { id -> projects.firstOrNull { it.id == id } }
    /** Goes up when a project's picture was drawn again, so the lists show the new one. */
    var pictureRev by mutableStateOf(0)
        private set
    /** The plate on screen is the one the texts kept between runs describe: false at start-up and while another project is being opened. */
    var plateReady by mutableStateOf(false)
        private set
    /** What the open project's file holds, to tell a change from a save that changes nothing. */
    private var projectWritten: Map<String, String>? = null
    private var projectJob: Job? = null
    private var pictureJob: Job? = null
    private var pictureStale = false

    /** Start-up: profiles unpacked, engine ready, printer selected and the saved plate back in place. */
    private val boot: Job

    init {
        // whether models are printed one by one decides how far apart they are put
        viewModelScope.launch {
            snapshotFlow { Triple(processPreset, presetRev, coreReady) }.collect { (process, _, ready) ->
                if (ready && process.isNotEmpty()) processOrder = runCatching { presetOptions("print").optString("print_sequence") }.getOrDefault("")
            }
        }
        BambuKeys.init(app)
        loadChoices()
        projects.addAll(store.list())
        // a project that was open and has gone since leaves its plate behind, as one that isn't saved as a project
        projectId = prefs.getString("project_id", null)?.takeIf { id -> projects.any { it.id == id } }
        projectWritten = projectId?.let { store.state(it) }
        for (t in CalibTest.entries) prefs.getString("calib_${t.id}", null)?.let { saved -> runCatching { calibRecords[t.id] = Calib.Record.fromJson(JSONObject(saved)) } }
        runCatching { JSONObject(prefs.getString("calib_readings", null) ?: "{}").let { j -> for (i in j.keys()) calibReadings[i.toInt()] = j.getDouble(i) } }
        // nothing refers to the G-code of an earlier run: it only fills the cache, more so when it was left half-written
        outDir.listFiles()?.forEach { it.deleteRecursively() }
        for (d in listOf("projects", "backup", "backup-in")) File(app.cacheDir, d).deleteRecursively()
        lastJob()
        boot = viewModelScope.launch { bootCore() }
    }

    /**
     * A slice or an upload under way is noted on disk, so that the next start can tell when the app died in the
     * middle of one: Android closes an app that needs more memory than the phone has, without a word.
     */
    private fun noteJob(kind: String, name: String) {
        prefs.edit().putString("job", JSONObject().put("kind", kind).put("name", name).put("pid", android.os.Process.myPid())
            .put("at", System.currentTimeMillis()).toString()).commit()
    }

    private fun jobOver() { prefs.edit().remove("job").commit() }

    /** Says what became of a job the last run never finished, where Android knows why that run ended. */
    private fun lastJob() {
        val job = prefs.getString("job", null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        // this very run's: the app was swiped away and opened again while its upload goes on
        if (job.optInt("pid") == android.os.Process.myPid()) return
        jobOver()
        val name = job.optString("name")
        val slice = job.optString("kind") == "slice"
        var memory = false; var crashed = false
        if (Build.VERSION.SDK_INT >= 30) {
            val end = runCatching {
                getApplication<Application>().getSystemService(ActivityManager::class.java)
                    .getHistoricalProcessExitReasons(null, job.optInt("pid"), 1).firstOrNull { it.timestamp >= job.optLong("at") }
            }.getOrNull()
            when (end?.reason) {
                // closed by the user, or replaced by an update: they know
                ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED, ApplicationExitInfo.REASON_PACKAGE_UPDATED -> return
                ApplicationExitInfo.REASON_LOW_MEMORY -> memory = true
                // phones that can't report the reason above end the app with this signal when memory runs out
                ApplicationExitInfo.REASON_SIGNALED -> {
                    if (end.status != 9) crashed = true
                    else if (!ActivityManager.isLowMemoryKillReportSupported()) memory = true
                }
                ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> crashed = true
                else -> {}
            }
        }
        val what = if (slice) "while it was slicing $name" else "while $name was on its way to the printer"
        val why = when {
            memory -> "Android closed Orca Mobile $what: the phone ran out of memory."
            crashed -> "Orca Mobile stopped working $what."
            else -> "Orca Mobile was closed $what."
        }
        val next = when {
            !slice -> "Look on the printer whether the whole file arrived before you print it. Sending it again is the safe way."
            memory -> "A big plate with thin layers needs a lot of it. Fewer objects at a time or thicker layers need less, and so does closing other apps before you slice."
            crashed -> "Slicing again may go through. If it stops at the same place every time, this model or one of its settings sets off a fault in the app."
            else -> "There is no G-code from it. Slice again to make it."
        }
        sliceProblem = SliceProblem("$why\n\n$next", "interrupted", if (slice) "The last slice didn't finish" else "The last upload didn't finish")
    }

    /**
     * The choices the app keeps between runs, read (again) into what the screen shows: the printer, the process, the
     * filaments and every edit on them. Start-up does this, and so does opening a project.
     */
    private fun loadChoices() {
        printerVendor = prefs.getString("vendor", "") ?: ""; printerPreset = prefs.getString("printer", "") ?: ""; processPreset = prefs.getString("process", "") ?: ""
        for ((k, m) in overrides.fixed) {
            m.clear()
            prefs.getString("ovr_$k", null)?.let { s -> runCatching { val o = JSONObject(s); o.keys().forEach { key -> m[key] = o.getString(key) } } }
        }
        slots.clear(); restoreSlots()
        activeSlot = 0
        flushEdits.clear()
        prefs.getString("flush_edits", null)?.let { saved ->
            runCatching { val a = JSONArray(saved); for (i in 0 until a.length()) a.getJSONArray(i).let { e -> flushEdits[flushKey(e.getInt(0), e.getInt(1))] = e.getDouble(2).toFloat() } }
        }
        loadPlates()
    }

    private fun restoreSlots() {
        val saved = prefs.getString("slots", null)
        if (saved != null) runCatching {
            val a = JSONArray(saved)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i); val e = o.optJSONObject("ovr")
                slots.add(FilamentSlot(o.getString("preset"), o.optInt("color", SLOT_COLORS[i % SLOT_COLORS.size]),
                    e?.keys()?.asSequence()?.associateWith { e.getString(it) } ?: emptyMap()))
            }
        }
        if (slots.isEmpty()) {
            // a plate saved before filament slots existed: one filament and its edits
            val e = prefs.getString("ovr_filament", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
            slots.add(FilamentSlot(prefs.getString("filament", "") ?: "", SLOT_COLORS[0], e?.keys()?.asSequence()?.associateWith { e.getString(it) } ?: emptyMap()))
        }
    }

    private suspend fun bootCore() {
        if (!OrcaCore.loaded) { coreStatus = "Engine failed to load: ${OrcaCore.loadError}"; return }
        val res = withContext(Dispatchers.IO) { Assets.ensureProfiles(getApplication()) { coreStatus = it } }
        val info = withContext(engine) { JSONObject(OrcaCore.init(res.absolutePath, dataDir.absolutePath)) }
        if (!info.optBoolean("ok", true)) { coreStatus = info.optString("error"); return }
        val v = withContext(engine) { JSONArray(OrcaCore.vendors()) }
        vendors.clear(); for (i in 0 until v.length()) vendors.add(v.getString(i))
        coreReady = true
        coreStatus = "OrcaSlicer ${info.optString("version")}"
        // the bed has to be known before anything is put on the plate
        if (printerPreset.isNotEmpty()) {
            selectPrinter(printerVendor, printerPreset, keepChoices = true).join()
            // The printer the plate was left with is gone (a preset of the user's that was removed, or one Orca
            // doesn't ship any more): nothing can be sliced until another is chosen, so that comes first.
            if (filaments.isEmpty()) {
                toast = "The printer “$printerPreset” isn't among the presets any more. Choose a printer again."
                printerPreset = ""; printerOwn = false; printerParent = ""
            }
        }
        if (printerPreset.isEmpty()) sheet = Sheet.Setup
        restorePlate()
        plateReady = true
        refreshPlateInfo()
        // the last change before the app was closed may not have reached the project's file
        touchProject()
    }

    /**
     * The printer picker was closed. The engine loads a brand that is looked at there beside the one in use (never in
     * its place: slicing and the settings pages need the chosen printer's presets); this lets it go.
     */
    fun doneBrowsing() { viewModelScope.launch { withContext(engine) { runCatching { OrcaCore.printerModels("") } } } }

    suspend fun printerModels(vendor: String): List<PrinterModel> = withContext(engine) {
        val a = JSONArray(OrcaCore.printerModels(vendor))
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            PrinterModel(vendor, o.getString("model"), o.optString("name", o.getString("model")),
                o.optJSONArray("nozzles").strings(), o.optJSONArray("presets").strings())
        }
    }

    fun selectPrinter(vendor: String, preset: String, keepChoices: Boolean = false) = viewModelScope.launch { choosePrinter(vendor, preset, keepChoices) }

    /** Makes [preset] the printer in use. False (and a word about it) when the engine can't load it. */
    private suspend fun choosePrinter(vendor: String, preset: String, keepChoices: Boolean): Boolean {
        // What each filament is made of, asked while the presets of the printer being left are still loaded: another
        // brand's presets don't know them, and the material is what is kept when the preset can't be.
        val had = slots.map { it.preset }
        val materials = withContext(engine) {
            had.map { name -> runCatching { JSONObject(OrcaCore.presetOptions("filament", name)).optString("filament_type") }.getOrDefault("") }
        }
        val r = withContext(engine) { JSONObject(OrcaCore.selectPrinter(vendor, preset)) }
        if (!r.optBoolean("ok")) { toast = r.optString("error", "Couldn't load that printer"); return false }
        if (!keepChoices) { overrides["printer"]!!.clear(); overrides["project"]!!.clear() }
        printerVendor = vendor; printerPreset = r.optString("name", preset)
        printerOwn = r.optBoolean("own"); printerParent = r.optString("parent")
        ownFilaments = r.optJSONArray("ownFilaments").strings().toSet(); ownProcesses = r.optJSONArray("ownProcesses").strings().toSet()
        presetRev++
        defaultBedType = r.optString("bedType", "High Temp Plate")
        multiBed = r.optBoolean("multiBed"); isBbl = r.optBoolean("bbl"); printerModel = r.optString("model")
        nozzles = r.optInt("nozzles", 1); sharedNozzle = r.optBoolean("sharedNozzle", true)
        profileHostType = r.optString("hostType")
        val own = runCatching { presetOptions("printer") }.getOrNull()
        gcodeFlavor = own?.optString("gcode_flavor").orEmpty()
        shared = sharedArea(own?.optString("extruder_printable_area").orEmpty())
        headRoom = own?.optString("extruder_clearance_radius")?.toFloatOrNull() ?: 0f
        val b = r.getJSONObject("bed")
        val oldBed = bed
        presetBed = Bed(b.getDouble("w").toFloat(), b.getDouble("d").toFloat(), b.getDouble("h").toFloat(), b.optDouble("x0", 0.0).toFloat(), b.optDouble("y0", 0.0).toFloat(), b.optBoolean("endless"))
        recomputeBed()
        filaments.clear(); filaments.addAll(r.getJSONArray("filaments").strings())
        processes.clear(); processes.addAll(r.getJSONArray("processes").strings())
        // A filament or process that suits the new printer too stays, as on the desktop: going from Orca's preset of
        // a printer to one's own copy of it must not undo the filaments. What doesn't suit it makes way for the
        // printer's default, and its edits go with it: they belong to the preset they were made on.
        val defaultFilament = r.optString("defaultFilament", filaments.firstOrNull() ?: "")
        if (slots.any { it.preset !in filaments }) {
            // the same material as before where this printer has a preset for it (the desktop does the same), else its default
            val stale = slots.map { it.preset !in filaments }
            val ask = JSONObject().put("types", JSONArray(slots.mapIndexed { i, f -> if (stale[i] && had.getOrNull(i) == f.preset) materials[i] else "" }))
                .put("like", JSONArray(slots.mapIndexed { i, f -> if (stale[i]) f.preset else "" }))
                .put("current", JSONArray(slots.mapIndexed { i, f -> if (stale[i]) "" else f.preset })).put("prefer", JSONObject(materialPresets as Map<*, *>))
                .put("usual", defaultFilament)
            val same = withContext(engine) { runCatching { JSONObject(OrcaCore.matchFilaments(ask.toString())).optJSONArray("slots") }.getOrNull() }
            slots.forEachIndexed { i, f ->
                if (!stale[i]) return@forEachIndexed
                val pick = same?.optJSONObject(i)?.takeIf { it.optString("kind") == "picked" }?.optString("preset")
                f.preset = pick?.takeIf { it in filaments } ?: defaultFilament
                f.overrides.clear()
            }
        }
        if (processPreset !in processes) { processPreset = r.optString("defaultProcess", processes.firstOrNull() ?: ""); overrides["print"]!!.clear() }
        if (!keepChoices) refitPlate(oldBed)
        save()
        markDirty()
        return true
    }

    /** Another preset for the slot being edited. Edits made on the old one are dropped unless they are to come along. */
    fun selectFilament(name: String, keepEdits: Boolean = false) {
        val f = slots.getOrNull(activeSlot) ?: return
        f.preset = name; if (!keepEdits) f.overrides.clear(); save(); markDirty()
        // remembered as the user's preset for its material: a spool of it found in the printer gets this one
        viewModelScope.launch {
            val material = runCatching { withContext(engine) { JSONObject(OrcaCore.presetOptions("filament", name)).optString("filament_type") } }.getOrDefault("").trim().uppercase()
            if (material.isEmpty() || materialPresets[material] == name) return@launch
            materialPresets[material] = name
            prefs.edit().putString("material_presets", JSONObject(materialPresets as Map<*, *>).toString()).apply()
        }
    }
    fun selectProcess(name: String, keepEdits: Boolean = false) { processPreset = name; if (!keepEdits) overrides["print"]!!.clear(); save(); markDirty() }

    fun presetName(type: String) = when (type) { "printer" -> printerPreset; "filament" -> filamentPreset; else -> processPreset }

    // ---------------- the user's own presets ----------------
    fun isOwn(type: String, name: String) = when (type) { "printer" -> printerOwn && name == printerPreset; "filament" -> name in ownFilaments; else -> name in ownProcesses }

    /** The lists of presets again, with the choices made kept where they still exist. */
    private suspend fun reloadPresets() {
        if (printerPreset.isNotEmpty()) selectPrinter(printerVendor, printerPreset, keepChoices = true).join()
    }

    /**
     * Keeps the edits made on a preset as a preset of the user's own called [name]: a new one, or the preset in use
     * itself when that is theirs and bears the name. The edits become part of it and it is the one in use from then on.
     * Returns what went wrong, or null.
     */
    suspend fun savePreset(type: String, name: String): String? {
        val edits = overrides[type] ?: return "Nothing to save."
        val req = JSONObject().put("type", type).put("base", presetName(type)).put("name", name.trim()).put("overrides", JSONObject(edits.toMap() as Map<*, *>))
        val r = withContext(engine) { JSONObject(OrcaCore.savePreset(req.toString())) }
        if (!r.optBoolean("ok")) return r.optString("error", "The preset couldn't be saved.")
        val saved = r.getString("name")
        when (type) {
            "printer" -> printerPreset = saved
            "filament" -> slots.getOrNull(activeSlot)?.preset = saved
            else -> processPreset = saved
        }
        edits.clear()
        save()
        reloadPresets()
        return null
    }

    /** Deletes one of the user's presets. What used it goes back to the preset it was built on. */
    fun deletePreset(type: String, name: String) = viewModelScope.launch {
        val r = withContext(engine) { JSONObject(OrcaCore.deletePreset(type, name)) }
        if (!r.optBoolean("ok")) { toast = r.optString("error", "The preset couldn't be deleted."); return@launch }
        val parent = r.optString("parent")
        when (type) {
            "printer" -> if (printerPreset == name) { printerPreset = parent; overrides["printer"]!!.clear() }
            "filament" -> for (f in slots) if (f.preset == name) { f.preset = parent; f.overrides.clear() }
            else -> if (processPreset == name) { processPreset = parent; overrides["print"]!!.clear() }
        }
        save()
        // a printer made from scratch is built on nothing: with it gone, another has to be chosen
        if (printerPreset.isEmpty()) sheet = Sheet.Setup else reloadPresets()
    }

    suspend fun userPrinters(): List<UserPrinter> = withContext(engine) {
        val a = JSONArray(OrcaCore.userPrinters())
        (0 until a.length()).map { a.getJSONObject(it) }.map { UserPrinter(it.getString("name"), it.optString("parent"), it.optString("vendor")) }.sortedBy { it.name.lowercase() }
    }

    /** All of the user's presets, whatever printer they are for, by name. */
    suspend fun ownPresets(): List<OwnPreset> = withContext(engine) {
        val a = JSONArray(OrcaCore.ownPresets())
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            OwnPreset(it.getString("type"), it.getString("name"), it.optString("parent"), it.optString("vendor"), it.optBoolean("known"),
                it.optJSONArray("printers").strings(), it.optInt("settings"), it.optLong("changed") * 1000)
        }.sortedBy { it.name.lowercase() }
    }

    /** The settings one of the user's presets holds itself, each with its label and its value in words, in the order of their labels. */
    suspend fun ownPresetSettings(p: OwnPreset): List<Pair<String, String>>? = withContext(engine) {
        val r = JSONObject(OrcaCore.ownPreset(p.type, p.name))
        if (!r.optBoolean("ok")) return@withContext null
        val values = r.getJSONObject("settings")
        val defs = JSONObject(OrcaCore.optionDefs(JSONArray(values.keys().asSequence().toList()).toString()))
        values.keys().asSequence().map { key ->
            val d = defs.optJSONObject(key); val v = values.getString(key).trim()
            val label = d?.optString("full_label")?.ifEmpty { d.optString("label") }?.ifEmpty { null } ?: key
            val choice = d?.optJSONArray("enum_values").strings().indexOf(v)
            label to when {
                key in SECRET_KEYS && v.isNotBlank() -> "••••••"
                choice >= 0 -> d?.optJSONArray("enum_labels").strings().getOrNull(choice)?.ifEmpty { null } ?: v
                d?.optString("type").orEmpty().startsWith("bool") -> when (v) { "1" -> "On"; "0" -> "Off"; else -> v }
                v.isBlank() -> "Empty"
                else -> v + d?.optString("sidetext").orEmpty().let { if (it.isEmpty() || v.endsWith("%") || v.length > 24) "" else " $it" }
            }
        }.sortedBy { it.first.lowercase() }.toList()
    }

    /**
     * Gives one of the user's presets another name. What names it follows: the presets that go with it (the engine sees to
     * those), what is chosen now, and the projects kept on this phone. Returns what went wrong, or null.
     */
    suspend fun renamePreset(type: String, name: String, to: String): String? {
        val n = to.trim()
        if (n == name) return null
        if (slicing || busy != null || !plateReady) return "Wait until the app is done with what it is doing."
        busy = "Renaming $name"
        try {
            val r = withContext(engine) { JSONObject(OrcaCore.renamePreset(type, name, n)) }
            if (!r.optBoolean("ok")) return r.optString("error", "The preset couldn't be renamed.")
            when (type) {
                "printer" -> { if (printerPreset == name) printerPreset = n; if (printerParent == name) printerParent = n }
                "filament" -> {
                    for (f in slots) if (f.preset == name) f.preset = n
                    if (name in materialPresets.values) {
                        for (k in materialPresets.keys.toList()) if (materialPresets[k] == name) materialPresets[k] = n
                        prefs.edit().putString("material_presets", JSONObject(materialPresets as Map<*, *>).toString()).apply()
                    }
                }
                else -> if (processPreset == name) processPreset = n
            }
            for (i in projects.indices) {
                val p = projects[i]
                if (p.id == projectId) continue   // it is written as it stands, by save()
                withContext(Dispatchers.IO) {
                    val state = store.state(p.id)?.let { ProjectStore.renamedPreset(it, type, name, n) } ?: return@withContext null
                    val info = if (type == "printer") p.copy(printer = n) else p
                    runCatching { store.write(info, state); info }.getOrNull()
                }?.let { projects[i] = it }
            }
            save()
            reloadPresets()
            return null
        } finally { busy = null }
    }

    /** Chooses one of the user's presets; false when it doesn't suit the printer in use. */
    fun useOwnPreset(p: OwnPreset, keepEdits: Boolean = false): Boolean {
        when (p.type) {
            "printer" -> selectUserPrinter(p.name, p.vendor)
            "filament" -> if (p.name in ownFilaments) selectFilament(p.name, keepEdits) else return false
            else -> if (p.name in ownProcesses) selectProcess(p.name, keepEdits) else return false
        }
        return true
    }

    /** A user's printer is loaded with the profiles of the vendor it is built on; one made from scratch with any. */
    fun selectUserPrinter(name: String, vendor: String) = selectPrinter(vendor.ifEmpty { printerVendor.ifEmpty { "Custom" } }, name)

    private fun isPresetFile(name: String) = PRESET_FILE_TYPES.any { name.endsWith(it, true) }

    /** Presets exported from desktop OrcaSlicer: single JSON files, or its bundles and zips of them. */
    fun importPresets(uris: List<Uri>) = viewModelScope.launch {
        if (uris.isEmpty()) return@launch
        if (uris.size == 1 && isBackup(uris[0])) { openBackup(uris[0]); return@launch }
        boot.join()
        if (!coreReady) return@launch
        val ctx = getApplication<Application>()
        val dir = File(ctx.cacheDir, "preset-import").apply { deleteRecursively(); mkdirs() }
        busy = "Reading presets"
        try {
            // each file in a folder of its own, under its own name: the name is how Orca tells what kind of file it is
            val files = withContext(Dispatchers.IO) {
                uris.mapIndexed { i, uri ->
                    File(File(dir, "$i").apply { mkdirs() }, displayName(uri).replace('/', '_').replace('\\', '_')).also { dst ->
                        ctx.contentResolver.openInputStream(uri)!!.use { src -> dst.outputStream().use { src.copyTo(it) } }
                    }
                }
            }
            val r = withContext(engine) { JSONObject(OrcaCore.importPresets(JSONObject().put("files", JSONArray(files.map { it.absolutePath })).toString())) }
            if (!r.optBoolean("ok")) { toast = r.optString("error", "Couldn't read those files"); return@launch }
            val got = r.getJSONArray("imported"); val not = r.getJSONArray("skipped")
            importReport = ImportReport(
                (0 until got.length()).map { got.getJSONObject(it) }.map { ImportedPreset(it.getString("type"), it.getString("name"), it.optString("vendor")) },
                (0 until not.length()).map { not.getJSONObject(it) }.map { it.getString("label") to it.getString("reason") })
            reloadPresets()
        } catch (e: Exception) {
            toast = "Couldn't read those files"
        } finally {
            busy = null
            withContext(Dispatchers.IO) { dir.deleteRecursively() }
        }
    }

    /**
     * One of the user's presets as a file the desktop takes with File, Import, Import configs. A printer brought in from
     * a computer can hold where it is reached and its password: those stay here.
     */
    suspend fun exportPreset(type: String, name: String): File? {
        val dir = File(getApplication<Application>().cacheDir, "presets").apply { mkdirs() }
        val out = File(dir, name.replace(Regex("[^A-Za-z0-9._ @()+-]"), "_") + ".json")
        val r = withContext(engine) { JSONObject(OrcaCore.exportPreset(type, name, out.absolutePath)) }
        if (!r.optBoolean("ok")) { toast = r.optString("error", "Couldn't write the preset file"); return null }
        val left = withContext(Dispatchers.IO) {
            runCatching {
                val preset = JSONObject(out.readText())
                val held = CONNECTION_KEYS.filter { preset.has(it) }
                if (held.isNotEmpty()) { held.forEach { preset.remove(it) }; out.writeText(preset.toString(4)) }
                held.isNotEmpty()
            }.getOrElse { out.delete(); null }
        }
        if (left == null) { toast = "Couldn't write the preset file"; return null }
        if (left) toast = "Shared without the printer's address and password"
        return out
    }

    // ---------------- filament slots ----------------
    /** One more filament, a copy of the slot being edited in the first colour no other slot has. */
    fun addSlot() {
        if (slots.size >= MAX_SLOTS) { toast = "Orca handles up to $MAX_SLOTS filaments"; return }
        val from = slots[activeSlot]
        val color = SLOT_COLORS.firstOrNull { c -> slots.none { it.color == c } } ?: SLOT_COLORS[slots.size % SLOT_COLORS.size]
        slots.add(FilamentSlot(from.preset, color, from.overrides.toMap()))
        activeSlot = slots.size - 1
        save(); markDirty()
    }

    /** Takes a filament off the printer. Objects that used it go back to the first one; later slots move up. */
    fun removeSlot(i: Int) {
        if (slots.size <= 1 || i !in slots.indices) return
        slots.removeAt(i); partPast = emptyList()   // what they would bring back counts the filaments as they were
        activeSlot = activeSlot.let { if (it > i) it - 1 else it }.coerceIn(0, slots.size - 1)
        // a model that used it goes back to the first filament; a part or a painted colour that did, to what its model prints with
        fun moved(slot: Int, orphan: Int) = if (slot == i) orphan else if (slot > i) slot - 1 else slot
        // settings that name a filament by number follow it: one that named the slot that went is dropped
        fun renumbered(m: Map<String, String>): Map<String, String> {
            if (OWN_SLOT_KEYS.none { it in m }) return m
            val out = LinkedHashMap(m)
            for (key in OWN_SLOT_KEYS) {
                val v = out[key]?.toIntOrNull() ?: continue
                if (v == i + 1) out.remove(key) else if (v > i + 1) out[key] = (v - 1).toString()
            }
            return out
        }
        for (k in objects.indices) objects[k].let { o ->
            objects[k] = o.copy(filament = moved(o.filament, 0), partSlots = o.partSlots.map { if (it < 0) it else moved(it, -1) }, paintSlots = o.paintSlots.map { if (it < 0) it else moved(it, -1) },
                settings = renumbered(o.settings), partSettings = o.partSettings.map { renumbered(it) }, extras = o.extras.map { e ->
                    e.copy(settings = renumbered(e.settings), shape = e.shape.art?.takeIf { it.inks.isNotEmpty() }?.let { a -> e.shape.with(a.copy(inks = a.inks.map { if (it.slot < 0) it else it.copy(slot = moved(it.slot, -1)) }), e.shape.skin) } ?: e.shape)
                },
                ranges = o.ranges.map { it.copy(settings = renumbered(it.settings)) })
        }
        val print = overrides["print"]!!
        for (key in SLOT_KEYS) {
            val v = print[key]?.toIntOrNull() ?: continue
            if (v == i + 1) print.remove(key) else if (v > i + 1) print[key] = (v - 1).toString()
        }
        // and so do the purge volumes typed for a pair of filaments
        val edits = flushEdits.toMap(); flushEdits.clear()
        for ((k, v) in edits) {
            val from = k / MAX_SLOTS; val to = k % MAX_SLOTS
            if (from == i || to == i) continue
            flushEdits[flushKey(if (from > i) from - 1 else from, if (to > i) to - 1 else to)] = v
        }
        renumberParked(i)
        // the orders the plates use their filaments in go on without it
        for (k in plates.indices) plates[k].let { p ->
            fun without(order: List<Int>) = order.mapNotNull { if (it == i + 1) null else if (it > i + 1) it - 1 else it }
            val m = if (slots.size < 2) p.withOrders(null, emptyList()) else p.withOrders(p.firstOrder?.let(::without), p.otherOrders.map { it.copy(order = without(it.order)) })
            val left = p.copy(settings = m).let { q -> q.withNozzles(q.nozzles?.filterIndexed { at, _ -> at != i }) }
            if (left != p.settings) { plates[k] = p.copy(settings = left); savePlates() }
        }
        persistPlate(); save(); markDirty()
    }

    /** How many objects on the plate print something with slot [i]: all of the model, one of its parts or a painted colour. */
    fun slotUsers(i: Int) = objects.count { i in it.usedSlots() }

    /** The same for the plates of the project that aren't on screen, by what their models name; [own]: only those whose own filament it is. */
    fun slotUsersElsewhere(i: Int, own: Boolean = false) =
        plates.withIndex().sumOf { (k, p) -> if (k == plateAt) 0 else if (own) p.ownSlots.count { it == i + 1 } else p.slotsNamed.count { i + 1 in it } }

    fun flushKey(from: Int, to: Int) = from * MAX_SLOTS + to

    /** Orca's own purge volume for a change from one slot to another, or null while it isn't known yet. */
    fun autoFlush(from: Int, to: Int): Float? = flush.takeIf { it.size == slots.size * slots.size }?.get(from * slots.size + to)

    /** Sets the purge volume (mm³) for a change from one slot to another; null goes back to Orca's own. */
    fun setFlush(from: Int, to: Int, mm3: Float?) {
        if (mm3 == null) flushEdits.remove(flushKey(from, to)) else flushEdits[flushKey(from, to)] = mm3.coerceIn(0f, 20000f)
        save(); markDirty()
    }

    fun setSlotColor(i: Int, color: Int) { slots.getOrNull(i)?.color = color or 0xFF000000.toInt(); save(); markDirty() }

    /** Orca keeps one bed temperature pair per plate type; these are the two that apply to the current plate. */
    fun bedTempKeys(): List<String> {
        val base = when (bedType) {
            "Cool Plate" -> "cool_plate_temp"
            "Textured Cool Plate" -> "textured_cool_plate_temp"
            "Engineering Plate" -> "eng_plate_temp"
            "Textured PEI Plate" -> "textured_plate_temp"
            "Supertack Plate" -> "supertack_plate_temp"
            else -> "hot_plate_temp"
        }
        return listOf("${base}_initial_layer", base)
    }

    /** Best guess of how to reach this printer over the network, from its Orca profile. */
    fun suggestedHostType(): HostType = if (isBbl) HostType.Bambu else when (profileHostType) {
        "prusalink", "prusaconnect" -> HostType.PrusaLink
        "duet" -> HostType.Duet
        "moonraker" -> HostType.Moonraker
        else -> if (gcodeFlavor == "klipper") HostType.Moonraker else if (gcodeFlavor == "reprapfirmware") HostType.Duet else HostType.OctoPrint
    }

    suspend fun presetOptions(type: String): JSONObject = withContext(engine) { JSONObject(OrcaCore.presetOptions(type, presetName(type))) }
    suspend fun optionDefs(keys: List<String>): JSONObject = withContext(engine) { JSONObject(OrcaCore.optionDefs(JSONArray(keys).toString())) }

    fun setOverride(type: String, key: String, value: String?) {
        val m = overrides[type] ?: return
        if (value == null) m.remove(key) else m[key] = value
        if (type == "printer") { val old = bed; recomputeBed(); refitPlate(old) }
        save(); markDirty()
    }

    private fun recomputeBed() {
        val o = overrides["printer"]!!
        var b = presetBed
        // printable_area is Orca's polygon of "XxY" corners
        o["printable_area"]?.let { area ->
            val pts = area.split(',').mapNotNull { p -> p.trim().split('x').mapNotNull { it.toFloatOrNull() }.takeIf { it.size == 2 } }
            if (pts.size >= 3) {
                val x0 = pts.minOf { it[0] }; val y0 = pts.minOf { it[1] }
                b = b.copy(w = pts.maxOf { it[0] } - x0, d = pts.maxOf { it[1] } - y0, originX = x0, originY = y0)
            }
        }
        o["printable_height"]?.toFloatOrNull()?.let { if (it > 0f) b = b.copy(h = it) }
        bed = b
    }

    /** Rectangular bed of the given size with the origin at the front-left corner (what nearly every printer uses). */
    fun setBedSize(w: Float, d: Float) {
        if (w < 10f || d < 10f) return
        val same = w == presetBed.w && d == presetBed.d && presetBed.originX == 0f && presetBed.originY == 0f
        fun n(v: Float) = if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()
        setOverride("printer", "printable_area", if (same) null else "0x0,${n(w)}x0,${n(w)}x${n(d)},0x${n(d)}")
    }

    fun saveHost(h: HostConfig) {
        // what was sent went to the printer it was sent to
        if (h.url != host.url || h.type != host.type) { results.values.forEach { it.sent = null }; sendStatus = null }
        host = h; watching = null; save()
    }

    private fun save() {
        prefs.edit().apply {
            putString("vendor", printerVendor); putString("printer", printerPreset)
            putString("process", processPreset)
            putString("host", host.toJson().toString())
            for ((k, m) in overrides.fixed) putString("ovr_$k", JSONObject(m.toMap()).toString())
            putString("slots", JSONArray().apply {
                for (f in slots) put(JSONObject().put("preset", f.preset).put("color", f.color).put("ovr", JSONObject(f.overrides.toMap())))
            }.toString())
            putString("flush_edits", flushEditsJson().toString())
            // what versions before filament slots read
            putString("filament", slots.firstOrNull()?.preset ?: "")
        }.apply()
        touchProject()
    }

    /** A setting changed: no plate's G-code is what would be sliced now. */
    private fun markDirty() {
        results.clear(); refusals.clear()
        plateDirty()
    }

    /** Something on the plate on screen changed. The other plates stay sliced. */
    private fun plateDirty() {
        forgetResult(plateAt)
        dirtySinceSlice = true; resultPlate = null
        leavePreview()
        refreshPlateInfo()
    }

    private fun forgetResult(i: Int) { plates.getOrNull(i)?.id?.let { results.remove(it); refusals.remove(it) } }

    /** Where the view stood before it was pointed at the preview of a calibration test, to go back to with the plate. */
    private var cameraBeforeTest: FloatArray? = null

    /** The preview is that of a test, which has a view of its own. */
    val testFramed: Boolean get() = cameraBeforeTest != null

    /** A test stands alone in the middle of an empty plate: its preview looks at the test rather than at the whole plate. */
    private fun frameTest() {
        val b = toolpaths?.bounds ?: return
        if (cameraBeforeTest == null) cameraBeforeTest = camera.save()
        camera.frame(floatArrayOf(b[0] - bed.originX, b[1] - bed.originY, 0f, b[3] - bed.originX, b[4] - bed.originY, b[5]), 1.5f)
    }

    /** Opens the preview: of the plate on screen when it is sliced, else of the G-code at hand (a test's, or a file's). */
    fun showPreview() {
        val id = plates.getOrNull(plateAt)?.id
        val mine = id?.let { results[it] }
        if (id == null || mine == null || resultPlate == id) { if (calibSliced != null) frameTest(); screen = Screen.Preview; return }
        viewModelScope.launch {
            if (busy != null || slicing) return@launch
            busy = "Loading the preview"
            try { takeResult(id, mine); screen = Screen.Preview }
            catch (e: Exception) { results.remove(id); dirtySinceSlice = true; toast = "The sliced file is gone. Slice this plate again." }
            finally { busy = null }
        }
    }

    /** Makes the G-code of a plate sliced earlier the one at hand. Only its file was kept: the moves are read again. */
    private suspend fun takeResult(id: Long, r: PlateResult) {
        val colors = slots.map { it.color }
        toolpaths = null
        val (tp, _) = withContext(Dispatchers.Default) { Gcode.parse(r.file, palette = colors) }
        gcodeFile = r.file; toolpaths = tp; stats = r.stats; usage = r.usage; toolChanges = r.toolChanges
        sliceWarnings.clear(); sliceWarnings.addAll(r.warnings); sendStatus = r.sent
        colorByFilament = r.usage.count { it.used } > 1
        calibSliced = null; dirtySinceSlice = false; resultPlate = id
    }

    /** From the preview back to the plate, seen from where it was seen before. */
    fun leavePreview() {
        if (screen != Screen.Preview) return
        cameraBeforeTest?.let { camera.restore(it) }; cameraBeforeTest = null
        screen = Screen.Plate
    }

    // ---------------- plate ----------------
    private fun displayName(uri: Uri): String = getApplication<Application>().contentResolver
        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        ?: uri.lastPathSegment?.substringAfterLast('/') ?: "model.stl"

    private fun isGcode(name: String) = name.endsWith(".gcode", true) || name.endsWith(".gco", true) || name.endsWith(".g", true)

    /** The kinds of model file the app opens. The engine's reader knows more, by way of libraries that aren't safe with a damaged file. */
    private fun isModel(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("stl", "step", "stp", "3mf", "obj", "amf", "svg")

    /** A private copy of a picked file: the plate keeps working when the original moves or its app goes away. */
    private suspend fun copyIn(uri: Uri, name: String): File {
        if (!isModel(name)) throw UnreadableFile(unreadable(name))
        val dst = File(modelsDir, "${System.currentTimeMillis()}_${name.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
        withContext(Dispatchers.IO) { getApplication<Application>().contentResolver.openInputStream(uri)!!.use { i -> dst.outputStream().use { i.copyTo(it) } } }
        return dst
    }

    private fun unreadable(name: String) = "Couldn't read $name. Supported: STL, STEP, 3MF, OBJ, AMF, SVG and G-code."

    private fun isSvg(name: String) = name.endsWith(".svg", true)

    /** The colours a drawing comes in (ARGB), those at the bottom first; none when it can't be read. */
    private suspend fun inksOf(svg: File): List<Int> = withContext(engine) {
        runCatching { JSONObject(OrcaCore.artMesh(JSONObject().put("svg", svg.absolutePath).put("inks", MAX_SLOTS).put("look", true).toString())).optJSONArray("inks") }.getOrNull()
    }?.let { a -> List(a.length()) { argb(a.getJSONObject(it).getString("colour")) } } ?: emptyList()

    /** What the engine is asked for [svg] with, but for the colours in [leave]. */
    private fun inkRequest(svg: File, out: File, leave: Set<Int>) = JSONObject().put("svg", svg.absolutePath).put("out", out.absolutePath)
        .put("inks", MAX_SLOTS).put("leave", JSONArray().apply { leave.forEach { put(colorHex(it)) } })
    private fun inksIn(r: JSONObject): List<Ink> = r.optJSONArray("inks")?.let { a -> List(a.length()) { a.getJSONObject(it).let { k -> Ink(k.getString("path"), argb(k.getString("colour"))) } } } ?: emptyList()

    /** The slot for each of [colours]: one that is loaded in about that colour, or a new one, as long as there is room for it. */
    private fun slotsIn(colours: List<Int>): List<Int> {
        fun apart(a: Int, b: Int) = listOf(16, 8, 0).sumOf { ((a shr it and 255) - (b shr it and 255)).let { d -> d * d } }
        val before = slots.size
        val out = colours.map { c ->
            val near = slots.indices.minBy { apart(slots[it].color, c) }
            if (apart(slots[near].color, c) < 3000 || slots.size >= MAX_SLOTS) near
            else { slots.add(FilamentSlot(slots[0].preset, c, slots[0].overrides.toMap())); slots.size - 1 }
        }
        if (slots.size > before) {
            save(); results.clear(); refusals.clear()
            toast = (if (slots.size - before == 1) "Filament ${slots.size} was added for a colour nothing loaded has." else "Filaments ${before + 1} to ${slots.size} were added for colours nothing loaded has.") + " Give them their material under Filament."
        }
        return out
    }

    fun dropDrawing() { pendingDrawing?.file?.delete(); pendingDrawing = null }

    /** The drawing that was asked about becomes a model: a part for every colour when [coloured], without those in [leave]. */
    fun importDrawing(coloured: Boolean, leave: Set<Int>) = viewModelScope.launch {
        val d = pendingDrawing ?: return@launch
        pendingDrawing = null
        if (busy != null) { d.file.delete(); return@launch }
        busy = "Opening ${d.name}"
        val out = File(modelsDir, "${System.currentTimeMillis()}_drawing.stl")
        var made: List<File> = listOf(out)
        try {
            val req = inkRequest(d.file, out, leave)
            val r = withContext(engine) { JSONObject(OrcaCore.artMesh(plateSized(req) { JSONObject(OrcaCore.artMesh(it.toString())) }.toString())) }
            if (!r.optBoolean("ok")) throw UnreadableFile(r.optString("error"))
            val inks = inksIn(r)
            made = inks.map { File(it.file) } + out
            if (coloured && inks.size > 1) {
                addModelFiles(inks.map { File(it.file) }, d.name, inks.indices.map { "${d.name} ${it + 1}" }, inks.map { it.color }); made = listOf(out)
            } else { addModelFiles(listOf(out), d.name, listOf(d.name)); made = inks.map { File(it.file) } }
        } catch (e: Exception) { toast = (e as? UnreadableFile)?.message ?: unreadable(d.name) } finally { busy = null; made.forEach { it.delete() }; d.file.delete() }
    }

    /** [req] for a drawing as a plate 2 mm thick, as wide as its file says when that is a size to print. */
    private fun plateSized(req: JSONObject, make: (JSONObject) -> JSONObject): JSONObject {
        val r = make(req)
        if (!r.optBoolean("ok")) throw UnreadableFile(r.optString("error"))
        val w = r.getDouble("w"); val h = r.getDouble("h")
        val k = if (max(w, h) in 10.0..200.0) 1.0 else 60.0 / max(w, h)
        return req.put("size", JSONArray().put(w * k).put(h * k).put(2.0))
    }

    private fun isStep(name: String) = name.endsWith(".step", true) || name.endsWith(".stp", true)

    /** A file that can't be used for a reason worth telling. */
    private class UnreadableFile(message: String) : IllegalArgumentException(message)

    /** A picked file as the engine reads it back every time: [files] with what each is called, or no names where the file says. */
    private class Readied(val files: List<File>, val names: List<String>?)

    /**
     * A STEP file holds solids, not triangles: it is meshed once, when it comes in, each of its solids into a file of its
     * own, and [copy] isn't needed any more. Any other file is ready as it is. Throws when there is no solid in it.
     */
    private suspend fun readied(copy: File, name: String): Readied {
        if (isSvg(name)) try {
            // a drawing becomes a plate 2 mm thick, as wide as its file says when that is a size to print
            val out = File(copy.absolutePath.substringBeforeLast('.') + ".stl")
            val req = JSONObject().put("svg", copy.absolutePath).put("out", out.absolutePath)
            val made = withContext(engine) { JSONObject(OrcaCore.artMesh(plateSized(req) { JSONObject(OrcaCore.artMesh(it.toString())) }.toString())) }
            if (!made.optBoolean("ok")) throw UnreadableFile(made.optString("error"))
            return Readied(listOf(out), listOf(name.substringBeforeLast('.')))
        } finally { copy.delete() }
        if (!isStep(name)) return Readied(listOf(copy), null)
        val said = busy
        busy = "Meshing $name"
        try {
            val r = withContext(engine) { JSONObject(OrcaCore.importStep(JSONObject().put("path", copy.absolutePath).put("out", copy.absolutePath.substringBeforeLast('.')).toString())) }
            if (!r.optBoolean("ok")) throw IllegalArgumentException(r.optString("error"))
            val title = name.substringBeforeLast('.')
            val parts = r.getJSONArray("parts").let { a -> List(a.length()) { a.getJSONObject(it) } }
            return Readied(parts.map { File(it.getString("path")) },
                parts.mapIndexed { i, p -> p.optString("name").trim().ifEmpty { if (parts.size == 1) title else "$title ${i + 1}" } })
        } finally { busy = said; copy.delete() }
    }

    /** Files from the picker: one is simply added; several may be the parts of one model, which only the user knows. */
    fun importPicked(uris: List<Uri>) {
        val (presets, models) = uris.partition { isPresetFile(displayName(it)) }
        importPresets(presets)
        if (models.size > 1 && models.none { isGcode(displayName(it)) }) pendingFiles = models
        else models.forEach { importUri(it) }
    }

    fun importUri(uri: Uri) = viewModelScope.launch {
        val ctx = getApplication<Application>()
        // A file opened from another app can arrive before the saved plate is back; adding it first would save a
        // plate with only that file and lose the rest.
        boot.join()
        // what comes in goes onto the plate
        if (screen == Screen.Assembly) closeAssembly()
        try {
            if (isBackup(uri)) { openBackup(uri); return@launch }
            val name = displayName(uri)
            if (isPresetFile(name)) { importPresets(listOf(uri)); return@launch }
            if (isGcode(name)) {
                val g = File(outDir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { i -> g.outputStream().use { i.copyTo(it) } } }
                sliceMessage = "Loading preview"
                val (tp, st) = withContext(Dispatchers.Default) { Gcode.parse(g) }
                gcodeFile = g; toolpaths = tp; stats = st; sliceWarnings.clear(); sendStatus = null
                usage = emptyList(); toolChanges = 0; colorByFilament = tp.tools > 1
                dirtySinceSlice = false; resultPlate = null; calibSliced = null; screen = Screen.Preview
                return@launch
            }
            val dst = copyIn(uri, name)
            if (isSvg(name)) {
                val inks = inksOf(dst)
                if (inks.size > 1) { pendingDrawing?.file?.delete(); pendingDrawing = DrawingOffer(dst, name.substringBeforeLast('.'), inks); return@launch }
            }
            if (modelsTotal > 0 && busy == null && name.endsWith(".3mf", true) && isProject(dst)) { pendingProject?.file?.delete(); pendingProject = ProjectFile(dst, name); return@launch }
            takeIn(dst, name)
        } catch (e: Exception) { toast = (e as? UnreadableFile)?.message ?: "Couldn't open that file" }
    }

    /** Whether a 3MF file is a project of OrcaSlicer or Bambu Studio, with settings and plates of its own. */
    private suspend fun isProject(f: File) = withContext(Dispatchers.IO) { runCatching { java.util.zip.ZipFile(f).use { it.getEntry("Metadata/project_settings.config") != null } }.getOrDefault(false) }

    /** What was asked about [pendingProject] is said: it opens as a project of its own ([alone]), or its models join those here. Null drops it. */
    fun openPending(alone: Boolean?) {
        val p = pendingProject ?: return
        pendingProject = null
        if (alone == null) { p.file.delete(); return }
        if (alone) {
            if (!mayLeavePlate()) { p.file.delete(); return }
            newProject()
        }
        viewModelScope.launch {
            try {
                takeIn(p.file, p.name)
                if (alone && modelsTotal > 0 && projectId == null) {
                    val title = p.name.substringBeforeLast('.').trim().ifEmpty { "Project" }
                    saveAsProject(generateSequence(1) { it + 1 }.map { if (it == 1) title else "$title $it" }.first { !projectNameTaken(it) })
                }
            } catch (e: Exception) { toast = "Couldn't open that file" }
        }
    }

    /** Puts what is in the app's own copy [dst] of a file called [name] on the plate. */
    private suspend fun takeIn(dst: File, name: String) {
            var ready: Readied? = null
            val added = try { ready = readied(dst, name); addModelFiles(ready.files, name.substringBeforeLast('.'), ready.names) }
            catch (e: Exception) { dst.delete(); ready?.files?.forEach { it.delete() }; toast = (e as? UnreadableFile)?.message ?: unreadable(name); return }
            if (name.endsWith(".3mf", true)) offerProject(dst, name.substringBeforeLast('.'), added)
            // The dialog about the project's settings says what its models brought along; without one, a note does.
            if (projectOffer == null && toast == null && added.own.any)
                toast = "${if (added.models == 1) "This model" else "These models"} came with ${added.own.words(added.models)}. Select ${if (added.models == 1) "it" else "one"} and tap the sliders to see them."
    }

    // ---------------- the settings a 3MF project was saved with ----------------
    /**
     * A project of OrcaSlicer or Bambu Studio carries the settings it was saved with. The printer in use stays; what
     * the project's author changed on the process and on the filaments is worked out for it and offered, when taking
     * it would change something. [added] says which slots the models of the file print with.
     */
    private suspend fun offerProject(file: File, name: String, added: Added) {
        if (!OrcaCore.loaded || printerPreset.isEmpty()) return
        val used = added.slots.filterKeys { it in slots.indices }.toSortedMap()
        val req = JSONObject().put("path", file.absolutePath).put("printer", printerPreset).put("process", processPreset)
            .put("filaments", JSONArray().apply { for ((slot, k) in used) put(JSONObject().put("file", k).put("preset", slots[slot].preset)) })
        val r = withContext(engine) { runCatching { JSONObject(OrcaCore.projectPlan(req.toString())) }.getOrNull() } ?: return
        if (!r.optBoolean("ok") || !r.optBoolean("has")) return
        fun part(o: JSONObject) = ProjectPart(o.optString("name"), o.optString("preset"), o.optString("kind"),
            o.optJSONObject("edits")?.let { e -> e.keys().asSequence().associateWith { e.getString(it) } } ?: emptyMap())
        val byFile = r.optJSONArray("filaments")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }?.associateBy { it.optInt("file") } ?: emptyMap()
        val sameModel = r.optBoolean("sameModel")
        val left = r.optJSONObject("left")
        val offer = ProjectOffer(
            name, r.optString("model").ifBlank { r.optString("printer") }, sameModel, r.optDouble("nozzle", 0.0), r.optDouble("ownNozzle", 0.0),
            part(r.getJSONObject("process")),
            used.mapNotNull { (slot, k) -> byFile[k]?.let { ProjectFilament(slot, it.optString("type"), argb(it.optString("colour")), part(it)) } },
            added.numbered,
            // the plate on the printer is the user's to say; only a project for this very model may ask for another
            r.optString("bedType").takeIf { sameModel && multiBed && it.isNotEmpty() && it != bedType },
            left?.optInt("gcode") ?: 0, left?.optInt("unknown") ?: 0, left?.optInt("printer") ?: 0, added.own, added.models)
        if (projectChangesProcess(offer) || offer.filaments.any { projectChangesFilament(it) }) projectOffer = offer
        // nothing to take, yet the plate would print in another material than the project's: that much is said
        else offer.filaments.firstNotNullOfOrNull { it.noPreset }?.let { toast = it }
    }

    /**
     * Whether [part] of a project says something about a choice that is [preset] now. It doesn't when it comes to the
     * same preset and brings no changes of its author's: the edits made here then stay as they are.
     */
    private fun projectSays(part: ProjectPart, preset: String) = part.preset != preset || part.edits.isNotEmpty()

    /** Whether taking the process of [o] would change what the plate prints with. */
    fun projectChangesProcess(o: ProjectOffer) =
        (projectSays(o.process, processPreset) && (o.process.preset != processPreset || o.process.edits != overrides["print"]!!.toMap())) || o.bedType != null

    /** The unsaved changes to the process that taking the process of [o] would drop. */
    fun projectDropsEdits(o: ProjectOffer) = overrides["print"]!!.let { mine -> if (projectSays(o.process, processPreset) && mine.toMap() != o.process.edits) mine.size else 0 }

    /** Whether taking filament [f] of a project would change what its slot prints with. A colour alone is no reason to ask. */
    fun projectChangesFilament(f: ProjectFilament): Boolean {
        val slot = slots.getOrNull(f.slot) ?: return false
        return projectSays(f.part, slot.preset) && (f.part.preset != slot.preset || f.part.edits != slot.overrides.toMap())
    }

    /**
     * Takes the settings of a project: its process with the author's changes as edits on top, and its filaments. The
     * edits show as unsaved changes like any others, so they can be looked at, undone one by one or saved as a preset.
     */
    fun applyProject(o: ProjectOffer, process: Boolean, filaments: Boolean) {
        if (process) {
            if (projectSays(o.process, processPreset) && o.process.preset in processes) {
                processPreset = o.process.preset
                overrides["print"]!!.apply { clear(); putAll(o.process.edits) }
            }
            o.bedType?.let { overrides["project"]!!["curr_bed_type"] = it }
        }
        if (filaments) for (f in o.filaments) {
            val slot = slots.getOrNull(f.slot) ?: continue
            if (projectSays(f.part, slot.preset) && f.part.preset in this.filaments) {
                slot.preset = f.part.preset
                slot.overrides.clear(); slot.overrides.putAll(f.part.edits)
            }
            if (o.colours && f.color != 0) slot.color = f.color
        }
        projectOffer = null
        presetRev++
        save(); markDirty()
        toast = "The project's settings are in use. They show as changes under ${if (process && filaments) "Process and Filament" else if (process) "Process" else "Filament"}."
    }

    /**
     * Several files as one model: each file is a part of it, placed where the file itself puts it, the way files
     * exported together from one design fit. Every part can then print with its own filament.
     */
    fun importJoined(uris: List<Uri>) = viewModelScope.launch {
        boot.join()
        val copies = ArrayList<File>()
        try {
            val names = uris.map { displayName(it) }
            val called = ArrayList<String>()
            for ((i, uri) in uris.withIndex()) {
                val r = readied(copyIn(uri, names[i]), names[i])
                copies.addAll(r.files); called.addAll(r.names?.takeIf { it.size > 1 } ?: listOf(names[i].substringBeforeLast('.')))
            }
            addModelFiles(copies, names.first().substringBeforeLast('.'), called)
        } catch (e: Exception) {
            copies.forEach { it.delete() }
            toast = "Couldn't read those files as one model. Supported: STL, STEP, 3MF, OBJ and AMF."
        }
    }

    /** One more file for the selected model: it becomes a part of it, where the file itself puts it. */
    fun importPart(uri: Uri) = viewModelScope.launch {
        val o = selected ?: return@launch
        val name = displayName(uri)
        var dst: List<File> = emptyList()
        busy = "Adding ${name.substringBeforeLast('.')}"
        try {
            dst = listOf(copyIn(uri, name))
            val ready = readied(dst[0], name)
            dst = ready.files
            val m = withContext(engine) { loadModel(o.sources.map { File(it) } + dst, o.pick) }
            val had = o.parts.size
            if (m.parts.size <= had) throw IllegalArgumentException("nothing printable in $name")
            // the parts the model already had keep their names and filaments; one new part takes the file's name
            val parts = m.parts.mapIndexed { i, p ->
                if (i < had) o.parts[i] else if (m.parts.size == had + 1) p.copy(name = name.substringBeforeLast('.')) else ready.names?.getOrNull(i - had)?.let { p.copy(name = it) } ?: p
            }
            // The centre of the model moves with what was added: shift it back so the parts it had stay where they
            // are on the plate. The two meshes start with the same triangle, each measured from its own centre.
            val d = if (o.mesh.triangles.size >= 3 && m.mesh.triangles.size >= 3)
                Mat3.apply(o.xf, o.mesh.triangles[0] - m.mesh.triangles[0], o.mesh.triangles[1] - m.mesh.triangles[1], o.mesh.triangles[2] - m.mesh.triangles[2])
            else floatArrayOf(0f, 0f, 0f)
            // likewise what the model had of its own; what the added file gives its own parts and modifiers comes with them
            val n = o.copy(sources = o.sources + dst.map { it.absolutePath }, mesh = m.mesh, x = o.x + d[0], y = o.y + d[1], parts = parts,
                partSlots = List(parts.size) { o.partSlot(it) }, paints = m.paints, stance = o.stance?.let { carried(o, it, d) },
                paintSlots = m.paints.map { k -> o.paintSlot(o.paints.indexOf(k)) }, rb = m.mesh.rotatedBounds(o.xf), marks = m.marks,
                partSettings = List(parts.size) { if (it < had) o.settingsOf(it) else m.partSettings.getOrElse(it) { emptyMap() } },
                // the shapes on it are measured from the centre too: they move back by as much as it moved
                extras = o.extras.map { e ->
                        if (o.mesh.triangles.size < 3 || m.mesh.triangles.size < 3) e
                        else e.copy(shape = e.shape.shifted(m.mesh.triangles[0] - o.mesh.triangles[0], m.mesh.triangles[1] - o.mesh.triangles[1], m.mesh.triangles[2] - o.mesh.triangles[2]))
                    } + shapesOf(m, from = o.sources.count { !it.endsWith(PAINT_EXT) }))
            update(o.id) { n }
            focusPart = parts.size - 1
            commitPlate()
        } catch (e: Exception) {
            dst.forEach { it.delete() }
            toast = if (isGcode(name)) "That is a sliced file, not a model" else "Couldn't read $name as a part. Supported: STL, STEP, 3MF, OBJ and AMF."
        } finally { busy = null }
    }

    /**
     * Puts what is in [files] on the plate. One file can hold several models (a project saved with a few objects):
     * each becomes a model of its own. Several files are one model, each file a part of it ([partNames]).
     */
    suspend fun addModelFiles(files: List<File>, name: String, partNames: List<String>? = null, colours: List<Int>? = null): Added {
        busy = "Opening $name"
        try {
            val joined = files.size > 1
            val read = withContext(engine) { if (joined) loadModels(files, -1) else loadModels(files, -2) }
            val all = read.models
            val models = all.withIndex().filter { it.value != null && it.value!!.mesh.triangleCount > 0 }
            if (models.isEmpty()) throw IllegalArgumentException("no triangles in $name")
            val numbered = ensureSlots(models.map { it.value!! }, read.colours)
            val paths = files.map { it.absolutePath }
            val inkSlots = colours?.let { slotsIn(it) }
            // put together in the assembly view of the program that wrote the file: that comes along when it says something
            val together = !joined && models.size > 1 && models.any { it.value?.stance != null && it.value?.stanceAsPlaced == false }
            val made = models.map { (k, loaded) ->
                val m = loaded!!
                // files joined by hand are named by the user's files, whatever is written inside them
                val parts = if (partNames != null && partNames.size == m.parts.size) m.parts.mapIndexed { i, p -> p.copy(name = partNames[i]) } else m.parts
                val (own, partSlots, paintSlots) = if (inkSlots != null && inkSlots.size == m.parts.size) Triple(inkSlots[0], inkSlots.map { if (it == inkSlots[0]) -1 else it }, emptyList()) else slotsFor(m, numbered)
                // what the file gives the model of its own comes with it: its settings, modifiers and height ranges
                PlacedObject(nextId++, if (models.size == 1) name else m.name.ifBlank { "$name ${k + 1}" }, paths, if (joined || all.size == 1) -1 else k, m.mesh,
                    bed.w / 2 + bed.originX, bed.d / 2 + bed.originY, filament = own, parts = parts, partSlots = partSlots, paints = m.paints, paintSlots = paintSlots, marks = m.marks,
                    settings = m.settings, partSettings = m.partSettings, extras = shapesOf(m), ranges = m.ranges, layers = m.layers?.let { LayerRecipe(byHand = true, hand = it) },
                    stance = m.stance.takeIf { together })
            }
            // A project of several plates: the models of its first plate join the plate on screen, and each plate
            // after it becomes a plate of this project, laid out the way the file has it.
            val origins = models.map { it.value!!.origin }
            val filePlate = models.map { it.value!!.plate }
            val usedPlates = filePlate.filter { it >= 0 }.distinct().sorted()
            val groups = if (joined || usedPlates.size < 2) listOf(made.indices.toList())
                else usedPlates.mapIndexed { n, k -> made.indices.filter { filePlate[it] == k || (n == 0 && filePlate[it] < 0) } }
            val wasEmpty = objects.isEmpty()
            val here = groups.first().map { made[it] }
            if (here.size == 1) place(here[0])
            else laidOut(here, groups.first().map { origins[it] }, objects.map { it.footprint() } + listOfNotNull(tower?.footprint()))?.let { objects.addAll(it) } ?: here.forEach { place(it) }
            // what a plate of the file prints with in place of its project's settings; a kind of plate only where the printer has several
            fun ownOf(k: Int) = read.own.getOrNull(k)?.settings.orEmpty().filterKeys { it != PlateTab.BED || multiBed }
            val takes = usedPlates.firstOrNull() ?: 0
            if (wasEmpty && !joined && plates[plateAt].settings.isEmpty() && read.own.getOrNull(takes) != null) {
                plates[plateAt] = plates[plateAt].copy(settings = ownOf(takes), locked = plates[plateAt].locked || read.own[takes].locked)
                if (!plates[plateAt].plain) savePlates()
            }
            val firstNew = plates.size
            for (g in groups.drop(1)) {
                val group = g.map { made[it] }
                if (plates.size >= MAX_PLATES) { group.forEach { place(it) }; continue }
                val at = laidOut(group, g.map { origins[it] }, emptyList())
                // what doesn't fit the bed the way the file lays it out is given its place when the plate is shown
                val text = JSONArray().apply { for (o in at ?: group) put(objectJson(o).apply { if (at == null) put("place", true) }) }
                plates.add(PlateTab(nextPlateId++, read.plates.getOrNull(filePlate[g.first()]).orEmpty().trim().take(40), text.toString(), settings = ownOf(filePlate[g.first()]), locked = read.own.getOrNull(filePlate[g.first()])?.locked == true))
            }
            val more = plates.size - firstNew
            if (more > 0) {
                // an empty, unnamed plate that takes the file's first plate takes its name too
                val name1 = read.plates.getOrNull(usedPlates.first()).orEmpty().trim().take(40)
                if (wasEmpty && plates[plateAt].name.isBlank() && name1.isNotEmpty()) plates[plateAt] = plates[plateAt].copy(name = name1)
                savePlates()
            }
            selectedId = if (made.size == 1) objects.last().id else null
            if (toast == null) {
                if (more > 0) toast = "$name comes on ${more + 1} plates: " +
                    (if (more == 1) "${plateName(firstNew)} was added for its second one." else "${plateName(firstNew)} to ${plateName(plates.size - 1)} were added for the others.")
                else if (made.size > 1) toast = "${made.size} models in $name: each is on the plate as a model of its own."
            }
            persistPlate(); plateDirty()
            // which of the file's filaments each slot now stands for
            val numbers = models.flatMap { (_, m) -> m!!.numbers }.distinct()
            val stands = if (!numbered) mapOf(0 to (numbers.firstOrNull() ?: 1))
                else numbers.filter { it - 1 in slots.indices }.associateBy { it - 1 } + (if (models.any { it.value!!.filament !in 1..slots.size } && 1 !in numbers) mapOf(0 to 1) else emptyMap())
            val own = FileOwn(
                made.count { o -> o.settings.isNotEmpty() || o.partSettings.any { it.isNotEmpty() } }, made.sumOf { o -> o.extras.count { it.isModifier } },
                made.sumOf { o -> o.extras.count { !it.isModifier } }, made.count { it.ranges.isNotEmpty() }, read.profiles, made.count { it.layers?.byHand == true })
            return Added(stands, numbered, own, made.size)
        } finally { busy = null }
    }

    /**
     * What [addModelFiles] put on the plate: the file filament (from 1) each slot it uses stands for, whether the file
     * numbers its colours, what its [models] models brought along of their own.
     */
    class Added(val slots: Map<Int, Int>, val numbered: Boolean, val own: FileOwn, val models: Int)

    /**
     * Models that came out of one file, set down the way the file lays them out, as a group in the middle of a plate
     * where [taken] footprints stand already. Null when that doesn't fit the bed or lands on something there.
     */
    private fun laidOut(made: List<PlacedObject>, origins: List<FloatArray>, taken: List<FloatArray>): List<PlacedObject>? {
        val at = made.mapIndexed { i, o -> o.copy(x = origins[i][0], y = origins[i][1]) }
        val x0 = at.minOf { it.footprint()[0] }; val y0 = at.minOf { it.footprint()[1] }; val x1 = at.maxOf { it.footprint()[2] }; val y1 = at.maxOf { it.footprint()[3] }
        if (x1 - x0 > bed.w || y1 - y0 > bed.d) return null
        val dx = bed.originX + bed.w / 2 - (x0 + x1) / 2; val dy = bed.originY + bed.d / 2 - (y0 + y1) / 2
        val moved = at.map { it.copy(x = it.x + dx, y = it.y + dy) }
        val gap = 2f
        fun clash(a: FloatArray, b: FloatArray) = a[0] < b[2] + gap && a[2] > b[0] - gap && a[1] < b[3] + gap && a[3] > b[1] - gap
        if (moved.any { m -> taken.any { clash(m.footprint(), it) } }) return null
        // models the file has on top of each other (some lie beside its plates) each get a spot of their own instead
        for (i in moved.indices) for (j in 0 until i) if (clash(moved[i].footprint(), moved[j].footprint())) return null
        return moved
    }

    /**
     * What the engine read of one model. [origin] is where its centre sits in the file's own coordinates. What its file
     * gives it of its own: [settings], those of its parts, its modifiers and other unprinted volumes ([extras],
     * which [shapesOf] makes shapes of) and its height ranges. [plate]: which of the file's plates it stands on (from 0), -1
     * when the file doesn't say.
     */
    private class Loaded(
        val name: String, val mesh: Mesh, val parts: List<ModelPart>, val paints: List<Int>, val filament: Int, val origin: FloatArray, val marks: Int = 0,
        val settings: Map<String, String> = emptyMap(), val partSettings: List<Map<String, String>> = emptyList(), val extras: List<FileShape> = emptyList(),
        val ranges: List<HeightRange> = emptyList(), val plate: Int = -1,
        /** Layer heights drawn by hand on the desktop, as [z, layer height…]. */
        val layers: FloatArray? = null,
        /** Where the file has it in the assembly view, and whether that is just where it stands on its plate. */
        val stance: Stance? = null, val stanceAsPlaced: Boolean = false,
    ) {
        /** Every filament number the file names for it: its own, its parts', its painted colours, and those its settings send something to. */
        val numbers: List<Int> get() = (parts.map { it.fileSlot } + paints + filament +
            (listOf(settings) + partSettings + extras.map { it.settings } + ranges.map { it.settings }).flatMap { m -> OWN_SLOT_KEYS.mapNotNull { m[it]?.toIntOrNull() } }).filter { it > 0 }
    }

    /** A volume of a model's file that isn't printed itself: its triangles in the frame of the model's mesh, how the file turned and sized it ([turn]) and which of the model's files it is from. */
    private class FileShape(val name: String, val kind: String, val settings: Map<String, String>, val turn: FloatArray?, val file: Int, val triangles: FloatArray)

    /**
     * The shapes the files of a model bring (those from its file number [from] on), as shapes like the ones made here:
     * they can be moved, sized and changed, and the engine is told to leave the files' own out (see [objectJson]). A
     * form the app doesn't have itself is kept in a file of its own.
     */
    private suspend fun shapesOf(m: Loaded, from: Int = 0): List<ModelExtra> = withContext(Dispatchers.IO) { m.extras.filter { it.file >= from }.mapNotNull { shapeOf(it) } }

    private fun shapeOf(e: FileShape): ModelExtra? {
        val f = MadeShape.found(e.triangles, e.turn) ?: return null
        val art = f.unit?.let { unit -> File(modelsDir, "${System.currentTimeMillis()}_${fileShapes.incrementAndGet()}_shape.stl").let { to -> MadeShape.writeUnit(unit, to); Art(to.absolutePath, e.name, 1f) } }
        return ModelExtra(e.name, e.kind, MadeShape(f.form, f.m, f.at[0], f.at[1], f.at[2], art), settings = e.settings)
    }
    private val fileShapes = java.util.concurrent.atomic.AtomicInteger()

    /**
     * The models in [files] as the engine reads them ([pick] as in [OrcaCore.loadModels]; an entry is null for an object
     * with nothing printable), and the filament colours the file was saved with (ARGB, 0 where unknown). The meshes
     * shown are the ones libslic3r will slice: same loader, same parts, centred on their bounding box like
     * ModelObject::center_around_origin. The Kotlin STL reader is only a fallback when the engine is missing.
     * Runs on the engine thread: painted models are unpacked with deep recursion.
     */
    private fun loadModels(files: List<File>, pick: Int): FileRead {
        val r = if (OrcaCore.loaded) OrcaCore.loadModels(files.joinToString("\n") { it.absolutePath }, pick) else null
        if (r != null && r.size >= 3) {
            val facts = JSONObject(r[0] as String)
            val colours = facts.optJSONArray("colours").strings().map { argb(it) }
            val models = (1 until r.size step 2).map { i ->
                val tri = r[i] as? FloatArray ?: return@map null
                val info = JSONObject(r[i + 1] as String)
                val runs = info.getJSONArray("runs").let { a -> IntArray(a.length()) { a.getInt(it) } }
                val named = info.getJSONArray("parts").let { a -> List(a.length()) { a.getJSONObject(it).let { p -> ModelPart(p.optString("name").ifBlank { "Part ${it + 1}" }, p.optInt("triangles"), p.optInt("filament")) } } }
                // files often give every part the same name (that of the file they were once imported from): number those
                val twice = named.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
                val seen = HashMap<String, Int>()
                val parts = named.map { p -> if (p.name in twice) p.copy(name = "${p.name} ${seen.merge(p.name, 1, Int::plus)}") else p }
                val paints = info.optJSONArray("paints")?.let { a -> List(a.length()) { a.getInt(it) } } ?: emptyList()
                val origin = info.optJSONArray("origin")?.let { a -> FloatArray(3) { a.optDouble(it, 0.0).toFloat() } } ?: FloatArray(3)
                val marks = (if (info.optBoolean("supports")) 1 else 0) or (if (info.optBoolean("seam")) 2 else 0) or (if (info.optBoolean("fuzzy")) 4 else 0)
                // the printable parts come first; what follows them are the volumes that aren't printed themselves
                val printed = (2 until runs.size step 3).sumOf { runs[it] } * 9
                val whole = Mesh(if (tri.size > printed) tri.copyOf(printed) else tri, runs)
                val mesh = whole.centered()
                val rest = if (tri.size > printed) tri.copyOfRange(printed, tri.size) else NO_TRIANGLES
                fun map(o: JSONObject?): Map<String, String> = o?.let { j -> j.keys().asSequence().associateWith { j.optString(it) } } ?: emptyMap()
                val partSettings = info.getJSONArray("parts").let { a -> List(a.length()) { map(a.getJSONObject(it).optJSONObject("settings")) } }
// in the frame of the parts: moved along with them when those were centred here
                val placed = if (mesh === whole || rest.isEmpty()) rest else Mesh.moved(rest, whole.center())
                var at = 0
                val extras = info.optJSONArray("extras")?.let { a -> List(a.length()) { a.getJSONObject(it).let { e ->
                    val end = (at + e.optInt("triangles") * 9).coerceAtMost(placed.size)
                    val turn = e.optJSONArray("m")?.takeIf { it.length() == 9 }?.let { m -> FloatArray(9) { m.optDouble(it, 0.0).toFloat() } }
                    FileShape(e.optString("name"), e.optString("kind"), map(e.optJSONObject("settings")), turn, e.optInt("file"), placed.copyOfRange(at.coerceAtMost(end), end)).also { at = end }
                } } } ?: emptyList()
                val ranges = info.optJSONArray("ranges")?.let { a -> List(a.length()) { a.getJSONObject(it).let { r -> HeightRange(r.optDouble("from", 0.0).toFloat(), r.optDouble("to", 0.0).toFloat(), map(r.optJSONObject("settings"))) } } } ?: emptyList()
                Loaded(info.optString("name"), mesh, parts, paints, info.optInt("filament"), origin, marks, map(info.optJSONObject("settings")), partSettings, extras,
                    ranges.sortedBy { it.from }, info.optInt("plate", -1), handLayers(info.optJSONArray("layers")),
                    stanceIn(info.optJSONObject("stance")), info.optJSONObject("stance")?.optBoolean("placed") == true)
            }
            return FileRead(models, colours, (facts.optInt("profiles") - models.count { it?.layers != null }).coerceAtLeast(0), facts.optJSONArray("plates").strings(),
                facts.optJSONArray("plateOwn")?.let { a -> List(a.length()) { k -> a.optJSONObject(k).let { o -> PlateOwn(PlateTab.settingsIn(o?.optJSONObject("config")), o?.optBoolean("locked") == true) } } } ?: emptyList())
        }
        val f = files.singleOrNull()?.takeIf { it.name.endsWith(".stl", true) } ?: throw IllegalArgumentException("Orca couldn't read ${files.first().name}")
        val mesh = Mesh.loadStl(f).centered()
        return FileRead(listOf(Loaded(f.nameWithoutExtension, mesh, listOf(ModelPart(f.nameWithoutExtension, mesh.triangleCount)), emptyList(), 0, FloatArray(3))), emptyList(), 0, emptyList())
    }

    /**
     * What the engine read of a set of files: the models, the filament colours they were saved with, how many models
     * have layer heights drawn by hand that didn't come along (several models read as one), and the names of the file's plates when it has several.
     */
    private class FileRead(val models: List<Loaded?>, val colours: List<Int>, val profiles: Int, val plates: List<String>, val own: List<PlateOwn> = emptyList())

    /** What a plate of a file has of its own (see [PlateTab]). */
    private class PlateOwn(val settings: Map<String, String>, val locked: Boolean)

    /** [z, layer height…] out of a file or a saved plate, if there is a usable one. */
    private fun handLayers(a: JSONArray?): FloatArray? = a?.takeIf { it.length() >= 4 && it.length() % 2 == 0 }?.let { FloatArray(it.length()) { i -> it.optDouble(i, 0.0).toFloat() } }

    /** "#RRGGBB" or "#RRGGBBAA" as opaque ARGB; 0 for anything else. */
    private fun argb(c: String) = c.removePrefix("#").take(6).takeIf { it.length == 6 }?.toIntOrNull(16)?.let { it or 0xFF000000.toInt() } ?: 0

    /** One model: everything in [files], or the object [pick] of the first of them. */
    private fun loadModel(files: List<File>, pick: Int = -1): Loaded =
        loadModels(files, pick).models.firstOrNull() ?: throw IllegalArgumentException("nothing printable in ${files.first().name}")

    /**
     * A file that comes in several colours (painted, or part by part) names them by filament number. Returns whether
     * [models] do, after adding the slots they need beyond the loaded ones, in the file's own colours where it gives
     * them: the models then show and print as designed once those slots have their material.
     */
    private fun ensureSlots(models: List<Loaded>, colours: List<Int>): Boolean {
        val numbers = models.flatMap { it.numbers }.distinct()
        if (numbers.size < 2 && models.all { it.paints.isEmpty() }) return false
        val wanted = numbers.max().coerceAtMost(MAX_SLOTS)
        val before = slots.size
        while (slots.size < wanted) {
            val i = slots.size
            val color = colours.getOrNull(i)?.takeIf { it != 0 } ?: SLOT_COLORS.firstOrNull { c -> slots.none { it.color == c } } ?: SLOT_COLORS[i % SLOT_COLORS.size]
            slots.add(FilamentSlot(slots[0].preset, color, slots[0].overrides.toMap()))
        }
        if (slots.size > before) {
            save(); results.clear(); refusals.clear()
            toast = (if (slots.size - before == 1) "This file comes in ${numbers.size} colours: filament ${slots.size} was added for it."
                     else "This file comes in ${numbers.size} colours: filaments ${before + 1} to ${slots.size} were added for it.") + " Give them their material under Filament."
        }
        return true
    }

    /**
     * The filaments a freshly loaded model starts with: its own slot, one per part (-1 = the model's) and one per
     * painted colour. With [numbered] the file's filament numbers are followed; otherwise it is all the first slot.
     */
    private fun slotsFor(m: Loaded, numbered: Boolean): Triple<Int, List<Int>, List<Int>> {
        if (!numbered) return Triple(0, emptyList(), emptyList())
        val own = (m.filament - 1).takeIf { it in slots.indices } ?: 0
        val partSlots = m.parts.map { p -> (p.fileSlot - 1).takeIf { it in slots.indices && it != own } ?: -1 }
        val paintSlots = m.paints.map { k -> (k - 1).takeIf { it in slots.indices } ?: -1 }
        return Triple(own, partSlots, paintSlots)
    }

    fun isOutside(o: PlacedObject): Boolean {
        val f = o.footprint(); val e = 0.01f
        return f[0] < bed.originX - e || f[1] < bed.originY - e || f[2] > bed.originX + bed.w + e || !bed.endless && f[3] > bed.originY + bed.d + e || o.size()[2] > bed.h + e
    }

    fun update(id: Long, f: (PlacedObject) -> PlacedObject) {
        val i = objects.indexOfFirst { it.id == id }; if (i < 0) return
        objects[i] = f(objects[i]); plateDirty()
    }

    /** A move or an edit is finished: save it, and get the prime tower out of the way if something now sits on it. */
    fun commitPlate() { settleTower(); persistPlate(); wrapLoose() }

    fun delete(id: Long) {
        val gone = objects.filter { it.id == id }.flatMap { it.allFiles }
        objects.removeAll { it.id == id }
        if (selectedId == id) { selectedId = null; layFlatMode = false; artToPlace = null; cutPlan = null }
        persistPlate(); plateDirty(); dropUnused(gone)
    }

    /**
     * Every model on the plate is a private copy of the file the user picked. Once nothing uses a copy (copies of an
     * object share one, and so do a project and its duplicate), it is only wasted space: neither a plate of this
     * project nor any saved project. The open project counts as the plates it has now, not as it was last written.
     * The user's own file is never touched.
     */
    private fun dropUnused(paths: Collection<String>) {
        val used = objects.flatMapTo(HashSet()) { it.allFiles }
        partPast.forEach { used.addAll(it.before.allFiles) }
        val kept = projects.filter { it.id != projectId }.flatMapTo(HashSet()) { it.files }
        // the plates that aren't on screen keep theirs too
        plates.forEachIndexed { i, p -> if (i != plateAt) kept.addAll(p.files) }
        for (path in paths) if (path !in used) File(path).let { if (it.parentFile == modelsDir && it.name !in kept) it.delete() }
    }

    fun duplicate(id: Long) {
        val o = objects.firstOrNull { it.id == id } ?: return
        // in the assembly view the copy is beside it too, not inside it
        place(o.copy(id = nextId++, stance = null), near = o); selectedId = objects.last().id; persistPlate(); plateDirty()
    }

    /**
     * Where the footprint of [o] can stand on a plate where [taken] footprints stand already: the centre of the free
     * spot nearest to ([mx], [my]), or null when there is none.
     */
    private fun freeSpot(o: PlacedObject, taken: List<FloatArray>, mx: Float, my: Float, gap: Float): Pair<Float, Float>? {
        val s = o.size(); val hw = s[0] / 2; val hd = s[1] / 2
        fun free(x: Float, y: Float): Boolean {
            if (x - hw < bed.originX || y - hd < bed.originY || x + hw > bed.originX + bed.w || y + hd > bed.originY + bed.d) return false
            return taken.none { f -> x - hw < f[2] + gap && x + hw > f[0] - gap && y - hd < f[3] + gap && y + hd > f[1] - gap }
        }
        var best: Pair<Float, Float>? = null; var bestD = Float.MAX_VALUE
        val step = 4f
        var y = bed.originY + hd
        while (y <= bed.originY + bed.d - hd + 0.01f) {
            var x = bed.originX + hw
            while (x <= bed.originX + bed.w - hw + 0.01f) {
                val d = (x - mx) * (x - mx) + (y - my) * (y - my)
                if (d < bestD && free(x, y)) { bestD = d; best = x to y }
                x += step
            }
            y += step
        }
        if (best == null && free(mx, my)) best = mx to my
        return best
    }

    /**
     * Adds an object at the free spot nearest to the middle of the plate (or to [near]), leaving everything else where
     * the user put it. Only when there's no room left does the whole plate get re-arranged.
     */
    private fun place(o: PlacedObject, near: PlacedObject? = null) {
        // footprint box centre relative to the object's position (differs once it is rotated)
        val cx = (o.rb[0] + o.rb[3]) / 2; val cy = (o.rb[1] + o.rb[4]) / 2
        val nf = near?.footprint()
        val mx = if (nf != null) (nf[0] + nf[2]) / 2 else bed.originX + bed.w / 2
        val my = if (nf != null) (nf[1] + nf[3]) / 2 else bed.originY + bed.d / 2
        val spot = freeSpot(o, objects.map { it.footprint() } + listOfNotNull(tower?.footprint()), mx, my, gapOn(plateAt))
        if (spot != null) objects.add(o.copy(x = spot.first - cx, y = spot.second - cy))
        else { objects.add(o); if (plateLocked) settleTower() else arrange() }
    }

    fun clearPlate() {
        val gone = objects.flatMap { it.allFiles }
        objects.clear(); selectedId = null; cutPlan = null; persistPlate(); plateDirty(); dropUnused(gone)
    }

    /** After the bed changed: keep the layout, centred on the new bed; re-arrange only if something no longer fits. */
    private fun refitPlate(old: Bed) {
        if (old == bed) return
        val dx = (bed.originX + bed.w / 2) - (old.originX + old.w / 2); val dy = (bed.originY + bed.d / 2) - (old.originY + old.d / 2)
        // the plates that aren't on screen move along; what no longer fits on one is arranged when it is shown
        shiftParked(dx, dy)
        if (objects.isEmpty()) return
        for (i in objects.indices) objects[i] = objects[i].copy(x = objects[i].x + dx, y = objects[i].y + dy)
        tower = tower?.let { it.copy(x = it.x + dx, y = it.y + dy) }
        if (!plateLocked && objects.any { isOutside(it) }) arrange() else { settleTower(); persistPlate() }
    }

    /** What the chosen process says of the print order, and the room (mm) the print head of the printer needs beside a finished model. */
    private var processOrder by mutableStateOf("")
    private var headRoom by mutableStateOf(0f)

    /** Whether the models of plate [i] are printed one after the other: by its own setting, or by the process. */
    fun oneByOne(i: Int) = (plates.getOrNull(i)?.settings?.get(PlateTab.ORDER) ?: overrides["print"]!!["print_sequence"] ?: processOrder) == "by object"

    /** How far apart (mm) models have to stand on plate [i]: printed one by one, the head has to pass between them. */
    fun gapOn(i: Int): Float = if (!oneByOne(i)) MODEL_GAP else max(MODEL_GAP, (overrides["printer"]!!["extruder_clearance_radius"]?.toFloatOrNull() ?: headRoom) + 1f)

    /** Shelf packing of the bounding-box footprints, biggest first, centred on the bed. */
    fun arrange() {
        if (objects.isEmpty()) return
        if (plateLocked) { toast = "${plateName(plateAt)} is locked: its models stay where they are"; return }
        val items = objects.sortedByDescending { it.size().let { s -> s[0] * s[1] } }
        val placed = ArrayList<Triple<PlacedObject, Float, Float>>() // object + centre of its footprint box
        var maxW = 0f; var totalH = 0f
        fun shelve(gap: Float) {
            placed.clear(); maxW = 0f
            var x = 0f; var y = 0f; var rowH = 0f
            for (o in items) {
                val s = o.size(); val w = s[0]; val d = s[1]
                if (x > 0 && x + w > bed.w) { x = 0f; y += rowH + gap; rowH = 0f }
                placed.add(Triple(o, x + w / 2, y + d / 2))
                x += w + gap; rowH = max(rowH, d); maxW = max(maxW, x - gap)
            }
            totalH = y + rowH
        }
        val gap = gapOn(plateAt)
        shelve(gap)
        if (totalH > bed.d && gap > MODEL_GAP) { shelve(MODEL_GAP); toast = "There isn't enough room on the plate to print these one by one" }
        val ox = bed.originX + (bed.w - maxW) / 2; val oy = bed.originY + (bed.d - totalH) / 2
        for ((o, px, py) in placed) {
            val i = objects.indexOfFirst { it.id == o.id }
            // the footprint box centre is offset from the mesh centre once the object is rotated
            val cx = (o.rb[0] + o.rb[3]) / 2; val cy = (o.rb[1] + o.rb[4]) / 2
            objects[i] = objects[i].copy(x = ox + px - cx, y = oy + py - cy)
        }
        settleTower(); persistPlate(); plateDirty()
    }

    // ---------------- prime tower ----------------
    /** What every nozzle of the printer reaches (x0, y0, x1, y1), where that is less than the plate: the tower has to stand in it. */
    private var shared: FloatArray? = null

    /** From the preset's areas, one for each nozzle: "0x0,325x0,325x320,0x320#25x0,…". */
    private fun sharedArea(said: String): FloatArray? {
        val areas = said.split('#').map { a -> a.split(',').mapNotNull { p -> p.split('x').mapNotNull { it.trim().toFloatOrNull() }.takeIf { it.size == 2 } } }.filter { it.size > 2 }
        if (areas.size < 2) return null
        return floatArrayOf(areas.maxOf { a -> a.minOf { it[0] } }, areas.maxOf { a -> a.minOf { it[1] } }, areas.minOf { a -> a.maxOf { it[0] } }, areas.minOf { a -> a.maxOf { it[1] } }).takeIf { it[0] < it[2] && it[1] < it[3] }
    }

    /** Where the tower may stand, models aside. */
    private fun towerRoom(): FloatArray {
        val b = floatArrayOf(bed.originX, bed.originY, bed.originX + bed.w, bed.originY + bed.d); val s = shared ?: return b
        return floatArrayOf(max(b[0], s[0]), max(b[1], s[1]), min(b[2], s[2]), min(b[3], s[3]))
    }

    private fun towerFits(t: Tower): Boolean {
        val f = t.footprint(); val gap = 4f; val room = towerRoom()
        if (f[0] < room[0] || f[1] < room[1] || f[2] > room[2] || f[3] > room[3]) return false
        return objects.none { o -> val b = o.footprint(); f[0] < b[2] + gap && f[2] > b[0] - gap && f[1] < b[3] + gap && f[3] > b[1] - gap }
    }

    /** The tower where it is if nothing is in its way there, otherwise at the nearest spot that is clear. */
    private fun cleared(t: Tower): Tower {
        if (towerFits(t)) return t
        var best: Tower? = null; var bestD = Float.MAX_VALUE
        val step = 4f; val room = towerRoom()
        var y = room[1] + t.brim
        while (y <= room[3] - t.d - t.brim + 0.01f) {
            var x = room[0] + t.brim
            while (x <= room[2] - t.w - t.brim + 0.01f) {
                val d = (x - t.x) * (x - t.x) + (y - t.y) * (y - t.y)
                if (d < bestD) { val c = t.copy(x = x, y = y); if (towerFits(c)) { bestD = d; best = c } }
                x += step
            }
            y += step
        }
        return best ?: t
    }

    /**
     * Puts the tower where all of what Orca built of it fits: [box] is how far that reaches from the tower's position
     * (min x, min y, max x, max y). False if there is no such place.
     */
    private fun towerMovedIn(box: JSONArray): Boolean {
        val t = tower ?: return false
        val b = FloatArray(4) { box.optDouble(it).toFloat() }
        // a millimetre to spare: the next one may come out a hair different
        val c = cleared(Tower(t.x + b[0] - 1f, t.y + b[1] - 1f, b[2] - b[0] + 2f, b[3] - b[1] + 2f, 0f, t.h))
        if (!towerFits(c)) return false
        tower = t.copy(x = c.x - b[0] + 1f, y = c.y - b[1] + 1f); saveTower()
        return true
    }

    private fun settleTower() {
        val t = tower ?: return
        val c = cleared(t)
        if (c != t) { tower = c; saveTower() }
    }

    fun moveTower(dx: Float, dy: Float) { tower = tower?.let { it.copy(x = it.x + dx, y = it.y + dy) }; forgetResult(plateAt); dirtySinceSlice = true; resultPlate = null }

    private fun towerJson() = tower?.let { JSONObject().put("x", it.x.toDouble()).put("y", it.y.toDouble()) }

    private fun saveTower() { tower?.let { prefs.edit().putString("tower", "${it.x},${it.y}").apply(); touchProject() } }

    /**
     * Asks Orca what this plate needs besides the models: whether a prime tower is printed and how big, and the purge
     * volumes between the filaments. Runs a moment after the last change, so dragging doesn't queue up requests.
     */
    private fun refreshPlateInfo() {
        infoJob?.cancel()
        if (slots.size < 2 || !coreReady || printerPreset.isEmpty()) { tower = null; flush = emptyList(); settingSlots = emptySet(); return }
        infoJob = viewModelScope.launch {
            delay(250)
            val req = plateConfigJson().put("objects", JSONArray().apply {
                for (o in objects) put(JSONObject().put("filaments", JSONArray(o.usedSlots().map { it.coerceIn(0, slots.size - 1) + 1 })).put("h", o.size()[2].toDouble()).apply {
                    // settings of its own may send supports, a kind of line or a modifier's share of it to another filament
                    if (o.settings.isNotEmpty()) put("config", JSONObject(o.settings))
                    val scopes = o.ownScopes().drop(1).filter { it.isNotEmpty() }
                    if (scopes.isNotEmpty()) put("scopes", JSONArray().apply { for (m in scopes) put(JSONObject(m)) })
                })
            })
            val r = withContext(engine) { JSONObject(OrcaCore.plateInfo(req.toString())) }
            if (!r.optBoolean("ok")) { tower = null; return@launch }
            flush = r.optJSONArray("flush")?.let { a -> List(a.length()) { a.getDouble(it).toFloat() } } ?: emptyList()
            settingSlots = r.optJSONArray("used")?.let { a -> (0 until a.length()).mapTo(HashSet()) { a.getInt(it) } } ?: emptySet()
            val t = r.optJSONObject("tower")
            if (t == null || !t.optBoolean("printed")) { tower = null; return@launch }
            val w = t.getDouble("w").toFloat(); val d = t.getDouble("d").toFloat()
            val brim = t.optDouble("brim", 0.0).toFloat().coerceAtLeast(0f); val h = t.optDouble("h", 0.0).toFloat()
            val old = tower
            if (old != null) {
                // only the size follows the settings; the tower moves when it is dragged, when something lands on it, or when
                // it has grown (another colour, a taller model) past the edge of the plate or into a model
                val grown = old.copy(w = w, d = d, brim = brim, h = h)
                tower = if (grown != old) cleared(grown) else old
                if (tower?.let { it.x != old.x || it.y != old.y } == true) saveTower()
            } else {
                // first time: where it was last left, else the back-right corner; whichever it is, clear of the models
                val saved = prefs.getString("tower", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 2 }
                val room = towerRoom()
                val x = saved?.get(0) ?: (room[2] - w - brim - 10f)
                val y = saved?.get(1) ?: (room[3] - d - brim - 10f)
                tower = cleared(Tower(x, y, w, d, brim, h))
            }
        }
    }

    // ---------------- several plates ----------------
    /** What plate [i] is called: the name it was given, or its number. */
    fun plateName(i: Int) = plates.getOrNull(i)?.name?.takeIf { it.isNotBlank() } ?: "Plate ${i + 1}"

    /** How many models stand on plate [i]. */
    fun plateModels(i: Int) = if (i == plateAt) objects.size else plates.getOrNull(i)?.count ?: 0

    /** The models of the whole project, on all of its plates. */
    val modelsTotal: Int get() = plates.indices.sumOf { plateModels(it) }

    /** The plates as they were left, read (again) into what the screen shows: at start-up and when a project is opened. */
    private fun loadPlates() {
        plates.clear(); around.clear()
        val saved = prefs.getString("plates", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        saved?.optJSONArray("list")?.let { list ->
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                plates.add(PlateTab(nextPlateId++, o.optString("name"), o.optJSONArray("objects")?.toString() ?: "[]", o.optString("tower").takeIf { it.isNotEmpty() },
                    PlateTab.settingsIn(o.optJSONObject("own")), o.optBoolean("locked")))
            }
        }
        if (plates.isEmpty()) plates.add(PlateTab(nextPlateId++, ""))
        plateAt = (saved?.optInt("at") ?: 0).coerceIn(0, plates.size - 1)
        resultPlate = null; results.clear(); refusals.clear()
    }

    /**
     * The plates as they are kept between runs: their names, and for all but the one on screen their models and
     * tower (that one's are under "plate" and "tower"). Null while there is only the one, unnamed: nothing more is
     * kept then than before a project could have several.
     */
    private fun platesText(): String? {
        if (plates.size == 1 && plates[0].plain) return null
        return JSONObject().put("at", plateAt).put("list", JSONArray().apply {
            plates.forEachIndexed { i, p ->
                put(JSONObject().put("name", p.name).apply {
                    if (p.settings.isNotEmpty()) put("own", JSONObject(p.settings))
                    if (p.locked) put("locked", true)
                    if (i != plateAt) { put("objects", runCatching { JSONArray(p.objects) }.getOrDefault(JSONArray())); p.tower?.let { put("tower", it) } }
                })
            }
        }).toString()
    }

    private fun savePlates() {
        val text = platesText()
        prefs.edit().apply { if (text == null) remove("plates") else putString("plates", text) }.apply()
        touchProject()
    }

    /** The plate on screen as it would be saved, put among the parked ones: done before another takes the screen. */
    private fun parkPlate() {
        plates[plateAt] = plates[plateAt].copy(objects = JSONArray().apply { for (o in objects) put(objectJson(o)) }.toString(),
            tower = tower?.let { "${it.x},${it.y}" } ?: prefs.getString("tower", null))
        // still in the view when every plate is
        val p = plates[plateAt]
        if (platesAround && objects.sumOf { it.mesh.triangleCount } <= aroundRoom) around[p.id] = Around(p.objects, objects.toList(), emptyList(), tower, true)
    }

    /**
     * Puts plate [i] on screen in place of the one there, which the caller has parked or let go. Its models are
     * read by the engine again, the way the plate comes back when the app starts.
     */
    private suspend fun bringPlate(i: Int) {
        val p = plates[i]
        plateAt = i
        plateReady = false
        try {
            // one write: should the app be closed right now, no plate is both on screen and parked, or neither
            prefs.edit().apply {
                putString("plate", p.objects)
                if (p.tower != null) putString("tower", p.tower) else remove("tower")
                val text = platesText()
                if (text == null) remove("plates") else putString("plates", text)
            }.apply()
            plates[i] = p.copy(objects = "[]", tower = null)
            // what the screen still holds of the plate being left
            sheet = Sheet.None; selectedId = null; layFlatMode = false; artToPlace = null; cutPlan = null; towerSelected = false; focusPart = null; focusPaint = null
            leavePreview()
            infoJob?.cancel()
            objects.clear(); tower = null
            // in the view of all plates its models are there already
            val here = around.remove(p.id)?.takeIf { it.text == p.objects && it.ready }
            if (here != null) { objects.addAll(here.objects); tower = here.tower } else restorePlate()
        } finally { plateReady = true }
        // the bed may have changed while the plate wasn't on screen
        if (!plates[i].locked && objects.any { isOutside(it) }) arrange()
        // the G-code at hand is this plate's again when it was sliced from it and nothing has changed since
        dirtySinceSlice = p.id !in results
        refreshPlateInfo()
        touchProject()
    }

    // ---- every plate in the view at once
    /**
     * What stands on a plate beside the one on screen, for the view of all plates: its models as read from [text], the
     * footprints (minX, minY, maxX, maxY) of those there was no memory for, and its prime tower as far as it is known.
     * [ready]: that is all there is to it, and the plate can take the screen as it is, without being read again. [at]: which
     * of the models in [text] each of [objects] is.
     */
    class Around(val text: String, val objects: List<PlacedObject>, val missing: List<FloatArray>, val tower: Tower?, val ready: Boolean, val at: List<Int> = objects.indices.toList()) {
        val triangles = objects.sumOf { it.mesh.triangleCount }
    }
    /** Show every plate of the project in the 3D view, side by side as the desktop does, rather than the one on screen alone. */
    var allPlates by mutableStateOf(prefs.getBoolean("all_plates", false)); private set
    fun showAllPlates(on: Boolean) { allPlates = on; prefs.edit().putBoolean("all_plates", on).apply() }
    /** Whether that is what the view shows now: with one plate there is nothing beside it. */
    val platesAround: Boolean get() = allPlates && plates.size > 1

    /** How far plate [i] stands from the one on screen, in mm to the right and to the back: the desktop's grid, with a fifth of a plate between two. */
    fun plateOffset(i: Int): FloatArray {
        val cols = kotlin.math.ceil(kotlin.math.sqrt(plates.size.toDouble())).toInt().coerceAtLeast(1)
        return floatArrayOf((i % cols - plateAt % cols) * bed.w * 1.2f, -(i / cols - plateAt / cols) * bed.d * 1.2f)
    }
    /** The plate at a point of the view of all plates, in mm from the front left corner of the one on screen; -1 between them. */
    fun plateUnder(x: Float, y: Float): Int = plates.indices.firstOrNull { i -> plateOffset(i).let { x >= it[0] && x <= it[0] + bed.w && y >= it[1] && y <= it[1] + bed.d } } ?: -1
    /** While a finger drags a model over the view of all plates: the other plate it is over, or -1. */
    var dropOver by mutableStateOf(-1)

    /** Models of the same files share their triangles, whichever plate they stand on. */
    private fun meshKey(files: List<String>, pick: Int) = files.joinToString("\n") + "\n" + pick

    /** Triangles the plates beside the one on screen may have together: each takes about 120 bytes, and a quarter of the app's memory is theirs. */
    private val aroundRoom = (Runtime.getRuntime().maxMemory() / 4 / 120).coerceAtMost(2_000_000L).toInt()

    /**
     * Reads the models of the plates beside the one on screen, those that have changed since they were last read, one
     * plate after the other as long as the caller waits for it. What there is no memory for stays a footprint.
     */
    suspend fun loadAround(always: Boolean = false) {
        if (!platesAround && !always) { around.clear(); return }
        around.keys.retainAll(plates.mapTo(HashSet()) { it.id })
        if (!coreReady || !plateReady) return
        val whole = HashMap<String, List<Loaded?>>()
        val at = HashMap<String, PlacedObject>()
        for (o in objects + around.values.flatMap { it.objects }) at[meshKey(o.sources, o.pick)] = o
        around.remove(plates[plateAt].id)
        var room = aroundRoom
        for (p in plates.toList()) {
            if (p.id == plates.getOrNull(plateAt)?.id) continue
            val had = around[p.id]
            if (had != null && had.text == p.objects) { room -= had.triangles; continue }
            val list = runCatching { JSONArray(p.objects) }.getOrDefault(JSONArray())
            val read = ArrayList<PlacedObject>(); val missing = ArrayList<FloatArray>(); val which = ArrayList<Int>()
            var ready = true
            for (n in 0 until list.length()) {
                val o = list.optJSONObject(n) ?: continue
                // one that still has to be given its place, or its file's shapes (see readBack), gets them when the plate is shown
                if (o.optBoolean("place") || o.optJSONArray("extras")?.length() != 0) { ready = false; o.put("extras", JSONArray()) }
                val files = o.optJSONArray("paths")?.strings()?.takeIf { it.isNotEmpty() } ?: listOf(o.optString("path"))
                val pick = o.optInt("object", -1)
                val same = at[meshKey(files, pick)]
                // the size of a file that isn't read yet says roughly how many triangles it has: 50 bytes each in an STL, far fewer packed
                val about = same?.mesh?.triangleCount?.toLong() ?: if (files.singleOrNull()?.let { it in whole } == true) 0L else files.sumOf { f -> File(f).length() / if (f.endsWith(".stl", true)) 50 else 12 }
                val back = if (about > room) null else try {
                    readBack(o, whole, { key -> at[key]?.let { Loaded(it.name, it.mesh, it.parts, it.paints, 0, floatArrayOf(0f, 0f, 0f), it.marks) } })
                } catch (e: OutOfMemoryError) { null }
                if (back != null && back.mesh.triangleCount <= room) { read.add(back); which.add(n); room -= back.mesh.triangleCount; at[meshKey(back.sources, back.pick)] = back }
                else {
                    ready = false
                    o.optJSONArray("box")?.takeIf { it.length() == 4 }?.let { b -> missing.add(FloatArray(4) { b.optDouble(it, 0.0).toFloat() }) }
                }
            }
            // the project may have moved on while a file was read; then this is asked again
            if (plates.none { it.id == p.id && it.objects == p.objects } || plates.getOrNull(plateAt)?.id == p.id) continue
            around[p.id] = Around(p.objects, read, missing, towerOn(p, had?.tower ?: tower), ready, which)
        }
    }

    /** The prime tower of a plate beside the one on screen: where it was left, about as big as [like]; none when nothing there changes filament. */
    private fun towerOn(p: PlateTab, like: Tower?): Tower? {
        if (p.slotsNamed.flatten().distinct().size < 2) return null
        val at = p.tower?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 2 } ?: return null
        return like?.copy(x = at[0], y = at[1], h = 0f)
    }

    // ---- the assembly view: the models of every plate put together, which changes nothing about what is printed
    /** The models in the assembly view, in the order of the plates. Empty while it isn't open. */
    var assembly by mutableStateOf<List<AssemblyItem>>(emptyList()); private set
    private val assemblyPast = mutableStateListOf<List<AssemblyItem>>()
    val assemblyUndoable: Boolean get() = assemblyPast.isNotEmpty()
    var assemblyPick by mutableStateOf<Long?>(null)
    var assemblyTab by mutableStateOf(AssemblyTab.Move)
    /** How far the models and their parts are drawn from the middle of it all: 1 is where they are, 2 twice as far. */
    var assemblySpread by mutableFloatStateOf(1f); private set
    /** The camera steps back as far as things spread, and closes in again with them. */
    fun spreadAssembly(to: Float) {
        assemblyCamera.distance = (assemblyCamera.distance * to / assemblySpread).coerceIn(SceneRenderer.MIN_DISTANCE, assemblyCamera.limit)
        assemblySpread = to
    }
    /** The face of the picked model that was tapped to be joined to another, until that one is. */
    var assemblyFace by mutableStateOf<FaceSpot?>(null)
    /** Where the picked model was joined last, and which way the face there looks: what it is turned about and moved off. */
    var assemblyJoint by mutableStateOf<FaceSpot?>(null)

    // ---- measuring in the assembly view
    /** Whether a tap measures instead of picking a model. */
    var measuring by mutableStateOf(false); private set
    private var measurePicks = emptyList<MeasurePick>()
    var measured by mutableStateOf<Measurement?>(null); private set
    private var measureJob: Job? = null

    fun setMeasure(on: Boolean) {
        measuring = on
        measureJob?.cancel(); measurePicks = emptyList(); measured = null
        if (on) { spreadAssembly(1f); assemblyPick = null; assemblyFace = null; assemblyJoint = null }
        else viewModelScope.launch(engine) { runCatching { OrcaCore.measure("{\"picks\":[]}") } }
    }

    /** One more thing to measure; the third takes the place of the second. */
    fun measureTap(p: MeasurePick) = measureAgain(measurePicks.take(1) + p)
    fun measureDrop(i: Int) = measureAgain(measurePicks.filterIndexed { k, _ -> k != i })

    /** Measures [picks] where their models are now. What can't be measured leaves things as they were. */
    private fun measureAgain(picks: List<MeasurePick> = measurePicks) {
        measureJob?.cancel()
        val on = picks.mapNotNull { p -> assembly.firstOrNull { it.o.id == p.id }?.let { p to it } }
        if (on.isEmpty()) { measurePicks = emptyList(); measured = null; return }
        val req = JSONObject().put("picks", JSONArray().apply {
            for ((p, a) in on) {
                val at = Mat3.apply(a.linear, p.at[0], p.at[1], p.at[2])
                put(JSONObject().put("key", meshKey(a.o.sources, a.o.pick) + a.linear.joinToString(",")).put("m", numbers(a.linear)).put("t", numbers(a.stance.t)).put("near", p.near.toDouble())
                    .put("at", numbers(FloatArray(3) { at[it] + a.stance.t[it] }))
                    .put("object", JSONObject().put("name", a.o.name).put("path", a.o.sources.first()).put("paths", JSONArray(a.o.sources)).put("object", a.o.pick).put("extras", JSONArray())))
            }
        }).toString()
        measureJob = viewModelScope.launch {
            // a big model takes a moment the first time
            val slow = launch { delay(400); if (busy == null) busy = "Measuring" }
            val r = try { withContext(engine) { JSONObject(OrcaCore.measure(req)) } } finally { slow.cancel(); if (busy == "Measuring") busy = null }
            if (!r.optBoolean("ok")) { toast = r.optString("error"); return@launch }
            fun way(k: String) = r.optJSONObject(k)?.let { MeasuredWay(it.getDouble("d").toFloat(), floats(it.getJSONArray("from")), floats(it.getJSONArray("to"))) }
            measurePicks = on.map { it.first }
            measured = Measurement(r.getJSONArray("features").let { f -> List(f.length()) { i -> f.getJSONObject(i).let { j ->
                Measured(j.getString("type"), floats(j.getJSONArray("a")), floats(j.getJSONArray("b")), j.optDouble("length", 0.0).toFloat(), j.optDouble("radius", 0.0).toFloat(), j.optDouble("area", 0.0).toFloat(), j.optJSONArray("triangles")?.let { floats(it) } ?: FloatArray(0))
            } } }, way("distance"), way("middles"), if (r.has("angle")) r.getDouble("angle").toFloat() else null, r.optBoolean("across"))
        }
    }

    private fun numbers(a: FloatArray) = JSONArray().apply { a.forEach { put(it.toDouble()) } }
    private fun floats(a: JSONArray) = FloatArray(a.length()) { a.optDouble(it, 0.0).toFloat() }

    /** `r` and `t` are read back by the app; `m`, the turn and the size together, is what the engine puts into a project file. */
    private fun stanceJson(o: PlacedObject, st: Stance) = JSONObject().put("r", numbers(st.r)).put("t", numbers(st.t)).put("m", numbers(Mat3.mulRaw(st.r, o.stretch)))
    private fun stanceIn(j: JSONObject?): Stance? {
        val r = (j?.optJSONArray("r") ?: j?.optJSONArray("m"))?.takeIf { it.length() == 9 } ?: return null
        val t = j?.optJSONArray("t")?.takeIf { it.length() == 3 } ?: return null
        return Stance(Mat3.rotationOf(floats(r)), floats(t)).takeIf { s -> (s.r + s.t).all { it.isFinite() } }
    }

    /** Where [o], which is on plate [plate], is in the assembly view as long as nobody has moved it there: as on its plate, the plates side by side. */
    private fun placedStance(o: PlacedObject, plate: Int): Stance {
        val at = plateOffset(plate); val first = plateOffset(0)
        return Stance(Mat3.rotationOf(o.xf), floatArrayOf(o.x + at[0] - first[0], o.y + at[1] - first[1], o.lift))
    }

    /** The stance of a model whose middle has moved by [by], measured along the axes of the plate, for everything of it to stay where it is. */
    private fun carried(o: PlacedObject, st: Stance, by: FloatArray): Stance {
        val d = Mat3.apply(Mat3.mulRaw(st.r, Mat3.transpose(Mat3.rotationOf(o.xf))), by[0], by[1], by[2])
        return Stance(st.r, FloatArray(3) { st.t[it] + d[it] })
    }

    fun openAssembly(measure: Boolean = false) {
        if (!mayLeavePlate()) return
        viewModelScope.launch {
            busy = "Putting it together"
            try {
                sheet = Sheet.None; layFlatMode = false; artToPlace = null; cutPlan = null; towerSelected = false
                loadAround(always = true)
                var left = 0
                val all = plates.indices.flatMap { i ->
                    val p = plates[i]
                    if (i == plateAt) objects.mapIndexed { k, o -> AssemblyItem(p.id, k, o, placedStance(o, i)) }
                    else around[p.id].let { a -> left += p.count - (a?.objects?.size ?: 0); a?.objects.orEmpty().mapIndexed { k, o -> AssemblyItem(p.id, a!!.at[k], o, placedStance(o, i)) } }
                }
                if (all.isEmpty()) { toast = "There are no models to put together yet"; return@launch }
                assemblyPast.clear(); assemblyPick = null; assemblyFace = null; assemblyJoint = null; assemblySpread = 1f
                assembly = all
                if (left > 0) toast = if (left == 1) "One model is too big to be shown here with the others" else "$left models are too big to be shown here with the others"
                frameAssembly()
                screen = Screen.Assembly
                setMeasure(measure)
            } finally { busy = null }
        }
    }

    fun closeAssembly() {
        if (screen == Screen.Assembly) screen = Screen.Plate
        if (measuring) setMeasure(false)
        assembly = emptyList(); assemblyPast.clear(); assemblyPick = null; assemblyFace = null; assemblyJoint = null
        if (!platesAround) around.clear()
    }

    /** Takes in the whole assembly, or just [one] of its models from where the camera stands. */
    fun frameAssembly(one: AssemblyItem? = null) {
        if (one != null) { assemblyCamera.frame(one.box, 2f); return }
        val b = AssemblyItem.boxOf(assembly) ?: return
        assemblyCamera.azimuth = SceneRenderer.DEFAULT_AZIMUTH; assemblyCamera.elevation = SceneRenderer.DEFAULT_ELEVATION
        assemblyCamera.limit = max(3000f, 6 * hypot(hypot(b[3] - b[0], b[4] - b[1]), b[5] - b[2]))
        assemblyCamera.frame(b)
    }

    /** What comes next can be undone: how it all is now is kept. */
    fun assemblyStep() { assemblyPast.add(assembly); if (assemblyPast.size > 60) assemblyPast.removeAt(0) }

    /** Moves model [id] in the assembly view. From the first time on each model keeps its place there, whatever is done on the plates. */
    fun assemble(id: Long, f: (AssemblyItem) -> Stance) {
        assembly = assembly.map { if (it.o.id == id) it.at(f(it)) else if (it.own) it else it.at(it.stance) }
    }

    fun undoAssembly() {
        assembly = assemblyPast.removeLastOrNull() ?: return
        assemblyFace = null; assemblyJoint = null
        saveAssembly(); if (measuring) measureAgain()
    }

    /** Everything back to how it stands on the plates. */
    fun resetAssembly() {
        assemblyStep()
        assembly = assembly.map { it.asPlaced() }
        assemblySpread = 1f; assemblyFace = null; assemblyJoint = null
        saveAssembly(); frameAssembly(); if (measuring) measureAgain()
    }

    /** Joins the picked model to another one: its face [mine] comes to lie on [other], middle on middle. */
    fun joinFaces(mine: FaceSpot, other: FaceSpot) {
        assemblyStep()
        val n = mine.normal; val m = other.normal
        val q = Mat3.fromTo(n[0], n[1], n[2], -m[0], -m[1], -m[2])
        assemble(mine.id) { it.turned(q, mine.at).let { s -> Stance(s.r, FloatArray(3) { k -> s.t[k] + other.at[k] - mine.at[k] }) } }
        assemblyFace = null; assemblyJoint = FaceSpot(mine.id, other.at, m)
        saveAssembly()
    }

    /** Keeps the assembly as it is now with the models. No plate has to be sliced again for it. */
    fun saveAssembly() {
        val here = plates.getOrNull(plateAt)?.id ?: return
        for ((plate, items) in assembly.groupBy { it.plate }) {
            if (plate == here) {
                for (a in items) if (objects.getOrNull(a.index)?.id == a.o.id) objects[a.index] = objects[a.index].copy(stance = a.stance.takeIf { a.own })
                persistPlate(); continue
            }
            val i = plates.indexOfFirst { it.id == plate }; if (i < 0) continue
            val list = runCatching { JSONArray(plates[i].objects) }.getOrNull() ?: continue
            for (a in items) list.optJSONObject(a.index)?.let { j -> if (a.own) j.put("stance", stanceJson(a.o, a.stance)) else j.remove("stance") }
            val text = list.toString()
            if (text == plates[i].objects) continue
            around[plate]?.takeIf { it.text == plates[i].objects }?.let { p ->
                val by = items.associateBy { it.o.id }
                around[plate] = Around(text, p.objects.map { o -> by[o.id]?.let { a -> o.copy(stance = a.stance.takeIf { a.own }) } ?: o }, p.missing, p.tower, p.ready, p.at)
            }
            plates[i] = plates[i].copy(objects = text)
        }
        savePlates()
    }

    /** Shows another plate of the project. The one on screen stays as it is, to come back to. */
    fun showPlate(i: Int) = viewModelScope.launch {
        boot.join()
        if (i !in plates.indices || i == plateAt || !mayLeavePlate()) return@launch
        busy = "Opening ${plateName(i)}"
        try { parkPlate(); bringPlate(i) } finally { busy = null }
    }

    /** Shows plate [i] from a list of the plates, in the [preview] when it is sliced. */
    fun openPlate(i: Int, preview: Boolean) = viewModelScope.launch {
        if (i !in plates.indices) return@launch
        sheet = Sheet.None
        if (i != plateAt) showPlate(i).join()
        if (preview && i == plateAt) showPreview()
    }

    /** One more plate, empty, after the others. It is the one on screen from then on. */
    fun addPlate() = viewModelScope.launch {
        boot.join()
        if (plates.size >= MAX_PLATES) { toast = "A project holds up to $MAX_PLATES plates"; return@launch }
        if (!mayLeavePlate()) return@launch
        parkPlate()
        plates.add(PlateTab(nextPlateId++, ""))
        bringPlate(plates.size - 1)
    }

    /**
     * Takes plate [i] out of the project, with what is on it. When it is the one on screen, the one after it takes its
     * place, or the one before it when it was the last. The only plate there is can't go: it is cleared instead.
     */
    fun removePlate(i: Int = plateAt) = viewModelScope.launch {
        boot.join()
        if (plates.size < 2 || i !in plates.indices || uploading || !mayLeavePlate()) return@launch
        forgetResult(i)
        if (i != plateAt) {
            val files = plates[i].files.map { File(modelsDir, it).absolutePath }
            reordered { plates.removeAt(i); if (i < plateAt) plateAt-- }
            savePlates(); dropUnused(files)
            return@launch
        }
        val gone = objects.flatMap { it.allFiles }
        reordered { plates.removeAt(plateAt) }
        val next = plateAt.coerceAtMost(plates.size - 1)
        busy = "Opening ${plateName(next)}"
        try { bringPlate(next) } finally { busy = null }
        dropUnused(gone)
    }

    /**
     * Changes which plates there are or their order ([change] keeps [plateAt] on the one on screen). The G-code of a
     * plate says in its name which one it is: files of plates that have another number now are renamed.
     */
    private fun reordered(change: () -> Unit) {
        val before = plates.withIndex().associate { (i, p) -> p.id to i }
        change()
        plates.forEachIndexed { i, p ->
            val was = before[p.id] ?: return@forEachIndexed
            val r = results[p.id] ?: return@forEachIndexed
            if (was == i) return@forEachIndexed
            val to = File(r.file.parentFile, r.file.name.replace("_plate_${was + 1}.gcode", "_plate_${i + 1}.gcode"))
            if (to == r.file) return@forEachIndexed
            if (!r.file.renameTo(to)) { results.remove(p.id); return@forEachIndexed }
            Bambu.shellOf(r.file).let { if (it.exists()) it.renameTo(Bambu.shellOf(to)) }
            results[p.id] = PlateResult(to, r.stats, r.usage, r.toolChanges, r.warnings).also { it.sent = r.sent }
            if (gcodeFile == r.file) gcodeFile = to
        }
    }

    /** Puts plate [from] in the place of plate [to]; those in between move up. [done]: false while a finger still drags it. */
    fun movePlate(from: Int, to: Int, done: Boolean = true) {
        if (from in plates.indices && to in plates.indices && from != to) {
            if (uploading || !mayLeavePlate()) return
            val shown = plates[plateAt].id
            reordered { plates.add(to, plates.removeAt(from)); plateAt = plates.indexOfFirst { it.id == shown } }
            plateOrderStale = true
        }
        if (done && plateOrderStale) { plateOrderStale = false; savePlates() }
    }
    private var plateOrderStale = false

    /** Gives plate [i] a value of its own for one of [PlateTab.KEYS], or with null the project's again. */
    fun setPlateSetting(i: Int, key: String, value: String?) {
        val p = plates.getOrNull(i) ?: return
        if (slicing || p.settings[key] == value) return
        plates[i] = p.copy(settings = if (value == null) p.settings - key else p.settings + (key to value))
        savePlates()
        if (i == plateAt) plateDirty() else forgetResult(i)
    }

    /** A printer whose two nozzles each print some of the filaments, which Orca shares out unless it is told: 1 is the left one. */
    val twoNozzles: Boolean get() = isBbl && nozzles == 2

    /** Opens the settings of the plate on screen, which have the nozzles. */
    fun showNozzles() { plateSettingsOf = plates.getOrNull(plateAt)?.id; sheet = Sheet.Plates }

    /** Which nozzle (from 1) prints each filament on plate [i]; null: Orca shares them out. */
    fun setFilamentNozzles(i: Int, of: List<Int>?) {
        val p = plates.getOrNull(i) ?: return
        val m = p.withNozzles(of)
        if (slicing || m == p.settings) return
        plates[i] = p.copy(settings = m)
        savePlates()
        if (i == plateAt) plateDirty() else forgetResult(i)
    }

    /** The order the filaments are used in on plate [i]: on its first layer (null: Orca finds one), and on ranges of the layers after it. */
    fun setFilamentOrder(i: Int, first: List<Int>?, others: List<LayerOrder>) {
        val p = plates.getOrNull(i) ?: return
        val m = p.withOrders(first, others)
        if (slicing || m == p.settings) return
        plates[i] = p.copy(settings = m)
        savePlates()
        if (i == plateAt) plateDirty() else forgetResult(i)
    }

    /** On a locked plate the models stay where they are: a finger doesn't drag them and nothing arranges them. */
    fun lockPlate(i: Int, on: Boolean) { val p = plates.getOrNull(i) ?: return; plates[i] = p.copy(locked = on); savePlates() }
    /** The row of plates shows once there are several, or when the only one has something of its own to be reminded of. */
    val platesShown: Boolean get() = plates.size > 1 || plates.any { !it.plain }
    val plateLocked: Boolean get() = plates.getOrNull(plateAt)?.locked == true

    /** A name for plate [i]; blank, or its own number, makes it "Plate 2" again, which follows its place among the plates. */
    fun renamePlate(i: Int, name: String) {
        val n = name.trim().take(40)
        val p = plates.getOrNull(i) ?: return
        plates[i] = p.copy(name = if (n.equals("Plate ${i + 1}", ignoreCase = true)) "" else n)
        savePlates()
    }

    /** What the plates look like, by [PlateTab.id], as far as they are drawn: see [drawPlates]. */
    val platePictures = mutableStateMapOf<Long, androidx.compose.ui.graphics.ImageBitmap>()
    private val platesDrawn = HashMap<Long, Int>()

    /** Draws the plates that have changed since they were last drawn, one after the other, as long as the caller waits for it. */
    suspend fun drawPlates() {
        platePictures.keys.retainAll(plates.mapTo(HashSet()) { it.id })
        for (p in plates.toList()) {
            val i = plates.indexOfFirst { it.id == p.id }
            if (i < 0 || !coreReady || !plateReady) continue
            val shown = if (i == plateAt) JSONArray().apply { for (o in objects) put(objectJson(o)) }.toString() else plates[i].objects
            val colours = slots.map { it.color }
            val now = 31 * shown.hashCode() + colours.hashCode()
            if (platesDrawn[p.id] == now) continue
            val png = if (plateModels(i) == 0) null else withContext(engine) {
                runCatching {
                    OrcaCore.platePicture(JSONObject().put("filaments", JSONArray().apply { for (c in colours) put(JSONObject().put("color", colorHex(c))) }).put("objects", JSONArray(shown)).toString(), PICTURE_SIZE)
                        ?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
                }.getOrNull()
            }
            platesDrawn[p.id] = now
            if (png == null) platePictures.remove(p.id) else platePictures[p.id] = png.asImageBitmap()
        }
    }

    /** The plate ([PlateTab.id]) whose settings the sheet of the plates shows; null: all plates. */
    var plateSettingsOf by mutableStateOf<Long?>(null)
    /** While a finger drags a model: which plate it is over, by its place among the pills of the plates ([plates].size: the one that adds a plate), or -1. */
    var dropAt by mutableStateOf(-1)
    /** Where across the view that finger is, from 0 to 1, or -1: near an end the row of plates runs on. */
    var dragX by mutableStateOf(-1f)
    /** A model is being dragged, and there are other plates it could be put on. */
    var carrying by mutableStateOf(false)

    /** A copy of plate [i] right after it, with everything on it. The two share their model files. */
    fun duplicatePlate(i: Int = plateAt) {
        if (!plateReady || paint != null || busy != null || slicing || uploading || i !in plates.indices) return
        if (plates.size >= MAX_PLATES) { toast = "A project holds up to $MAX_PLATES plates"; return }
        if (i == plateAt) parkPlate()
        val p = plates[i]
        reordered {
            val list = runCatching { JSONArray(p.objects).also { a -> for (k in 0 until a.length()) a.optJSONObject(k)?.remove("stance") }.toString() }.getOrDefault(p.objects)
            plates.add(i + 1, p.copy(id = nextPlateId++, objects = list, name = if (p.name.isBlank()) "" else "${p.name} - Copy".take(40)))
            if (i < plateAt) plateAt++
        }
        // the one on screen has its models there, not in its text
        if (i == plateAt) plates[i] = p.copy(objects = "[]", tower = null)
        savePlates()
        toast = "${plateName(i + 1)} is a copy of ${plateName(i)}"
    }

    /**
     * Takes a model off the plate on screen and puts it on plate [target] of the project (-1: on a new one), at a
     * free spot near its middle or, let go there, at the spot [at] (its own x and y on that plate). The plate on screen
     * stays the one in view.
     */
    fun moveToPlate(id: Long, target: Int, at: FloatArray? = null) {
        val o = objects.firstOrNull { it.id == id } ?: return
        if (!plateReady || paint != null || busy != null || slicing) return
        var t = target
        if (t < 0) {
            if (plates.size >= MAX_PLATES) { toast = "A project holds up to $MAX_PLATES plates"; return }
            plates.add(PlateTab(nextPlateId++, "")); t = plates.size - 1
        }
        if (t !in plates.indices || t == plateAt) return
        val p = plates[t]
        // Where the models of that plate stand is known from when it was last on screen. The tower is as big there as here.
        val towerThere = tower?.let { here -> p.tower?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 2 }?.let { here.copy(x = it[0], y = it[1]).footprint() } }
        val spot = if (at != null) at[0] + (o.rb[0] + o.rb[3]) / 2 to at[1] + (o.rb[1] + o.rb[4]) / 2 else p.boxes?.let { freeSpot(o, it + listOfNotNull(towerThere), bed.originX + bed.w / 2, bed.originY + bed.d / 2, gapOn(t)) }
        val there = if (spot == null) o else o.copy(x = spot.first - (o.rb[0] + o.rb[3]) / 2, y = spot.second - (o.rb[1] + o.rb[4]) / 2)
        // no room (or no telling): it is given a place, or the plate is arranged, when that plate is shown
        val text = runCatching { JSONArray(p.objects) }.getOrDefault(JSONArray()).put(objectJson(there).apply { if (spot == null) put("place", true) })
        plates[t] = p.copy(objects = text.toString())
        around[p.id]?.takeIf { it.text == p.objects && spot != null }?.let { around[p.id] = Around(plates[t].objects, it.objects + there, it.missing, it.tower, it.ready) }
        objects.removeAll { it.id == id }
        if (selectedId == id) { selectedId = null; layFlatMode = false; artToPlace = null; cutPlan = null }
        sheet = Sheet.None
        // the other plate first: were the app closed in between, the model would be on both rather than on neither
        forgetResult(t)
        savePlates(); persistPlate(); plateDirty()
        toast = "${o.name} is on ${plateName(t)} now"
    }

    /** Filament [i] was taken off the printer: the models on the plates that aren't on screen follow, as those on screen do. */
    private fun renumberParked(i: Int) {
        fun slot(v: Int, orphan: Int) = if (v == i + 1) orphan else if (v > i + 1) v - 1 else v
        fun renumber(a: JSONArray?) { if (a != null) for (k in 0 until a.length()) a.put(k, slot(a.optInt(k), 0)) }
        fun config(c: JSONObject?) {
            if (c == null) return
            for (key in OWN_SLOT_KEYS) {
                val v = c.optString(key).toIntOrNull() ?: continue
                if (v == i + 1) c.remove(key) else if (v > i + 1) c.put(key, (v - 1).toString())
            }
        }
        fun configs(a: JSONArray?, inner: Boolean) { if (a != null) for (k in 0 until a.length()) a.optJSONObject(k)?.let { config(if (inner) it.optJSONObject("config") else it) } }
        var changed = false
        for (k in plates.indices) {
            if (k == plateAt) continue
            val a = runCatching { JSONArray(plates[k].objects) }.getOrNull() ?: continue
            if (a.length() == 0) continue
            for (n in 0 until a.length()) {
                val o = a.optJSONObject(n) ?: continue
                // a model that used it goes back to the first filament; a part or a painted colour that did, to what its model prints with
                o.put("filament", slot(o.optInt("filament", 1), 1))
                renumber(o.optJSONArray("parts")); renumber(o.optJSONArray("paint"))
                config(o.optJSONObject("config")); configs(o.optJSONArray("partConfig"), false)
                configs(o.optJSONArray("extras"), true); configs(o.optJSONArray("shapes"), true); configs(o.optJSONArray("ranges"), true)
                o.optJSONArray("shapes")?.let { sh -> for (q in 0 until sh.length()) configs(sh.optJSONObject(q)?.optJSONArray("inks"), true) }
            }
            plates[k] = plates[k].copy(objects = a.toString()); changed = true
        }
        if (changed) savePlates()
    }

    /** The bed moved by ([dx], [dy]): what stands on the plates that aren't on screen moves with it. */
    private fun shiftParked(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        var changed = false
        for (k in plates.indices) {
            if (k == plateAt) continue
            val p = plates[k]
            val a = runCatching { JSONArray(p.objects) }.getOrNull() ?: continue
            for (n in 0 until a.length()) {
                val o = a.optJSONObject(n) ?: continue
                o.put("x", o.optDouble("x", 0.0) + dx); o.put("y", o.optDouble("y", 0.0) + dy)
                o.optJSONArray("box")?.takeIf { it.length() == 4 }?.let { b -> for (c in 0 until 4) b.put(c, b.optDouble(c, 0.0) + if (c % 2 == 0) dx else dy) }
            }
            val t = p.tower?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 2 }?.let { "${it[0] + dx},${it[1] + dy}" }
            if (a.length() == 0 && t == p.tower) continue
            plates[k] = p.copy(objects = a.toString(), tower = t); changed = true
        }
        if (changed) savePlates()
    }

    // ---------------- editing the selected object ----------------
    private val selected: PlacedObject? get() = objects.firstOrNull { it.id == selectedId }

    /** A new transform for an object, keeping its footprint centred where it was. */
    private fun PlacedObject.retransformed(m: FloatArray): PlacedObject {
        val n = withXf(m)
        return n.copy(x = x + (rb[0] + rb[3]) / 2 - (n.rb[0] + n.rb[3]) / 2, y = y + (rb[1] + rb[4]) / 2 - (n.rb[1] + n.rb[4]) / 2)
    }

    /** Replaces the selected object's transform (used while a slider is being dragged). */
    fun setTransform(id: Long, m: FloatArray) = update(id) { it.retransformed(m) }

    /** Applies a transform in plate axes on top of what the selected object already has. */
    fun transformSelected(world: FloatArray) { val id = selectedId ?: return; update(id) { it.retransformed(Mat3.mulRaw(world, it.xf)) }; commitPlate() }

    fun rotateSelected(axis: Char, deg: Float) = transformSelected(axisRotation(axis, deg))

    fun axisRotation(axis: Char, deg: Float) = when (axis) { 'x' -> Mat3.axisAngle(1f, 0f, 0f, deg); 'y' -> Mat3.axisAngle(0f, 1f, 0f, deg); else -> Mat3.axisAngle(0f, 0f, 1f, deg) }

    fun resetRotation() { val id = selectedId ?: return; update(id) { it.retransformed(it.withoutRotation().xf) }; commitPlate() }
    fun resetScale() { val id = selectedId ?: return; update(id) { it.retransformed(it.withoutScale().xf) }; commitPlate() }

    /** Orca's auto-orientation (least support / best bed contact) for the selected object. */
    fun autoOrient() = viewModelScope.launch {
        val o = selected ?: return@launch
        busy = "Finding the best orientation"
        val r = withContext(engine) { OrcaCore.autoOrient(o.sources.joinToString("\n"), o.pick, o.xf) }
        busy = null
        if (r == null || r.size != 9) { toast = "Auto-orient didn't work for this model"; return@launch }
        update(o.id) { it.retransformed(r) }; commitPlate()
    }

    fun setFilament(id: Long, slot: Int) { update(id) { it.copy(filament = slot.coerceIn(0, slots.size - 1)) }; persistPlate() }

    /** The filament of one part of a model; -1 lets it print with the model's own again. */
    fun setPartSlot(id: Long, part: Int, slot: Int) {
        update(id) { o -> o.copy(partSlots = List(o.parts.size) { if (it == part) slot.coerceIn(-1, slots.size - 1) else o.partSlot(it) }) }
        persistPlate()
    }

    /** The filament of one of the colours painted on a model ([index] into its paints); -1 prints those areas like the rest of their part. */
    fun setPaintSlot(id: Long, index: Int, slot: Int) {
        update(id) { o -> o.copy(paintSlots = List(o.paints.size) { if (it == index) slot.coerceIn(-1, slots.size - 1) else o.paintSlot(it) }) }
        persistPlate()
    }

    fun setLayers(id: Long, recipe: LayerRecipe?) { update(id) { it.copy(layers = recipe) }; persistPlate() }

    /** The layer heights Orca would give [o] with [recipe]: {profile:[z,h,…], layers, plainLayers, minHeight, maxHeight, layerHeight, height}. */
    suspend fun layerProfile(o: PlacedObject, recipe: LayerRecipe): JSONObject = withContext(engine) {
        JSONObject(OrcaCore.layerProfile(configJson().put("objects", JSONArray().put(objectJson(o.copy(layers = recipe)))).toString()))
    }

    private fun cutRequest(o: PlacedObject, c: CutPlan) = JSONObject().put("path", o.sources.first()).put("paths", JSONArray(o.sources)).put("object", o.pick)
        .put("xf", JSONArray().apply { o.xf.forEach { put(it.toDouble()) } }).put("axis", c.axis).put("frame", JSONArray().apply { c.frame.forEach { put(it) } }).put("pos", c.level(o))

    private fun jointJson(p: JointPlan, at: List<Pair<Float, Float>>?) = JSONObject().put("type", p.kind.id).put("shape", p.shape.id).put("taper", p.taper)
        .put("size", p.size.toDouble()).put("depth", p.depth.toDouble()).put("gap", p.gap.toDouble()).apply {
            if (p.kind == JointKind.Dovetail) put("shift", p.shift.toDouble()).put("across", p.across).put("count", p.count).put("narrow", p.narrow.toDouble())
            else if (at == null) put("count", p.count)
            else put("points", JSONArray().also { a -> at.forEach { a.put(JSONArray().put(it.first.toDouble()).put(it.second.toDouble())) } })
        }

    private suspend fun askJoints(o: PlacedObject, cut: CutPlan, plan: JointPlan): JointSpots? {
        val r = withContext(engine) { JSONObject(OrcaCore.cutJoints(cutRequest(o, cut).put("joints", jointJson(plan, plan.own)).toString())) }
        if (!r.optBoolean("ok")) return null
        fun numbers(a: JSONArray) = FloatArray(a.length()) { a.getDouble(it).toFloat() }
        val at = r.getJSONArray("points"); val fits = r.getJSONArray("fits"); val face = r.getJSONArray("face")
        return JointSpots(o.id, cut, plan, List(at.length()) { i -> numbers(at.getJSONArray(i)).let { it[0] to it[1] } },
            List(fits.length()) { fits.getBoolean(it) }, List(face.length()) { numbers(face.getJSONArray(it)) })
    }

    /** Finds the places for the connectors of [plan] on [cut], for the 3D view to show. */
    suspend fun findJoints(o: PlacedObject, cut: CutPlan, plan: JointPlan) {
        try {
            val tail = plan.kind == JointKind.Dovetail
            val least = if (plan.kind == JointKind.Snaps) 4f else 2f
            var p = plan; var r = askJoints(o, cut, p)
            fun JointSpots.room() = if (tail) fits.all { it } else at.size >= p.count
            // a dovetail may have its room the other way
            if (tail && p.guess && r != null && !r.room()) askJoints(o, cut, p.copy(across = !p.across))?.let { if (it.room()) { r = it; p = it.plan } }
            while (p.guess && r?.room() == false && (p.size > least || p.depth > least)) {
                p = p.copy(size = max(least, p.size - (if (tail) max(1f, p.size / 6) else 1f)), depth = max(least, p.depth - 1f)); r = askJoints(o, cut, p)
            }
            // no size will do: the first guess says so as well as the smallest
            if (p != plan && (if (tail) r?.room() == false else r?.at?.isEmpty() == true)) { p = plan; r = askJoints(o, cut, p) }
            if (jointPlan != plan) return
            jointSpots = r; if (p != plan) jointPlan = p
        } catch (e: org.json.JSONException) { jointSpots = null }
    }

    /** A tap on the cut face at [u], [v]: takes away the connector within [reach] mm of it, or puts one there if it fits. */
    fun tapJoint(u: Float, v: Float, reach: Float) {
        val spots = jointSpots ?: return
        val o = selected?.takeIf { it.id == spots.of } ?: return
        if (spots.plan != jointPlan || spots.cut != cutPlan) return   // still being worked out
        if (spots.plan.kind == JointKind.Dovetail) {
            // the nearest one goes where the finger is, and the others with it
            val at = spots.at.minByOrNull { if (spots.plan.across) abs(v - it.second) else abs(u - it.first) } ?: return
            val by = if (spots.plan.across) v - at.second else u - at.first
            jointPlan = spots.plan.copy(shift = ((spots.plan.shift + by) * 10).roundToInt() / 10f, guess = false)
            return
        }
        val near = spots.at.minByOrNull { hypot(it.first - u, it.second - v) }
        if (near != null && hypot(near.first - u, near.second - v) <= max(spots.plan.size / 2, reach)) {
            jointPlan = spots.plan.copy(own = spots.at - near); return
        }
        val plan = spots.plan.copy(own = spots.at + (u to v))
        viewModelScope.launch {
            val r = askJoints(o, spots.cut, plan) ?: return@launch
            if (jointPlan != spots.plan || cutPlan != spots.cut) return@launch
            if (r.fits.last()) { jointSpots = r; jointPlan = plan }
            else toast = "A connector doesn't fit there: it needs solid material all round it"
        }
    }

    /**
     * Cuts the selected object with the plane of [cut].
     * The low part stays where it is; the other one is put down beside it. The top part of a cut
     * across Z stands on its cut face, or is turned over with [flip].
     */
    fun cutSelected(cut: CutPlan, keepLow: Boolean, keepHigh: Boolean, flip: Boolean, joints: JointSpots? = null) = viewModelScope.launch {
        val whole = selected ?: return@launch
        if (!keepLow && !keepHigh) { toast = "Keep at least one of the two parts"; return@launch }
        // a drawing in its colours is cut colour by colour
        val o = whole.copy(extras = whole.extras.flatMap { e ->
            val a = e.shape.art
            if (e.kind != "part" || a == null || a.inks.isEmpty() || !cut.sides(whole, e.shape).let { it.first && it.second }) listOf(e)
            else a.inks.mapIndexed { n, k -> e.copy(name = "${e.name} ${n + 1}", shape = e.shape.with(Art(k.file, a.name, a.ratio), e.shape.skin?.ink(n)), settings = if (k.slot >= 0) e.settings + ("extruder" to "${k.slot + 1}") else e.settings) }
        })
        busy = "Cutting ${o.name}"
        try {
            val prefix = File(modelsDir, "${System.currentTimeMillis()}_${o.name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40)}").absolutePath
            val req = cutRequest(o, cut).put("out", prefix)
            // raised text and drawings the cut goes through are cut with the model
            val through = o.extras.indices.filter { k -> o.extras[k].let { e -> e.kind == "part" && e.shape.looks.art != null && cut.sides(o, e.shape).let { it.first && it.second } } }
            if (through.isNotEmpty()) req.put("texts", JSONArray().apply {
                for (k in through) o.extras[k].shape.let { sh ->
                    val l = sh.looks
                    put(JSONObject().put("file", l.art!!.file).put("m", numbers(l.m)).put("at", numbers(floatArrayOf(l.x, l.y, l.z))).put("frame", numbers(sh.m)))
                }
            })
            if (joints != null && joints.at.isNotEmpty()) req.put("joints", jointJson(joints.plan, joints.at))
            val r = withContext(engine) { JSONObject(OrcaCore.cutMesh(req.toString())) }
            if (!r.optBoolean("ok")) { toast = r.optString("error", "The cut didn't work"); return@launch }
            val sides = r.getJSONArray("parts")
            val texts = r.optJSONArray("texts")
            val stands = o.stance ?: placedStance(o, plateAt)
            val names = when (cut.axis) { 0 -> "left" to "right"; 1 -> "front" to "back"; else -> "bottom" to "top" }
            val made = ArrayList<PlacedObject>()
            var flat = false
            for (i in 0 until sides.length()) {
                val p = sides.getJSONObject(i); val low = p.getString("side") == "a"
                // the last file of a side is what was painted on it
                val files = (p.getJSONArray("paths").strings() + listOfNotNull(p.optString("paint").ifEmpty { null })).map { File(it) }
                val halves = through.indices.map { texts?.optJSONObject(it)?.optJSONObject(p.getString("side")) }
                if (if (low) !keepLow else !keepHigh) { (files + halves.mapNotNull { it?.let { h -> File(h.getString("path")) } }).forEach { it.delete() }; continue }
                // every part of the model was cut on its own: each side keeps the parts it got a piece of, with their filaments
                val from = p.getJSONArray("from").let { a -> List(a.length()) { a.getInt(it) } }
                val m = withContext(engine) { loadModel(files) }
                val name = if (keepLow && keepHigh) "${o.name} ${if (low) names.first else names.second}" else o.name
                val parts = m.parts.mapIndexed { k, part -> part.copy(name = o.parts.getOrNull(from.getOrElse(k) { -1 })?.name ?: part.name) }
                // The pieces keep the settings of the model and of its parts. What goes by height (layers drawn by hand, height
                // ranges) comes along at the height it was. A piece put down leaning another way than it stood keeps its height ranges as
                // modifiers that lean with it; layers can only be flat, so their heights are left behind.
                // The shapes on it go with the pieces they reach into; of text that is raised each has what is on its side.
                val c = floatArrayOf(p.getDouble("cx").toFloat(), p.getDouble("cy").toFloat(), p.getDouble("cz").toFloat())
                val extras = o.extras.mapIndexedNotNull { k, e ->
                    val sh = e.shape
                    if (k in through) {
                        // a drawing from now on: half a text can't be written anew
                        val h = halves[through.indexOf(k)] ?: return@mapIndexedNotNull null
                        val to = floats(h.getJSONArray("at"))
                        return@mapIndexedNotNull e.copy(shape = MadeShape("art", floats(h.getJSONArray("m")), to[0] - c[0], to[1] - c[1], to[2] - c[2],
                            Art(h.getString("path"), sh.art?.name ?: e.name, (h.getDouble("sx") / h.getDouble("sy")).toFloat())))
                    }
                    val on = cut.sides(o, sh, if (e.kind == "part") 0f else joints?.plan?.depth ?: 0f)
                    if (!(if (low) on.first else on.second)) return@mapIndexedNotNull null
                    val at = sh.place(o.xf)
                    e.copy(shape = MadeShape(sh.form, Mat3.mulRaw(o.xf, sh.m), at[0] - c[0], at[1] - c[1], at[2] - c[2], sh.art, sh.skin?.let { k ->
                        val to = sh.looks.place(o.xf); Skin(k.file, k.show, Mat3.mulRaw(o.xf, k.m), to[0] - c[0], to[1] - c[1], to[2] - c[2], k.inks)
                    }))
                }
                val foot = p.getDouble("cz").toFloat() - p.getDouble("sz").toFloat() / 2 - o.rb[2]
                val over = !low && cut.axis == 2 && flip
                val span = if (!low && cut.axis == 2 && cut.tilt != 0f) null else Span(foot, foot + p.getDouble("sz").toFloat(), o.rb[5] - o.rb[2], over)
                val leant = if (span != null) emptyList() else o.ranges.mapNotNull { h ->
                    // what all of the piece has of its own goes before a height range, but not before a modifier
                    val own = h.settings.filterKeys { key -> key != "layer_height" && !parts.indices.all { k -> key in o.settingsOf(from.getOrElse(k) { -1 }) } }
                    val foot = c[2] - p.getDouble("sz").toFloat() / 2 - 1f; val head = c[2] + p.getDouble("sz").toFloat() / 2 + 1f
                    val lo = maxOf(o.rb[2] + h.from, foot); val hi = minOf(o.rb[2] + h.to, head)
                    if ("layer_height" in h.settings) flat = true
                    if (own.isEmpty() || hi - lo < 0.05f || lo > head - 1f || hi < foot + 1f) null
                    else ModelExtra("Height ${app.orcamobile.ui.mm(h.from)}–${app.orcamobile.ui.mm(h.to)} mm", "modifier", MadeShape.squareToPlate("box", Mat3.IDENTITY,
                        floatArrayOf(p.getDouble("sx").toFloat() + 2f, p.getDouble("sy").toFloat() + 2f, hi - lo), floatArrayOf(0f, 0f, (lo + hi) / 2 - c[2])), settings = own)
                }
                if (span == null && o.layers?.hand != null) flat = true
                var n = PlacedObject(nextId++, name, files.map { it.absolutePath }, -1, m.mesh, o.x + p.getDouble("cx").toFloat(), o.y + p.getDouble("cy").toFloat(),
                    filament = o.filament, layers = o.layers?.of(span), extras = leant + extras, ranges = if (span == null) emptyList() else o.ranges.mapNotNull { it.of(span) }.sortedBy { it.from },
                    paints = m.paints, paintSlots = m.paints.map { k -> o.paintSlot(o.paints.indexOf(k)) }, marks = m.marks, parts = if (parts.size == 1) listOf(parts[0].copy(name = name)) else parts,
                    partSlots = List(parts.size) { k -> o.partSlot(from.getOrElse(k) { -1 }) },
                    settings = o.settings, partSettings = List(parts.size) { k -> o.settingsOf(from.getOrElse(k) { -1 }) },
                    // in the assembly view the pieces stay together
                    stance = carried(o, stands, c).let { Stance(Mat3.mul(it.r, Mat3.transpose(Mat3.rotationOf(o.xf))), it.t) })
                // the upper part of a level cut stands on its cut face as it is; one cut at an angle is turned to
                if (!low && cut.axis == 2 && (flip || cut.tilt != 0f)) {
                    var m = Mat3.axisAngle(1f, 0f, 0f, if (flip) 180f else 0f)
                    if (cut.tilt != 0f) { val t = Math.toRadians(cut.turn.toDouble()); m = Mat3.mul(m, Mat3.axisAngle(cos(t).toFloat(), sin(t).toFloat(), 0f, -cut.tilt)) }
                    n = n.withXf(m)
                }
                made.add(n)
            }
            val dowel = r.optString("dowel").takeIf { it.isNotEmpty() }?.let { File(it) }
            if (made.isEmpty()) { dowel?.delete(); toast = "The cut didn't leave anything to keep"; return@launch }
            val loose = dowel?.let { withContext(engine) { loadModel(listOf(it)) } }
            objects.removeAll { it.id == o.id }
            // the first part stays in place; a second one would sit on or against it, so it goes to the nearest free spot
            objects.add(made[0])
            if (made.size > 1) place(made[1], near = made[0])
            if (loose != null) repeat(r.optInt("dowels")) {
                place(PlacedObject(nextId++, "${o.name} dowel", listOf(dowel.absolutePath), -1, loose.mesh, 0f, 0f, filament = o.filament,
                    parts = loose.parts.map { it.copy(name = "${o.name} dowel") }, settings = o.settings), near = made.last())
            }
            // the sheet steps aside so the parts can be seen; the first one stays selected for whatever comes next
            selectedId = made[0].id; cutPlan = null; if (sheet == Sheet.Object) sheet = Sheet.None
            settleTower(); persistPlate(); plateDirty(); dropUnused(whole.allFiles)
            if (flat) toast = "The top piece leans another way now, so it prints with even layer heights"
        } catch (e: Exception) {
            toast = "The cut didn't work"
        } finally { busy = null }
    }

    /** The heights of [o] a piece of it with [mesh] is at, whose middle is [middle] above that of the model. */
    private fun span(o: PlacedObject, mesh: Mesh, middle: Float): Span {
        val b = mesh.rotatedBounds(o.xf); val half = (b[5] - b[2]) / 2; val foot = middle - half - o.rb[2]
        return Span(foot, foot + 2 * half, o.rb[5] - o.rb[2])
    }

    /**
     * Takes the selected model apart, every piece staying where it is. [apart]: into models of their own, which are its
     * parts when it has several, else the pieces of it that don't touch each other. Otherwise those pieces become the
     * parts of the same model, each free to have its own filament and settings.
     */
    fun splitSelected(apart: Boolean) = viewModelScope.launch {
        val o = selected ?: return@launch
        if (busy != null || slicing) return@launch
        busy = "Taking ${o.name} apart"
        var files = emptyList<File>()
        try {
            val prefix = File(modelsDir, "${System.currentTimeMillis()}_${o.name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40)}").absolutePath
            val byParts = apart && o.parts.size > 1
            val req = JSONObject().put("path", o.sources.first()).put("paths", JSONArray(o.sources)).put("object", o.pick).put("by", if (byParts) "parts" else "shells")
                .put("together", !apart).put("out", prefix).put("most", MAX_PIECES)
            val r = withContext(engine) { JSONObject(OrcaCore.splitMesh(req.toString())) }
            if (!r.optBoolean("ok")) {
                toast = when (r.optString("kind")) {
                    "whole" -> "${o.name} is a single piece: there is nothing to take apart"
                    "many" -> "${o.name} comes apart into ${r.optInt("count")} pieces, more than the $MAX_PIECES the app can handle one by one"
                    else -> r.optString("error", "That didn't work")
                }
                return@launch
            }
            val pieces = r.getJSONArray("pieces").let { a -> List(a.length()) { a.getJSONObject(it) } }
            fun paint(j: JSONObject) = listOfNotNull(j.optString("paint").ifEmpty { null }).map { File(it) }
            val shapes = pieces.map { File(it.getString("path")) }
            files = shapes + pieces.flatMap { paint(it) } + paint(r)
            val from = pieces.map { it.getInt("from") }
            if (!apart && pieces.size == o.parts.size) { files.forEach { it.delete() }; toast = "Its parts are in one piece each already"; return@launch }
            // several pieces of one part go by its name and a number
            val name = pieces.indices.map { i ->
                val part = o.parts.getOrNull(from[i])?.name ?: o.name
                val whole = if (o.parts.size == 1) o.name else part
                if (from.count { it == from[i] } == 1) whole else "$whole ${from.take(i + 1).count { it == from[i] }}"
            }
            if (apart) {
                val stands = o.stance ?: placedStance(o, plateAt)
                val made = pieces.mapIndexed { i, p ->
                    val own = listOf(shapes[i]) + paint(p)
                    val m = withContext(engine) { loadModel(own) }
                    val c = p.getJSONArray("c")
                    // where the middle of the piece stands on the plate with the model as it is turned and sized
                    val at = Mat3.apply(o.xf, c.getDouble(0).toFloat(), c.getDouble(1).toFloat(), c.getDouble(2).toFloat())
                    val slot = o.partSlot(from[i]).takeIf { it >= 0 } ?: o.filament
                    PlacedObject(nextId++, name[i], own.map { it.absolutePath }, -1, m.mesh, o.x + at[0], o.y + at[1], o.xf, filament = slot,
                        // it stood this high in the model and is put down on the plate now
                        layers = o.layers?.of(span(o, m.mesh, at[2])), ranges = span(o, m.mesh, at[2]).let { s -> o.ranges.mapNotNull { it.of(s) } },
                        paints = m.paints, paintSlots = m.paints.map { k -> o.paintSlot(o.paints.indexOf(k)) }, marks = m.marks,
                        parts = listOf(ModelPart(name[i], m.mesh.triangleCount)), settings = o.settings + o.settingsOf(from[i]),
                        stance = carried(o, stands, at))
                }
                objects.removeAll { it.id == o.id }
                // each stays in its place as long as it has it to itself: a lid that lay on its box is put down beside it
                var moved = 0
                for (n in made) {
                    val f = n.footprint()
                    val free = objects.none { val b = it.footprint(); f[0] < b[2] && f[2] > b[0] && f[1] < b[3] && f[3] > b[1] }
                    if (free) objects.add(n) else { place(n, near = n); moved++ }
                }
                selectedId = null; sheet = Sheet.None
                toast = "${o.name} is ${made.size} models now" + if (moved > 0) ". Those that stood on or inside another are beside it." else ""
            } else {
                val m = withContext(engine) { loadModel(shapes + paint(r)) }
                // the middle of the model moves if a sliver at its edge was left out
                val shift = Mat3.apply(o.xf, m.origin[0], m.origin[1], m.origin[2])
                val n = o.copy(sources = (shapes + paint(r)).map { it.absolutePath }, pick = -1, mesh = m.mesh, x = o.x + shift[0], y = o.y + shift[1], rb = m.mesh.rotatedBounds(o.xf),
                    parts = m.parts.mapIndexed { i, p -> p.copy(name = name.getOrElse(i) { p.name }) }, partSlots = from.map { o.partSlot(it) }, paints = m.paints, paintSlots = m.paints.map { k -> o.paintSlot(o.paints.indexOf(k)) }, marks = m.marks,
                    stance = o.stance?.let { carried(o, it, shift) }, partSettings = from.map { o.settingsOf(it) }, extras = o.extras.map { it.copy(shape = it.shape.shifted(-m.origin[0], -m.origin[1], -m.origin[2])) })
                objects[objects.indexOfFirst { it.id == o.id }] = n
                toast = "${o.name} has ${n.parts.size} parts now. Each can have a filament and settings of its own."
            }
            settleTower(); persistPlate(); plateDirty(); dropUnused(o.allFiles)
        } catch (e: Exception) {
            if (objects.none { x -> files.any { it.absolutePath in x.sources } }) files.forEach { it.delete() }
            toast = "Taking it apart didn't work"
        } finally { busy = null }
    }

    // ---------------- what a model has of its own ----------------
    private var ownKeyLists: Pair<List<String>, List<String>>? = null

    /** The settings a model can be given of its own, or ([part]) one of its parts, modifiers and height ranges. */
    suspend fun ownKeys(part: Boolean): List<String> {
        val lists = ownKeyLists ?: withContext(engine) { JSONObject(OrcaCore.ownKeys()).let { it.optJSONArray("model").strings() to it.optJSONArray("part").strings() } }.also { ownKeyLists = it }
        return if (part) lists.second else lists.first
    }

    /** The settings [o] has at [t], or null when it has no such part, modifier or range (any more). */
    fun ownSettings(o: PlacedObject, t: OwnTarget): Map<String, String>? = when (t) {
        OwnTarget.Model -> o.settings
        is OwnTarget.Part -> if (t.index in o.parts.indices) o.settingsOf(t.index) else null
        is OwnTarget.Extra -> o.extras.getOrNull(t.index)?.takeIf { it.hasSettings }?.settings
        is OwnTarget.Range -> o.ranges.getOrNull(t.index)?.settings
    }

    private fun PlacedObject.withOwn(t: OwnTarget, f: (Map<String, String>) -> Map<String, String>): PlacedObject = when (t) {
        OwnTarget.Model -> copy(settings = f(settings))
        is OwnTarget.Part -> if (t.index !in parts.indices) this else copy(partSettings = List(parts.size) { if (it == t.index) f(settingsOf(it)) else settingsOf(it) })
        is OwnTarget.Extra -> copy(extras = extras.mapIndexed { i, e -> if (i == t.index && e.hasSettings) e.copy(settings = f(e.settings)) else e })
        is OwnTarget.Range -> copy(ranges = ranges.mapIndexed { i, r -> if (i == t.index) r.copy(settings = f(r.settings)) else r })
    }

    /** Gives a model, or one of its parts, modifiers or height ranges, a setting of its own; null takes it away again. */
    fun setOwn(id: Long, t: OwnTarget, key: String, value: String?) {
        update(id) { o -> o.withOwn(t) { m -> if (value == null) m - key else m + (key to value) } }
        persistPlate()
    }

    /** Takes away every setting a model has at [t]: it prints there like the rest again. */
    fun clearOwn(id: Long, t: OwnTarget) { update(id) { o -> o.withOwn(t) { emptyMap() } }; persistPlate() }

    /** Whether a modifier, a cut-out or a support shape of a model is used. */
    fun setExtraOn(id: Long, index: Int, on: Boolean) {
        update(id) { o -> o.copy(extras = o.extras.mapIndexed { i, e -> if (i == index) e.copy(on = on) else e }) }
        persistPlate()
    }

    /**
     * One more height range for a model, above the ones it has, as far up as it goes or [HeightRange]s of 5 mm. Returns
     * its place in the list, or -1 when the model is covered to its top.
     */
    fun addRange(id: Long): Int {
        val o = objects.firstOrNull { it.id == id } ?: return -1
        val top = o.size()[2]
        val from = o.ranges.maxOfOrNull { it.to }?.coerceAtLeast(0f) ?: 0f
        if (from >= top - 0.05f) return -1
        val to = if (top - from <= 7.5f) top else from + 5f
        update(id) { it.copy(ranges = (it.ranges + HeightRange(from, to)).sortedBy { r -> r.from }) }
        persistPlate()
        return objects.firstOrNull { it.id == id }?.ranges?.indexOfFirst { it.from == from && it.to == to } ?: -1
    }

    /** Moves the ends of a height range. Returns where it sits in the list afterwards: the ranges stay in order, bottom up. */
    fun setRange(id: Long, index: Int, from: Float, to: Float): Int {
        val o = objects.firstOrNull { it.id == id } ?: return index
        val r = o.ranges.getOrNull(index) ?: return index
        val lo = from.coerceAtLeast(0f); val hi = to.coerceAtLeast(lo + 0.05f)
        val moved = r.copy(from = lo, to = hi)
        update(id) { it.copy(ranges = (it.ranges.filterIndexed { i, _ -> i != index } + moved).sortedBy { x -> x.from }) }
        persistPlate()
        // by what it is, not by which object it is: a move that changes nothing leaves the list as it was
        return objects.firstOrNull { it.id == id }?.ranges?.indexOfFirst { it == moved }?.takeIf { it >= 0 } ?: index
    }

    fun removeRange(id: Long, index: Int) { update(id) { it.copy(ranges = it.ranges.filterIndexed { i, _ -> i != index }) }; persistPlate() }

    /** Opens the sheet of the selected model's own settings, at [at]. */
    fun openModelSettings(at: OwnTarget = OwnTarget.Model) { ownStart = at; sheet = Sheet.ModelSettings }

    // ---------------- shapes made in the app ----------------
    /**
     * Adds a shape of a [form] of [MadeShape] to a model as a "modifier", a "negative" part (a cut-out), a support
     * "blocker" or "enforcer", or a seam shape ([kind]). It starts in the middle of the model, square to the plate: half as
     * wide as the model and as tall as it, or for a sphere half its smallest side. A seam shape starts as a narrow one
     * across the back of the model, where a seam is mostly wanted. Returns its place among the model's extras, or -1.
     */
    fun addShape(id: Long, kind: String, form: String): Int {
        val o = objects.firstOrNull { it.id == id } ?: return -1
        val seam = kind.startsWith("seam"); val size = o.size()
        val shape = MadeShape.squareToPlate(form, o.xf, if (seam) floatArrayOf(3f, (size[1] / 5).coerceIn(4f, 12f), size[2]) else MadeShape.startSize(form, size),
            floatArrayOf((o.rb[0] + o.rb[3]) / 2, if (seam) o.rb[4] else (o.rb[1] + o.rb[4]) / 2, (o.rb[2] + o.rb[5]) / 2))
        update(id) { it.copy(extras = it.extras + ModelExtra(shapeName(o, kind), kind, shape)) }
        persistPlate()
        if (kind == "enforcer") wantSupports(id)
        return o.extras.size
    }

    private fun kindName(kind: String) = when (kind) { "modifier" -> "Modifier"; "negative" -> "Cut-out"; "blocker" -> "Support blocker"; "enforcer" -> "Support enforcer"; else -> "Seam shape" }

    /** A name for a new shape of [kind] that no other shape of the model [o] has. */
    private fun shapeName(o: PlacedObject, kind: String): String {
        val what = kindName(kind); val taken = o.extras.mapTo(HashSet()) { it.name }
        return generateSequence(1) { it + 1 }.map { if (it == 1) what else "$what $it" }.first { it !in taken }
    }

    /**
     * Makes the made shape at [index] something else to its model. The settings it had as a modifier wait in case it becomes
     * one again. A name it was given by the app changes with it; one the person gave stays.
     */
    fun setShapeKind(id: Long, index: Int, kind: String) {
        val o = objects.firstOrNull { it.id == id } ?: return; val e = o.extras.getOrNull(index)?.takeIf { it.kind != kind } ?: return
        val own = kindName(e.kind) != kindName(kind) && Regex(Regex.escape(kindName(e.kind)) + "( \\d+)?").matches(e.name)
        val name = if (own) shapeName(o, kind) else e.name
        update(id) { x -> x.copy(extras = x.extras.mapIndexed { i, y -> if (i == index) y.copy(kind = kind, name = name) else y }) }
        persistPlate()
        if (kind == "enforcer") wantSupports(id)
    }

    fun renameShape(id: Long, index: Int, name: String) {
        if (name.isBlank()) return
        update(id) { x -> x.copy(extras = x.extras.mapIndexed { i, y -> if (i == index) y.copy(name = name.trim().take(60)) else y }) }
        persistPlate()
    }

    /**
     * An enforcer only does something while supports are on. They are switched on for its model alone, for nothing but what
     * asks for them: what painting supports does for the whole plate.
     */
    private fun wantSupports(id: Long) = viewModelScope.launch {
        val preset = runCatching { presetOptions("print") }.getOrNull() ?: return@launch
        val o = objects.firstOrNull { it.id == id } ?: return@launch
        fun value(key: String) = o.settings[key] ?: overrides["print"]!![key] ?: preset.optString(key)
        if (value("enable_support") == "1") return@launch
        setOwn(id, OwnTarget.Model, "support_type", if (value("support_type").startsWith("tree")) "tree(manual)" else "normal(manual)")
        setOwn(id, OwnTarget.Model, "enable_support", "1")
        toast = "Supports are now on for this model, only where an enforcer or paint asks for them."
    }

    /** Brings the form of a shape in from a file: everything in it, as one modifier of the model [id], as big as the file says, in the middle. */
    fun addMeshShape(id: Long, uri: Uri) = viewModelScope.launch {
        if (busy != null) return@launch
        val file = displayName(uri); val title = file.substringBeforeLast('.')
        var files: List<File> = emptyList()
        val out = File(modelsDir, "${System.currentTimeMillis()}_shape.stl")
        var kept = false
        busy = "Opening $title"
        try {
            files = listOf(copyIn(uri, file))
            files = readied(files[0], file).files
            val mesh = withContext(engine) { loadModel(files).mesh }
            if (mesh.triangleCount > MOST_SHAPE_TRIANGLES) throw UnreadableFile("$title is too detailed for a shape: ${mesh.triangleCount / 1000} thousand triangles. Up to ${MOST_SHAPE_TRIANGLES / 1000} thousand work.")
            val b = mesh.bounds(); val size = FloatArray(3) { b[it + 3] - b[it] }
            if (mesh.triangleCount == 0 || size.min() < 0.01f) throw UnreadableFile("$title is flat: a shape needs an inside.")
            withContext(Dispatchers.IO) { MadeShape.writeUnit(mesh, out) }
            val o = objects.firstOrNull { it.id == id } ?: return@launch
            val at = floatArrayOf((o.rb[0] + o.rb[3]) / 2, (o.rb[1] + o.rb[4]) / 2, (o.rb[2] + o.rb[5]) / 2)
            val plain = MadeShape.squareToPlate("mesh", o.xf, size, at)
            val shape = MadeShape("mesh", plain.m, plain.x, plain.y, plain.z, Art(out.absolutePath, title, 1f))
            val taken = o.extras.mapTo(HashSet()) { it.name }
            val name = generateSequence(1) { it + 1 }.map { if (it == 1) title else "$title $it" }.first { it !in taken }
            update(id) { it.copy(extras = it.extras + ModelExtra(name, "modifier", shape)) }
            kept = true
            persistPlate()
            selectedId = id
            openShape(o.extras.size, ShapeTab.Form)
        } catch (e: Exception) {
            toast = (e as? UnreadableFile)?.message ?: if (isGcode(file)) "That is a sliced file, not a model" else "Couldn't read $file as a shape. Supported: STL, STEP, 3MF, OBJ, AMF and SVG."
        } finally { busy = null; files.forEach { it.delete() }; if (!kept) out.delete() }
    }

    /** The made shape at [index] of a model's extras, or null when that is none (any more). */
    fun shapeOf(o: PlacedObject, index: Int): MadeShape? = o.extras.getOrNull(index)?.shape

    /** Gives the made shape at [index] another size, place or form. Not saved until [commitPlate]: a slider calls this as it moves. */
    fun setShape(id: Long, index: Int, shape: MadeShape) {
        val old = objects.firstOrNull { it.id == id }?.extras?.getOrNull(index)?.shape?.skin
        update(id) { o -> o.copy(extras = o.extras.mapIndexed { i, e -> if (i == index) e.copy(shape = shape) else e }) }
        if (old != null && old !== shape.skin) dropUnused(old.files)
    }

    /** Takes a made shape away from its model, with the settings it had as a modifier. */
    fun removeShape(id: Long, index: Int) {
        val file = objects.firstOrNull { it.id == id }?.extras?.getOrNull(index)?.shape?.files
        update(id) { o -> if (index in o.extras.indices) o.copy(extras = o.extras.filterIndexed { i, _ -> i != index }) else o }
        persistPlate()
        if (file != null) dropUnused(file)
    }

    /** Opens the sheet that sizes and places the made shape at [index] of the selected model's extras, on [tab]. */
    fun openShape(index: Int, tab: ShapeTab = ShapeTab.Size) { partHold = null; shapeLifts = false; shapeIndex = index; shapeTab = tab; sheet = Sheet.Shape }

    // ---------------- moving a part of a model ----------------
    /** The part of the selected model that is being moved, while the sheet for shapes is open on it. */
    var partHold by mutableStateOf<PartHold?>(null); private set

    /** Takes part [part] of the selected model in hand, to size, place and turn it. Others that were moved before stay so. */
    fun openPart(part: Int, tab: ShapeTab = ShapeTab.Place) {
        val o = selected ?: return
        if (busy != null || slicing || part !in o.parts.indices) return
        partHold?.takeIf { it.id == o.id }?.let { partHold = PartHold(it.id, part, it.parts, it.on); return }
        viewModelScope.launch {
            busy = "Taking ${o.parts[part].name} in hand"
            try {
                val (held, on) = withContext(Dispatchers.IO) {
                    val dir = File(getApplication<Application>().cacheDir, "parts").apply { deleteRecursively(); mkdirs() }
                    val stamp = System.nanoTime()
                    o.mesh.pieces.associate { (i, mesh) ->
                        val b = mesh.bounds(); val c = mesh.center(); val f = File(dir, "${stamp}_$i.stl")
                        MadeShape.writeUnit(mesh, f)
                        val shape = MadeShape("mesh", Mat3.scale(max(1e-3f, b[3] - b[0]), max(1e-3f, b[4] - b[1]), max(1e-3f, b[5] - b[2])), c[0], c[1], c[2], Art(f.absolutePath, "", 1f))
                        shape.reach(o.xf)   // worked out here and not under the finger
                        i to HeldPart(mesh, shape, shape)
                    } to o.extras.withIndex().filter { it.value.shape.onFace }.associate { (k, e) -> k to o.mesh.pieces.minBy { it.second.distance2(e.shape.x, e.shape.y, e.shape.z) }.first }
                }
                if (part !in held || objects.none { it === o }) return@launch
                partHold = PartHold(o.id, part, held, on)
                shapeLifts = false; shapeIndex = -1; shapeTab = tab; sheet = Sheet.Shape
            } catch (e: Exception) { toast = "This part can't be moved" } finally { busy = null }
        }
    }

    /** The part in hand another size, place or turn; null puts it back where the model has it. */
    fun setPart(shape: MadeShape?) {
        val h = partHold ?: return; val p = h.parts[h.part] ?: return
        partHold = PartHold(h.id, h.part, h.parts + (h.part to HeldPart(p.mesh, p.was, shape ?: p.was)), h.on)
    }

    /** The sheet for a shape or a part is done with: what was moved stays there. */
    fun closeShape() { val h = partHold; if (h == null) commitPlate() else letGo(h); sheet = Sheet.None }

    /** A model before and after a part of it was moved or taken out. [middle] is where the middle of the later mesh is in the earlier one. */
    private class PartStep(val before: PlacedObject, val after: PlacedObject, val middle: FloatArray)
    /** The last of those, that they can be taken back. Their files are kept that long. */
    private var partPast by mutableStateOf(emptyList<PartStep>())

    /** [o] is still what [step] made of it, but for where it stands on the plate and how it was turned there. */
    private fun PartStep.made(o: PlacedObject) = o.id == after.id && o.copy(x = after.x, y = after.y, xf = after.xf, rb = after.rb) == after

    /** The last part of [o] that was moved or taken out can be put back: nothing else was changed on the model since. */
    fun canUndoPart(o: PlacedObject) = partPast.lastOrNull { it.after.id == o.id }?.made(o) == true

    /** The model as it was before its last part was moved or taken out, where it stands now; with [only], if it is still the one of these files. */
    fun undoPart(id: Long, only: List<String>? = null) {
        if (busy != null || slicing || partHold != null || paint != null || cutPlan != null || screen != Screen.Plate) return
        val i = objects.indexOfFirst { it.id == id }; val now = objects.getOrNull(i) ?: return
        val step = partPast.lastOrNull { it.after.id == id }?.takeIf { it.made(now) && (only == null || only == now.sources) } ?: return
        if (sheet == Sheet.Shape) sheet = Sheet.None
        val by = Mat3.apply(now.xf, step.middle[0], step.middle[1], step.middle[2])
        objects[i] = step.before.copy(x = now.x - by[0], y = now.y - by[1], xf = now.xf, rb = step.before.mesh.rotatedBounds(now.xf))
        partPast = partPast - step
        focusPart = null
        commitPlate(); plateDirty(); dropUnused(now.allFiles)
    }

    /** Steps that can't be taken back any more go, and the oldest where they hold more than a phone has room for. */
    private fun prunePartPast() {
        if (partPast.isEmpty()) return
        var room = 600_000
        val keep = partPast.reversed().filterIndexed { i, s ->
            room -= s.before.mesh.triangleCount
            (i == 0 || room >= 0) && objects.firstOrNull { it.id == s.after.id }?.let { canUndoPart(it) } == true
        }.reversed()
        if (keep.size == partPast.size) return
        val gone = partPast - keep.toSet(); partPast = keep
        dropUnused(gone.flatMap { it.before.allFiles })
    }

    /** Takes the part in hand out of its model. */
    fun removePart() { val h = partHold ?: return; letGo(h, h.part); sheet = Sheet.None }

    /** The model of [h] with its parts where they were moved to, and without part [without]. The other parts stay where they are on the plate. */
    private fun letGo(h: PartHold, without: Int = -1) {
        partHold = null
        val o = objects.firstOrNull { it.id == h.id } ?: return
        if (!h.moved && without < 0) return
        viewModelScope.launch {
            busy = if (without < 0) "Moving" else "Taking it out"
            var files = emptyList<File>()
            try {
                val prefix = File(modelsDir, "${System.currentTimeMillis()}_${o.name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40)}").absolutePath
                val moves = JSONArray().apply { for ((i, p) in h.parts) if (p.moved && i != without) put(JSONObject().put("part", i).put("m", numbers(p.by))
                    .put("from", numbers(floatArrayOf(p.was.x, p.was.y, p.was.z))).put("to", numbers(floatArrayOf(p.now.x, p.now.y, p.now.z)))) }
                val req = JSONObject().put("path", o.sources.first()).put("paths", JSONArray(o.sources)).put("object", o.pick).put("by", "parts").put("together", true)
                    .put("out", prefix).put("most", 100000).put("moves", moves).put("leave", JSONArray().apply { if (without >= 0) put(without) })
                val r = withContext(engine) { JSONObject(OrcaCore.splitMesh(req.toString())) }
                if (!r.optBoolean("ok")) { toast = r.optString("error", "That didn't work"); return@launch }
                val pieces = r.getJSONArray("pieces").let { a -> List(a.length()) { a.getJSONObject(it) } }
                files = pieces.map { File(it.getString("path")) } + listOfNotNull(r.optString("paint").ifEmpty { null }).map { File(it) }
                val from = pieces.map { it.getInt("from") }
                val m = withContext(engine) { loadModel(files) }
                if (m.parts.size != from.size) throw IllegalStateException("${m.parts.size} parts of ${from.size}")
                val now = objects.indexOfFirst { it === o }
                if (now < 0) { files.forEach { it.delete() }; return@launch }
                // the middle of the model moves with its parts: shifted back, so that those left alone stay where they are
                val shift = Mat3.apply(o.xf, m.origin[0], m.origin[1], m.origin[2])
                objects[now] = o.copy(sources = files.map { it.absolutePath }, pick = -1, mesh = m.mesh, x = o.x + shift[0], y = o.y + shift[1], rb = m.mesh.rotatedBounds(o.xf),
                    parts = m.parts.mapIndexed { i, p -> p.copy(name = o.parts.getOrNull(from[i])?.name ?: p.name) }, partSlots = from.map { o.partSlot(it) },
                    paints = m.paints, paintSlots = m.paints.map { k -> o.paintSlot(o.paints.indexOf(k)) }, marks = m.marks,
                    stance = o.stance?.let { carried(o, it, shift) }, partSettings = from.map { o.settingsOf(it) },
                    // the text on a part goes with it, also when that is taken out
                    extras = h.carried(o.extras).filterIndexed { i, _ -> without < 0 || h.on[i] != without }.map { it.copy(shape = it.shape.shifted(-m.origin[0], -m.origin[1], -m.origin[2])) })
                focusPart = null
                partPast = partPast + PartStep(o, objects[now], m.origin)
                commitPlate(); plateDirty(); dropUnused(o.allFiles)
                val name = o.parts.getOrNull(if (without >= 0) without else h.part)?.name ?: "The part"
                val made = files.map { it.absolutePath }
                val said = if (without >= 0) "$name is taken out" else "$name is moved"
                toastUndo = said to { undoPart(o.id, made) }; toast = said
            } catch (e: Exception) {
                if (objects.none { x -> files.any { it.absolutePath in x.sources } }) files.forEach { it.delete() }
                toast = "That didn't work. The model is as it was."
            } finally { busy = null }
        }
    }

    // ---------------- text and drawings ----------------
    /** The model's files and those of the text and drawings on it. */
    private val PlacedObject.allFiles: List<String> get() = sources + extras.flatMap { it.shape.files }
    private val fontsDir = File(app.filesDir, "fonts")

    /** Fonts that can be printed with: those the person brought in, then the phone's, the ones for other scripts last. */
    val fonts: List<Font> by lazy { listFonts() }
    private var broughtFonts by mutableStateOf(readBrought())
    val allFonts: List<Font> get() = broughtFonts + fonts

    private fun listFonts(): List<Font> {
        val files = File("/system/fonts").listFiles().orEmpty().filter { f -> f.extension.lowercase() in setOf("ttf", "otf", "ttc") && !Regex("Emoji|Clock|-VF|Fallback|Symbols").containsMatchIn(f.name) }
        return files.sortedWith(compareBy({ Regex("^Noto(Sans|Serif|Naskh|Kufi)[A-Z]").containsMatchIn(it.name) }, { it.name })).map { Font(it.absolutePath, fontName(it)) }
    }
    private fun readBrought() = fontsDir.listFiles().orEmpty().sortedBy { it.name }.map { Font(it.absolutePath, fontName(it)) }
    private fun fontName(f: File) = f.nameWithoutExtension.removeSuffix("-Regular").replace(Regex("[-_]+"), " ").replace(Regex("(?<=[a-z])(?=[A-Z])"), " ")

    /** A font file from the person: kept in the app, so that text made with it can be changed later. */
    fun bringFont(uri: Uri) = viewModelScope.launch {
        val name = displayName(uri).replace(Regex("[^A-Za-z0-9._-]"), "_")
        val f = File(fontsDir, name)
        try {
            withContext(Dispatchers.IO) { fontsDir.mkdirs(); getApplication<Application>().contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } } }
            // the engine is asked for one letter with it
            val probe = File(modelsDir, "probe.stl")
            val r = withContext(engine) { JSONObject(OrcaCore.artMesh(JSONObject().put("text", "A").put("font", f.absolutePath).put("out", probe.absolutePath).toString())) }
            probe.delete()
            if (!r.optBoolean("ok") && r.optString("missing").isEmpty()) { f.delete(); toast = "$name isn't a font this app can use. TTF and OTF files work."; return@launch }
            broughtFonts = readBrought()
            artDraft = artDraft?.copy(font = f.absolutePath)
        } catch (e: Exception) { f.delete(); toast = "Couldn't read $name" }
    }

    /** Opens the sheet for new text: on the model [on], or by itself. */
    fun openText(on: Long?) {
        val had = prefs.getString("art_font", null)
        val list = allFonts
        val font = list.firstOrNull { it.path == had } ?: listOf("Roboto-Bold", "DroidSans-Bold", "Roboto-Regular").firstNotNullOfOrNull { n -> list.firstOrNull { File(it.path).nameWithoutExtension == n } } ?: list.firstOrNull()
        artDraft = ArtDraft(on, if (on == null) ArtUse.Alone else ArtUse.Raised, font = font?.path.orEmpty(), height = startHeight(on), depth = if (on == null) 2f else 1f, wrap = prefs.getBoolean("art_wrap", false))
        sheet = Sheet.Art
    }

    private fun startHeight(on: Long?): Float {
        val size = objects.firstOrNull { it.id == on }?.size() ?: return 15f
        return (size.sorted()[1] / 4).coerceIn(4f, 30f).let { Math.round(it).toFloat() }
    }

    /** Opens the sheet for a drawing on the model [on]. */
    fun openDrawing(on: Long, uri: Uri) = viewModelScope.launch {
        val name = displayName(uri)
        if (!isSvg(name)) { toast = "$name isn't an SVG file"; return@launch }
        try {
            artDraft?.svg?.delete()
            val copy = File(getApplication<Application>().cacheDir, "drawing.svg")
            withContext(Dispatchers.IO) { getApplication<Application>().contentResolver.openInputStream(uri)!!.use { i -> copy.outputStream().use { i.copyTo(it) } } }
            val inks = inksOf(copy)
            artDraft = ArtDraft(on, ArtUse.Raised, inks = inks, coloured = inks.size > 1, svg = copy, name = name.substringBeforeLast('.'), height = startHeight(on) * 2, wrap = prefs.getBoolean("art_wrap", false))
            sheet = Sheet.Art
        } catch (e: Exception) { toast = "Couldn't read $name" }
    }

    /** Opens the sheet on text that is there already, to change what it says or its font. */
    fun editText(o: PlacedObject, index: Int) {
        val e = o.extras.getOrNull(index) ?: return
        val a = e.shape?.art ?: return
        artDraft = ArtDraft(o.id, if (e.kind == "part") ArtUse.Raised else ArtUse.Engraved, a.text ?: return, font = a.font, gap = a.gap, align = a.align, bold = a.bold, edit = index, wrap = a.wrap)
        sheet = Sheet.Art
    }

    /** Makes what [d] says. Text on a model then waits for the tap that says where; changed text stays where it is. */
    fun makeArt(d: ArtDraft) = viewModelScope.launch {
        if (busy != null) return@launch
        busy = "Making it"
        val out = File(modelsDir, "${System.currentTimeMillis()}_art.stl")
        var kept = false; var inks = emptyList<Ink>()
        try {
            val name = d.svg?.let { d.name } ?: d.text.trim().lineSequence().first().take(24)
            val req = if (d.svg != null && d.inks.size > 1) inkRequest(d.svg, out, d.leave) else JSONObject().put("out", out.absolutePath)
            if (d.svg != null) req.put("svg", d.svg.absolutePath)
            else req.put("text", d.text.trim('\n', ' ')).put("font", d.font).put("gap", d.gap.toDouble()).put("align", d.align).put("bold", if (d.bold) 0.35 else 0.0)
            var r = withContext(engine) { JSONObject(OrcaCore.artMesh(req.toString())) }
            if (!r.optBoolean("ok")) { toast = r.optString("error"); return@launch }
            inks = inksIn(r)
            val coloured = d.coloured && d.use == ArtUse.Raised && inks.size > 1
            if (!coloured) { inks.forEach { File(it.file).delete() }; inks = emptyList() }
            val ratio = (r.getDouble("w") / r.getDouble("h")).toFloat()
            val missing = r.optString("missing")
            if (d.svg == null) prefs.edit().putString("art_font", d.font).apply()
            // the height asked for is that of a capital letter; a drawing's is its own
            val capital = if (d.svg != null) 0.0 else {
                val probe = File(modelsDir, "probe.stl")
                try { withContext(engine) { JSONObject(OrcaCore.artMesh(JSONObject().put("text", "H").put("font", d.font).put("out", probe.absolutePath).toString())) }.optDouble("h", 7.2) } finally { probe.delete() }
            }
            val height = if (d.svg != null) d.height else (r.getDouble("h") * d.height / capital).toFloat()
            if (d.use == ArtUse.Alone) {
                r = withContext(engine) { JSONObject(OrcaCore.artMesh(req.put("size", JSONArray().put((height * ratio).toDouble()).put(height.toDouble()).put(d.depth.toDouble())).toString())) }
                if (!r.optBoolean("ok")) { toast = r.optString("error"); return@launch }
                addModelFiles(listOf(out), name, listOf(name)); kept = true
                sheet = Sheet.None; artDraft = null
            } else {
                val o = objects.firstOrNull { it.id == d.on } ?: return@launch
                val art = Art(out.absolutePath, name, ratio, if (d.svg != null) null else d.text, d.font, d.gap, d.align, d.bold, d.wrap, inks = inks)
                if (d.edit < 0) prefs.edit().putBoolean("art_wrap", d.wrap).apply()
                kept = true
                if (d.edit >= 0) {
                    val old = o.extras.getOrNull(d.edit)?.shape
                    if (old?.art == null) { out.delete(); return@launch }
                    // letters keep their height: more lines make the whole taller
                    val lines = { t: String? -> t.orEmpty().trim('\n', ' ').count { it == '\n' } + 1 }
                    val shape = old.artChanged(art.copy(lift = old.art.lift)).let { n -> if (lines(art.text) == lines(old.art.text)) n else n.artSized(o.xf, 1, n.size(o.xf)[1] * lines(art.text) / lines(old.art.text), "part") }
                    update(o.id) { x -> x.copy(extras = x.extras.mapIndexed { i, e -> if (i == d.edit) e.copy(name = name, shape = shape) else e }) }
                    persistPlate(); dropUnused(old.files); wrapLoose(); artDraft = null
                    openShape(d.edit, ShapeTab.Form)
                } else {
                    selectedId = o.id
                    artToPlace = ArtToPlace(o.id, art, d.use.kind, height, d.depth)
                    sheet = Sheet.None
                }
            }
            if (missing.isNotEmpty()) toast = "This font doesn't have these characters: $missing"
        } catch (e: Exception) { toast = "That didn't work" } finally { busy = null; if (!kept) { out.delete(); inks.forEach { File(it.file).delete() } } }
    }

    /** Text that is on a model already gets another place on it with the next tap. */
    fun moveArt(o: PlacedObject, index: Int) {
        val e = o.extras.getOrNull(index) ?: return; val a = e.shape?.art ?: return
        val size = e.shape.size(o.xf)
        artToPlace = ArtToPlace(o.id, a, e.kind, size[1], size[2] - ART_SINK, index); sheet = Sheet.None
    }

    fun cancelArt() {
        val p = artToPlace ?: return
        artToPlace = null; artDraft = null
        if (p.index < 0) dropUnused(listOf(p.art.file) + p.art.inks.map { it.file }) else openShape(p.index, ShapeTab.Place)
    }

    /** The tap: text goes on the face at [at] that looks along [n], both in the plate's axes and from the middle of the model. */
    fun placeArt(at: FloatArray, n: FloatArray) {
        val p = artToPlace ?: return
        val o = objects.firstOrNull { it.id == p.on } ?: run { artToPlace = null; return }
        // it goes a little deeper into the model, or stands a little out of it, than what shows: no gap, no skin left over the cut
        val out = (p.depth - ART_SINK) / 2 * if (p.kind == "part") 1f else -1f
        val shape = MadeShape.onFace(o.xf, floatArrayOf(p.height * p.art.ratio, p.height, p.depth + ART_SINK), at, n, out, if (p.index >= 0 || p.art.inks.isEmpty()) p.art else slotsIn(p.art.inks.map { it.color }).let { to -> p.art.copy(inks = p.art.inks.mapIndexed { i, k -> k.copy(slot = to[i]) }) })
        update(o.id) { x ->
            if (p.index in x.extras.indices) x.copy(extras = x.extras.mapIndexed { i, e -> if (i == p.index) e.copy(shape = shape) else e })
            else x.copy(extras = x.extras + ModelExtra(p.art.name, p.kind, shape))
        }
        o.extras.getOrNull(p.index)?.shape?.skin?.let { dropUnused(it.files) }
        persistPlate(); plateDirty(); wrapLoose()
        artToPlace = null; artDraft = null
        openShape(if (p.index >= 0) p.index else o.extras.size, if (p.index >= 0) ShapeTab.Place else ShapeTab.Size)
    }

    /** Whether the text or drawing at [index] of [o] bends along the surface. */
    fun setWrap(o: PlacedObject, index: Int, on: Boolean) {
        val sh = o.extras.getOrNull(index)?.shape ?: return; val a = sh.art ?: return
        prefs.edit().putBoolean("art_wrap", on).apply()
        setShape(o.id, index, sh.with(a.copy(wrap = on, lift = 0f), null)); commitPlate()
    }

    /** Which filament the colour [ink] of the drawing at [index] prints with; -1: that of the model. */
    fun setInk(o: PlacedObject, index: Int, ink: Int, slot: Int) {
        val sh = o.extras.getOrNull(index)?.shape ?: return; val a = sh.art ?: return
        setShape(o.id, index, sh.with(a.copy(inks = a.inks.mapIndexed { i, k -> if (i == ink) k.copy(slot = slot) else k }), sh.skin)); commitPlate()
    }

    private var wrapJob: Job? = null

    /** Has the engine bend what follows the surface of its model and was made, moved or changed since it last did. */
    private fun wrapLoose() {
        if (wrapJob?.isActive == true || !coreReady) return
        fun next() = objects.firstNotNullOfOrNull { o -> o.extras.firstOrNull { it.shape.art?.wrap == true && it.shape.skin == null }?.let { o to it } }
        if (next() == null) return
        wrapJob = viewModelScope.launch {
            while (true) {
                val (o, e) = next() ?: break
                val flat = e.shape; val art = flat.art!!
                val stamp = "${System.currentTimeMillis()}_${fileShapes.incrementAndGet()}"
                val out = File(modelsDir, "${stamp}_bent.stl"); val show = if (e.kind == "part") null else File(modelsDir, "${stamp}_level.stl")
                val inks = art.inks.indices.map { File(modelsDir, "${stamp}_bent_${it + 1}.stl").absolutePath }
                val sign = if (e.kind == "part") 1f else -1f
                fun floats(a: FloatArray) = JSONArray().apply { a.forEach { put(it.toDouble()) } }
                val req = JSONObject().put("paths", JSONArray(o.sources)).put("xf", floats(o.xf)).put("file", art.file).put("m", floats(flat.m))
                    .put("at", floats(floatArrayOf(flat.x, flat.y, flat.z))).put("lift", ((flat.size(o.xf)[2] / 2 - ART_SINK) * sign + art.lift).toDouble()).put("out", out.absolutePath)
                if (o.pick >= 0) req.put("object", o.pick)
                if (inks.isNotEmpty()) req.put("pieces", JSONArray().apply { art.inks.forEachIndexed { n, k -> put(JSONObject().put("file", k.file).put("out", inks[n])) } })
                if (show != null) req.put("show", show.absolutePath).put("top", 0.05)
                val r = withContext(engine) { runCatching { JSONObject(OrcaCore.wrapArt(req.toString())) }.getOrElse { JSONObject().put("error", "That didn't work") } }
                // it may have been moved on or taken away meanwhile, on this model or a copy of it
                val there = objects.any { x -> x.extras.any { it.shape === flat } }
                val shape = if (r.optBoolean("ok")) {
                    fun at(j: JSONObject, key: String, n: Int) = j.getJSONArray(key).let { a -> FloatArray(n) { a.getDouble(it).toFloat() } }
                    val p = at(r, "at", 3); val seat = r.getJSONObject("seat"); val s = at(seat, "at", 3)
                    MadeShape(flat.form, at(seat, "m", 9), s[0], s[1], s[2], art, Skin(out.absolutePath, show?.absolutePath, at(r, "m", 9), p[0], p[1], p[2], inks))
                } else { if (there) toast = r.optString("error"); flat.with(art.copy(wrap = false, lift = 0f), null) }
                if (!there) { out.delete(); show?.delete(); inks.forEach { File(it).delete() }; continue }
                for (x in objects.filter { x -> x.extras.any { it.shape === flat } })
                    update(x.id) { y -> y.copy(extras = y.extras.map { if (it.shape === flat) it.copy(shape = shape) else it }) }
                // that isn't a change of the person's: a part moved before it can still be put back
                fun PlacedObject.bent() = if (extras.none { it.shape === flat }) this else copy(extras = extras.map { if (it.shape === flat) it.copy(shape = shape) else it })
                partPast = partPast.map { p -> PartStep(p.before.bent(), p.after.bent(), p.middle) }
                persistPlate()
            }
        }
    }

    private var cameraBefore: FloatArray? = null

    /**
     * Where the camera stands while a shape is worked on: close on its model ([box], in the viewer's coordinates),
     * with room for the sheet that covers half the view. Null says that is over: it goes back to where it stood.
     */
    fun shapeCamera(box: FloatArray?) {
        if (box == null) cameraBefore?.let { camera.restore(it); cameraBefore = null }
        else if (cameraBefore == null) { cameraBefore = camera.save(); camera.frame(box, 1.7f) }
    }

    // ---------------- painting on the selected object ----------------
    /** The two buffers the engine draws the painted model into by turns, and which of them is on screen. Engine thread only. */
    private var paintBuffers = arrayOfNulls<LiveMesh>(2)
    private var paintFront = 0
    /** One request to the engine. Points of a brush stroke ([stroke]) that pile up while it is busy are sent in one piece. */
    private class PaintBatch(val op: JSONObject, var rays: FloatArray?, val stroke: Boolean, var end: Boolean)
    private val paintQueue = ArrayDeque<PaintBatch>()
    private var paintJob: Job? = null
    private var paintCamera: FloatArray? = null
    private var lastPaintKind: PaintKind? = null
    /** The brush and the fill stay as they were set from one model to the next: brush radius (mm) and fill angle. */
    private var lastPaintTool = floatArrayOf(2f, 30f)
    private var lastPaintFlat = false

    /** Opens the paint screen on a model, on [kind] or on the kind painted last. */
    fun startPaint(id: Long, kind: PaintKind? = null) = viewModelScope.launch {
        val o = objects.firstOrNull { it.id == id } ?: return@launch
        if (paint != null || busy != null) return@launch
        if (!coreReady) { toast = coreStatus; return@launch }
        if (o.mesh.triangleCount > PAINT_MAX_TRIANGLES) {
            toast = "%,d triangles are more than a phone can paint on. Simplify the model first.".format(o.mesh.triangleCount); return@launch
        }
        busy = "Getting ${o.name} ready to paint"
        try {
            val r = withContext(engine) { JSONObject(OrcaCore.paintOpen(objectJson(o).put("filaments", slots.size).apply {
                // text raised on the model isn't painted: only the parts of its files are
                optJSONArray("shapes")?.let { a -> put("shapes", JSONArray().apply { for (k in 0 until a.length()) a.getJSONObject(k).let { if (it.optString("kind") != "part") put(it) } }) }
            }.toString())) }
            if (!r.optBoolean("ok")) { toast = r.optString("error").ifEmpty { "This model can't be painted" }; return@launch }
            // a colour to start with that shows: the first filament the model doesn't already print with
            val colour = (slots.indices.firstOrNull { it != o.filament } ?: 0) + 1
            val p = PaintSession(id, kind ?: lastPaintKind ?: if (slots.size > 1) PaintKind.Colour else PaintKind.Supports, colour)
            p.radius = lastPaintTool[0]; p.angle = lastPaintTool[1]; p.flat = lastPaintFlat
            // a band to start with in the middle of the model, thick enough to be seen and taken hold of
            o.size()[2].let { h -> p.from = (h * 4f).roundToInt() / 10f; p.to = (h * 6f).roundToInt() / 10f; if (p.to <= p.from) { p.from = 0f; p.to = h } }
            sheet = Sheet.None; layFlatMode = false; artToPlace = null; cutPlan = null; towerSelected = false; selectedId = id
            paintBuffers = arrayOfNulls(2); paintFront = 0; paintQueue.clear()
            paintCamera = camera.save()
            val f = o.footprint()
            camera.frame(floatArrayOf(f[0] - bed.originX, f[1] - bed.originY, 0f, f[2] - bed.originX, f[3] - bed.originY, o.size()[2]))
            paint = p
            paintEdit("show")
        } finally { busy = null }
    }

    private fun paintOp(p: PaintSession, op: String) = JSONObject().put("op", op).put("kind", p.kind.ordinal)
        // filling a colour stops where another colour begins; the other kinds fill by the shape alone
        .put("tool", when { p.tool == PaintTool.Brush -> 0; p.kind == PaintKind.Colour -> 2; else -> 1 })
        .put("state", p.mark).put("radius", p.radius.toDouble()).put("angle", p.angle.toDouble()).put("flat", p.flat)
        .apply { objects.firstOrNull { it.id == p.objectId }?.let { o -> paintClip(o) }?.let { c -> put("clip", JSONArray(c.map { it.toDouble() })) } }

    /** Where the model being painted is cut open, on the plate (as the viewer has it): nx, ny, nz, d. */
    fun paintSection(o: PlacedObject): FloatArray? {
        val c = paint?.section ?: return null
        val f = o.footprint(); val top = o.size()[2]
        var low = Float.MAX_VALUE; var high = -Float.MAX_VALUE
        for (x in floatArrayOf(f[0], f[2])) for (y in floatArrayOf(f[1], f[3])) for (z in floatArrayOf(0f, top)) {
            val at = c.nx * (x - bed.originX) + c.ny * (y - bed.originY) + c.nz * z
            low = min(low, at); high = max(high, at)
        }
        return floatArrayOf(c.nx, c.ny, c.nz, high - c.depth * (high - low))
    }

    /** The same plane in the coordinates of the model's own mesh. */
    fun paintClip(o: PlacedObject): FloatArray? {
        val c = paintSection(o) ?: return null; val m = o.xf
        return floatArrayOf(
            m[0] * c[0] + m[3] * c[1] + m[6] * c[2], m[1] * c[0] + m[4] * c[1] + m[7] * c[2], m[2] * c[0] + m[5] * c[1] + m[8] * c[2],
            c[3] - c[0] * (o.x - bed.originX) - c[1] * (o.y - bed.originY) - c[2] * o.lift)
    }

    /** Opens the model being painted across the way it is looked at now, or closes it again. */
    fun paintLookInside(on: Boolean) {
        val p = paint ?: return
        if (!on) { p.section = null; return }
        val el = Math.toRadians(camera.elevation.toDouble()); val az = Math.toRadians(camera.azimuth.toDouble())
        p.section = PaintSection((cos(el) * sin(az)).toFloat(), (-cos(el) * cos(az)).toFloat(), sin(el).toFloat(), p.section?.depth ?: 0.5f)
    }

    /** On the engine thread: one step of painting, with the result drawn into the buffer that isn't on screen. */
    private fun paintCall(op: JSONObject, rays: FloatArray?): Pair<JSONObject, LiveMesh?> {
        val i = 1 - paintFront
        var target = paintBuffers[i] ?: LiveMesh(1 shl 20).also { paintBuffers[i] = it }
        fun run(request: String, points: FloatArray?): JSONObject = synchronized(target) {
            JSONObject(OrcaCore.paintApply(request, points, target.data)).also { if (it.has("floats")) { target.floats = it.getInt("floats"); target.version++ } }
        }
        var r = run(op.toString(), rays)
        val need = r.optLong("need", 0L)
        if (r.optBoolean("ok") && need > 0L) {
            // the painted model has outgrown the buffer: a roomier one, and the same picture again
            if (need > 400L * 1024 * 1024) return JSONObject().put("ok", false).put("error", "This model has become too detailed to paint on further") to null
            target = LiveMesh((need + need / 2).toInt()); paintBuffers[i] = target
            r = run(JSONObject().put("op", "show").put("kind", r.optInt("kind")).toString(), null)
        }
        if (!r.has("floats")) return r to null
        paintFront = i
        return r to target
    }

    private fun paintSend(b: PaintBatch) {
        val p = paint ?: return
        val last = paintQueue.lastOrNull()
        if (b.stroke && last != null && last.stroke && !last.end) { last.rays = (last.rays ?: FloatArray(0)) + (b.rays ?: FloatArray(0)); last.end = b.end }
        else paintQueue.addLast(b)
        if (paintJob?.isActive == true) return
        paintJob = viewModelScope.launch {
            while (paint === p) {
                val next = paintQueue.removeFirstOrNull() ?: break
                if (next.stroke) next.op.put("end", next.end)
                val (r, mesh) = withContext(engine) { paintCall(next.op, next.rays) }
                if (paint !== p) break
                if (!r.optBoolean("ok")) { toast = r.optString("error").ifEmpty { "Painting didn't work" }; continue }
                p.undo = r.optInt("undo"); p.redo = r.optInt("redo"); p.changed = r.optBoolean("changed"); p.triangles = r.optInt("triangles")
                r.optJSONArray("has")?.let { a -> p.has = List(PaintKind.entries.size) { a.optBoolean(it) } }
                // going back a step can land in another kind of paint: the screen follows it there
                if (next.op.optString("op").let { it == "undo" || it == "redo" }) PaintKind.entries.getOrNull(r.optInt("kind", -1))?.let { p.kind = it }
                if (mesh != null) { p.mesh = mesh; p.frame++ }
                if (r.has("gaps")) toast = when (val n = r.optInt("gaps")) { 0 -> "There are no gaps that small"; 1 -> "One gap filled"; else -> "$n gaps filled" }
            }
        }
    }

    /** The brush went along [rays] (origin and direction per point, in the coordinates of the model's mesh); [end]: the finger lifted. */
    fun paintStroke(rays: FloatArray, end: Boolean) { val p = paint ?: return; paintSend(PaintBatch(paintOp(p, "stroke"), rays, true, end)) }

    /** A tap with the fill tool, [ray] as in [paintStroke]. */
    fun paintFill(ray: FloatArray) { val p = paint ?: return; paintSend(PaintBatch(paintOp(p, "stroke"), ray, false, true)) }

    /** "undo", "redo", "clear" (everything of the kind on screen comes off) or "show" (only redraws). */
    fun paintEdit(op: String) { val p = paint ?: return; paintSend(PaintBatch(paintOp(p, op), null, false, true)) }

    /** Every face that hangs over at less than [angle] degrees from level gets what the brush leaves. */
    fun paintOverhangs(angle: Float) { val p = paint ?: return; paintSend(PaintBatch(paintOp(p, "overhangs").put("angle", angle.toDouble()), null, false, true)) }

    /** Everything between the two heights of the height tool gets what the brush leaves. */
    fun paintBand() { val p = paint ?: return; paintSend(PaintBatch(paintOp(p, "height").put("from", p.from.toDouble()).put("to", p.to.toDouble()), null, false, true)) }

    /** Areas smaller than [area] mm² take the colour of what is around them. */
    fun paintGaps(area: Float) { val p = paint ?: return; paintSend(PaintBatch(paintOp(p, "gaps").put("area", area.toDouble()), null, false, true)) }

    fun setPaintKind(kind: PaintKind) {
        val p = paint ?: return
        if (p.kind == kind) return
        p.kind = kind; lastPaintKind = kind
        paintEdit("show")
    }

    /**
     * Leaves the paint screen. With [save], what was painted goes into a paint file of the model's own and the plate
     * shows the model with it; the files the model came from are never changed.
     */
    fun finishPaint(save: Boolean) = viewModelScope.launch {
        val p = paint ?: return@launch
        // a second tap on Done while the first is still saving must not save twice
        if (paintLeaving) return@launch
        paintLeaving = true
        try { leavePaint(p, save) } finally { paintLeaving = false }
    }

    private var paintLeaving = false

    private suspend fun leavePaint(p: PaintSession, save: Boolean) {
        paintJob?.join()
        val o = objects.firstOrNull { it.id == p.objectId }
        lastPaintKind = p.kind; lastPaintTool = floatArrayOf(p.radius, p.angle); lastPaintFlat = p.flat
        if (save && p.changed && o != null) {
            busy = "Saving what you painted"
            try {
                val file = File(modelsDir, "${System.currentTimeMillis()}_${o.name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40)}$PAINT_EXT")
                val r = withContext(engine) { JSONObject(OrcaCore.paintSave(file.absolutePath)) }
                if (!r.optBoolean("ok")) { toast = r.optString("error").ifEmpty { "Couldn't save what was painted" }; return }
                val before = o.sources.filter { it.endsWith(PAINT_EXT) }
                val sources = o.sources.filterNot { it.endsWith(PAINT_EXT) } + file.absolutePath
                val m = withContext(engine) { loadModel(sources.map { File(it) }, o.pick) }
                // in a paint file a colour's number is the slot it was painted with
                update(o.id) {
                    it.copy(sources = sources, mesh = m.mesh, paints = m.paints, paintSlots = m.paints.map { k -> (k - 1).takeIf { slot -> slot in slots.indices } ?: -1 },
                        marks = m.marks, rb = m.mesh.rotatedBounds(it.xf))
                }
                persistPlate(); dropUnused(before)
                paintFollowUp(r)
            } catch (e: Exception) {
                toast = "Couldn't save what was painted"; return
            } finally { busy = null }
        }
        paint = null; paintQueue.clear()
        paintCamera?.let { camera.restore(it) }; paintCamera = null
        withContext(engine) { paintBuffers = arrayOfNulls(2); OrcaCore.paintClose() }
    }

    /** Paint only prints when the setting it belongs to lets it: that is switched on here, and said. */
    private suspend fun paintFollowUp(saved: JSONObject) {
        val preset = runCatching { presetOptions("print") }.getOrNull() ?: return
        val edits = overrides["print"]!!
        fun value(key: String) = edits[key] ?: preset.optString(key)
        val notes = ArrayList<String>()
        if (saved.optBoolean("enforcers") && value("enable_support") != "1") {
            setOverride("print", "support_type", if (value("support_type").startsWith("tree")) "tree(manual)" else "normal(manual)")
            setOverride("print", "enable_support", "1")
            notes += "Supports are now on, only where you painted them."
        }
        if (saved.optBoolean("fuzzy") && value("fuzzy_skin").let { it == "disabled_fuzzy" || it.isEmpty() }) {
            setOverride("print", "fuzzy_skin", "none")
            notes += "Fuzzy skin is now on for the painted areas."
        }
        if (notes.isNotEmpty()) toast = notes.joinToString(" ") + " Process has the settings."
    }

    // ---------------- engine requests ----------------
    /** Printer, process, filament slots and every edit: the part of a request that decides the settings. */
    private fun configJson(): JSONObject = JSONObject()
        .put("printer", printerPreset).put("process", processPreset)
        .put("filaments", JSONArray().apply {
            for (f in slots) put(JSONObject().put("preset", f.preset).put("color", colorHex(f.color)).put("overrides", JSONObject(f.overrides.toMap())))
        })
        .put("overrides", JSONObject().apply { for ((k, m) in overrides.fixed) put(k, JSONObject(m.toMap())) })
        .put("flushEdits", flushEditsJson())

    /** [configJson] with what the plate on screen has of its own in place of the project's: what it is sliced with. */
    private fun plateConfigJson(): JSONObject = configJson().apply {
        // the nozzles chosen for a printer with two mean nothing on any other
        val own = plates.getOrNull(plateAt)?.settingsFor(slots.size).orEmpty() - (if (twoNozzles) emptySet() else setOf(PlateTab.NOZZLE_MODE, PlateTab.NOZZLES))
        val edits = getJSONObject("overrides")
        for ((k, v) in own) (if (k == PlateTab.ORDER || k == PlateTab.SPIRAL) "print" else "project").let { type -> (edits.optJSONObject(type) ?: JSONObject().also { edits.put(type, it) }).put(k, v) }
    }

    /** [[from, to, mm³], …] for the pairs of slots that exist. */
    private fun flushEditsJson() = JSONArray().apply {
        for ((k, v) in flushEdits) {
            val from = k / MAX_SLOTS; val to = k % MAX_SLOTS
            if (from < slots.size && to < slots.size) put(JSONArray().put(from).put(to).put(v.toDouble()))
        }
    }

    /**
     * One object as the engine takes it, which is also how the plate is saved. Slots go out 1-based, 0 standing for
     * "the model's own filament" (a part) or "not painted" (a painted colour); `names` and `box` are only read back
     * by the app.
     */
    private fun objectJson(o: PlacedObject) = JSONObject().put("name", o.name).put("path", o.sources.first())
        .put("x", o.x.toDouble()).put("y", o.y.toDouble())
        // where it stands, for the app alone: a model can be given a free spot on a plate whose models aren't loaded
        .put("box", JSONArray().apply { o.footprint().forEach { put(it.toDouble()) } })
        .put("xf", JSONArray().apply { o.xf.forEach { put(it.toDouble()) } })
        .put("filament", o.filament.coerceIn(0, slots.size - 1) + 1)
        .apply {
            o.stance?.let { put("stance", stanceJson(o, it)) }
            fun out(slot: Int) = if (slot in slots.indices) slot + 1 else 0
            if (o.sources.size > 1) put("paths", JSONArray(o.sources))
            if (o.pick >= 0) put("object", o.pick)
            if (o.parts.size > 1) {
                put("parts", JSONArray().apply { for (i in o.parts.indices) put(out(o.partSlot(i))) })
                put("names", JSONArray(o.parts.map { it.name }))
            }
            // indexed by the file's filament number, so a colour the file doesn't use is a 0 in between
            if (o.paints.isNotEmpty()) put("paint", JSONArray().apply { for (k in 1..o.paints.max()) put(out(o.paintSlot(o.paints.indexOf(k)))) })
            o.layers?.let { put("layers", JSONObject().put("quality", it.quality.toDouble()).put("smooth", it.smooth).put("radius", it.radius).put("keepMin", it.keepMin).apply {
                if (it.hand != null) put("byHand", it.byHand).put("hand", JSONArray().apply { for (v in it.hand) put(Math.round(v * 10000.0) / 10000.0) })
            }) }
            // what the model has of its own
            if (o.settings.isNotEmpty()) put("config", JSONObject(o.settings))
            if (o.partSettings.any { it.isNotEmpty() }) put("partConfig", JSONArray().apply { for (i in o.parts.indices) put(JSONObject(o.settingsOf(i))) })
            // None of the volumes its files bring besides the parts are taken from there: those that are still on the model
            // are among its shapes. This empty list says so to the engine, and to the app when it reads the plate again.
            put("extras", JSONArray())
            if (o.extras.isNotEmpty()) put("shapes", JSONArray().apply {
                for (e in o.extras) e.shape.let { sh ->
                    put(JSONObject().put("kind", e.kind).put("form", sh.form).put("name", e.name).put("use", e.on)
                        .put("m", JSONArray().apply { sh.m.forEach { put(it.toDouble()) } })
                        .put("at", JSONArray().put(sh.x.toDouble()).put(sh.y.toDouble()).put(sh.z.toDouble()))
                        .put("config", JSONObject(e.settings)).apply {
                            sh.art?.let { a ->
                                put("file", a.file).put("art", JSONObject().put("name", a.name).put("ratio", a.ratio.toDouble()).put("text", a.text).put("font", a.font)
                                    .put("gap", a.gap.toDouble()).put("align", a.align).put("bold", a.bold).put("wrap", a.wrap).put("lift", a.lift.toDouble()))
                                if (a.inks.isNotEmpty()) put("inks", JSONArray().apply { for (k in a.inks) put(JSONObject().put("file", k.file).put("colour", colorHex(k.color))
                                    .put("config", JSONObject().apply { if (k.slot >= 0) put("extruder", "${k.slot.coerceAtMost(slots.size - 1) + 1}") })) })
                            }
                            sh.skin?.let { k ->
                                put("skin", JSONObject().put("paths", JSONArray(listOfNotNull(k.file, k.show))).apply { if (k.inks.isNotEmpty()) put("inks", JSONArray().apply { k.inks.forEach { put(JSONObject().put("file", it)) } }) }.put("m", JSONArray().apply { k.m.forEach { put(it.toDouble()) } })
                                    .put("at", JSONArray().put(k.x.toDouble()).put(k.y.toDouble()).put(k.z.toDouble())))
                            }
                        })
                }
            })
            if (o.ranges.isNotEmpty()) put("ranges", JSONArray().apply { for (r in o.ranges) put(JSONObject().put("from", r.from.toDouble()).put("to", r.to.toDouble()).put("config", JSONObject(r.settings))) })
        }

    private fun persistPlate() {
        val a = JSONArray()
        for (o in objects) a.put(objectJson(o))
        prefs.edit().putString("plate", a.toString()).apply()
        saveTower()
        touchProject()
        prunePartPast()
    }

    /**
     * The model that [o] stands for, as [objectJson] wrote it; null when its files are gone or can't be read. [whole]
     * keeps the files already read; [known] may have a model of the same files at hand, which is then not read again.
     * [onShapes] is told when shapes of its file have become the plate's own.
     */
    private suspend fun readBack(o: JSONObject, whole: HashMap<String, List<Loaded?>>, known: ((String) -> Loaded?)? = null, onShapes: () -> Unit = {}): PlacedObject? {
        // a model whose paint file went missing still comes back, unpainted
        // a path is the one the file had when the plate was saved: after the phone's data was moved, its name still finds it
        val files = (o.optJSONArray("paths")?.strings()?.takeIf { it.isNotEmpty() } ?: listOf(o.getString("path")))
            .map { p -> File(p).takeIf { it.exists() } ?: File(modelsDir, File(p).name) }
            .filter { it.exists() || !it.name.endsWith(PAINT_EXT) }
        if (files.isEmpty() || files.any { !it.exists() }) return null
        val pick = o.optInt("object", -1)
        val m = known?.invoke(meshKey(files.map { it.absolutePath }, pick)) ?: try {
            // several models out of one file: the file is read once for all of them
            if (pick >= 0 && files.size == 1) whole.getOrPut(files[0].absolutePath) { withContext(engine) { loadModels(files, -2).models } }.getOrNull(pick) ?: return null
            else withContext(engine) { loadModel(files, pick) }
        } catch (e: Exception) { return null }
        fun matrix(key: String) = o.optJSONArray(key)?.let { r -> if (r.length() == 9) FloatArray(9) { r.getDouble(it).toFloat() } else null }
        // plates saved before objects could be stretched kept a rotation and one scale factor
        val xf = matrix("xf") ?: matrix("rot")?.let { r -> Mat3.mulRaw(r, o.optDouble("scale", 1.0).toFloat().let { k -> Mat3.scale(k, k, k) }) } ?: Mat3.IDENTITY
        val layers = o.optJSONObject("layers")?.let { LayerRecipe(it.optDouble("quality", 0.5).toFloat(), it.optBoolean("smooth", true), it.optInt("radius", 5), it.optBoolean("keepMin", false),
            it.optBoolean("byHand") && it.has("hand"), handLayers(it.optJSONArray("hand"))) }
        fun slot(saved: Int) = (saved - 1).takeIf { it in slots.indices } ?: -1
        val names = o.optJSONArray("names").strings()
        val parts = if (names.size == m.parts.size) m.parts.mapIndexed { k, p -> p.copy(name = names[k]) } else m.parts
        val partSlots = o.optJSONArray("parts")?.let { p -> List(parts.size) { k -> slot(p.optInt(k, 0)) } } ?: emptyList()
        val paintSlots = o.optJSONArray("paint")?.let { p -> m.paints.map { k -> slot(p.optInt(k - 1, 0)) } } ?: emptyList()
        // What the model has of its own is what the plate was saved with, not what its file says. The shapes its
        // file came with are among the plate's own since 0.26.0; a plate saved before that says which of them are
        // used, in the order of the file, and they become the plate's now. One saved before the app knew of them
        // printed without the modifiers and with the others: it comes back like that, each modifier switched off
        // with the settings its file gives it, ready to be switched on.
        fun map(j: JSONObject?): Map<String, String> = j?.let { c -> c.keys().asSequence().associateWith { c.optString(it) } } ?: emptyMap()
        val savedExtras = o.optJSONArray("extras")
        val extras = if (savedExtras?.length() == 0) emptyList() else withContext(Dispatchers.IO) { m.extras.mapIndexedNotNull { k, f ->
            val saved = savedExtras?.optJSONObject(k); val e = shapeOf(f) ?: return@mapIndexedNotNull null
            if (saved == null) e.copy(on = !e.isModifier) else e.copy(on = saved.optBoolean("use"), settings = map(saved.optJSONObject("config")))
        } }
        if (extras.isNotEmpty()) onShapes()
        val shapes = o.optJSONArray("shapes")?.let { a ->
            (0 until a.length()).mapNotNull { k ->
                val sh = a.optJSONObject(k) ?: return@mapNotNull null
                val to = sh.optJSONArray("m")?.takeIf { it.length() == 9 } ?: return@mapNotNull null
                val at = sh.optJSONArray("at")?.takeIf { it.length() == 3 } ?: return@mapNotNull null
                val art = sh.optJSONObject("art")?.let { a ->
                    val file = sh.optString("file").let { p -> File(p).takeIf { it.exists() } ?: File(modelsDir, File(p).name) }
                    if (!file.exists()) return@mapNotNull null
                    Art(file.absolutePath, a.optString("name"), a.optDouble("ratio", 1.0).toFloat(), if (a.has("text")) a.getString("text") else null, a.optString("font"),
                        a.optDouble("gap", 0.0).toFloat(), a.optInt("align", 1), a.optBoolean("bold"), a.optBoolean("wrap"), a.optDouble("lift", 0.0).toFloat(), sh.optJSONArray("inks")?.let { q -> (0 until q.length()).mapNotNull { n -> q.optJSONObject(n)?.let { k ->
                            val f = k.optString("file").let { p -> File(p).takeIf { it.exists() } ?: File(modelsDir, File(p).name) }
                            if (!f.exists()) null else Ink(f.absolutePath, argb(k.optString("colour")), (k.optJSONObject("config")?.optString("extruder")?.toIntOrNull() ?: 0) - 1)
                        } } } ?: emptyList())
                }
                val skin = sh.optJSONObject("skin")?.let { k ->
                    fun found(p: String) = File(p).takeIf { it.exists() } ?: File(modelsDir, File(p).name)
                    val files = k.optJSONArray("paths").strings().map { found(it) }
                    val inks = k.optJSONArray("inks")?.let { q -> List(q.length()) { found(q.optJSONObject(it)?.optString("file").orEmpty()) } } ?: emptyList()
                    val by = k.optJSONArray("m")?.takeIf { it.length() == 9 }; val to = k.optJSONArray("at")?.takeIf { it.length() == 3 }
                    // without its files it is bent again
                    if (by == null || to == null || files.isEmpty() || !(files + inks).all { it.isFile } || inks.size != art?.inks.orEmpty().size) null
                    else Skin(files[0].absolutePath, files.getOrNull(1)?.absolutePath, FloatArray(9) { by.optDouble(it, 0.0).toFloat() }, to.optDouble(0, 0.0).toFloat(), to.optDouble(1, 0.0).toFloat(), to.optDouble(2, 0.0).toFloat(), inks.map { it.absolutePath })
                }
                ModelExtra(sh.optString("name"), sh.optString("kind", "modifier"),
                    MadeShape(sh.optString("form", "box"), FloatArray(9) { to.optDouble(it, 0.0).toFloat() }, at.optDouble(0, 0.0).toFloat(), at.optDouble(1, 0.0).toFloat(), at.optDouble(2, 0.0).toFloat(), art, skin),
                    sh.optBoolean("use", true), map(sh.optJSONObject("config")))
            }
        } ?: emptyList()
        val partSettings = o.optJSONArray("partConfig")?.let { a -> List(parts.size) { k -> map(a.optJSONObject(k)) } } ?: emptyList()
        val ranges = o.optJSONArray("ranges")?.let { a -> (0 until a.length()).mapNotNull { k -> a.optJSONObject(k)?.let { r -> HeightRange(r.optDouble("from", 0.0).toFloat(), r.optDouble("to", 0.0).toFloat(), map(r.optJSONObject("config"))) } } } ?: emptyList()
        return PlacedObject(nextId++, o.getString("name"), files.map { it.absolutePath }, pick, m.mesh, o.getDouble("x").toFloat(), o.getDouble("y").toFloat(), xf,
            (o.optInt("filament", 1) - 1).coerceIn(0, slots.size - 1), layers, parts, partSlots, m.paints, paintSlots, marks = m.marks,
            settings = map(o.optJSONObject("config")), partSettings = partSettings, extras = extras + shapes, ranges = ranges, stance = stanceIn(o.optJSONObject("stance")))
    }

    private suspend fun restorePlate() {
        val a = JSONArray(prefs.getString("plate", "[]"))
        val whole = HashMap<String, List<Loaded?>>()
        // models that came to this plate while it wasn't on screen and found no spot then: they get one once the others stand
        val later = ArrayList<PlacedObject>()
        var broughtOver = false
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val back = readBack(o, whole) { broughtOver = true } ?: continue
            if (o.optBoolean("place")) later.add(back) else objects.add(back)
        }
        later.forEach { place(it) }
        if (later.isNotEmpty() || broughtOver) persistPlate()
        // copies left behind by objects that are no longer on the plate (imports wait for this, so none is in flight)
        dropUnused(modelsDir.listFiles()?.map { it.absolutePath } ?: emptyList())
    }

    // ---------------- projects ----------------
    /** The texts that make the plate in use, as they are kept between runs (see [ProjectStore.KEYS]). */
    private fun plateState(): Map<String, String> = ProjectStore.KEYS.mapNotNull { k -> prefs.getString(k, null)?.let { k to it } }.toMap()

    /**
     * Something about the plate or its settings changed. The open project is written a moment later, so that a
     * slider being dragged doesn't write a file at every step.
     */
    private fun touchProject() {
        if (projectId == null || !plateReady) return
        projectJob?.cancel()
        projectJob = viewModelScope.launch { delay(600); writeProject() }
    }

    /** Writes the open project, when what it holds has changed. */
    private fun writeProject() {
        val id = projectId ?: return
        if (!plateReady) return
        val i = projects.indexOfFirst { it.id == id }
        if (i < 0) return
        val state = plateState()
        if (state == projectWritten) return
        val info = projects[i].copy(modified = System.currentTimeMillis(), models = ProjectStore.modelCount(state), printer = printerPreset, filaments = slots.size,
            files = ProjectStore.filesOfState(state), plates = ProjectStore.plateCount(state))
        try { store.write(info, state) } catch (e: Exception) { toast = "The project couldn't be saved. Is the phone's storage full?"; return }
        projects[i] = info; projectWritten = state; pictureStale = true
    }

    /**
     * Brings the open project's file and picture up to date at once: before its plate makes way for another, when
     * the list of projects is opened and when the app goes out of sight.
     */
    fun settleProject() {
        if (projectId == null) return
        projectJob?.cancel(); projectJob = null
        writeProject()
        drawPicture()
    }

    /** Draws the open project's picture again when the plate has changed since. The engine does it, after what it is busy with. */
    private fun drawPicture() {
        val id = projectId ?: return
        if (!pictureStale || !plateReady || !coreReady) return
        pictureStale = false
        // The first plate that has something on it, as it stands now: it may have changed, or made way for another
        // project, by the time the engine gets to it.
        val first = plates.indices.firstOrNull { plateModels(it) > 0 }
        val shown = when (first) {
            null -> null
            plateAt -> JSONArray().apply { for (o in objects) put(objectJson(o)) }
            else -> runCatching { JSONArray(plates[first].objects) }.getOrNull()
        }
        val req = if (shown == null) null else JSONObject()
            .put("filaments", JSONArray().apply { for (f in slots) put(JSONObject().put("color", colorHex(f.color))) })
            .put("objects", shown).toString()
        val before = pictureJob
        pictureJob = viewModelScope.launch {
            before?.join()
            val png = req?.let { r -> withContext(engine) { runCatching { OrcaCore.platePicture(r, PICTURE_SIZE) }.getOrNull() } }
            if (projects.none { it.id == id }) return@launch   // deleted in the meantime
            withContext(Dispatchers.IO) { runCatching { store.setPicture(id, png) } }
            pictureRev++
        }
    }

    /** Where a project's picture is kept; the file is missing for an empty plate and until the first picture is drawn. */
    fun projectPicture(id: String): File = store.picture(id)

    /** Whether another project ([except]: the one being renamed) already has [name]. */
    fun projectNameTaken(name: String, except: String? = null) = projects.any { it.id != except && it.name.equals(name.trim(), ignoreCase = true) }

    /** A name to start from for the plate as it stands: its first model's, or "Project 3". */
    fun suggestProjectName(): String {
        val model = objects.firstOrNull()?.name?.trim()?.takeIf { it.isNotEmpty() }
        if (model != null && !projectNameTaken(model)) return model
        val base = model ?: "Project"
        var n = if (model == null) projects.size + 1 else 2
        while (projectNameTaken("$base $n")) n++
        return "$base $n"
    }

    private fun newProjectId(): String {
        var t = System.currentTimeMillis()
        while (projects.any { it.id == "p" + t.toString(36) }) t++
        return "p" + t.toString(36)
    }

    /**
     * Keeps the plate as it stands as a project called [name]: from then on every change is written to it. When
     * the plate already is a project, that one stays as it is and the new one goes on from here. False when the
     * name is taken or nothing could be written.
     */
    fun saveAsProject(name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty() || projectNameTaken(n) || !plateReady) return false
        settleProject()
        val now = System.currentTimeMillis()
        val state = plateState()
        val info = ProjectInfo(newProjectId(), n, now, now, ProjectStore.modelCount(state), printerPreset, slots.size, ProjectStore.filesOfState(state), ProjectStore.plateCount(state))
        try { store.write(info, state) } catch (e: Exception) { toast = "The project couldn't be saved. Is the phone's storage full?"; return false }
        projects.add(0, info)
        projectId = info.id; projectWritten = state; pictureStale = true
        prefs.edit().putString("project_id", info.id).apply()
        drawPicture()
        return true
    }

    fun renameProject(id: String, name: String): Boolean {
        val n = name.trim()
        val i = projects.indexOfFirst { it.id == id }
        if (i < 0 || n.isEmpty() || projectNameTaken(n, id)) return false
        if (id == projectId) { projectJob?.cancel(); projectJob = null; writeProject() }
        val state = store.state(id) ?: return false
        val info = projects[i].copy(name = n)
        try { store.write(info, state) } catch (e: Exception) { return false }
        projects[i] = info
        return true
    }

    /** Puts projects in [folder] (blank: in none). Where one is kept isn't a change to it: its date stays. */
    fun moveProjects(ids: Collection<String>, folder: String) = moveProjects(ids.associateWith { folder })

    /** Everything in the folder [from], and in the folders in it, goes to [to] (blank: to none), in the same order there. */
    fun moveFolder(from: String, to: String) =
        moveProjects(projects.filter { Folders.within(it.folder, from) }.associate { it.id to Folders.join(to, it.folder.removePrefix(from).removePrefix("/")) })

    private fun moveProjects(where: Map<String, String>) = viewModelScope.launch {
        settleProject()
        var failed = false
        for ((id, folder) in where) {
            val to = Folders.clean(folder)
            val i = projects.indexOfFirst { it.id == id }
            if (i < 0 || projects[i].folder == to) continue
            val info = projects[i].copy(folder = to)
            val ok = withContext(Dispatchers.IO) { runCatching { store.write(info, store.state(id)!!) }.isSuccess }
            // it may have been written to or removed while the file was
            val now = projects.indexOfFirst { it.id == id }
            if (!ok) failed = true else if (now >= 0) projects[now] = projects[now].copy(folder = to)
        }
        if (failed) toast = "Not every project could be moved. Is the phone's storage full?"
    }

    /** The folders there are, by name, each followed by those in it. */
    val projectFolders: List<String> get() = Folders.all(projects.map { it.folder })

    /** How the list of projects is sorted: one of [ProjectSort]. */
    var projectSort by mutableStateOf(runCatching { ProjectSort.valueOf(prefs.getString("project_sort", "") ?: "") }.getOrDefault(ProjectSort.Changed))
        private set
    fun sortProjects(by: ProjectSort) { projectSort = by; prefs.edit().putString("project_sort", by.name).apply() }

    /** A copy of a project under a name of its own. The two share their model files until one of them changes. */
    fun duplicateProject(id: String) = viewModelScope.launch {
        if (id == projectId) { settleProject(); pictureJob?.join() }
        val p = projects.firstOrNull { it.id == id } ?: return@launch
        val state = withContext(Dispatchers.IO) { store.state(id) }
        if (state == null) { toast = "“${p.name}” can't be read"; return@launch }
        val base = p.name.replace(Regex(" - Copy( \\d+)?$"), "") + " - Copy"
        var name = base; var n = 2
        while (projectNameTaken(name)) name = "$base ${n++}"
        val now = System.currentTimeMillis()
        val info = p.copy(id = newProjectId(), name = name, created = now, modified = now)
        val ok = withContext(Dispatchers.IO) { runCatching { store.write(info, state); store.copyPicture(id, info.id) }.isSuccess }
        if (!ok) { toast = "The copy couldn't be saved. Is the phone's storage full?"; return@launch }
        projects.add(info); pictureRev++
        toast = "“$name” is a copy of “${p.name}”"
    }

    /**
     * Removes a project from the phone, with the copies of its models nothing else uses. When it is the open one,
     * what is on the plate stays there, as a plate that isn't saved as a project.
     */
    fun deleteProject(id: String) {
        val i = projects.indexOfFirst { it.id == id }
        if (i < 0) return
        val p = projects.removeAt(i)
        if (id == projectId) {
            projectJob?.cancel(); projectJob = null
            projectId = null; projectWritten = null
            prefs.edit().remove("project_id").apply()
        }
        store.delete(id)
        dropUnused(p.files.map { File(modelsDir, it).absolutePath })
    }

    /** Whether the plate can make way for another right now; says why when it can't. */
    private fun mayLeavePlate(): Boolean {
        if (slicing) { toast = "Wait for the slice to finish, or stop it first"; return false }
        return paint == null && busy == null && plateReady
    }

    /** An empty plate that belongs to no project. The printer, the filaments and the settings stay as they are. */
    fun newProject() {
        if (!mayLeavePlate()) return
        settleProject()
        projectId = null; projectWritten = null
        prefs.edit().remove("project_id").apply()
        leavePreview()
        // one empty plate: the others go with what was on them
        val parked = plates.filterIndexed { i, _ -> i != plateAt }.flatMap { it.files }.map { File(modelsDir, it).absolutePath }
        plates.clear(); plates.add(PlateTab(nextPlateId++, "")); plateAt = 0
        savePlates()
        clearPlate()
        dropUnused(parked)
        sheet = Sheet.None; layFlatMode = false; artToPlace = null; towerSelected = false; focusPart = null; focusPaint = null
    }

    /**
     * Opens a saved project in place of the plate. A plate that is a project itself is written first; one that isn't
     * is gone afterwards, which the screen asks about before it calls this.
     */
    fun openProject(id: String) = viewModelScope.launch {
        boot.join()
        val p = projects.firstOrNull { it.id == id } ?: return@launch
        if (id == projectId || !mayLeavePlate()) return@launch
        busy = "Opening ${p.name}"
        try {
            val state = withContext(Dispatchers.IO) { store.state(id) }
            if (state == null) { toast = "“${p.name}” can't be read"; return@launch }
            settleProject()
            val before = printerVendor to printerPreset
            plateReady = false
            prefs.edit().apply {
                for (k in ProjectStore.KEYS) state[k]?.let { putString(k, it) } ?: remove(k)
                putString("project_id", id)
            }.apply()
            projectId = id; projectWritten = state; pictureStale = !store.picture(id).exists()   // one out of a backup may have none yet
            // what the screen still holds of the plate being left
            sheet = Sheet.None; selectedId = null; layFlatMode = false; artToPlace = null; cutPlan = null; towerSelected = false; focusPart = null; focusPaint = null
            leavePreview()
            infoJob?.cancel()
            objects.clear(); tower = null; flush = emptyList(); settingSlots = emptySet()
            loadChoices()
            var refit = false
            if (printerPreset.isEmpty() || !choosePrinter(printerVendor, printerPreset, keepChoices = true)) {
                // The project's printer is one of the user's own that has been removed since. It opens with the
                // printer that was in use: the edits made on the other printer mean nothing to this one.
                val gone = printerPreset
                printerVendor = before.first; printerPreset = before.second
                overrides["printer"]!!.clear()
                if (printerPreset.isNotEmpty()) choosePrinter(printerVendor, printerPreset, keepChoices = true)
                toast = if (gone.isEmpty()) null else "The printer “$gone” of this project isn't among the presets any more. It opens with the printer that was in use."
                refit = true
            }
            restorePlate()
            plateReady = true
            if (refit && !plateLocked && objects.any { isOutside(it) }) arrange()
            val saved = runCatching { JSONArray(state["plate"] ?: "[]").length() }.getOrDefault(0)
            if (objects.size < saved && toast == null)
                toast = if (saved - objects.size == 1) "One model of this project couldn't be read and was left out." else "${saved - objects.size} models of this project couldn't be read and were left out."
            save()
            markDirty()
        } finally { plateReady = true; busy = null }
    }

    /**
     * The project as a 3MF project file, the kind OrcaSlicer on a computer saves and opens: every plate with its
     * models where they stand, the filaments and every setting. Null (and a word about it) when it can't be written.
     */
    suspend fun exportProject(): File? {
        if (modelsTotal == 0) { toast = "Add a model first"; return null }
        if (!coreReady) { toast = coreStatus; return null }
        if (slicing) { toast = "Wait for the slice to finish first"; return null }
        if (busy != null) return null
        infoJob?.join(); wrapJob?.join()
        settleTower()
        val title = project?.name ?: objects.firstOrNull()?.name ?: plates.firstNotNullOfOrNull { p -> runCatching { JSONArray(p.objects).optJSONObject(0)?.optString("name") }.getOrNull()?.takeIf { it.isNotBlank() } } ?: "Project"
        val out = File(File(getApplication<Application>().cacheDir, "projects").apply { mkdirs() }, ProjectStore.fileName(title) + ".3mf")
        val req = configJson().put("output", out.absolutePath).put("title", title)
        fun at(x: Double, y: Double) = JSONObject().put("x", x).put("y", y)
        if (plates.size == 1 && plates[0].plain) {
            req.put("objects", JSONArray().apply { for (o in objects) put(objectJson(o)) })
            tower?.let { req.put("tower", at(it.x.toDouble(), it.y.toDouble())) }
        } else req.put("plates", JSONArray().apply {
            // every plate of the project, in its order: the desktop lays them out side by side
            plates.forEachIndexed { i, p ->
                put(JSONObject().put("name", p.name).put("config", JSONObject(p.settingsFor(slots.size))).put("locked", p.locked).apply {
                    if (i == plateAt) {
                        put("objects", JSONArray().apply { for (o in objects) put(objectJson(o)) })
                        tower?.let { put("tower", at(it.x.toDouble(), it.y.toDouble())) }
                    } else {
                        put("objects", runCatching { JSONArray(p.objects) }.getOrDefault(JSONArray()))
                        p.tower?.split(',')?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 2 }?.let { put("tower", at(it[0], it[1])) }
                    }
                })
            }
        })
        busy = "Writing ${out.name}"
        try {
            val r = withContext(engine) { JSONObject(OrcaCore.saveProject(req.toString())) }
            if (!r.optBoolean("ok")) { toast = r.optString("error", "The project file couldn't be written"); return null }
            return out
        } finally { busy = null }
    }

    /** Puts a file the app made where the user chose to keep it. */
    fun saveCopy(file: File, to: Uri) = viewModelScope.launch {
        val ok = withContext(Dispatchers.IO) {
            runCatching { getApplication<Application>().contentResolver.openOutputStream(to)!!.use { o -> file.inputStream().use { it.copyTo(o) } } }.isSuccess
        }
        toast = if (ok) "${file.name} is saved" else "The file couldn't be saved there"
    }

    // ---------------- backup ----------------
    /** A backup that was opened and waits for the user to say what to take from it. */
    var backupOffer by mutableStateOf<BackupOffer?>(null)
        private set
    /** What came of bringing one in, until it has been read. */
    var backupReport by mutableStateOf<BackupReport?>(null)
    /** Why a backup couldn't be made or read, said on its sheet. */
    var backupProblem by mutableStateOf<String?>(null)
    /** How much of a backup has been written or taken in, while that is under way; below 0: it can't be told, nor stopped. */
    var backupPart by mutableStateOf<Float?>(null)
        private set
    /** When the last backup was made on this phone; 0: never. */
    var backupAt by mutableStateOf(prefs.getLong("backup_at", 0))
        private set
    private var backupJob: Job? = null
    fun stopBackup() { backupJob?.cancel() }

    private suspend fun isBackup(uri: Uri) = withContext(Dispatchers.IO) {
        runCatching { getApplication<Application>().contentResolver.openInputStream(uri)!!.use { Backup.startsLikeOne(it) } }.getOrDefault(false)
    }

    /** The user's preset files as they are on disk: type and file. */
    private fun ownPresetFiles(): List<Pair<String, File>> = listOf("printer" to "machine", "filament" to "filament", "print" to "process").flatMap { (type, name) ->
        val dir = File(dataDir, "user/default/$name")
        listOf(dir, File(dir, "base")).flatMap { d -> d.listFiles { f -> f.isFile && f.extension == "json" }.orEmpty().sortedBy { it.name } }.map { type to it }
    }

    private fun holdsConnection() = ownPresetFiles().any { (type, f) -> type == "printer" && runCatching { JSONObject(f.readText()).let { o -> CONNECTION_KEYS.any { o.optString(it).isNotBlank() } } }.getOrDefault(false) }

    /** What a backup made now would hold. */
    suspend fun backupPlan(): BackupPlan {
        val plate = if (projectId == null && modelsTotal > 0) suggestProjectName() else null
        val files = projects.flatMapTo(HashSet()) { it.files }
        if (plate != null) files.addAll(ProjectStore.filesOfState(plateState()))
        val n = projects.size
        return withContext(Dispatchers.IO) {
            val fonts = fontsDir.listFiles().orEmpty()
            BackupPlan(n, ownPresetFiles().size, fonts.size, files.sumOf { File(modelsDir, it).length() } + fonts.sumOf { it.length() }, plate, host.configured || holdsConnection())
        }
    }

    fun backupName(): String = "Orca Mobile backup " + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ENGLISH).format(java.util.Date()) + ".zip"

    /** Whether the app can be busy with a backup now; says so when it can't. */
    private fun mayBackUp(): Boolean {
        val free = coreReady && plateReady && busy == null && !slicing && paint == null
        if (!free) backupProblem = "Wait until the app is done with what it is doing."
        return free
    }

    /**
     * Writes a backup to [out]: every project with its models, the presets, the fonts, and what the calibration tests
     * found. A plate that is no project yet goes in as one. [connection]: with how the printer is reached and its password.
     */
    private suspend fun writeBackup(connection: Boolean, out: () -> OutputStream, tell: (String?, Float) -> Unit = { what, part -> if (what != null) busy = what; backupPart = part }, back: () -> java.io.InputStream?) {
        settleProject()
        pictureJob?.join()
        val version = getApplication<Application>().let { it.packageManager.getPackageInfo(it.packageName, 0).versionName.orEmpty() }
        val list = projects.toList()
        val now = System.currentTimeMillis()
        val plate = if (projectId == null && modelsTotal > 0) plateState().let { s ->
            ProjectInfo(newProjectId(), suggestProjectName(), now, now, ProjectStore.modelCount(s), printerPreset, slots.size, ProjectStore.filesOfState(s), ProjectStore.plateCount(s)) to s
        } else null
        val settings = JSONObject().put("vendor", printerVendor).put("printer", printerPreset).put("materials", JSONObject(materialPresets.toMap() as Map<*, *>))
            .put("calibration", JSONObject().apply { for ((k, r) in calibRecords) put(k, r.toJson()) })
        val note = Backup.note(now, version, projectId ?: plate?.first?.id, host.takeIf { connection && it.configured }?.toJson(), settings)
        // Orca's files are read where nothing else can be writing them
        val presets = withContext(engine) { ownPresetFiles().map { (type, f) -> Triple(type, f.name, f.readText()) } }
        withContext(Dispatchers.IO) {
            val files = (list.flatMap { it.files } + plate?.first?.files.orEmpty()).toSortedSet().map { File(modelsDir, it) }.filter { it.exists() }
            val fonts = fontsDir.listFiles().orEmpty().toList()
            val total = (files + fonts).sumOf { it.length() }.coerceAtLeast(1)
            var count = 0
            Backup.Writer(out()) { done -> ensureActive(); tell(null, (done.toFloat() / total).coerceAtMost(1f)) }.use { w ->
                w.text(Backup.NOTE, note)
                for (p in list) {
                    w.text("projects/${p.id}.json", ProjectStore.text(p, store.state(p.id) ?: continue))
                    store.picture(p.id).takeIf { it.exists() }?.let { w.file("projects/${p.id}.png", it) }
                }
                if (plate != null) w.text("projects/${plate.first.id}.json", ProjectStore.text(plate.first, plate.second))
                for ((type, name, text) in presets) {
                    val o = runCatching { JSONObject(text) }.getOrNull() ?: continue
                    if (!connection) CONNECTION_KEYS.forEach { o.remove(it) }
                    w.text("presets/$type/$name", o.toString(1))
                }
                for (f in fonts) w.file("fonts/${f.name}", f)
                for (f in files) w.file("models/${f.name}", f)
                count = w.count
            }
            // a backup is only worth something when it can be read: that is seen now, not on the day it is needed
            withContext(Dispatchers.Main) { tell("Checking the backup", 0f) }
            val copy = runCatching { back() }.getOrNull()   // a place that only takes files can't be asked
            if (copy != null && !Backup.whole(copy, count) { ensureActive() }) throw BadBackup("The backup came out damaged and was thrown away. Try again, or save it somewhere else.")
        }
        backupAt = now
        prefs.edit().putLong("backup_at", now).apply()
    }

    /** Runs [work] as the one thing the app is busy with; what goes wrong is said on the sheet. */
    private fun backupWork(said: String, failed: String, work: suspend () -> Unit) {
        if (!mayBackUp()) return
        backupProblem = null; busy = said; backupPart = 0f
        backupJob = viewModelScope.launch {
            try { work() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: BadBackup) { backupProblem = e.message }
            catch (e: Exception) { backupProblem = failed }
            finally { busy = null; backupPart = null }
        }
    }

    /** Makes a backup as a file for another app to take; [then] gets it. */
    fun shareBackup(connection: Boolean, then: (File) -> Unit) = backupWork("Making the backup", "The backup couldn't be made. Is the phone's storage full?") {
        val dir = File(getApplication<Application>().cacheDir, "backup")
        val f = File(dir, backupName())
        try { writeBackup(connection, { dir.deleteRecursively(); dir.mkdirs(); f.outputStream() }) { f.inputStream() } } catch (e: Exception) { dir.deleteRecursively(); throw e }
        then(f)
    }

    /** Makes a backup right where the user wants it kept. One that was stopped or failed leaves no half file behind. */
    fun saveBackup(connection: Boolean, to: Uri) = backupWork("Making the backup", "The backup couldn't be written there. Is there room for it?") {
        val resolver = getApplication<Application>().contentResolver
        try { writeBackup(connection, { resolver.openOutputStream(to, "wt")!! }) { resolver.openInputStream(to) } }
        catch (e: Exception) { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { runCatching { android.provider.DocumentsContract.deleteDocument(resolver, to) } }; throw e }
        toast = "The backup is saved"
    }

    // ---- backups that are made without being asked for: into a folder the user picked, when the app is left and one is due
    /** Days between two of them; 0: none are made. */
    var autoEvery by mutableIntStateOf(prefs.getInt("auto_every", 0))
        private set
    /** The folder they go in, as Android names it to the app; empty: none was picked. */
    var autoFolder by mutableStateOf(prefs.getString("auto_folder", "").orEmpty())
        private set
    /** When the last look at it ended well, and what went wrong since. */
    var autoAt by mutableStateOf(prefs.getLong("auto_at", 0))
        private set
    var autoProblem by mutableStateOf(prefs.getString("auto_problem", "").orEmpty())
        private set
    private var autoJob: Job? = null
    private var autoTried = 0L

    /** The folder's name, for people. */
    fun autoFolderName(): String = runCatching { android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(autoFolder)).substringAfter(':').trimEnd('/').substringAfterLast('/') }.getOrDefault("").ifEmpty { "The folder you picked" }

    fun backUpEvery(days: Int) { autoEvery = days; prefs.edit().putInt("auto_every", days).apply(); if (days == 0) { autoJob?.cancel(); failedAuto("") } }

    /** Backups go into [tree] from now on. The first one is made at once: a folder that doesn't work shows now. */
    fun pickAutoFolder(tree: Uri) {
        val resolver = getApplication<Application>().contentResolver
        val keep = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (runCatching { resolver.takePersistableUriPermission(tree, keep) }.isFailure) { backupProblem = "Android doesn't let the app keep that folder. Pick another."; return }
        val old = autoFolder
        if (old.isNotEmpty() && old != tree.toString()) runCatching { resolver.releasePersistableUriPermission(Uri.parse(old), keep) }
        autoFolder = tree.toString()
        // the ones in the folder before stay there: they aren't the app's to clear away any more
        prefs.edit().putString("auto_folder", autoFolder).apply { if (old != autoFolder) remove("auto_files").remove("auto_holds") }.apply()
        if (autoEvery == 0) backUpEvery(1)
        failedAuto("")
        backupWork("Making the backup", "The backup couldn't be written there. Is there room for it?") { autoBackup { what, part -> if (what != null) busy = what; backupPart = part } }
    }

    private fun failedAuto(why: String) { autoProblem = why; prefs.edit().putString("auto_problem", why).apply() }

    /** What a backup would hold, as a text that changes when any of it does. */
    private suspend fun backupHolds(): String {
        val all = projects.joinToString("|") { "${it.id}:${it.modified}:${it.name}:${it.folder}" } + "#" + (if (projectId == null && modelsTotal > 0) plateState().toString() else "") + "#" + calibRecords.values.joinToString { it.toJson().toString() }
        return withContext(Dispatchers.IO) {
            val files = (ownPresetFiles().map { it.second } + fontsDir.listFiles().orEmpty()).joinToString("|") { "${it.name}:${it.length()}:${it.lastModified()}" }
            java.security.MessageDigest.getInstance("SHA-256").digest((all + "#" + files).toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }

    /** Puts a backup in the folder and clears away the oldest of its own there, so that [AUTO_KEPT] are left. None is made when nothing has changed since the last. */
    private suspend fun autoBackup(tell: (String?, Float) -> Unit) {
        val resolver = getApplication<Application>().contentResolver
        val tree = Uri.parse(autoFolder)
        settleProject()
        val holds = backupHolds()
        val mine = JSONArray(prefs.getString("auto_files", "[]")).let { a -> List(a.length()) { a.getString(it) } }
        fun there(u: String) = runCatching { resolver.query(Uri.parse(u), arrayOf(android.provider.DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { it.moveToFirst() && (it.isNull(0) || it.getLong(0) > 0) } }.getOrNull() == true
        val now = System.currentTimeMillis()
        if (holds != prefs.getString("auto_holds", "") || !withContext(Dispatchers.IO) { mine.isNotEmpty() && there(mine.last()) }) {
            val to = withContext(Dispatchers.IO) {
                val dir = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
                runCatching { android.provider.DocumentsContract.createDocument(resolver, dir, "application/zip", backupName().replace(".zip", " auto.zip")) }.getOrNull()
            } ?: throw BadBackup("The folder for the automatic backups can't be reached any more. Pick it again.")
            try { writeBackup(false, { resolver.openOutputStream(to, "wt")!! }, tell) { resolver.openInputStream(to) } }
            catch (e: Exception) { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { runCatching { android.provider.DocumentsContract.deleteDocument(resolver, to) } }; throw e }
            val kept = mine + to.toString()
            prefs.edit().putString("auto_files", JSONArray(kept.takeLast(AUTO_KEPT)).toString()).putString("auto_holds", holds).apply()
            withContext(Dispatchers.IO) { for (u in kept.dropLast(AUTO_KEPT)) runCatching { android.provider.DocumentsContract.deleteDocument(resolver, Uri.parse(u)) } }
        }
        autoAt = now; prefs.edit().putLong("auto_at", now).apply(); failedAuto("")
    }

    /** The app is out of sight: the time for a backup, if one is due. It makes way for whatever the user comes back to do, and is tried again the next time. */
    fun leftAlone() {
        val now = System.currentTimeMillis()
        // a bit less than the days, so that someone who leaves the app at eight every evening gets one every evening
        val due = autoEvery > 0 && autoFolder.isNotEmpty() && (now < autoAt || now - autoAt > autoEvery * 86_400_000L - 4 * 3_600_000L) && (now < autoTried || now - autoTried > 600_000L)
        fun taken() = busy != null || slicing || uploading || paint != null || slicingAll != null
        if (!due || autoJob?.isActive == true || !coreReady || !plateReady) return
        val app = getApplication<Application>()
        autoJob = viewModelScope.launch {
            delay(2500)   // a file picker or a glance at a message isn't leaving
            if (Work.onScreen || taken() || Work.now.value != null) return@launch
            val title = "Backing up"
            val self = coroutineContext[Job]
            Work.begin(app, title, "Your projects and presets") { self?.cancel() }
            var failed: String? = null
            try {
                autoBackup { what, part -> if (taken()) self?.cancel() else if (Work.now.value?.title == title) Work.update(if (what != null) "Checking it" else Work.now.value?.detail.orEmpty(), part) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                // a model that was taken off the plate meanwhile is no failure of the folder's
                if (!Work.onScreen) { autoTried = System.currentTimeMillis(); failed = (e as? BadBackup)?.message ?: "It couldn't be written to the folder. Is there room for it?" }
            } finally {
                val news = failed != null && autoProblem.isEmpty()   // said once, not every day
                failed?.let { failedAuto(it) }
                if (Work.now.value?.title == title) { if (news) Work.end(app, "The automatic backup failed", failed.orEmpty()) else Work.end(app) }
            }
        }
    }

    /** Opens a backup and shows what is in it. Nothing is brought in yet. */
    fun openBackup(uri: Uri) = viewModelScope.launch {
        boot.join()
        dropBackup()
        sheet = Sheet.Backup
        backupWork("Reading the backup", "That file can't be read.") {
            val dir = File(getApplication<Application>().cacheDir, "backup-in")
            val mine = projects.map { it.name to it.id }
            val offer = try {
                settleProject()
                val here = withContext(engine) { ownPresetFiles().mapNotNull { (type, f) -> runCatching { JSONObject(f.readText()).let { o -> (type to o.optString("name").ifEmpty { f.nameWithoutExtension }) to o } }.getOrNull() }.toMap() }
                withContext(Dispatchers.IO) {
                    dir.deleteRecursively(); dir.mkdirs()
                    val f = File(dir, "backup.zip")
                    getApplication<Application>().contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> Backup.copy(i, o) { ensureActive() } } }
                    val held = mine.map { (name, id) -> Triple(name, id, store.state(id)?.takeIf { st -> ProjectStore.filesOfState(st).all { File(modelsDir, it).exists() } }?.let { Backup.print(it) }) }   // one that has lost a model can do with the backup's
                    Backup.read(f, { p, state ->
                        val print = Backup.print(state)
                        // one that came in beside the phone's own under a longer name is the same all the same
                        if (held.any { (name, id, has) -> has == print && (id == p.id || name.startsWith(p.name)) }) Kept.Same else if (held.any { it.second == p.id }) Kept.Differs else Kept.New
                    }, { type, name, o ->
                        val has = here[type to name]
                        if (has == null) Kept.New
                        else if (Backup.print(has, CONNECTION_KEYS) == Backup.print(o, CONNECTION_KEYS) && CONNECTION_KEYS.none { o.optString(it).isNotBlank() && o.optString(it) != has.optString(it) }) Kept.Same
                        else Kept.Differs
                    })
                }
            } catch (e: Exception) { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }; throw e }
            backupOffer = offer
        }
    }

    /** Lets go of an opened backup. */
    fun dropBackup() {
        if (busy != null) return
        backupProblem = null
        val f = backupOffer?.file ?: return
        backupOffer = null
        f.parentFile?.deleteRecursively()
    }

    /**
     * Brings in what was chosen of the backup on offer: the projects in [ids], the presets this phone doesn't have
     * ([presets]) and the ones that differ here ([replace]), and how the printer is reached ([connection]). Nothing that
     * is on the phone is lost, but for the presets the user wants replaced: a project that differs comes in beside the
     * phone's own.
     */
    fun restoreBackup(ids: Set<String>, presets: Boolean, replace: Boolean, connection: Boolean) {
        val offer = backupOffer ?: return
        backupWork("Bringing the backup in", "The backup couldn't be brought in whole. Is the phone's storage full?") {
            // a phone the app is new on goes on where the other one left off
            val fresh = printerPreset.isEmpty() && projects.isEmpty() && modelsTotal == 0
            settleProject()
            val left = ArrayList<Pair<String, String>>(); val came = ArrayList<String>(); val renamed = ArrayList<Pair<String, String>>()
            val ownIds = HashMap<String, String>()
            withContext(Dispatchers.IO) {
                java.util.zip.ZipFile(offer.file).use { zip ->
                    val chosen = offer.projects.filter { it.info.id in ids }
                    val files = chosen.flatMapTo(sortedSetOf()) { it.info.files }
                    val total = files.sumOf { zip.getEntry("models/$it")?.size ?: 0 } + offer.fonts.sumOf { zip.getEntry("fonts/$it")?.size ?: 0 }
                    if (modelsDir.usableSpace < total + 50_000_000) throw BadBackup("There isn't enough room on this phone: these projects need ${total / 1_000_000 + 50} MB.")
                    var done = 0L
                    val count = { n: Int -> ensureActive(); done += n; backupPart = (done.toFloat() / total.coerceAtLeast(1)).coerceAtMost(1f) }
                    fontsDir.mkdirs()
                    val fonts = offer.fonts.associateWith { Backup.take(zip, "fonts/$it", fontsDir, it, count) }
                    val models = files.associateWith { Backup.take(zip, "models/$it", modelsDir, it, count) }
                    for (p in chosen) {
                        val state = Backup.relocated(p.state) { key, path ->
                            val name = File(path).name
                            if (key == "font") { if (path == "/system/fonts/$name") path else File(fontsDir, fonts[name] ?: name).absolutePath }
                            else File(modelsDir, models[name] ?: name).absolutePath
                        }
                        val lost = p.info.files.count { models[it] == null && !it.endsWith(PAINT_EXT) }
                        withContext(Dispatchers.Main) {
                            // under its own number where that is free, so that the same backup is known again next time
                            val id = if (projects.none { it.id == p.info.id }) p.info.id else newProjectId()
                            var name = if (p.kept == Kept.Differs) "${p.info.name} (backup)" else p.info.name
                            val base = name; var n = 2
                            while (projectNameTaken(name)) name = "$base ${n++}"
                            val info = p.info.copy(id = id, name = name, files = ProjectStore.filesOfState(state))
                            withContext(Dispatchers.IO) {
                                store.write(info, state)
                                zip.getEntry("projects/${p.info.id}.png")?.takeIf { it.size in 1..8_000_000 }?.let { e -> zip.getInputStream(e).use { Backup.atMost(it, 8_000_000) } }?.let { store.setPicture(id, it) }
                            }
                            projects.add(info); ownIds[p.info.id] = id
                            came += name; if (name != p.info.name) renamed += p.info.name to name
                            if (lost > 0) left += name to if (lost == 1) "One of its model files is missing or damaged in the backup." else "$lost of its model files are missing or damaged in the backup."
                        }
                    }
                }
            }
            broughtFonts = readBrought()
            pictureRev++
            var got = 0
            val take = offer.presets.filter { it.kept == Kept.New && presets || it.kept == Kept.Differs && replace }
            if (take.isNotEmpty()) {
                val dir = File(getApplication<Application>().cacheDir, "backup-in/presets")
                // Orca may have to load the profiles of several brands for it, and can't be stopped on the way
                busy = "Reading the presets"; backupPart = -1f
                val r = withContext(kotlinx.coroutines.NonCancellable + engine) {
                    dir.deleteRecursively()
                    val here = ownPresetFiles().filter { it.first == "printer" }.mapNotNull { (_, f) -> runCatching { JSONObject(f.readText()) }.getOrNull() }.associateBy { it.optString("name") }
                    val files = take.mapIndexed { i, p ->
                        val o = JSONObject(p.data.toString())
                        if (!connection) CONNECTION_KEYS.forEach { o.remove(it) }
                        // the backup's preset takes the place of the phone's; how the printer is reached stays with it
                        here[p.name]?.takeIf { p.type == "printer" }?.let { h -> for (k in CONNECTION_KEYS) if (!o.has(k) && h.has(k)) o.put(k, h.get(k)) }
                        File(File(dir, "$i").apply { mkdirs() }, "${p.type}.json").apply { writeText(o.toString(1)) }
                    }
                    JSONObject(OrcaCore.importPresets(JSONObject().put("files", JSONArray(files.map { it.absolutePath })).toString()))
                }
                if (r.optBoolean("ok")) {
                    got = r.getJSONArray("imported").length()
                    r.getJSONArray("skipped").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { left += it.getString("label") to it.getString("reason") } }
                } else left += "Presets" to r.optString("error", "Orca couldn't read them.")
                reloadPresets()
            }
            // what the phone has found out for itself stays; the backup fills in the rest
            offer.settings.optJSONObject("materials")?.let { m -> for (k in m.keys()) if (k !in materialPresets) materialPresets[k] = m.optString(k) }
            prefs.edit().putString("material_presets", JSONObject(materialPresets.toMap() as Map<*, *>).toString()).apply()
            offer.settings.optJSONObject("calibration")?.let { c ->
                for (t in CalibTest.entries) if (t.id !in calibRecords) c.optJSONObject(t.id)?.let { o ->
                    runCatching { calibRecords[t.id] = Calib.Record.fromJson(o); prefs.edit().putString("calib_${t.id}", o.toString()).apply() }
                }
            }
            val host = offer.host?.takeIf { connection }?.let { HostConfig.fromJson(it) }
            if (host != null) saveHost(host)
            backupReport = BackupReport(came, renamed, got, host != null, left)
            busy = null
            dropBackup()
            sheet = Sheet.None
            if (fresh) {
                val open = ownIds[offer.settings.optString("open")]
                if (open != null) openProject(open).join()
                else offer.settings.optString("printer").takeIf { it.isNotEmpty() }?.let { choosePrinter(offer.settings.optString("vendor"), it, keepChoices = false) }
            }
        }
    }

    // ---------------- slicing ----------------
    fun slice() = viewModelScope.launch {
        if (objects.isEmpty()) { toast = "Add a model first"; return@launch }
        if (!coreReady) { toast = coreStatus; return@launch }
        if (busyElsewhere()) return@launch
        misfit()?.let { sliceProblem = SliceProblem(it, "failed", "This plate can't be printed as it is"); return@launch }
        slicePlate()
    }

    /** What stands beside the plate or is taller than the printer, in words; null when everything fits. The engine itself doesn't look. */
    private fun misfit(): String? {
        val out = objects.filter { isOutside(it) }
        return when (out.size) {
            0 -> null
            1 -> "${out[0].name} doesn't fit where it stands. Move it, turn it or make it smaller."
            else -> "${out.size} models don't fit where they stand, ${out[0].name} among them. Move or turn them, or make them smaller."
        }
    }

    /** Slices the plate on screen. False when that didn't come to a G-code file. */
    private suspend fun slicePlate(): Boolean {
        infoJob?.join(); wrapJob?.join()
        settleTower()
        // Printers take plain file names. A model named in another script would come out as underscores only: the
        // file it was opened from names the G-code then.
        fun plain(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40).takeIf { n -> n.any { it.isLetterOrDigit() } }
        val first = objects.first()
        val base = plain(first.name) ?: first.sources.firstOrNull()?.let { plain(File(it).nameWithoutExtension.substringAfter('_')) } ?: "plate"
        val req = plateConfigJson().put("mixTemps", mixTemps).put("objects", JSONArray().apply { for (o in objects) put(objectJson(o)) })
        towerJson()?.let { req.put("tower", it) }
        // with several plates the file says which one it is: two plates may well start with the same model
        val which = if (plates.size > 1) "_plate_${plateAt + 1}" else ""
        return runSlice(req, if (objects.size == 1) "$base$which.gcode" else "${base}_and_${objects.size - 1}_more$which.gcode", null)
    }

    /**
     * Slices every plate of the project that has models and isn't sliced already, one after the other, and shows
     * what came of each. A plate is put on screen for it, the way it is when it is opened by hand: what still needed a
     * place gets one, and the prime tower is as big as that plate needs. One that Orca refuses doesn't stop the others.
     */
    fun sliceAll() = viewModelScope.launch {
        if (!coreReady) { toast = coreStatus; return@launch }
        if (busyElsewhere() || slicingAll != null || !mayLeavePlate()) return@launch
        val todo = plates.indices.filter { plateModels(it) > 0 && plates[it].id !in results }
        if (plates.indices.none { plateModels(it) > 0 }) { toast = "Add a model first"; return@launch }
        if (todo.isEmpty()) { sheet = Sheet.Sliced; return@launch }
        val home = plates[plateAt].id
        val app = getApplication<Application>()
        stopAll = false; refusals.clear(); sheet = Sheet.None
        sliceProgress = 0; sliceMessage = "Preparing"; sliceStopping = false; sliceStoppable = true
        slicingAll = Batch(1, todo.size, plateName(todo[0]))
        // one job from the first plate to the last: Android lets an app that is out of sight go on with a job, not start one
        Work.begin(app, if (todo.size == 1) "Slicing ${plateName(todo[0])}" else "Slicing ${todo.size} plates", "Preparing") { stopAll = true; sliceStopping = true; OrcaCore.cancel() }
        var done = 0
        try {
            for ((n, i) in todo.withIndex()) {
                if (stopAll) break
                slicingAll = Batch(n + 1, todo.size, plateName(i))
                sliceProgress = 0; sliceMessage = "Preparing"
                if (i != plateAt) { parkPlate(); bringPlate(i) }
                // a model whose file is gone doesn't come back with its plate
                if (objects.isEmpty()) { refusals[plates[i].id] = "Its models can't be read any more"; continue }
                if (stopAll) break
                misfit()?.let { refusals[plates[i].id] = it }
                if (plates[i].id !in refusals && slicePlate()) done++
            }
            val back = plates.indexOfFirst { it.id == home }
            if (back >= 0 && back != plateAt) { parkPlate(); bringPlate(back) }
        } finally {
            slicingAll = null; slicing = false
            val failed = refusals.size
            if (stopAll) Work.end(app)
            else Work.end(app, if (failed == 0) "Every plate is sliced" else "$done of ${todo.size} plates sliced",
                if (failed == 0) "Ready to print" else "Orca couldn't slice ${if (failed == 1) "one of them" else "$failed of them"}")
        }
        if (stopAll && done == 0) toast = "Slicing cancelled" else sheet = Sheet.Sliced
    }

    /** A calibration test being sliced: enough to note down what its result will be worked out from. */
    private class CalibJob(val test: CalibTest, val values: CalibValues, val slot: Int, val facts: CalibFacts, val more: Boolean = false)

    /**
     * Slices a calibration test for the filament in [slot]. The plate is left as it is: the test is a print of its own,
     * made from the settings in use plus what the test changes for itself. [part] is another plate of the batch that was
     * sliced last, whose readings stay; without it the test starts afresh.
     */
    fun sliceCalibration(test: CalibTest, v: CalibValues, slot: Int, facts: CalibFacts, part: Int? = null) = viewModelScope.launch {
        if (!coreReady) { toast = coreStatus; return@launch }
        if (slot !in slots.indices || Calib.problem(test, v, facts) != null) return@launch
        if (busyElsewhere()) return@launch
        infoJob?.join(); wrapJob?.join()
        // the progress is shown on the screen under the sheet
        sheet = Sheet.None
        val req = configJson().put("mixTemps", mixTemps).put("calib", Calib.request(test, v, slot, part ?: 0))
        runSlice(req, Calib.fileName(test, v), CalibJob(test, v, slot, facts, part != null))
    }

    /**
     * One slice from the request to the preview: the plate's, or that of a calibration test ([calib]). While all
     * plates are sliced it is one of several: it is noted down, and what goes wrong with it too, and nothing is opened.
     * Returns whether there is a G-code file now.
     */
    private suspend fun runSlice(req: JSONObject, name: String, calib: CalibJob?, again: Boolean = false): Boolean {
        slicing = true; sliceProgress = 0; sliceMessage = "Preparing"
        sliceStopping = false; sliceStoppable = true
        // The G-code is made beside the one in use and takes its place once it is whole: a slice that fails or is
        // stopped leaves the last result as it was, still there to preview and to print.
        val fresh = File(outDir, "new").apply { deleteRecursively(); mkdirs() }
        val made = File(fresh, name)
        val all = slicingAll
        val plateId = if (calib == null) plates.getOrNull(plateAt)?.id else null
        // each plate has a folder of its own, a test another
        val home = File(outDir, plateId?.let { "plate$it" } ?: "test")
        var out = File(home, name)
        req.put("output", made.absolutePath)
        if (isBbl) req.put("package", Bambu.shellOf(made).absolutePath)
        val colors = slots.map { it.color }
        // the slice goes on with the screen off or another app in front, and says so in the notifications
        val app = getApplication<Application>()
        noteJob("slice", out.name)
        if (all == null) Work.begin(app, "Slicing ${out.name}", "Preparing") { sliceStopping = true; OrcaCore.cancel() }
        val res = withContext(engine) {
            JSONObject(OrcaCore.slice(req.toString(), object : OrcaCore.Progress {
                override fun onProgress(percent: Int, message: String) {
                    if (all == null) Work.update(message, percent / 100f)
                    else Work.update((if (all.of > 1) "${all.at} of ${all.of} · " else "") + message, (all.at - 1 + percent / 100f) / all.of)
                    viewModelScope.launch(Dispatchers.Main) { sliceProgress = percent; sliceMessage = message }
                }
            }))
        }
        if (!res.optBoolean("ok")) {
            slicing = false
            jobOver()
            fresh.deleteRecursively()
            val message = res.optString("error", "Slicing failed")
            val kind = res.optString("kind")
            if (kind == "tower" && calib == null && !again && !sliceStopping && res.optJSONArray("box")?.let { towerMovedIn(it) } == true) {
                toast = "The prime tower came out bigger than planned, so it was moved further in"
                return runSlice(req.put("tower", towerJson()), name, null, again = true)
            }
            if (all != null) {
                if (!stopAll && plateId != null) refusals[plateId] = message.substringBefore("If you still want to print, you can enable the option in Preferences").trim()
                return false
            }
            if (kind.isEmpty() && message == "Slicing cancelled") Work.end(app)
            else Work.end(app, "Orca couldn't slice ${out.name}", message.lineSequence().firstOrNull().orEmpty())
            // Why Orca wouldn't slice comes with an explanation, and often a way out: that gets a dialog, and where
            // the app has the way out (the desktop names a Preferences entry instead) the dialog offers it. Only
            // a slice the user stopped needs no more than a word.
            if (kind.isEmpty() && message == "Slicing cancelled") toast = message
            // a test that can't be made is a matter of its values: back to the page that has them
            else if (calib != null) { sliceProblem = SliceProblem(message, "failed", "Orca can't make this test"); calibPage = calib.test.id; sheet = Sheet.Calibration }
            else sliceProblem = SliceProblem(message.substringBefore("If you still want to print, you can enable the option in Preferences").trim() +
                // the pieces of a cut each keep their part of the layers drawn, so two of them rarely agree: say what helps
                (if ("same variable layer height" in message) "\n\nPut these models on plates of their own, or switch the prime tower off (Process, Multi-material)." else ""), kind.ifEmpty { "failed" })
            return false
        }
        if (all == null) {
            sliceMessage = "Loading preview"; sliceStoppable = false
            Work.update("Loading the preview", null, stoppable = false)
        } else sliceMessage = "Reading what came of it"
        val (tp, st) = try { withContext(Dispatchers.Default) { Gcode.parse(made, palette = colors) } }
            catch (e: Throwable) { if (all == null) Work.end(app); jobOver(); slicing = false; fresh.deleteRecursively(); throw e }
        // The result of a plate stays until the plate changes, so any of them can be printed. Whatever else there is,
        // an older slice, a test, a file opened from elsewhere, only wastes cache space from here on.
        val kept = results.filterKeys { it != plateId }.values.mapNotNullTo(HashSet()) { it.file.parentFile }
        outDir.listFiles()?.forEach { if (it != fresh && it !in kept) it.deleteRecursively() }
        home.mkdirs()
        // only the engine knows how many plates a batch of patterns takes
        if (calib != null) out = File(home, Calib.partName(name, res.optInt("part"), res.optInt("parts", 1)))
        if (!made.renameTo(out)) { made.copyTo(out, overwrite = true); made.delete() }
        Bambu.shellOf(made).let { if (it.exists()) it.renameTo(Bambu.shellOf(out)) }
        fresh.deleteRecursively()
        sliceWarnings.clear(); sendStatus = null
        res.optJSONArray("warnings")?.strings()?.let { sliceWarnings.addAll(it) }
        gcodeFile = out; toolpaths = tp
        stats = st.copy(
            printTime = res.optString("printTime").ifEmpty { st.printTime },
            filamentGrams = res.optString("filamentGrams").ifEmpty { st.filamentGrams },
        )
        usage = res.optJSONArray("filaments")?.let { a ->
            (0 until a.length()).map { i -> a.getJSONObject(i).let { u -> FilamentUse(i, u.optDouble("g", 0.0), u.optDouble("m", 0.0), u.optDouble("mm3", 0.0), u.optDouble("tower", 0.0), u.optDouble("flush", 0.0), u.optInt("nozzle")) } }
        } ?: emptyList()
        toolChanges = res.optInt("toolChanges", 0)
        colorByFilament = usage.count { it.used } > 1
        // the tower as it was really built, so the plate shows what the print will look like
        if (calib == null) res.optJSONObject("tower")?.let { t ->
            tower = tower?.copy(w = t.optDouble("w").toFloat(), d = t.optDouble("d").toFloat(), brim = t.optDouble("brim", 0.0).toFloat().coerceAtLeast(0f))
        }
        calib?.let { job ->
            val rec = Calib.Record(job.values, job.slot, slots.getOrNull(job.slot)?.preset.orEmpty(), job.facts.type, job.facts.flow,
                res.optDouble("calibHeight", 0.0).takeIf { it > 0 } ?: Calib.height(job.test, job.values, job.facts), if (job.test == CalibTest.Pa) job.facts.layer else 0.0, printerPreset, Calib.Pattern.list(res.optJSONArray("patterns")),
                res.optInt("part"), res.optInt("perPlate")).let { now ->
                    // another plate of the same batch, unless the plate has come to hold more of them or fewer since
                    val before = calibRecords[job.test.id]?.takeIf { job.more && it.perPlate == now.perPlate && it.patterns.size == now.patterns.size }
                    if (job.test == CalibTest.Pa && before == null) forgetReadings()
                    now.sliced(before?.made.orEmpty() + now.part)
                }
            calibRecords[job.test.id] = rec
            prefs.edit().putString("calib_${job.test.id}", rec.toJson().toString()).apply()
        }
        slicing = false; dirtySinceSlice = false; calibSliced = calib?.test?.id
        resultPlate = plateId
        if (plateId != null) { results[plateId] = PlateResult(out, stats!!, usage, toolChanges, sliceWarnings.toList()); refusals.remove(plateId) }
        jobOver()
        if (all != null) return true
        showPreview()
        Work.end(app, "${out.name} is sliced",
            listOfNotNull(stats?.printTime?.takeIf { it.isNotBlank() }, stats?.filamentGrams?.takeIf { it.isNotBlank() }?.let { "$it g" }).joinToString(" · ").ifEmpty { "Ready to print" })
        return true
    }

    // ---------------- calibration ----------------
    /** Opens the calibration tests, for the filament the filament sheet was last on. */
    fun openCalibration() { calibPage = null; calibSlot = activeSlot.coerceIn(0, slots.size - 1); sheet = Sheet.Calibration }

    /** What a test for the filament in [slot] would start from, or null when the engine can't say. */
    suspend fun calibFacts(slot: Int): CalibFacts? {
        if (!coreReady) return null
        val req = configJson().put("slot", slot + 1).toString()
        val r = withContext(engine) { runCatching { JSONObject(OrcaCore.calibInfo(req)) }.getOrNull() }
        return r?.takeIf { it.optBoolean("ok") }?.let { CalibFacts(it) }
    }

    /**
     * Puts the result of a test on the filament in [slot], or on the printer and the process where it is theirs, as edits
     * on the preset: there to print with, to change, or to save as a preset.
     */
    fun applyCalib(slot: Int, result: Calib.Result) {
        val f = slots.getOrNull(slot) ?: return
        f.overrides.putAll(result.edits)
        overrides["printer"]!!.putAll(result.printer)
        overrides["print"]!!.putAll(result.process)
        save(); markDirty()
        toast = result.said
    }

    /** An upload started before the app was swiped away may still be running when it is opened again. */
    private fun busyElsewhere(): Boolean {
        val w = Work.now.value ?: return false
        toast = "${w.title} is still under way"
        return true
    }

    /** Stops the slice under way; the notification's Stop comes through here too. */
    fun cancelSlice() { Work.stop() }

    // Not in the screen's own scope: an upload goes on when the app is swiped away, or the printer would be left with
    // half a file and a print that never starts.
    fun send(startPrint: Boolean, bambu: BambuJob? = null) = Work.scope.launch {
        val f = gcodeFile ?: return@launch
        val result = resultPlate?.let { results[it] }
        if (!host.configured) { sheet = Sheet.Connection; return@launch }
        if (uploading || busyElsewhere()) return@launch
        uploading = true; uploadProgress = 0f
        val app = getApplication<Application>()
        val where = printerAddress
        noteJob("send", f.name)
        Work.begin(app, "Sending ${f.name}", "To $where")
        if (startPrint) PrintLive.expect(app, f.name.removeSuffix(".gcode"))
        try {
            val sent = withContext(Dispatchers.IO) {
                val whole = asSent(f)
                // all of it sent is not yet all of it received: the printer still has to take it in and answer
                PrintHost(host).upload(whole, whole.name, startPrint, bambu) { p -> uploadProgress = p; if (p < 1f) Work.update("To $where", p) else Work.update("Waiting for the printer's answer", null) }
            }
            sendStatus = when (sent) {
                PrintHost.Sent.Started -> "Sent to $where · print started"
                PrintHost.Sent.Queued -> "Sent to $where · added to the print queue"
                PrintHost.Sent.Uploaded, PrintHost.Sent.NotStarted -> "Uploaded to $where"
            }
            result?.sent = sendStatus
            if (sent == PrintHost.Sent.Started) PrintWatch.begin(app, host, f.name, fresh = true)
            val late = "The file is on the printer, but the print didn't start. Check that the printer is ready, then start it from there."
            if (sent == PrintHost.Sent.NotStarted) toast = late
            // the print's own progress says the same, and goes on saying it
            if (sent == PrintHost.Sent.Started && PrintWatch.shows(app)) Work.end(app)
            else Work.end(app, "${f.name} is on the printer", if (sent == PrintHost.Sent.NotStarted) late else sendStatus.orEmpty())
        } catch (e: Exception) {
            sendStatus = null
            toast = e.message ?: "Upload failed"
            Work.end(app, "${f.name} didn't reach the printer", e.message ?: "Upload failed")
        } finally { uploading = false; jobOver(); if (Work.now.value != null) Work.end(app) }
    }

    /** A G-code file as the printer in use takes it: Bambu Lab's want it in a package with what is known of the plate. */
    private fun asSent(f: File): File = if (host.type != HostType.Bambu) f
        else Bambu.pack(f) ?: throw app.orcamobile.net.PrintHostException("A Bambu Lab printer only takes plates sliced for one. Choose that printer, then slice the plate again.")

    /** The sliced file to share: for a Bambu Lab printer the package, which can be printed from a card or opened on a computer. */
    suspend fun shareable(): File? = gcodeFile?.let { f -> withContext(Dispatchers.IO) { runCatching { Bambu.pack(f) }.getOrNull() ?: f } }

    /** What the sliced plate needs of each filament it prints with. */
    suspend fun needs(): List<Need> {
        val used = (if (usage.any { it.used }) usage.filter { it.used }.map { it.slot } else objects.flatMap { it.usedSlots() }).distinct().sorted()
        val req = JSONObject().put("types", JSONArray(slots.map { "" })).put("current", JSONArray(slots.map { it.preset }))
        val made = withContext(engine) { runCatching { JSONObject(OrcaCore.matchFilaments(req.toString())).getJSONArray("slots").let { a -> List(a.length()) { a.getJSONObject(it).optString("have") } } }.getOrDefault(emptyList()) }
        return used.map { k -> Need(k, made.getOrElse(k) { "" }, slots.getOrNull(k)?.color, usage.firstOrNull { it.slot == k }?.nozzle?.takeIf { it > 0 }) }
    }

    private val printerAddress: String get() = host.url.removePrefix("http://").removePrefix("https://").trimEnd('/')

    /** Puts the G-code of every sliced plate on the printer, one after the other. None is started: a print needs a clear bed. */
    fun sendAll() = Work.scope.launch {
        if (!host.configured) { sheet = Sheet.Connection; return@launch }
        if (uploading || busyElsewhere()) return@launch
        val todo = plates.indices.mapNotNull { i -> results[plates[i].id]?.takeIf { it.sent == null }?.let { plateName(i) to it } }
        if (todo.isEmpty()) return@launch
        val app = getApplication<Application>()
        val where = printerAddress
        uploading = true; uploadProgress = 0f
        noteJob("send", if (todo.size == 1) todo[0].second.file.name else "${todo.size} plates")
        Work.begin(app, if (todo.size == 1) "Sending ${todo[0].first}" else "Sending ${todo.size} plates", "To $where")
        try {
            for ((n, plate) in todo.withIndex()) {
                val (name, r) = plate
                sendingAll = Batch(n + 1, todo.size, name); uploadProgress = 0f
                withContext(Dispatchers.IO) {
                    val whole = asSent(r.file)
                    PrintHost(host).upload(whole, whole.name, false) { p -> uploadProgress = p; Work.update("$name, to $where", (n + p) / todo.size) }
                }
                r.sent = "Uploaded to $where"
                if (resultPlate?.let { results[it] } === r) sendStatus = r.sent
            }
            Work.end(app, if (todo.size == 1) "${todo[0].first} is on the printer" else "${todo.size} plates are on the printer", "Start each from the printer once the bed is clear.")
        } catch (e: Exception) {
            val name = sendingAll?.name ?: "A plate"
            toast = "$name: ${e.message ?: "Upload failed"}"
            Work.end(app, "$name didn't reach the printer", e.message ?: "Upload failed")
        } finally { sendingAll = null; uploading = false; jobOver(); if (Work.now.value != null) Work.end(app) }
    }

    // ---------------- the printer itself ----------------
    /** The printer whose page is open, where that isn't the one in use: a print is followed on the printer it was sent to. */
    var watching by mutableStateOf<HostConfig?>(null)
        private set
    val pageHost: HostConfig get() = watching ?: host

    /** The page that shows what the printer is doing; without a printer, the connection settings. */
    fun openDevice(of: HostConfig? = null) {
        watching = of?.takeIf { it.configured && it.toJson().toString() != host.toJson().toString() }
        if (watching == null && !canWatch) { sheet = Sheet.Connection; return }
        if (of != null) sheet = Sheet.None
        if (screen != Screen.Device) deviceBack = screen
        screen = Screen.Device
    }
    fun closeDevice() { if (screen == Screen.Device) screen = deviceBack }

    /** The spools the printer holds, or null when it has no box for them, can't be asked or doesn't answer. */
    suspend fun printerSpools(): FilamentBox? =
        if (!asksSpools) null else withContext(Dispatchers.IO) { runCatching { Printer.of(host).filaments() }.getOrNull() }

    /** Which preset each of the printer's spools would print with on this plate, place by place. */
    suspend fun spoolPlan(box: FilamentBox): List<SpoolPlan> {
        val places = minOf(box.places, MAX_SLOTS)
        val req = JSONObject().put("types", JSONArray((0 until places).map { box.at(it)?.material ?: "" }))
            .put("current", JSONArray((0 until places).map { slots.getOrNull(it)?.preset ?: "" })).put("prefer", JSONObject(materialPresets as Map<*, *>))
        val r = withContext(engine) { JSONObject(OrcaCore.matchFilaments(req.toString())) }
        val a = r.optJSONArray("slots") ?: return emptyList()
        return (0 until a.length()).map { i -> a.getJSONObject(i).let { o -> SpoolPlan(i, box.at(i), o.optString("preset"), o.optString("kind"), o.optString("have")) } }
    }

    /** Asks the printer what it holds and puts the answer up for a decision. */
    fun offerSpools(known: FilamentBox? = null) = viewModelScope.launch {
        if (spoolAsking) return@launch
        spoolAsking = true
        try {
            val box = known ?: printerSpools()
            when {
                box == null -> toast = "The printer reports no filament box, or didn't answer"
                box.spools.none { !it.unsure } -> toast = if (box.spools.isEmpty()) "${box.kind}: nothing is loaded" else "${box.kind}: it can't say what it holds"
                !coreReady -> toast = coreStatus
                else -> spoolOffer = SpoolOffer(box, spoolPlan(box))
            }
        } finally { spoolAsking = false }
    }

    /** Makes the plate's filaments those of the printer: slot 1 is its first place, and so on. */
    fun useSpools(offer: SpoolOffer) {
        val top = offer.plan.filter { it.spool?.unsure == false }.maxOfOrNull { it.place } ?: return
        // an empty place before a loaded one keeps its number: the slot that stands for it gets the first filament's preset
        while (slots.size <= top && slots.size < MAX_SLOTS) slots.add(FilamentSlot(slots[0].preset, SLOT_COLORS[slots.size % SLOT_COLORS.size]))
        for (p in offer.plan) {
            val slot = slots.getOrNull(p.place) ?: continue
            val spool = p.spool?.takeIf { !it.unsure } ?: continue
            // edits belong to the preset they were made on
            if (p.kind == "picked" && p.preset.isNotEmpty() && p.preset != slot.preset) { slot.preset = p.preset; slot.overrides.clear() }
            spool.color?.let { slot.color = it }
        }
        save(); markDirty()
        toast = if (offer.box.kind == FilamentBox.SPOOLMAN) "The plate's first filament is the spool in use now" else "The plate's filaments are the printer's now"
    }

    /** The same for a printer that only knows the spool in use, from Spoolman: its material, and whether enough is left on it. */
    private suspend fun shelfNotes(): List<String> {
        if (host.type != HostType.Moonraker) return emptyList()
        val spool = withContext(Dispatchers.IO) { runCatching {
            val m = Moonraker(host)
            m.shelf()?.takeIf { it.connected }?.active?.let { id -> m.keptSpools().firstOrNull { it.id == id } }
        }.getOrNull() } ?: return emptyList()
        // a plate of several filaments has them changed by hand: which of them is on the printer now isn't known
        val i = (if (usage.any { it.used }) usage.filter { it.used }.map { it.slot } else objects.flatMap { it.usedSlots() }).distinct().singleOrNull() ?: return emptyList()
        val notes = ArrayList<String>()
        if (spool.material.isNotEmpty()) {
            val box = FilamentBox(FilamentBox.SPOOLMAN, i + 1, listOf(Spool(i, "", spool.material, spool.color)))
            val p = runCatching { spoolPlan(box) }.getOrNull()?.getOrNull(i)
            if (p != null && p.kind != "kept") notes += "Filament ${i + 1} is ${p.have.ifEmpty { "another material" }} here, and the spool in use, ${spool.title}, is ${spool.material}."
        }
        val takes = usage.firstOrNull { it.slot == i }?.grams ?: 0.0
        if (spool.left != null && takes > spool.left) notes += "${spool.title} has about ${grams(spool.left.coerceAtLeast(0.0))} left by Spoolman's count, and this plate takes ${grams(takes)}."
        return notes
    }

    /**
     * Where the filaments the sliced plate prints with differ from the spools in the printer's box, in words: empty
     * when they agree, when the printer has no box or when it doesn't say.
     */
    suspend fun spoolNotes(): List<String> {
        val box = printerSpools()?.takeIf { it.places > 0 } ?: return shelfNotes()
        val plan = runCatching { spoolPlan(box) }.getOrNull() ?: return emptyList()
        val used = (if (usage.any { it.used }) usage.filter { it.used }.map { it.slot } else objects.flatMap { it.usedSlots() }).toSortedSet()
        return used.mapNotNull { i ->
            val p = plan.getOrNull(i)
            val spool = p?.spool
            when {
                p == null -> "Filament ${i + 1} has no place in the printer's ${box.kind}."
                spool == null -> "Filament ${i + 1}: nothing is loaded in ${box.label(i)}."
                spool.unsure -> "Filament ${i + 1}: the printer can't say what ${box.label(i)} holds. Its screen shows whether a spool is in there."
                p.kind != "kept" -> "Filament ${i + 1} is ${p.have.ifEmpty { "another material" }} here, and ${box.label(i)} holds ${spool.material}."
                else -> null
            }
        }
    }

    override fun onCleared() {
        // The screen is gone for good (the app was swiped away): a slice has nowhere left to show its result.
        if (slicing || slicingAll != null) { stopAll = true; OrcaCore.cancel(); jobOver(); Work.end(getApplication()) }
        projectJob?.cancel(); writeProject()
        engine.close()
    }

    suspend fun testHost(h: HostConfig): Result<String> = withContext(Dispatchers.IO) { runCatching { PrintHost(h).test() } }

    companion object {
        const val MAX_SLOTS = 16
        /** As many plates as a project of the desktop can have. */
        /** How far apart models are put, mm. */
        private const val MODEL_GAP = 6f
        const val MAX_PLATES = 36
        /** The most pieces a model is taken apart into: beyond it, it is a scan or a mesh full of holes, not an assembly. */
        const val MAX_PIECES = 60
        /** What was painted on a model in the app is kept in a file of this kind, among the model's own files. */
        const val PAINT_EXT = ".orcapaint"
        /** Past this many triangles a model is more than a phone can paint on smoothly. */
        const val PAINT_MAX_TRIANGLES = 500_000
        /** The most triangles a file can have to become a shape of a model: every layer of the model is cut with all of it. */
        const val MOST_SHAPE_TRIANGLES = 300_000
        /** A project's picture in the lists, in pixels: sharp at the size a phone shows it. */
        const val PICTURE_SIZE = 384

        /** Colours new filament slots start with: easy to tell apart on the plate, and none of them the app's own teal. */
        val SLOT_COLORS = listOf(
            0xFFDCE0E4.toInt(), 0xFFF2994A.toInt(), 0xFF2F6FDE.toInt(), 0xFF2E9E4F.toInt(), 0xFFE5484D.toInt(), 0xFFF2C94C.toInt(),
            0xFF8E4EC6.toInt(), 0xFF2B2D31.toInt(), 0xFFE86CA8.toInt(), 0xFF7A5A44.toInt(), 0xFF6FCBEB.toInt(), 0xFF9AA3AD.toInt(),
        )

        /** Process settings whose value is a filament slot number (0 = the object's own filament). */
        val SLOT_KEYS = listOf(
            "support_filament", "support_interface_filament", "wipe_tower_filament", "outer_wall_filament_id", "inner_wall_filament_id",
            "sparse_infill_filament_id", "internal_solid_filament_id", "top_surface_filament_id", "bottom_surface_filament_id",
        )

        /** The settings a model, a part, a modifier or a height range can name a filament with: a modifier's own filament is "extruder". */
        val OWN_SLOT_KEYS = SLOT_KEYS - "wipe_tower_filament" + "extruder"

        fun colorHex(c: Int) = "#%06X".format(c and 0xFFFFFF)

        /** A filament preset name without the printer it was tuned for: "Generic PLA @Creality K1 Max" → "Generic PLA". */
        fun shortName(preset: String) = preset.substringBefore(" @").trim().ifEmpty { preset }

        /** Files the desktop exports presets as. */
        val PRESET_FILE_TYPES = listOf(".json", ".orca_printer", ".orca_filament", ".orca_bundle", ".zip")
    }
}

fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }
