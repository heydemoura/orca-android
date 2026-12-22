package app.orcamobile.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.OwnTarget
import app.orcamobile.ShapeTab
import app.orcamobile.Sheet
import app.orcamobile.model.ART_SINK
import app.orcamobile.model.MadeShape
import app.orcamobile.model.ModelExtra
import app.orcamobile.model.PlacedObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

// A shape made in the app for one model (a box, a cylinder or a sphere that is its modifier, a cut-out or says where
// supports go) gets its form, size and place here. The desktop does this with the gizmos of its 3D view. On a phone
// the sheet stays low, like the one of the model's tools, so the model stays in view above it with the shape drawn
// stronger than the model's other shapes.

private fun tabIcon(t: ShapeTab): ImageVector = when (t) {
    ShapeTab.Form -> Icons.Outlined.Category
    ShapeTab.Size -> Icons.Outlined.AspectRatio
    ShapeTab.Place -> Icons.Outlined.OpenWith
    ShapeTab.Turn -> Icons.AutoMirrored.Outlined.RotateRight
}

private val forms = listOf("box" to "Box", "cylinder" to "Cylinder", "sphere" to "Sphere")

/** A length as the sheet writes it: two decimals at most, none that say nothing. */
private fun len(v: Float) = mm(if (abs(v) < 0.005f) 0f else v)

/** A made shape in a line: "Box · 20 × 20 × 10 mm", "Cylinder · Ø 8 × 20 mm", "Sphere · Ø 12 mm". */
internal fun shapeWords(shape: MadeShape, xf: FloatArray): String {
    val s = shape.size(xf)
    return when (shape.form) {
        "sphere" -> "Sphere · Ø ${len(s[0])} mm"
        "art" -> "${if (shape.art?.text != null) "Text" else "Drawing"} · ${len(s[0])} × ${len(s[1])} mm"
        "cylinder" -> "Cylinder · Ø ${len(s[0])} × ${len(s[2])} mm"
        // its sides in the order of the plate's axes, whichever way it has been turned
        else -> shape.along(xf).let { a -> "Box · ${len(s[a[0]])} × ${len(s[a[1]])} × ${len(s[a[2]])} mm" }
    }
}

@Composable
fun ShapeSheet(s: AppState) {
    val o = s.objects.firstOrNull { it.id == s.selectedId } ?: run { s.sheet = Sheet.None; return }
    val index = s.shapeIndex
    val e = o.extras.getOrNull(index)
    val shape = e?.shape ?: run { s.sheet = Sheet.None; return }
    var asking by remember { mutableStateOf(false) }
    // a sphere looks the same whichever way it is turned
    val shown = if (shape.form == "sphere" && s.shapeTab == ShapeTab.Turn) ShapeTab.Size else s.shapeTab
    fun remove() { s.removeShape(o.id, index); s.openModelSettings() }
    // like the sheet of the model's tools, this one stops short of half the screen
    val cap = (LocalConfiguration.current.screenHeightDp * 0.47f).dp
    Column(Modifier.fillMaxWidth().heightIn(max = cap)) {
        Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(e.name.ifBlank { extraKind(e) }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(shapeWords(shape, o.xf) + if (e.on) "" else " · not used", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // what a modifier changes is set where the model's other settings are
            if (e.hasSettings) FilledTonalButton(onClick = { s.commitPlate(); s.openModelSettings(OwnTarget.Extra(index)) }, contentPadding = PaddingValues(horizontal = 14.dp)) {
                Icon(Icons.Outlined.Tune, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Settings")
            }
            IconButton(onClick = { if (e.settings.isEmpty()) remove() else asking = true }) { Icon(Icons.Outlined.Delete, "Remove this shape") }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            for (t in ShapeTab.entries) ToolCell(t.label, on = t == shown, tab = true, onClick = { s.shapeTab = t }, enabled = t != ShapeTab.Turn || shape.form != "sphere") { tint ->
                Icon(tabIcon(t), null, Modifier.size(22.dp), tint = tint)
            }
        }
        HorizontalDivider(Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(top = 4.dp, bottom = 24.dp)) {
            when (shown) {
                ShapeTab.Form -> if (shape.art != null) ArtForm(s, o, index, e) else FormTab(s, o, index, shape)
                ShapeTab.Size -> if (shape.art != null) ArtSize(s, o, index, shape, e) else SizeTab(s, o, index, shape)
                ShapeTab.Place -> if (shape.art != null) ArtPlace(s, o, index, shape) else PlaceTab(s, o, index, shape)
                ShapeTab.Turn -> if (shape.art != null) ArtTurn(s, o, index, shape) else TurnTab(s, o, index, shape, e)
            }
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Remove ${e.name.ifBlank { "this modifier" }}?") },
        text = { Text(if (e.settings.size == 1) "The setting it has goes with it." else "The ${e.settings.size} settings it has go with it.") },
        confirmButton = { TextButton(onClick = { asking = false; remove() }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { asking = false }) { Text("Keep it") } },
    )
}

// ---------------------------------------------------------------- text and drawings on a model

@Composable
private fun ArtForm(s: AppState, o: PlacedObject, index: Int, e: ModelExtra) {
    val text = e.shape?.art?.text
    if (text != null) {
        SectionLabel("What it says")
        Text(text, fontFamily = fontFamily(e.shape.art.font), style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(8.dp))
        FilledTonalButton(onClick = { s.editText(o, index) }, contentPadding = PaddingValues(horizontal = 16.dp)) {
            Icon(Icons.Outlined.Edit, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Change the text or font")
        }
    }
    if (e.kind != "part") { Hint("It is cut into the model."); return }
    if (s.slots.size < 2) { Hint("It prints with the filament of the model. Add a second filament to give it a colour of its own."); return }
    SectionLabel("Its filament")
    val own = e.settings["extruder"]?.toIntOrNull()?.minus(1)?.takeIf { it in s.slots.indices }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(own == null, { s.setOwn(o.id, OwnTarget.Extra(index), "extruder", null) }, { Text("The model's") })
        s.slots.forEachIndexed { i, f ->
            FilterChip(own == i, { s.setOwn(o.id, OwnTarget.Extra(index), "extruder", "${i + 1}") }, { SlotDot(i, f.color) })
        }
    }
}

@Composable
private fun ArtSize(s: AppState, o: PlacedObject, index: Int, shape: MadeShape, e: ModelExtra) {
    val size = shape.size(o.xf); val most = max(20f, ceil(o.size().max() * 1.2f))
    fun set(axis: Int, mm: Float) { if (mm.isFinite()) s.setShape(o.id, index, shape.artSized(o.xf, axis, mm.coerceIn(0.1f, 2000f), e.kind)) }
    Spacer(Modifier.height(6.dp))
    LabeledSlider("Width", size[0], 1f..most, "mm", onDone = { s.commitPlate() }, step = 0.5f, format = ::len) { set(0, it) }
    LabeledSlider("Height", size[1], 1f..most, "mm", onDone = { s.commitPlate() }, step = 0.5f, format = ::len) { set(1, it) }
    LabeledSlider(if (e.kind == "part") "Raised" else "Deep", max(0f, size[2] - ART_SINK), 0.2f..10f, "mm", onDone = { s.commitPlate() }, step = 0.1f, format = ::len) { set(2, it.coerceAtLeast(0.1f) + ART_SINK) }
    Hint("Width and height keep their proportion.")
}

@Composable
private fun ArtPlace(s: AppState, o: PlacedObject, index: Int, shape: MadeShape) {
    fun move(axis: Int, mm: Float) { s.setShape(o.id, index, shape.artMoved(o.xf, axis, mm)); s.commitPlate() }
    Spacer(Modifier.height(12.dp))
    FilledTonalButton(onClick = { s.moveArt(o, index) }, Modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
        Icon(Icons.Outlined.TouchApp, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Tap another place on the model")
    }
    @Composable fun steps(label: String, axis: Int, less: String, more: String, by: List<Float>) {
        SectionLabel(label)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (d in by.reversed().map { -it } + by) OutlinedButton(onClick = { move(axis, d) }, Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "${mm(abs(d))} mm ${if (d < 0) less else more}" },
                shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(0.dp)) { Text((if (d < 0) "−" else "+") + mm(abs(d)), maxLines = 1, softWrap = false) }
        }
    }
    steps("Left or right (mm)", 0, "left", "right", listOf(0.5f, 2f, 10f))
    steps("Down or up (mm)", 1, "down", "up", listOf(0.5f, 2f, 10f))
    steps("Into or out of the face (mm)", 2, "in", "out", listOf(0.1f, 0.5f, 2f))
    Hint("It stays flat: on a round face, push it in until all of it touches, or keep it small.")
}

@Composable
private fun ArtTurn(s: AppState, o: PlacedObject, index: Int, shape: MadeShape) {
    SectionLabel("Turn it on its face")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(90f, 15f, 5f, -5f, -15f, -90f).forEach { d ->
            OutlinedButton(onClick = { s.setShape(o.id, index, shape.artSpun(o.xf, d)); s.commitPlate() }, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(0.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "Turn ${abs(d).toInt()} degrees ${if (d > 0) "left" else "right"}" }) {
                Text((if (d > 0) "↺ " else "↻ ") + "${abs(d).toInt()}°", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
            }
        }
    }
    Hint("It turns about its own middle, and goes along when the model is turned or resized.")
}

@Composable
private fun FormTab(s: AppState, o: PlacedObject, index: Int, shape: MadeShape) {
    Spacer(Modifier.height(12.dp))
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        forms.forEachIndexed { i, (form, label) ->
            SegmentedButton(selected = shape.form == form, onClick = { s.setShape(o.id, index, shape.formed(o.xf, form)); s.commitPlate() },
                shape = SegmentedButtonDefaults.itemShape(i, forms.size)) { Text(label, maxLines = 1, softWrap = false) }
        }
    }
    Spacer(Modifier.height(4.dp))
    Hint(when (shape.form) {
        "cylinder" -> "A cylinder stands upright as it is made. Turn it to lay it down."
        "sphere" -> "A sphere is as wide as it is tall, whichever way the model is turned."
        else -> "A box starts with its sides along the plate's. Each side has a length of its own."
    })
    FilledTonalButton(onClick = { s.shapeTab = ShapeTab.Size }, contentPadding = PaddingValues(horizontal = 16.dp)) {
        Text("Next: its size"); Spacer(Modifier.width(6.dp)); Icon(Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(18.dp))
    }
}

@Composable
private fun SizeTab(s: AppState, o: PlacedObject, index: Int, shape: MadeShape) {
    val size = shape.size(o.xf)
    val model = o.size()
    // a slider reaches half again as far as the model does; a typed size can go beyond
    fun top(vararg sides: Float) = max(20f, ceil(sides.max() * 1.5f))
    fun resize(axis: Int, mm: Float) { if (mm.isFinite()) s.setShape(o.id, index, shape.resized(o.xf, axis, mm.coerceIn(0.1f, 2000f))) }
    @Composable fun side(label: String, axis: Int, most: Float) =
        LabeledSlider(label, size[axis], 0.5f..most, "mm", onDone = { s.commitPlate() }, step = 0.1f, format = ::len) { resize(axis, it) }
    Spacer(Modifier.height(6.dp))
    // A side is called by the axis of the plate it runs along (most nearly, once the shape or its model is turned).
    val own = shape.along(o.xf)
    when (shape.form) {
        "sphere" -> side("Ø", 0, top(model[0], model[1], model[2]))
        "cylinder" -> {
            val up = own.indexOf(2)   // the axis of the plate the cylinder's own runs along: upright, or lying
            side("Ø", 0, top(*FloatArray(3) { if (it == up) 0f else model[it] }))
            side(if (up == 2) "Height" else "Length", 2, top(model[up]))
        }
        else -> { side("X", own[0], top(model[0])); side("Y", own[1], top(model[1])); side("Z", own[2], top(model[2])) }
    }
    Hint("It grows from its underside up, and sideways from its middle. The model is ${len(model[0])} × ${len(model[1])} × ${len(model[2])} mm.")
}

@Composable
private fun PlaceTab(s: AppState, o: PlacedObject, index: Int, shape: MadeShape) {
    val p = shape.place(o.xf); val reach = shape.reach(o.xf)
    val model = o.size()
    // the middle of the model as it stands on the plate, and how far the shape's underside is above the plate
    val cx = (o.rb[0] + o.rb[3]) / 2; val cy = (o.rb[1] + o.rb[4]) / 2
    val low = p[2] - o.rb[2] - reach[2]
    fun move(axis: Int, v: Float) { if (v.isFinite()) s.setShape(o.id, index, shape.placed(o.xf, axis, v.coerceIn(-5000f, 5000f))) }
    @Composable fun way(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) =
        LabeledSlider(label, value, range, "mm", onDone = { s.commitPlate() }, step = 0.1f, format = ::len, onChange = onChange)
    SectionLabel("From the middle of the model")
    // as far as just outside the model, either way
    (model[0] / 2 + reach[0]).let { r -> way("X", p[0] - cx, -r..r) { move(0, it + cx) } }
    (model[1] / 2 + reach[1]).let { r -> way("Y", p[1] - cy, -r..r) { move(1, it + cy) } }
    SectionLabel("Its underside, above the plate")
    way("Z", low, -2 * reach[2]..model[2]) { move(2, it + o.rb[2] + reach[2]) }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AssistChip(onClick = { s.setShape(o.id, index, shape.placed(o.xf, 0, cx).placed(o.xf, 1, cy)); s.commitPlate() }, label = { Text("Centre") })
        AssistChip(onClick = { move(2, o.rb[2] + reach[2]); s.commitPlate() }, label = { Text("On the plate") })
        AssistChip(onClick = { move(2, o.rb[5] - reach[2]); s.commitPlate() }, label = { Text("Up to the top") })
    }
}

@Composable
private fun TurnTab(s: AppState, o: PlacedObject, index: Int, shape: MadeShape, e: ModelExtra) {
    var axis by remember { mutableStateOf('z') }
    TurnSteps(axis, { axis = it }) { deg -> s.setShape(o.id, index, shape.turned(o.xf, s.axisRotation(axis, deg))); s.commitPlate() }
    if (!shape.isSquare(o.xf)) TextButton(onClick = { s.setShape(o.id, index, shape.squared(o.xf)); s.commitPlate() }) {
        Icon(Icons.Outlined.Restore, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Square to the plate again")
    }
    Hint("It turns about its own middle. When the model is turned or resized, ${if (e.isModifier) "its modifiers" else "its shapes"} go along.")
}
