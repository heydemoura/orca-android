package app.orcamobile

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.orcamobile.core.OrcaCore
import app.orcamobile.model.Gcode
import app.orcamobile.model.GcodeStats
import app.orcamobile.model.Mesh
import app.orcamobile.model.PlacedObject
import app.orcamobile.net.HostConfig
import app.orcamobile.net.PrintHost
import app.orcamobile.viewer.Toolpaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.max
import kotlin.math.sqrt

data class PrinterModel(val vendor: String, val model: String, val name: String, val nozzles: List<String>, val presets: List<String>)
data class Bed(val w: Float, val d: Float, val h: Float, val originX: Float = 0f, val originY: Float = 0f)

enum class Screen { Plate, Preview }
enum class Sheet { None, Printer, Filament, Process, Object, Connection, Setup }

class AppState(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("orca", Context.MODE_PRIVATE)
    private val dataDir = File(app.filesDir, "orca").apply { mkdirs() }
    private val modelsDir = File(app.filesDir, "models").apply { mkdirs() }
    private val outDir = File(app.cacheDir, "gcode").apply { mkdirs() }

    var coreStatus by mutableStateOf("Loading the Orca engine…")
    var coreReady by mutableStateOf(false)
    var screen by mutableStateOf(Screen.Plate)
    var sheet by mutableStateOf(Sheet.None)
    var toast by mutableStateOf<String?>(null)

    // presets
    var vendors = mutableStateListOf<String>()
    var printerVendor by mutableStateOf(prefs.getString("vendor", "") ?: "")
    var printerPreset by mutableStateOf(prefs.getString("printer", "") ?: "")
    var filamentPreset by mutableStateOf(prefs.getString("filament", "") ?: "")
    var processPreset by mutableStateOf(prefs.getString("process", "") ?: "")
    var filaments = mutableStateListOf<String>()
    var processes = mutableStateListOf<String>()
    var bed by mutableStateOf(Bed(220f, 220f, 250f))
    /** User edits on top of the selected presets, by preset type. Persisted. */
    val overrides = mapOf(
        "printer" to mutableStateMapOf<String, String>(),
        "filament" to mutableStateMapOf<String, String>(),
        "print" to mutableStateMapOf<String, String>(),
    )

    // plate
    val objects = mutableStateListOf<PlacedObject>()
    var selectedId by mutableStateOf<Long?>(null)
    private var nextId = 1L

    // slicing
    var slicing by mutableStateOf(false)
    var sliceProgress by mutableStateOf(0)
    var sliceMessage by mutableStateOf("")
    var gcodeFile by mutableStateOf<File?>(null)
    var toolpaths by mutableStateOf<Toolpaths?>(null)
    var stats by mutableStateOf<GcodeStats?>(null)
    var sliceWarnings = mutableStateListOf<String>()
    var dirtySinceSlice by mutableStateOf(true)

    // network
    var host by mutableStateOf(HostConfig.fromJson(prefs.getString("host", null)?.let { JSONObject(it) }))
    var uploading by mutableStateOf(false)
    var uploadProgress by mutableStateOf(0f)

    init {
        for ((k, m) in overrides) prefs.getString("ovr_$k", null)?.let { s ->
            val o = JSONObject(s); o.keys().forEach { key -> m[key] = o.getString(key) }
        }
        viewModelScope.launch { bootCore() }
    }

    private suspend fun bootCore() {
        if (!OrcaCore.loaded) { coreStatus = "Engine failed to load: ${OrcaCore.loadError}"; return }
        val res = withContext(Dispatchers.IO) { Assets.ensureProfiles(getApplication()) { coreStatus = it } }
        val info = withContext(Dispatchers.IO) { JSONObject(OrcaCore.init(res.absolutePath, dataDir.absolutePath)) }
        if (!info.optBoolean("ok", true)) { coreStatus = info.optString("error"); return }
        val v = withContext(Dispatchers.IO) { JSONArray(OrcaCore.vendors()) }
        vendors.clear(); for (i in 0 until v.length()) vendors.add(v.getString(i))
        coreReady = true
        coreStatus = "OrcaSlicer ${info.optString("version")}"
        if (printerPreset.isNotEmpty()) selectPrinter(printerVendor, printerPreset, keepChoices = true)
        else sheet = Sheet.Setup
        restorePlate()
    }

    suspend fun printerModels(vendor: String): List<PrinterModel> = withContext(Dispatchers.IO) {
        val a = JSONArray(OrcaCore.printerModels(vendor))
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            PrinterModel(vendor, o.getString("model"), o.optString("name", o.getString("model")),
                o.optJSONArray("nozzles").strings(), o.optJSONArray("presets").strings())
        }
    }

    fun selectPrinter(vendor: String, preset: String, keepChoices: Boolean = false) = viewModelScope.launch {
        val r = withContext(Dispatchers.IO) { JSONObject(OrcaCore.selectPrinter(vendor, preset)) }
        if (!r.optBoolean("ok")) { toast = r.optString("error", "Couldn't load that printer"); return@launch }
        if (!keepChoices) overrides["printer"]!!.clear()
        printerVendor = vendor; printerPreset = preset
        val b = r.getJSONObject("bed")
        bed = Bed(b.getDouble("w").toFloat(), b.getDouble("d").toFloat(), b.getDouble("h").toFloat(), b.optDouble("x0", 0.0).toFloat(), b.optDouble("y0", 0.0).toFloat())
        filaments.clear(); filaments.addAll(r.getJSONArray("filaments").strings())
        processes.clear(); processes.addAll(r.getJSONArray("processes").strings())
        if (!keepChoices || filamentPreset !in filaments) filamentPreset = r.optString("defaultFilament", filaments.firstOrNull() ?: "")
        if (!keepChoices || processPreset !in processes) processPreset = r.optString("defaultProcess", processes.firstOrNull() ?: "")
        save()
        markDirty()
    }

    fun selectFilament(name: String) { filamentPreset = name; overrides["filament"]!!.clear(); save(); markDirty() }
    fun selectProcess(name: String) { processPreset = name; overrides["print"]!!.clear(); save(); markDirty() }

    fun presetName(type: String) = when (type) { "printer" -> printerPreset; "filament" -> filamentPreset; else -> processPreset }

    suspend fun presetOptions(type: String): JSONObject = withContext(Dispatchers.IO) { JSONObject(OrcaCore.presetOptions(type, presetName(type))) }
    suspend fun optionDefs(keys: List<String>): JSONObject = withContext(Dispatchers.IO) { JSONObject(OrcaCore.optionDefs(JSONArray(keys).toString())) }

    fun setOverride(type: String, key: String, value: String?) {
        val m = overrides[type]!!
        if (value == null) m.remove(key) else m[key] = value
        save(); markDirty()
    }

    fun saveHost(h: HostConfig) { host = h; save() }

    private fun save() {
        prefs.edit().apply {
            putString("vendor", printerVendor); putString("printer", printerPreset)
            putString("filament", filamentPreset); putString("process", processPreset)
            putString("host", host.toJson().toString())
            for ((k, m) in overrides) putString("ovr_$k", JSONObject(m.toMap()).toString())
        }.apply()
    }

    private fun markDirty() { dirtySinceSlice = true; if (screen == Screen.Preview) screen = Screen.Plate }

    // ---------------- plate ----------------
    fun importUri(uri: Uri) = viewModelScope.launch {
        val ctx = getApplication<Application>()
        try {
            val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "model.stl"
            val dst = File(modelsDir, "${System.currentTimeMillis()}_${name.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
            withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { i -> dst.outputStream().use { i.copyTo(it) } } }
            addModelFile(dst, name.substringBeforeLast('.'))
        } catch (e: Exception) { toast = "Couldn't open that file: ${e.message}" }
    }

    suspend fun addModelFile(file: File, name: String) {
        val mesh = withContext(Dispatchers.Default) { normalize(Mesh.loadStl(file)) }
        val o = PlacedObject(nextId++, name, file.absolutePath, mesh, bed.w / 2 + bed.originX, bed.d / 2 + bed.originY)
        objects.add(o)
        selectedId = o.id
        if (objects.size > 1) arrange()
        persistPlate(); markDirty()
    }

    /** Centre the mesh on its XY centre with min Z = 0 so the plate transform is simple. */
    private fun normalize(m: Mesh): Mesh {
        val b = m.bounds()
        val cx = (b[0] + b[3]) / 2; val cy = (b[1] + b[4]) / 2; val z0 = b[2]
        val t = m.triangles.copyOf()
        var i = 0
        while (i < t.size) { t[i] -= cx; t[i + 1] -= cy; t[i + 2] -= z0; i += 3 }
        return Mesh(t)
    }

    fun update(id: Long, f: (PlacedObject) -> PlacedObject) {
        val i = objects.indexOfFirst { it.id == id }; if (i < 0) return
        objects[i] = f(objects[i]); markDirty()
    }

    fun commitPlate() = persistPlate()

    fun delete(id: Long) { objects.removeAll { it.id == id }; if (selectedId == id) selectedId = null; persistPlate(); markDirty() }

    fun duplicate(id: Long) {
        val o = objects.firstOrNull { it.id == id } ?: return
        objects.add(o.copy(id = nextId++)); arrange(); persistPlate(); markDirty()
    }

    fun clearPlate() { objects.clear(); selectedId = null; persistPlate(); markDirty() }

    /** Simple shelf packing by footprint radius, centred on the bed. */
    fun arrange() {
        if (objects.isEmpty()) return
        val gap = 6f
        val items = objects.map { it to it.size().let { s -> sqrt(s[0] * s[0] + s[1] * s[1]) } }.sortedByDescending { it.second }
        val placed = ArrayList<Triple<PlacedObject, Float, Float>>()
        var x = 0f; var y = 0f; var rowH = 0f; var maxW = 0f
        for ((o, diag) in items) {
            val s = o.size(); val w = max(s[0], diag * 0.75f); val d = max(s[1], diag * 0.75f)
            if (x > 0 && x + w > bed.w) { x = 0f; y += rowH + gap; rowH = 0f }
            placed.add(Triple(o, x + w / 2, y + d / 2))
            x += w + gap; rowH = max(rowH, d); maxW = max(maxW, x - gap)
        }
        val totalH = y + rowH
        val ox = bed.originX + (bed.w - maxW) / 2; val oy = bed.originY + (bed.d - totalH) / 2
        for ((o, px, py) in placed) {
            val i = objects.indexOfFirst { it.id == o.id }
            objects[i] = objects[i].copy(x = ox + px, y = oy + py)
        }
        persistPlate(); markDirty()
    }

    private fun persistPlate() {
        val a = JSONArray()
        for (o in objects) a.put(JSONObject().put("name", o.name).put("path", o.sourcePath).put("x", o.x).put("y", o.y).put("rotZ", o.rotZ).put("scale", o.scale))
        prefs.edit().putString("plate", a.toString()).apply()
    }

    private suspend fun restorePlate() {
        val a = JSONArray(prefs.getString("plate", "[]"))
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i); val f = File(o.getString("path"))
            if (!f.exists()) continue
            val mesh = withContext(Dispatchers.Default) { normalize(Mesh.loadStl(f)) }
            objects.add(PlacedObject(nextId++, o.getString("name"), f.absolutePath, mesh, o.getDouble("x").toFloat(), o.getDouble("y").toFloat(), o.getDouble("rotZ").toFloat(), o.getDouble("scale").toFloat()))
        }
    }

    // ---------------- slicing ----------------
    fun slice() = viewModelScope.launch {
        if (objects.isEmpty()) { toast = "Add a model first"; return@launch }
        if (!coreReady) { toast = coreStatus; return@launch }
        slicing = true; sliceProgress = 0; sliceMessage = "Preparing"; sliceWarnings.clear()
        val base = objects.first().name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40)
        val out = File(outDir, "$base.gcode")
        val req = JSONObject()
            .put("printer", printerPreset).put("filament", filamentPreset).put("process", processPreset)
            .put("overrides", JSONObject().apply { for ((k, m) in overrides) put(k, JSONObject(m.toMap())) })
            .put("output", out.absolutePath)
            .put("objects", JSONArray().apply {
                for (o in objects) put(JSONObject().put("path", o.sourcePath).put("name", o.name).put("x", o.x).put("y", o.y).put("rotZ", o.rotZ).put("scale", o.scale))
            })
        val res = withContext(Dispatchers.IO) {
            JSONObject(OrcaCore.slice(req.toString(), object : OrcaCore.Progress {
                override fun onProgress(percent: Int, message: String) {
                    viewModelScope.launch(Dispatchers.Main) { sliceProgress = percent; sliceMessage = message }
                }
            }))
        }
        if (!res.optBoolean("ok")) {
            slicing = false
            toast = res.optString("error", "Slicing failed")
            return@launch
        }
        res.optJSONArray("warnings")?.strings()?.let { sliceWarnings.addAll(it) }
        sliceMessage = "Loading preview"
        val (tp, st) = withContext(Dispatchers.Default) { Gcode.parse(out) }
        gcodeFile = out; toolpaths = tp
        stats = st.copy(
            printTime = res.optString("printTime").ifEmpty { st.printTime },
            filamentGrams = res.optString("filamentGrams").ifEmpty { st.filamentGrams },
        )
        slicing = false; dirtySinceSlice = false
        screen = Screen.Preview
    }

    fun cancelSlice() { OrcaCore.cancel() }

    fun send(startPrint: Boolean) = viewModelScope.launch {
        val f = gcodeFile ?: return@launch
        if (!host.configured) { sheet = Sheet.Connection; return@launch }
        uploading = true; uploadProgress = 0f
        try {
            withContext(Dispatchers.IO) { PrintHost(host).upload(f, f.name, startPrint) { p -> uploadProgress = p } }
            toast = if (startPrint) "Sent · printing ${f.name}" else "Uploaded ${f.name}"
        } catch (e: Exception) {
            toast = e.message ?: "Upload failed"
        } finally { uploading = false }
    }

    suspend fun testHost(h: HostConfig): Result<String> = withContext(Dispatchers.IO) { runCatching { PrintHost(h).test() } }
}

fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }
