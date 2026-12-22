package app.orcamobile.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.OwnTarget
import app.orcamobile.ShapeTab
import app.orcamobile.Sheet
import app.orcamobile.model.ModelExtra
import app.orcamobile.model.PlacedObject
import org.json.JSONObject

// What one model prints with in place of the process: settings of its own, settings of single parts, modifiers and
// other shapes that aren't printed (the ones its files bring, and boxes, cylinders and spheres made here), and
// stretches of its height with settings of theirs. The desktop keeps this in a tree of objects beside a second tab
// of its process panel. Here it is one sheet per model, opened from the model's card on the plate: the model first,
// and one page each for a part, a modifier or a height range. A shape made here is sized and placed in a sheet of
// its own, low enough to watch it on the model (see ShapeSheet).

/** Orca's settings as this sheet needs them: every one a model can take, with the process's value in [Opt.presetValue]. */
private class OwnData(val opts: Map<String, Opt>, val modelKeys: List<String>, val partKeys: List<String>) {
    /** What can be set at [t]: a modifier can also move its share of the model to another filament, a range has its layer height. */
    fun keys(t: OwnTarget): List<String> = when (t) {
        OwnTarget.Model -> modelKeys
        is OwnTarget.Part -> partKeys
        is OwnTarget.Extra -> listOf("extruder") + partKeys
        is OwnTarget.Range -> listOf("layer_height") + partKeys
    }

    /** Settings in a line, for a row that stands for them: "Wall loops: 6 · Sparse infill density: 40%". */
    fun summary(m: Map<String, String>, limit: Int = 2): String =
        m.entries.take(limit).joinToString(" · ") { (k, v) -> opts[k]?.let { "${it.label}: ${readable(it, v)}" } ?: k } + if (m.size > limit) " · +${m.size - limit}" else ""
}

/** The settings most often given to one model alone, and those most often given to one part, modifier or range. */
private val commonModel = listOf(
    "wall_loops", "top_shell_layers", "bottom_shell_layers", "sparse_infill_density", "sparse_infill_pattern", "enable_support", "support_type",
    "support_threshold_angle", "support_on_build_plate_only", "brim_type", "brim_width", "layer_height", "seam_position", "fuzzy_skin", "ironing_type",
    "outer_wall_speed", "inner_wall_speed", "sparse_infill_speed",
)
private val commonPart = listOf(
    "extruder", "layer_height", "wall_loops", "top_shell_layers", "bottom_shell_layers", "sparse_infill_density", "sparse_infill_pattern", "fuzzy_skin",
    "ironing_type", "outer_wall_speed", "inner_wall_speed", "sparse_infill_speed",
)

/** What can't be offered as a setting of a model's own: no name to show, nothing a field could edit, or a filament's own value. */
private fun pickable(o: Opt) = o.type != "none" && o.type != "points" && o.label != o.key && !o.key.startsWith("filament_")

@Composable
private fun rememberOwnData(s: AppState): OwnData? {
    var data by remember { mutableStateOf<OwnData?>(null) }
    LaunchedEffect(s.processPreset, s.presetRev) {
        val model = s.ownKeys(false); val part = s.ownKeys(true)
        val preset = s.presetOptions("print")
        val edits = s.overrides["print"]!!
        val keys = (model + part + "extruder").distinct()
        val values = JSONObject()
        for (k in keys) values.put(k, edits[k] ?: if (preset.has(k)) preset.optString(k) else continue)
        // a modifier's own filament: 0 leaves its share of the model with the filament of the part it is in
        values.put("extruder", "0")
        val opts = parseOpts(values, s.optionDefs(keys), keys, fullLabels = true).associate { o -> o.key to o.copy(label = if (o.key == "extruder") "Filament" else standalone(o)) }
        data = OwnData(opts, model.filter { it in opts }, part.filter { it in opts })
    }
    return data
}

/** What a shape that isn't printed is to its model, and what it does while it is in use. */
internal fun extraKind(e: ModelExtra) = when (e.kind) {
    "modifier" -> "Modifier"
    "negative" -> if (e.shape?.onFace == true) "Engraving" else "Cut-out"
    "part" -> "Raised"
    "blocker" -> "Support blocker"
    "enforcer" -> "Support enforcer"
    else -> "Seam shape"
}

/**
 * A line that says it for a row: short enough to stay on one line beside the switch, but for a modifier's settings.
 * A shape made here that isn't a modifier is named after what it does: its line says its form and size instead
 * ([xf]: the model's transform), which tells two of a kind apart.
 */
private fun extraDoes(e: ModelExtra, d: OwnData, xf: FloatArray): String {
    val shape = e.shape
    return when {
        shape != null && !e.hasSettings -> shapeWords(shape, xf) + if (e.on) "" else " · not used"
        !e.on -> "${extraKind(e)} · not used"
        e.kind == "modifier" -> "Modifier · " + if (e.settings.isEmpty()) "changes nothing yet" else d.summary(e.settings)
        e.kind == "part" -> "Raised · " + d.summary(e.settings)
        e.kind == "negative" -> "Cut out of the model"
        e.kind == "blocker" -> "Keeps supports away"
        e.kind == "enforcer" -> "Supports are built here"
        else -> seamDoes(e.kind)
    }
}

/** What a seam shape does, by its kind. */
internal fun seamDoes(kind: String) = when (kind) {
    "seam" -> "The seam goes to the middle of it"
    "seam_left" -> "The seam goes to its left end"
    "seam_right" -> "The seam goes to its right end"
    "seam_in" -> "The seam goes somewhere in it"
    "seam_out" -> "The seam stays out of it"
    else -> "Paint for the seam doesn't count in it"
}

internal fun extraIcon(kind: String): ImageVector = when (kind) {
    "modifier" -> Icons.Outlined.ViewInAr
    "negative" -> Icons.Outlined.ContentCut
    "part" -> Icons.Outlined.TextFields
    "blocker" -> Icons.Outlined.Block
    "enforcer" -> Icons.Outlined.Foundation
    else -> Icons.Outlined.LinearScale
}

internal fun mm(v: Float) = "%.2f".format(v).trimEnd('0').trimEnd('.', ',')

@Composable
fun ModelSettingsSheet(s: AppState) {
    val o = s.objects.firstOrNull { it.id == s.selectedId } ?: run { s.sheet = Sheet.None; return }
    val data = rememberOwnData(s)
    var target by remember(o.id) { mutableStateOf(s.ownStart) }
    var picking by remember(o.id) { mutableStateOf(false) }
    var shaping by remember(o.id) { mutableStateOf(false) }
    // the model's page keeps its place while one of its parts, modifiers or ranges is looked at
    val home = rememberScrollState()
    // a height range that was just removed has no page any more: the model's is shown
    val at = target.takeIf { s.ownSettings(o, it) != null } ?: OwnTarget.Model
    BackHandler(picking || shaping || at != OwnTarget.Model) { if (picking) picking = false else if (shaping) shaping = false else target = OwnTarget.Model }
    Column(Modifier.fillMaxHeight(0.94f)) {
        if (data == null) {
            SheetTitle("Model settings", o.name)
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Column
        }
        when {
            picking -> SettingPicker(s, o, at, data) { picking = false }
            shaping -> ShapePicker(s, o) { shaping = false }
            at == OwnTarget.Model -> ModelPage(s, o, data, home, onOpen = { target = it }, onAdd = { picking = true }, onShape = { shaping = true })
            else -> TargetPage(s, o, at, data, onBack = { target = OwnTarget.Model }, onAdd = { picking = true }, onMoved = { target = it })
        }
    }
}

@Composable
private fun ColumnScope.ModelPage(
    s: AppState, o: PlacedObject, d: OwnData, scroll: androidx.compose.foundation.ScrollState, onOpen: (OwnTarget) -> Unit, onAdd: () -> Unit, onShape: () -> Unit,
) {
    SheetTitle("Model settings", o.name)
    Column(Modifier.weight(1f).verticalScroll(scroll)) {
        if (!o.hasOwn) Text(
            "This model prints with the process settings, like everything on the plate. What you set here is its own: more walls, another infill, supports for this model alone.",
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ListHeader("The whole model")
        OwnRows(s, o, OwnTarget.Model, d)
        AddButton("Add a setting", onAdd)

        if (o.parts.size > 1) {
            ListHeader("Its ${o.parts.size} parts")
            o.parts.forEachIndexed { i, part ->
                val own = o.settingsOf(i)
                TargetRow(Icons.Outlined.Extension, null, part.name, if (own.isEmpty()) "Like the model" else d.summary(own)) { onOpen(OwnTarget.Part(i)) }
            }
        }

        ListHeader("Modifiers and other shapes")
        o.extras.forEachIndexed { i, e ->
            // a modifier leads to its settings; a shape made here that has none, to where it is sized and placed
            ExtraRow(e, extraDoes(e, d, o.xf), onToggle = { s.setExtraOn(o.id, i, it) }, openLabel = if (e.isModifier) "Its settings" else "Size and place",
                onOpen = if (e.isModifier) ({ onOpen(OwnTarget.Extra(i)) }) else if (e.made) ({ s.openShape(i) }) else null)
        }
        val fromFile = o.extras.count { !it.made }
        Text(when {
            o.extras.isEmpty() -> "Text or a drawing on the model, or a shape that isn't printed itself: where it overlaps the model it changes how the model prints, cuts a piece out of it, or says where supports or the seam go."
            fromFile == 0 && o.extras.all { it.shape?.onFace == true } -> "Text and drawings show on the plate the way they will print."
            fromFile == 0 -> "They show see-through on the plate while the model is selected."
            fromFile == o.extras.size -> "These shapes came with the model's file. They show see-through on the plate while the model is selected."
            else -> "Shapes that came with the model's file can be switched off, but not moved. All of them show see-through on the plate while the model is selected."
        }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        AddButton("Add a shape", onShape)

        ListHeader("Height ranges")
        if (o.ranges.isEmpty()) Text("A stretch of the model's height can print with a layer height and settings of its own: finer layers for the top, a denser foot.",
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        o.ranges.forEachIndexed { i, r ->
            TargetRow(Icons.Outlined.Height, null, "${mm(r.from)} to ${mm(r.to)} mm", if (r.settings.isEmpty()) "Like the model" else d.summary(r.settings)) { onOpen(OwnTarget.Range(i)) }
        }
        AddButton("Add a height range") {
            val i = s.addRange(o.id)
            if (i < 0) { s.toast = "The ranges already reach the top of the model"; return@AddButton }
            // what a range is most often for, there to be changed: the layer height the model has now
            (o.settings["layer_height"] ?: d.opts["layer_height"]?.presetValue)?.let { s.setOwn(o.id, OwnTarget.Range(i), "layer_height", it) }
            onOpen(OwnTarget.Range(i))
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** The page of one part, one modifier or one height range of a model. */
@Composable
private fun ColumnScope.TargetPage(s: AppState, o: PlacedObject, t: OwnTarget, d: OwnData, onBack: () -> Unit, onAdd: () -> Unit, onMoved: (OwnTarget) -> Unit) {
    val settings = s.ownSettings(o, t) ?: return
    val extra = (t as? OwnTarget.Extra)?.let { o.extras[it.index] }
    when (t) {
        is OwnTarget.Part -> SheetTitle(o.parts[t.index].name, "A part of ${o.name}", onBack)
        is OwnTarget.Extra -> SheetTitle(extra!!.name.ifBlank { "Modifier" }, if (extra.isModifier) "A modifier of ${o.name}" else "On ${o.name}", onBack)
        else -> SheetTitle("Height range", o.name, onBack)
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        if (extra != null) Row(
            Modifier.fillMaxWidth().toggleable(extra.on, role = Role.Switch) { s.setExtraOn(o.id, (t as OwnTarget.Extra).index, it) }.heightIn(min = 56.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(if (extra.isModifier) "Use this modifier" else "Print it", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Switch(extra.on, null)
        }
        if (t is OwnTarget.Range) RangeEnds(s, o, t.index, onMoved)
        extra?.shape?.let { shape ->
            TargetRow(Icons.Outlined.OpenWith, null, "Size and place", shapeWords(shape, o.xf)) { s.openShape((t as OwnTarget.Extra).index) }
        }
        Text(when (t) {
            is OwnTarget.Part -> "This part prints with these settings. The rest comes from the model, then from the process."
            is OwnTarget.Extra -> if (extra?.isModifier == false) "It prints with these settings. The rest comes from the model, then from the process." else "Where this shape overlaps the model, the model prints with these settings."
            else -> "Between the two heights, measured up from the plate, the model prints with these settings. It is ${mm(o.size()[2])} mm tall."
        }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OwnRows(s, o, t, d)
        if (t is OwnTarget.Range && o.layers != null && "layer_height" in settings) Text(
            "Variable layer height is on for this model and decides how thick its layers are. The layer height set here waits until that is off.",
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        AddButton("Add a setting", onAdd)
        if (t is OwnTarget.Range) TextButton(onClick = { s.removeRange(o.id, t.index); onBack() }, modifier = Modifier.padding(horizontal = 12.dp)) {
            Icon(Icons.Outlined.Delete, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Remove this range")
        } else if (extra?.made == true) TextButton(onClick = { s.removeShape(o.id, (t as OwnTarget.Extra).index); onBack() }, modifier = Modifier.padding(horizontal = 12.dp)) {
            Icon(Icons.Outlined.Delete, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (extra.isModifier) "Remove this modifier" else "Remove it")
        } else if (settings.size > 1) TextButton(onClick = { s.clearOwn(o.id, t) }, modifier = Modifier.padding(horizontal = 12.dp)) {
            Icon(Icons.Outlined.Close, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Take all ${settings.size} away")
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** The settings a model has at [t], each with the control that suits it and a way to take it away. */
@Composable
private fun OwnRows(s: AppState, o: PlacedObject, t: OwnTarget, d: OwnData) {
    val settings = s.ownSettings(o, t) ?: return
    Column(Modifier.padding(horizontal = 8.dp)) {
        for ((key, value) in settings) key(key) {
            val opt = d.opts[key]
            if (opt != null) OptionField(s, opt, value, slot = key in AppState.OWN_SLOT_KEYS, own = true) { s.setOwn(o.id, t, key, it) }
            // a setting from a file that this version has no editor for: kept, shown as it is written, removable
            else Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(key, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(value, Modifier.widthIn(max = 160.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = { s.setOwn(o.id, t, key, null) }) { Icon(Icons.Outlined.Close, "Take this setting away", Modifier.size(18.dp)) }
            }
        }
    }
}

@Composable
private fun AddButton(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.padding(horizontal = 12.dp)) {
        Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(label)
    }
}

/** A row that leads to the page of a part or a height range. */
@Composable
private fun TargetRow(icon: ImageVector, tint: Color?, title: String, note: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(note, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        leadingContent = { Icon(icon, null, tint = tint ?: MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

/**
 * A modifier or another shape of the model that isn't printed: what it is, what it does, and the switch that says
 * whether it is used. A modifier leads on to its settings. The icon has the colour the shape is drawn in on the plate.
 */
@Composable
private fun ExtraRow(e: ModelExtra, does: String, onToggle: (Boolean) -> Unit, openLabel: String, onOpen: (() -> Unit)?) {
    val dark = isSystemInDarkTheme()
    ListItem(
        headlineContent = { Text(e.name.ifBlank { extraKind(e) }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(does, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        leadingContent = { Icon(extraIcon(e.kind), null, tint = if (e.on) kindTint(e.kind, dark) else MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // the switch is read out on its own: it says what it switches
                Switch(e.on, onToggle, Modifier.semantics { contentDescription = "Use ${e.name.ifBlank { extraKind(e) }}" })
                if (onOpen != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.padding(start = 4.dp)) else Spacer(Modifier.width(28.dp))
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = if (onOpen != null) Modifier.clickable(onClickLabel = openLabel, onClick = onOpen) else Modifier,
    )
}

/**
 * What a new shape is to be for the model. It is made as a box in the middle of the model and handed to the sheet
 * that gives it its form, size and place, with the model in view.
 */
@Composable
private fun ColumnScope.ShapePicker(s: AppState, o: PlacedObject, onBack: () -> Unit) {
    val dark = isSystemInDarkTheme()
    fun add(kind: String) {
        val i = s.addShape(o.id, kind, "box")
        if (i >= 0) s.openShape(i, ShapeTab.Form)
    }
    SheetTitle("Add a shape", "To ${o.name}", onBack)
    val drawing = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) s.openDrawing(o.id, uri) }
    val meshFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) s.addMeshShape(o.id, uri) }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        listOf(
            Triple(Icons.Outlined.TextFields, "Text", "Raised on the model or cut into it, in a filament of its own if you like."),
            Triple(Icons.Outlined.Draw, "Drawing", "The outlines of an SVG file: a logo, a symbol."),
        ).forEachIndexed { i, (icon, title, does) ->
            ListItem(
                headlineContent = { Text(title) }, supportingContent = { Text(does) }, leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) },
                trailingContent = { Icon(Icons.Filled.Add, null) }, colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClickLabel = "Add") { if (i == 0) s.openText(o.id) else drawing.launch(arrayOf("*/*")) },
            )
        }
        listOf(
            Triple("modifier", "Modifier", "Where it overlaps the model, the model prints with other settings: denser infill, more walls, another filament."),
            Triple("negative", "Cut-out", "Its form is taken out of the model: a hole, a slot, a pocket."),
            Triple("blocker", "Support blocker", "No supports are built where it is."),
            Triple("enforcer", "Support enforcer", "Supports are built under what overhangs inside it, whatever the overhang angle."),
            Triple("seam", "Seam shape", "The seam goes where it crosses the outer wall, or stays out of it."),
        ).forEach { (kind, title, does) ->
            ListItem(
                headlineContent = { Text(title) },
                supportingContent = { Text(does) },
                leadingContent = { Icon(extraIcon(kind), null, tint = kindTint(kind, dark)) },
                trailingContent = { Icon(Icons.Filled.Add, null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClickLabel = "Add") { add(kind) },
            )
        }
        ListItem(
            headlineContent = { Text("Shape from a file") },
            supportingContent = { Text("An STL, STEP, 3MF or OBJ file as a modifier, a cut-out or any of the above.") },
            leadingContent = { Icon(Icons.Outlined.FileOpen, null, tint = MaterialTheme.colorScheme.primary) },
            trailingContent = { Icon(Icons.Filled.Add, null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable(onClickLabel = "Choose a file") { meshFile.launch(arrayOf("*/*")) },
        )
        Text("Next you give it its form, its size and its place, with the model in view. What it does can be changed there too.",
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The colour a shape is drawn in on the plate, in a shade that reads on the sheet. */
internal fun kindTint(kind: String, dark: Boolean) = Color(when (kind) {
    "modifier" -> if (dark) 0xFFF2C94C.toInt() else 0xFF8F6400.toInt()
    "blocker" -> PaintColors.OFF
    "enforcer" -> PaintColors.ON
    "negative", "part" -> if (dark) 0xFFB8C0C8.toInt() else 0xFF4A5058.toInt()
    else -> PaintColors.FUZZY
})

/** Where a height range starts and ends, in mm up from the plate. A typed value is taken when the field is left. */
@Composable
private fun RangeEnds(s: AppState, o: PlacedObject, index: Int, onMoved: (OwnTarget) -> Unit) {
    val r = o.ranges.getOrNull(index) ?: return
    val top = o.size()[2]
    val focus = LocalFocusManager.current
    fun move(from: Float, to: Float) { val i = s.setRange(o.id, index, from, to); if (i != index) onMoved(OwnTarget.Range(i)) }
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf("From" to r.from, "To" to r.to).forEachIndexed { end, (label, value) ->
            val shown = mm(value)
            var text by remember(shown) { mutableStateOf(shown) }
            fun commit() {
                if (text == shown) return
                val v = text.trim().replace(',', '.').toFloatOrNull()
                // an end may not cross the other one: the value goes back to what it was
                if (v == null || v < 0f || (end == 0 && v >= r.to) || (end == 1 && v <= r.from)) { text = shown; return }
                if (v != value) if (end == 0) move(v, r.to) else move(r.from, v)
            }
            OutlinedTextField(text, { text = it }, Modifier.weight(1f).onFocusChanged { if (!it.isFocused) commit() }, singleLine = true,
                label = { Text(label) }, suffix = { Text("mm", style = MaterialTheme.typography.labelSmall) }, shape = RoundedCornerShape(12.dp),
                textStyle = MaterialTheme.typography.bodyMedium,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }))
        }
    }
    if (r.from >= top - 0.01f) Text("This range starts above the model: it changes nothing.",
        Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

/** Every setting that can be given at [t], to pick one from: the usual ones first, the rest by Orca's headings or by search. */
@Composable
private fun ColumnScope.SettingPicker(s: AppState, o: PlacedObject, t: OwnTarget, d: OwnData, onBack: () -> Unit) {
    val has = s.ownSettings(o, t)?.keys ?: emptySet()
    val opts = remember(t, d) { d.keys(t).mapNotNull { d.opts[it] }.filter { pickable(it) } }
    val common = remember(t, opts) { (if (t == OwnTarget.Model) commonModel else commonPart).mapNotNull { k -> opts.firstOrNull { it.key == k } } }
    val cats = remember(opts) { opts.map { it.category }.distinct().sortedWith(compareBy({ categoryRank(it) }, { it })) }
    var q by remember { mutableStateOf("") }
    var cat by remember { mutableStateOf<String?>(null) }
    SheetTitle("Add a setting", when (t) {
        OwnTarget.Model -> "For ${o.name}"
        is OwnTarget.Part -> "For the part ${o.parts.getOrNull(t.index)?.name.orEmpty()}"
        is OwnTarget.Extra -> o.extras.getOrNull(t.index)?.name.orEmpty().let { n -> if (n.isBlank() || n == "Modifier") "For this modifier" else if (n.startsWith("Modifier ")) "For ${n.replaceFirstChar { it.lowercase() }}" else "For the modifier $n" }
        is OwnTarget.Range -> "For the height range"
    }, onBack)
    SearchField(q, { q = it }, "Search ${opts.size} settings")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // a search looks through all of them: no heading is picked while one is typed, and picking one ends it
        FilterChip(cat == null && q.isBlank(), { cat = null; q = "" }, label = { Text("Common") })
        cats.forEach { c -> FilterChip(cat == c && q.isBlank(), { cat = c; q = "" }, label = { Text(c) }) }
    }
    val shown = when {
        q.isNotBlank() -> opts.filter { it.label.contains(q, true) || it.key.contains(q.trim().replace(' ', '_'), true) }.sortedBy { it.label.lowercase() }
        cat == null -> common
        else -> opts.filter { it.category == cat }.sortedBy { it.label.lowercase() }
    }
    LazyColumn(Modifier.weight(1f)) {
        items(shown, key = { it.key }) { opt ->
            val set = opt.key in has
            ListItem(
                headlineContent = { Text(opt.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                supportingContent = {
                    Text(if (set) "Already set here" else if (opt.key == "extruder") "The filament of the part it is in" else "${opt.category} · now ${readable(opt, opt.presetValue)}",
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                trailingContent = { if (set) Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.primary) else Icon(Icons.Filled.Add, null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                // it starts out with the value the process has, to be changed on the page it lands on
                modifier = Modifier.clickable(enabled = !set, onClickLabel = "Add") { s.setOwn(o.id, t, opt.key, opt.presetValue); onBack() },
            )
        }
        if (shown.isEmpty()) item { Text("Nothing matches “$q”.", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Spacer(Modifier.height(24.dp)) }
    }
}
