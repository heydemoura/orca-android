package app.orcamobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.Role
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
import app.orcamobile.model.PartHold
import app.orcamobile.model.PlacedObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

// A shape made in the app for one model (a box, a cylinder, a form from a file… that is its modifier, a cut-out or says
// where supports or the seam go) gets its form, size and place here. The desktop does this with the gizmos of its 3D view. On a phone
// the sheet stays low, like the one of the model's tools, so the model stays in view above it with the shape drawn
// stronger than the model's other shapes.

private fun tabIcon(t: ShapeTab): ImageVector = when (t) {
    ShapeTab.Form -> Icons.Outlined.Category
    ShapeTab.Size -> Icons.Outlined.AspectRatio
    ShapeTab.Place -> Icons.Outlined.OpenWith
    ShapeTab.Turn -> Icons.AutoMirrored.Outlined.RotateRight
}

private val forms = listOf("box" to "Box", "cylinder" to "Cylinder", "sphere" to "Sphere", "cone" to "Cone", "hexagon" to "Hexagon", "wedge" to "Wedge")

/** What a shape can be to its model; the seam shapes are told apart further on. */
private val roles = listOf("modifier" to "Modifier", "negative" to "Cut-out", "blocker" to "No supports", "enforcer" to "Supports", "seam" to "Seam")
private val seams = listOf("seam" to "In its middle", "seam_left" to "At its left end", "seam_right" to "At its right end", "seam_in" to "Anywhere in it", "seam_out" to "Not in it")

/** A length as the sheet writes it: two decimals at most, none that say nothing. */
private fun len(v: Float) = mm(if (abs(v) < 0.005f) 0f else v)

/** A made shape in a line: "Box · 20 × 20 × 10 mm", "Hexagon · 10 × 5 mm" (across its flats, and tall), "Cylinder · Ø 8 × 20 mm", "Sphere · Ø 12 mm". */
internal fun shapeWords(shape: MadeShape, xf: FloatArray): String {
    val s = shape.size(xf)
    return when (shape.form) {
        "sphere" -> "Sphere · Ø ${len(s[0])} mm"
        "art" -> "${if (shape.art?.text != null) "Text" else "Drawing"} · ${len(s[0])} × ${len(s[1])} mm"
        "cylinder", "cone" -> "${if (shape.form == "cone") "Cone" else "Cylinder"} · Ø ${len(s[0])} × ${len(s[2])} mm"
        "hexagon" -> "Hexagon · ${len(s[0])} × ${len(s[2])} mm"
        // its sides in the order of the plate's axes, whichever way it has been turned
        else -> shape.along(xf).let { a -> "${when (shape.form) { "wedge" -> "Wedge · "; "mesh" -> ""; else -> "Box · " }}${len(s[a[0]])} × ${len(s[a[1]])} × ${len(s[a[2]])} mm" }
    }
}

/**
 * What is set on the shape in hand. Unlike a sheet it lets touches above it through: the shape is dragged there with a
 * finger, another one is taken with a tap, and the view turns as always.
 */
@Composable
fun ShapePanel(s: AppState, modifier: Modifier = Modifier) {
    BackHandler { s.closeShape() }
    Surface(modifier.widthIn(max = 640.dp).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 3.dp) {
        // it stops short of half the screen, and is as tall on every tab: the model stays where it is
        val tall = (LocalConfiguration.current.screenHeightDp * 0.45f).dp
        Box(Modifier.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)).padding(top = 14.dp)) { ShapeSheet(s, Modifier.height(tall)) }
    }
}

/** The same with the phone on its side, as the content of the panel there. */
@Composable
fun ShapePanelSide(s: AppState) {
    BackHandler { s.closeShape() }
    ShapeSheet(s, Modifier.fillMaxHeight().padding(top = 10.dp))
}

@Composable
private fun ShapeSheet(s: AppState, modifier: Modifier) {
    val o = s.objects.firstOrNull { it.id == s.selectedId } ?: run { s.sheet = Sheet.None; return }
    s.partHold?.let { h -> if (h.id == o.id) { PartSheet(s, o, h, modifier); return } }
    val index = s.shapeIndex
    val e = o.extras.getOrNull(index)
    val shape = e?.shape ?: run { s.sheet = Sheet.None; return }
    var asking by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    // a sphere looks the same whichever way it is turned
    val shown = if (shape.form == "sphere" && s.shapeTab == ShapeTab.Turn) ShapeTab.Size else s.shapeTab
    fun remove() { s.removeShape(o.id, index); s.openModelSettings() }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                // text is called what it says
                Row(if (shape.onFace) Modifier else Modifier.clickable(onClickLabel = "Rename") { naming = true }, verticalAlignment = Alignment.CenterVertically) {
                    Text(e.name.ifBlank { extraKind(e) }, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!shape.onFace) Icon(Icons.Outlined.Edit, null, Modifier.padding(start = 6.dp).size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(shapeWords(shape, o.xf) + if (e.on) "" else " · not used", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // what a modifier changes is set where the model's other settings are
            if (e.hasSettings) FilledTonalIconButton(onClick = { s.commitPlate(); s.openModelSettings(OwnTarget.Extra(index)) }) { Icon(Icons.Outlined.Tune, "What it prints with") }
            IconButton(onClick = { if (e.settings.isEmpty()) remove() else asking = true }) { Icon(Icons.Outlined.Delete, "Remove this shape") }
            Button(onClick = { s.closeShape() }, contentPadding = PaddingValues(horizontal = 18.dp)) { Text("Done", fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.width(8.dp))
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            for (t in ShapeTab.entries) ToolCell(t.label, on = t == shown, tab = true, onClick = { s.shapeTab = t }, enabled = t != ShapeTab.Turn || shape.form != "sphere") { tint ->
                Icon(tabIcon(t), null, Modifier.size(22.dp), tint = tint)
            }
        }
        HorizontalDivider(Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(top = 4.dp, bottom = 24.dp)) {
            when (shown) {
                ShapeTab.Form -> if (shape.onFace) ArtForm(s, o, index, e) else FormTab(s, o, index, shape, e.kind)
                ShapeTab.Size -> if (shape.onFace) ArtSize(s, o, index, shape, e) else SizeTab(o, shape, "$index", { s.commitPlate() }) { s.setShape(o.id, index, it) }
                ShapeTab.Place -> if (shape.onFace) ArtPlace(s, o, index, shape) else PlaceTab(s, o, shape, { s.commitPlate() }) { s.setShape(o.id, index, it) }
                ShapeTab.Turn -> if (shape.onFace) ArtTurn(s, o, index, shape) else TurnTab(s, o, shape, "It turns about its own middle. When the model is turned or resized, ${if (e.isModifier) "its modifiers" else "its shapes"} go along.") { s.setShape(o.id, index, it); s.commitPlate() }
            }
        }
    }
    if (naming) {
        var name by remember { mutableStateOf(e.name) }
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { Text("Rename this shape") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") }) },
            confirmButton = { TextButton(onClick = { naming = false; s.renameShape(o.id, index, name) }, enabled = name.isNotBlank()) { Text("Rename") } },
            dismissButton = { TextButton(onClick = { naming = false }) { Text("Cancel") } },
        )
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
    val inks = e.shape.art?.inks.orEmpty()
    if (inks.isNotEmpty()) {
        SectionLabel("Its colours and their filaments")
        inks.forEachIndexed { n, ink ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                InkDot(ink.color); Spacer(Modifier.width(12.dp))
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    s.slots.forEachIndexed { i, f -> FilterChip(ink.slot == i, { s.setInk(o, index, n, i) }, { SlotDot(i, f.color) }, Modifier.semantics { contentDescription = "Colour ${n + 1} in filament ${i + 1}" }) }
                    FilterChip(ink.slot < 0, { s.setInk(o, index, n, -1) }, { Text("The model's") })
                }
            }
        }
        return
    }
    e.shape?.art?.let { a -> AppSwitchRow("Follow the surface", "It bends round the model instead of lying flat.", a.wrap) { s.setWrap(o, index, it) } }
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
    Hint("Or drag it over the model with a finger. " + if (shape.art?.wrap == true) "It bends to where it is let go." else "It stays flat: on a round face, let it follow the surface (under Form).")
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
private fun Chips(items: List<Pair<String, String>>, chosen: String, onPick: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((id, label) in items) FilterChip(id == chosen, { if (id != chosen) onPick(id) }, { Text(label, maxLines = 1, softWrap = false) })
    }
}

@Composable
private fun FormTab(s: AppState, o: PlacedObject, index: Int, shape: MadeShape, kind: String) {
    SectionLabel("Its form")
    // the form a file brought stays there to go back to
    Chips(if (shape.art != null) listOf("mesh" to "From the file") + forms else forms, shape.form) { s.setShape(o.id, index, shape.formed(o.xf, it)); s.commitPlate() }
    when (shape.form) {
        "cylinder" -> Hint("A cylinder stands upright as it is made. Turn it to lay it down.")
        "cone" -> Hint("A cone points up as it is made. Turn it over for a countersunk hole.")
        "hexagon" -> Hint("Its size is measured across the flats, like that of a nut.")
        "wedge" -> Hint("A wedge is a ramp: full height on one side, nothing on the other.")
    }
    SectionLabel("What it does")
    val role = if (kind.startsWith("seam")) "seam" else kind
    Chips(roles, role) { s.setShapeKind(o.id, index, it) }
    if (role == "seam") {
        SectionLabel("The seam goes")
        Chips(seams, kind) { s.setShapeKind(o.id, index, it) }
        Hint("Let it stick out of the model and reach through the outer wall. Left and right are as seen from outside.")
    } else Hint(when (role) {
        "modifier" -> "Where it overlaps the model, the model prints with the settings it has."
        "negative" -> "Its form is taken out of the model."
        "blocker" -> "No supports are built where it is."
        else -> "Supports are built under what overhangs inside it."
    })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = { s.shapeTab = ShapeTab.Size }, contentPadding = PaddingValues(horizontal = 16.dp)) {
            Text("Next: its size"); Spacer(Modifier.width(6.dp)); Icon(Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(18.dp))
        }
        if (role == "modifier") FilledTonalButton(onClick = { s.commitPlate(); s.openModelSettings(OwnTarget.Extra(index)) }, contentPadding = PaddingValues(horizontal = 16.dp)) {
            Icon(Icons.Outlined.Tune, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Its settings")
        }
    }
}

@Composable
private fun SizeTab(o: PlacedObject, shape: MadeShape, which: String, done: () -> Unit, set: (MadeShape) -> Unit) {
    val size = shape.size(o.xf)
    val model = o.size()
    // a slider reaches half again as far as the model does; a typed size can go beyond
    fun top(vararg sides: Float) = max(20f, ceil(sides.max() * 1.5f))
    // what a file brought keeps its proportions until it is told otherwise
    var together by remember(o.id, which) { mutableStateOf(shape.form == "mesh") }
    fun resize(axis: Int, mm: Float) {
        if (!mm.isFinite()) return
        val to = mm.coerceIn(0.1f, 2000f)
        set(if (together && shape.form == "mesh" && size[axis] > 1e-4f) shape.scaled(o.xf, to / size[axis]) else shape.resized(o.xf, axis, to))
    }
    @Composable fun side(label: String, axis: Int, most: Float) =
        LabeledSlider(label, size[axis], 0.5f..most, "mm", onDone = done, step = 0.1f, format = ::len) { resize(axis, it) }
    Spacer(Modifier.height(6.dp))
    // A side is called by the axis of the plate it runs along (most nearly, once the shape or its model is turned).
    val own = shape.along(o.xf)
    when (shape.form) {
        "sphere" -> side("Ø", 0, top(model[0], model[1], model[2]))
        "cylinder", "cone", "hexagon" -> {
            val up = own.indexOf(2)   // the axis of the plate the cylinder's own runs along: upright, or lying
            side(if (shape.form == "hexagon") "Flats" else "Ø", 0, top(*FloatArray(3) { if (it == up) 0f else model[it] }))
            side(if (up == 2) "Height" else "Length", 2, top(model[up]))
        }
        else -> { side("X", own[0], top(model[0])); side("Y", own[1], top(model[1])); side("Z", own[2], top(model[2])) }
    }
    if (shape.form == "mesh") Row(Modifier.fillMaxWidth().toggleable(together, role = Role.Checkbox) { together = it }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(together, null); Spacer(Modifier.width(10.dp)); Text("Keep its proportions", style = MaterialTheme.typography.bodyMedium)
    }
    Hint("It grows from its underside up, and sideways from its middle. The model is ${len(model[0])} × ${len(model[1])} × ${len(model[2])} mm.")
}

@Composable
private fun PlaceTab(s: AppState, o: PlacedObject, shape: MadeShape, done: () -> Unit, set: (MadeShape) -> Unit) {
    val p = shape.place(o.xf); val reach = shape.reach(o.xf)
    val model = o.size()
    // the middle of the model as it stands on the plate, and how far the shape's underside is above the plate
    val cx = (o.rb[0] + o.rb[3]) / 2; val cy = (o.rb[1] + o.rb[4]) / 2
    val ends = shape.ends(o.xf)
    val low = p[2] - o.rb[2] + ends[0]
    fun move(axis: Int, v: Float) { if (v.isFinite()) set(shape.placed(o.xf, axis, v.coerceIn(-5000f, 5000f))) }
    @Composable fun way(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) =
        LabeledSlider(label, value, range, "mm", onDone = done, step = 0.1f, format = ::len, onChange = onChange)
    SectionLabel("Drag it with a finger")
    Chips(listOf("over" to "Over the plate", "up" to "Up and down"), if (s.shapeLifts) "up" else "over") { s.shapeLifts = it == "up" }
    SectionLabel("From the middle of the model")
    // as far as just outside the model, either way
    (model[0] / 2 + reach[0]).let { r -> way("X", p[0] - cx, -r..r) { move(0, it + cx) } }
    (model[1] / 2 + reach[1]).let { r -> way("Y", p[1] - cy, -r..r) { move(1, it + cy) } }
    SectionLabel("Its underside, above the plate")
    way("Z", low, ends[0] - ends[1]..model[2]) { move(2, it + o.rb[2] - ends[0]) }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AssistChip(onClick = { set(shape.placed(o.xf, 0, cx).placed(o.xf, 1, cy)); done() }, label = { Text("Centre") })
        AssistChip(onClick = { move(2, o.rb[2] - ends[0]); done() }, label = { Text("On the plate") })
        AssistChip(onClick = { move(2, o.rb[5] - ends[1]); done() }, label = { Text("Up to the top") })
    }
}

@Composable
private fun TurnTab(s: AppState, o: PlacedObject, shape: MadeShape, hint: String, set: (MadeShape) -> Unit) {
    var axis by remember { mutableStateOf('z') }
    TurnSteps(axis, { axis = it }) { deg -> set(shape.turned(o.xf, s.axisRotation(axis, deg))) }
    if (!shape.isSquare(o.xf)) TextButton(onClick = { set(shape.squared(o.xf)) }) {
        Icon(Icons.Outlined.Restore, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Square to the plate again")
    }
    Hint(hint)
}

// ---------------------------------------------------------------- a part of a model

/** The same for a part of the model, which only moves for good when it is let go: with Done, or by going back. */
@Composable
private fun PartSheet(s: AppState, o: PlacedObject, h: PartHold, modifier: Modifier) {
    val p = h.parts[h.part] ?: return
    val shown = if (s.shapeTab == ShapeTab.Form) ShapeTab.Place else s.shapeTab
    var asking by remember { mutableStateOf(false) }
    val name = o.parts.getOrNull(h.part)?.name ?: "Part"
    val size = p.now.size(o.xf).let { l -> p.now.along(o.xf).map { l[it] } }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(size.joinToString(" × ") { len(it) } + " mm", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { s.setPart(null) }, enabled = p.moved) { Icon(Icons.Outlined.Restore, "Back to where it was") }
            if (o.parts.size > 1) IconButton(onClick = { asking = true }) { Icon(Icons.Outlined.Delete, "Take this part out") }
            Button(onClick = { s.closeShape() }, contentPadding = PaddingValues(horizontal = 18.dp)) { Text("Done", fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.width(8.dp))
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            for (t in listOf(ShapeTab.Place, ShapeTab.Turn, ShapeTab.Size)) ToolCell(t.label, on = t == shown, tab = true, onClick = { s.shapeTab = t }) { tint ->
                Icon(tabIcon(t), null, Modifier.size(22.dp), tint = tint)
            }
        }
        HorizontalDivider(Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(top = 4.dp, bottom = 24.dp)) {
            when (shown) {
                ShapeTab.Size -> SizeTab(o, p.now, "part ${h.part}", {}) { s.setPart(it) }
                ShapeTab.Turn -> TurnTab(s, o, p.now, "It turns about its own middle.") { s.setPart(it) }
                else -> PlaceTab(s, o, p.now, {}) { s.setPart(it) }
            }
            Hint("Tap another part to move that one. Text on a part goes with it; modifiers and other shapes stay where they are. The model is put down on the plate again when you are done.")
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Take $name out?") },
        text = { Text("The model is left without this part and the text on it. That can't be undone.") },
        confirmButton = { TextButton(onClick = { asking = false; s.removePart() }) { Text("Take it out") } },
        dismissButton = { TextButton(onClick = { asking = false }) { Text("Keep it") } },
    )
}
