package app.orcamobile.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.RotateLeft
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.CutPose
import app.orcamobile.CutPlan
import app.orcamobile.JointKind
import app.orcamobile.JointPlan
import app.orcamobile.JointShape
import app.orcamobile.JointSpots
import app.orcamobile.ObjectTab
import app.orcamobile.PaintKind
import app.orcamobile.Sheet
import app.orcamobile.model.LayerCurve
import app.orcamobile.model.LayerRecipe
import app.orcamobile.model.LayerStroke
import app.orcamobile.model.Mat3
import app.orcamobile.model.PlacedObject
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

fun toolIcon(t: ObjectTab): ImageVector = when (t) {
    ObjectTab.Move -> Icons.Outlined.OpenWith
    ObjectTab.Rotate -> Icons.AutoMirrored.Outlined.RotateRight
    ObjectTab.Scale -> Icons.Outlined.AspectRatio
    ObjectTab.Cut -> Icons.Outlined.HorizontalSplit
    ObjectTab.Layers -> Icons.Outlined.LineWeight
    ObjectTab.Filament -> Icons.Outlined.Palette
}

/**
 * The six things that can be done to a model, as one row that fits a narrow phone. On the plate they open the sheet
 * on that tool; in the sheet they are its tabs ([selected] set). The filament tool shows the model's own slot.
 */
@Composable
fun ToolRow(s: AppState, o: PlacedObject, selected: ObjectTab?, onPick: (ObjectTab) -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        for (t in ObjectTab.entries) ToolCell(t.label, on = t == selected, tab = selected != null, onClick = { onPick(t) }) { tint ->
            if (t == ObjectTab.Filament) SlotDot(o.filament, s.slots.getOrNull(o.filament)?.color ?: s.slots.first().color, 22.dp)
            else Icon(toolIcon(t), null, Modifier.size(22.dp), tint = tint)
        }
    }
}

/**
 * One tool in a row of them: its icon over its name, an equal share of the row wide. As a [tab] it is one of the
 * sheet's tabs, the one that is [on] marked; otherwise a button.
 */
@Composable
fun RowScope.ToolCell(label: String, on: Boolean, tab: Boolean, onClick: () -> Unit, enabled: Boolean = true, icon: @Composable (androidx.compose.ui.graphics.Color) -> Unit) {
    val tint = (if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface).let { if (enabled) it else it.copy(alpha = 0.38f) }
    Column(
        Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
            .background(if (on) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
            .then(if (tab) Modifier.selectable(on, enabled = enabled, role = Role.Tab, onClick = onClick) else Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick))
            .heightIn(min = 52.dp).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
    ) {
        icon(tint)
        Text(label, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1, softWrap = false,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
fun ObjectSheet(s: AppState, side: Boolean = false) {
    val o = s.objects.firstOrNull { it.id == s.selectedId } ?: run { s.sheet = Sheet.None; return }
    val size = o.size()
    // The sheet stops short of half the screen so the model stays in view while it is worked on; a long tool scrolls.
    // Beside the model, with the phone on its side, it has the whole height, and a button to close it with.
    val cap = (LocalConfiguration.current.screenHeightDp * 0.47f).dp
    Column(if (side) Modifier.fillMaxSize().padding(top = 10.dp) else Modifier.fillMaxWidth().heightIn(max = cap)) {
        Row(Modifier.padding(start = 20.dp, end = if (side) 12.dp else 20.dp), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) {
            Text(o.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("%.1f × %.1f × %.1f mm".format(size[0], size[1], size[2]) + (if (o.scale in 0.9995f..1.0005f) "" else " · %.0f%%".format(o.scale * 100f)) +
                if (o.parts.size > 1) " · ${o.parts.size} parts" else "",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (s.isOutside(o)) Text("Doesn't fit the plate at this position or size", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
            if (side) Button(onClick = { s.commitPlate(); s.sheet = Sheet.None }, contentPadding = PaddingValues(horizontal = 18.dp)) { Text("Done", fontWeight = FontWeight.SemiBold) }
        }
        Spacer(Modifier.height(8.dp))
        Box(Modifier.padding(horizontal = 12.dp)) { ToolRow(s, o, s.objectTab) { s.objectTab = it } }
        HorizontalDivider(Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(top = 4.dp, bottom = 24.dp)) {
            when (s.objectTab) {
                ObjectTab.Move -> MoveTool(s, o)
                ObjectTab.Rotate -> RotateTool(s)
                ObjectTab.Scale -> ScaleTool(s, o)
                ObjectTab.Cut -> {
                    var apart by rememberSaveable { mutableStateOf(false) }
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                        listOf("Cut with a plane", "Take apart").forEachIndexed { i, label ->
                            SegmentedButton(selected = apart == (i == 1), onClick = { apart = i == 1 }, shape = SegmentedButtonDefaults.itemShape(i, 2), icon = {}) { Text(label, maxLines = 1) }
                        }
                    }
                    if (apart) TakeApart(s, o) else CutTool(s, o)
                }
                ObjectTab.Layers -> LayersTool(s, o)
                ObjectTab.Filament -> FilamentTool(s, o)
            }
        }
    }
}

// ---------------------------------------------------------------- move

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MoveTool(s: AppState, o: PlacedObject) {
    SectionLabel("Position on the plate")
    LabeledSlider("X", o.x, s.bed.originX..s.bed.originX + s.bed.w, "mm", onDone = { s.commitPlate() }) { v -> s.update(o.id) { it.copy(x = v) } }
    LabeledSlider("Y", o.y, s.bed.originY..s.bed.originY + s.bed.d, "mm", onDone = { s.commitPlate() }) { v -> s.update(o.id) { it.copy(y = v) } }
    TextButton(onClick = {
        s.update(o.id) { val f = it.footprint(); it.copy(x = it.x + s.bed.originX + s.bed.w / 2 - (f[0] + f[2]) / 2, y = it.y + s.bed.originY + s.bed.d / 2 - (f[1] + f[3]) / 2) }
        s.commitPlate()
    }) {
        Icon(Icons.Outlined.CenterFocusStrong, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Centre on plate")
    }
    Hint("On the plate, long-press a model and drag it to move it by hand.")
    // to another plate of the project: each plate is sliced and printed on its own
    SectionLabel("Plate")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        s.plates.forEachIndexed { i, _ ->
            FilterChip(i == s.plateAt, { if (i != s.plateAt) s.moveToPlate(o.id, i) }, label = { Text(s.plateName(i), maxLines = 1, overflow = TextOverflow.Ellipsis) })
        }
        AssistChip(onClick = { s.moveToPlate(o.id, -1) }, label = { Text("New plate") }, leadingIcon = { Icon(Icons.Filled.Add, null, Modifier.size(18.dp)) })
    }
    Hint(if (s.plates.size > 1) "Tap a plate to move this model there, or drag it on the plate and let go over another plate's tab."
         else "A project can have several plates, each sliced and printed on its own. New plate moves this model to one.")
}

// ---------------------------------------------------------------- rotate

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RotateTool(s: AppState) {
    var axis by remember { mutableStateOf('z') }
    var angle by remember { mutableStateOf("30") }
    val focus = LocalFocusManager.current
    TurnSteps(axis, { axis = it }) { s.rotateSelected(axis, it) }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        val deg = angle.trim().replace(',', '.').toFloatOrNull()?.takeIf { it > 0f && it <= 360f }
        OutlinedTextField(angle, { angle = it }, Modifier.width(132.dp), singleLine = true, label = { Text("Any angle") }, suffix = { Text("°") },
            isError = deg == null, shape = RoundedCornerShape(12.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }))
        Spacer(Modifier.width(8.dp))
        FilledTonalIconButton(enabled = deg != null, onClick = { deg?.let { s.rotateSelected(axis, it) } }, modifier = Modifier.size(48.dp)) { Icon(Icons.AutoMirrored.Outlined.RotateLeft, "Turn left by this angle") }
        Spacer(Modifier.width(4.dp))
        FilledTonalIconButton(enabled = deg != null, onClick = { deg?.let { s.rotateSelected(axis, -it) } }, modifier = Modifier.size(48.dp)) { Icon(Icons.AutoMirrored.Outlined.RotateRight, "Turn right by this angle") }
    }
    SectionLabel("Which way up")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = { s.sheet = Sheet.None; s.layFlatMode = true }, contentPadding = PaddingValues(horizontal = 14.dp)) {
            Icon(Icons.Outlined.VerticalAlignBottom, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Lay a face flat")
        }
        FilledTonalButton(onClick = { s.autoOrient() }, contentPadding = PaddingValues(horizontal = 14.dp)) {
            Icon(Icons.Outlined.AutoFixHigh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Auto-orient")
        }
    }
    TextButton(onClick = { s.resetRotation() }) {
        Icon(Icons.Outlined.Restore, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Back to how the file had it")
    }
}

/** Which of the plate's axes to turn around, and six steps to turn by: for a model, and for a shape made for one. */
@Composable
fun TurnSteps(axis: Char, onAxis: (Char) -> Unit, level: String = "Z spins it on the plate", onTurn: (Float) -> Unit) {
    SectionLabel("Turn around")
    Row(verticalAlignment = Alignment.CenterVertically) {
        SingleChoiceSegmentedButtonRow {
            listOf('x', 'y', 'z').forEachIndexed { i, a ->
                SegmentedButton(selected = axis == a, onClick = { onAxis(a) }, shape = SegmentedButtonDefaults.itemShape(i, 3)) { Text(a.uppercase()) }
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(if (axis == 'z') level else "${axis.uppercase()} tips it over", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.height(6.dp))
    // six steps in one row, each a full-height touch target even on a narrow phone
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(-90f, -45f, -15f, 15f, 45f, 90f).forEach { d ->
            val label = (if (d > 0) "+" else "−") + abs(d).toInt() + "°"
            OutlinedButton(onClick = { onTurn(d) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "Turn by $label" },
                shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(0.dp)) {
                Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
            }
        }
    }
}

// ---------------------------------------------------------------- scale

@Composable
private fun ScaleTool(s: AppState, o: PlacedObject) {
    var keep by remember { mutableStateOf(true) }
    val size = o.size()
    SectionLabel("Size")
    LabeledSlider("Scale", o.scale * 100f, 10f..400f, "%", onDone = { s.commitPlate() }) { v ->
        // every entry of the transform grows alike, so a model that was stretched keeps its proportions
        if (v >= 1f && v <= 10000f) s.setTransform(o.id, FloatArray(9) { o.xf[it] * (v / 100f / o.scale) })
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(50, 100, 150, 200).forEach { p ->
            AssistChip(onClick = { s.setTransform(o.id, FloatArray(9) { o.xf[it] * (p / 100f / o.scale) }); s.commitPlate() }, label = { Text("$p%") })
        }
    }
    SectionLabel("Exact size")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("X", "Y", "Z").forEachIndexed { a, label ->
            SizeField(label, size[a], Modifier.weight(1f)) { v ->
                val k = v / size[a]
                // along the plate's own axis, whichever way the model is turned
                s.transformSelected(if (keep) Mat3.scale(k, k, k) else Mat3.scale(if (a == 0) k else 1f, if (a == 1) k else 1f, if (a == 2) k else 1f))
            }
        }
    }
    Row(
        Modifier.fillMaxWidth().toggleable(keep, role = Role.Switch) { keep = it }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Keep proportions", style = MaterialTheme.typography.bodyMedium)
            Text(if (keep) "Changing one side resizes the whole model" else "Each side stretches on its own", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(keep, null)
    }
    SectionLabel("Mirror")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("X" to "left to right", "Y" to "front to back", "Z" to "top to bottom").forEachIndexed { a, (label, how) ->
            OutlinedButton(onClick = { s.transformSelected(Mat3.scale(if (a == 0) -1f else 1f, if (a == 1) -1f else 1f, if (a == 2) -1f else 1f)) },
                modifier = Modifier.semantics { contentDescription = "Mirror $how" }, contentPadding = PaddingValues(horizontal = 14.dp)) {
                Icon(Icons.Outlined.Flip, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(label)
            }
        }
    }
    if (o.mirrored) Hint("This model is mirrored.")
    TextButton(onClick = { s.resetScale() }) {
        Icon(Icons.Outlined.Restore, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Back to the size in the file")
    }
}

/** One side of the model in millimetres; applied when the keyboard is closed or the field is left. */
@Composable
private fun SizeField(label: String, value: Float, modifier: Modifier, onSet: (Float) -> Unit) {
    val shown = "%.2f".format(value)
    var text by remember(shown) { mutableStateOf(shown) }
    // Done and losing focus both end an edit, one right after the other: the resize is relative, so it must run once
    var applied by remember(shown) { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    fun commit() {
        if (text == applied) return
        val v = text.trim().replace(',', '.').toFloatOrNull()
        if (v == null || v < 0.1f || v > 100000f || value <= 0f) { text = shown; return }
        if (abs(v - value) > 0.004f) { applied = text; onSet(v) }
    }
    OutlinedTextField(text, { text = it }, modifier.onFocusChanged { if (!it.isFocused) commit() }, singleLine = true,
        label = { Text(label) }, suffix = { Text("mm", style = MaterialTheme.typography.labelSmall) }, shape = RoundedCornerShape(12.dp),
        textStyle = MaterialTheme.typography.bodyMedium,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }))
}

// ---------------------------------------------------------------- cut

@Composable
private fun CutTool(s: AppState, o: PlacedObject) {
    // where the cut goes is kept with the app's state: the tool is built anew when the phone is turned
    val pose = remember(o.id) { s.cutPose?.takeIf { it.of == o.id } ?: CutPose(o.id).also { s.cutPose = it } }
    var axis by pose::axis
    val size = o.size()
    val len = size[axis]
    var keepLow by pose::keepLow
    var keepHigh by pose::keepHigh
    var flip by pose::flip
    var tilt by pose::tilt
    var turn by pose::turn
    // the plane the 3D view draws through the model while this tool is open
    val at = (pose.at ?: (len / 2f)).coerceIn(0f, len)
    val cut = CutPlan(axis, at, near = tilt != 0f, tilt = tilt, turn = if (tilt == 0f) 0f else turn)
    LaunchedEffect(o.id, cut) { s.cutPlan = cut }
    DisposableEffect(Unit) { onDispose { s.cutPlan = null; if (s.sheet != Sheet.Object || s.objectTab != ObjectTab.Cut) s.cutPose = null } }
    val parts = when (axis) { 0 -> "left" to "right"; 1 -> "front" to "back"; else -> "bottom" to "top" }

    SectionLabel("Cut across")
    Row(verticalAlignment = Alignment.CenterVertically) {
        SingleChoiceSegmentedButtonRow {
            listOf(2 to "Z", 0 to "X", 1 to "Y").forEachIndexed { i, (a, label) ->
                SegmentedButton(selected = axis == a, onClick = { if (axis != a) { axis = a; pose.at = null; tilt = 0f; turn = 0f } }, shape = SegmentedButtonDefaults.itemShape(i, 3)) { Text(label) }
            }
        }
        Spacer(Modifier.width(12.dp))
        Text("Makes a ${parts.first} and a ${parts.second} part", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.height(4.dp))
    // a cut at the very edge leaves nothing on one side
    val edge = if (len > 1f) 0.2f else len * 0.1f
    LabeledSlider("At", at, edge..max(edge, len - edge), "mm") { pose.at = it.coerceIn(edge, max(edge, len - edge)) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        listOf("¼" to 0.25f, "½" to 0.5f, "¾" to 0.75f).forEach { (label, f) -> AssistChip(onClick = { pose.at = len * f }, label = { Text(label) }) }
        Text(when (axis) { 0 -> "from the left side"; 1 -> "from the front"; else -> "up from the plate" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    LabeledSlider("Tilt", tilt, -80f..80f, "°", step = 1f) { tilt = it.coerceIn(-85f, 85f) }
    if (tilt != 0f) {
        LabeledSlider("Turn", turn, -90f..90f, "°", step = 1f) { turn = it.coerceIn(-180f, 180f) }
        Hint("Tilt leans the cut about the middle of the model. Turn is the way it leans.")
    }
    SectionLabel("Keep")
    CheckRow("The ${parts.first} part", keepLow) { keepLow = it }
    CheckRow("The ${parts.second} part", keepHigh) { keepHigh = it }
    if (axis == 2 && keepHigh) CheckRow("Turn the top part over, cut face up", flip) { flip = it }
    Connectors(s, o, cut)
    Spacer(Modifier.height(8.dp))
    val plan = s.jointPlan
    val spots = s.jointSpots?.takeIf { plan != null && it.of == o.id && it.plan == plan && it.cut == cut }
    Button(onClick = { s.cutSelected(cut, keepLow, keepHigh, flip, spots) }, enabled = (keepLow || keepHigh) && (plan == null || spots != null && spots.fits.all { it }), modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 14.dp)) {
        Icon(Icons.Outlined.HorizontalSplit, null); Spacer(Modifier.width(8.dp)); Text("Cut", fontWeight = FontWeight.SemiBold)
    }
    if (!keepLow && !keepHigh) Hint("Keep at least one of the two parts.")
    else if (keepLow && keepHigh) Hint("The ${parts.first} part stays where it is; the ${parts.second} part is put down next to it" + (if (tilt != 0f && axis == 2 && !flip) ", standing on its cut face." else "."))
    if (o.painted) Hint("What is painted on this model stays on the pieces. The cut face itself is unpainted and prints with the filament of its part.")
    // the settings of the model and of its parts go to both pieces, and what goes by height as long as they stand as they did
    val leans = tilt != 0f && axis == 2 && keepHigh
    val drawn = o.layers?.byHand == true
    if (leans && (o.ranges.isNotEmpty() || drawn)) Hint("The top part will stand another way than it did, so it loses its " +
        listOfNotNull(if (o.ranges.isEmpty()) null else "height ranges", if (drawn) "layer heights drawn by hand" else null).joinToString(" and ") + ".")
    // its shapes go with the pieces they reach into
    if (o.extras.any { e -> e.kind == "part" && cut.sides(o, e.shape) == (true to true) }) Hint("The pieces come without the raised text or drawing the cut goes through.")
}

/** The connectors of a cut: what they are, how big, how many. Where they go is shown on the model, and changed on a drawing of the cut face. */
@Composable
private fun Connectors(s: AppState, o: PlacedObject, cut: CutPlan) {
    val plan = s.jointPlan
    LaunchedEffect(o.id, o.xf, o.sources, cut, plan) {
        if (plan == null) { s.jointSpots = null; return@LaunchedEffect }
        if (s.jointSpots?.let { it.of == o.id && it.cut == cut && it.plan == plan } == true) return@LaunchedEffect
        delay(120)   // a slider on the move
        s.findJoints(o, cut, plan)
    }
    // places chosen by hand belong to this cut face
    LaunchedEffect(o.id, o.xf, cut.axis, cut.tilt, cut.turn) { s.jointPlan?.let { if (it.own != null && s.jointSpots?.let { j -> j.of == o.id && j.cut.faces(cut) } != true) s.jointPlan = it.copy(own = null) } }
    SectionLabel("Connectors")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        (listOf<JointKind?>(null) + JointKind.entries).forEach { k ->
            FilterChip(selected = plan?.kind == k, onClick = {
                val single = k == JointKind.Dovetail
                s.jointPlan = when {
                    k == null -> null
                    plan?.kind == k -> plan
                    plan != null && !single && plan.kind != JointKind.Dovetail -> if (k == JointKind.Snaps) plan.copy(kind = k, size = max(4f, plan.size), depth = max(4f, plan.depth)) else plan.copy(kind = k)
                    else -> {
                        // something in proportion to the face and to the thinner of the two pieces
                        val size = o.size()
                        val wide = minOf(size[(cut.axis + 1) % 3], size[(cut.axis + 2) % 3])
                        val deep = minOf(cut.pos, size[cut.axis] - cut.pos)
                        if (single) (wide / 3).roundToInt().coerceIn(3, 40).let { JointPlan(k, it.toFloat(), minOf(it / 2, (deep / 3).roundToInt()).coerceIn(2, 15).toFloat(), count = 1, guess = true) }
                        else {
                            val least = if (k == JointKind.Snaps) 4 else 2
                            JointPlan(k, (wide / 5).roundToInt().coerceIn(least, 8).toFloat(), (deep / 3).roundToInt().coerceIn(least, 8).toFloat(), guess = true)
                        }
                    }
                }
            }, label = { Text(k?.label ?: "None") })
        }
    }
    if (plan == null) return
    fun set(p: JointPlan) { s.jointPlan = p.copy(guess = false) }
    Text(when (plan.kind) {
        JointKind.Pegs -> "Pegs on one part go into holes in the other."
        JointKind.Dowels -> "Both parts get holes. The dowels are put on the plate as models of their own."
        JointKind.Snaps -> "Split pegs on one part bend together and click into holes in the other."
        JointKind.Dovetail -> if (plan.count > 1) "Tongues on one part slide into slots in the other, from the side." else "A tongue on one part slides into a slot in the other, from the side."
    },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
    val tail = plan.kind == JointKind.Dovetail
    if (plan.kind == JointKind.Pegs || plan.kind == JointKind.Dowels) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        JointShape.entries.forEach { FilterChip(selected = plan.shape == it, onClick = { set(plan.copy(shape = it)) }, label = { Text(it.label) }) }
        if (plan.kind == JointKind.Pegs) FilterChip(selected = plan.taper, onClick = { set(plan.copy(taper = !plan.taper)) }, label = { Text("Tapered") })
    }
    val least = if (plan.kind == JointKind.Snaps) 4f else 2f
    LabeledSlider(if (tail) "Width" else "Size", plan.size, least..(if (tail) 60f else 30f), "mm", step = 0.5f) { set(plan.copy(size = it.coerceIn(if (plan.kind == JointKind.Snaps) 4f else 1f, if (tail) 300f else 100f))) }
    LabeledSlider("Depth", plan.depth, 2f..30f, "mm", step = 0.5f) { set(plan.copy(depth = it.coerceIn(1f, 100f))) }
    LabeledSlider("Gap", plan.gap, 0f..0.5f, "mm", step = 0.05f, format = { "%.2f".format(it) }) { set(plan.copy(gap = it.coerceIn(0f, 1f))) }
    val spots = s.jointSpots?.takeIf { it.of == o.id && it.cut.faces(cut) }
    val count = plan.own?.size ?: plan.count
    if (tail) LabeledSlider("Taper", abs(plan.narrow), 0f..10f, "°", step = 0.5f, format = { "%.1f".format(it) }) { set(plan.copy(narrow = it.coerceIn(0f, 30f) * if (plan.narrow < 0f) -1 else 1)) }
    if (tail) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Which way it slides", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (plan.shift != 0f) TextButton(onClick = { set(plan.copy(shift = 0f)) }) { Text("To the middle") }
        // four ways when it has a narrow end: every second quarter turn swaps the ends
        OutlinedButton(onClick = { set(plan.copy(across = !plan.across, shift = 0f, narrow = if (plan.across && plan.narrow != 0f) -plan.narrow else plan.narrow)) }) { Text("Turn") }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (tail) (if (count == 1) "1 dovetail" else "$count dovetails side by side") else if (count == 1) "1 connector" else "$count connectors", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (plan.own != null) TextButton(onClick = { set(plan.copy(own = null, count = plan.own.size.coerceIn(1, 12))) }) { Text("Place for me") }
        FilledTonalIconButton(onClick = { set(plan.copy(own = null, count = count - 1)) }, enabled = count > 1) { Icon(Icons.Outlined.Remove, if (tail) "One dovetail less" else "One connector less") }
        Spacer(Modifier.width(8.dp))
        FilledTonalIconButton(onClick = { set(plan.copy(own = null, count = count + 1)) }, enabled = count < 12) { Icon(Icons.Filled.Add, if (tail) "One dovetail more" else "One connector more") }
    }
    if (spots != null) CutFace(spots) { u, v, reach -> s.tapJoint(u, v, reach) }
    val bad = spots?.fits?.count { !it } ?: 0
    val warn = when {
        spots == null || spots.plan != plan || spots.cut != cut -> null
        tail && bad > 0 && count > 1 -> "There isn't enough material for $count of them like this. Make them narrower or less deep, or take one away."
        tail && bad > 0 -> "There isn't enough material for this dovetail here. Make it narrower or less deep, turn it, or move it."
        bad > 0 -> (if (bad == 1) "The connector in red doesn't" else "The $bad connectors in red don't") + " fit there. Tap to take away, or make them smaller."
        plan.own == null && spots.at.isEmpty() -> "There is no room for connectors like this here. Make them smaller or less deep, or move the cut."
        plan.own == null && spots.at.size < plan.count -> "There is only room for ${spots.at.size} like this."
        else -> null
    }
    if (spots == null || spots.plan != plan || spots.cut != cut) Hint("Looking for solid places on the cut face…")
    else if (warn != null) Text(warn, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 6.dp))
    else Hint(if (tail && plan.count > 1) "Tap the cut face to move the nearest dovetail there. The others go with it." else if (tail) "Tap the cut face to move the dovetail there." else "Tap the cut face to add a connector, or a connector to take it away.")
    if (plan.kind == JointKind.Snaps) Hint("Print a small test first: how firmly they hold depends on the material and on the gap.")
    if (tail && plan.narrow != 0f) Hint("They slide together from the wide end and wedge tight when they meet edge to edge. A smaller gap holds sooner.")
    if (tail && cut.axis == 2) Hint("The slot prints best with its opening up: turn the top part over.")
    if ((plan.kind == JointKind.Pegs || plan.kind == JointKind.Snaps) && (cut.axis != 2 || cut.tilt != 0f)) Hint("These pegs stick out ${if (cut.tilt == 0f) "sideways" else "at an angle"}. Turn that part before printing, or use dowels.")
}

/** The cut face seen square on, filling the width, with the connectors on it. [onTap] gets the place on the face and how far (mm) a finger reaches. */
@Composable
private fun CutFace(spots: JointSpots, onTap: (Float, Float, Float) -> Unit) {
    // the way it is looked at: from above, from the right, or from the front, so that up on the plate is up here
    val swap = spots.cut.axis == 1
    val h = if (swap) 1 else 0
    val box = remember(spots.face) {
        val b = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (ring in spots.face) for (i in 0 until ring.size / 2) {
            val x = ring[i * 2 + h]; val y = ring[i * 2 + 1 - h]
            b[0] = minOf(b[0], x); b[1] = minOf(b[1], y); b[2] = max(b[2], x); b[3] = max(b[3], y)
        }
        b
    }
    if (box[2] <= box[0] || box[3] <= box[1]) return
    val face = MaterialTheme.colorScheme.secondaryContainer
    val line = MaterialTheme.colorScheme.onSurfaceVariant
    val good = MaterialTheme.colorScheme.primary
    val bad = MaterialTheme.colorScheme.error
    val now by rememberUpdatedState(spots)
    val tap by rememberUpdatedState(onTap)
    fun scale(w: Float, height: Float, pad: Float) = minOf((w - 2 * pad) / (box[2] - box[0]), (height - 2 * pad) / (box[3] - box[1]))
    Canvas(
        Modifier.fillMaxWidth().height(200.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .semantics { contentDescription = if (spots.plan.kind == JointKind.Dovetail) (if (spots.at.size == 1) "The cut face with a dovetail" else "The cut face with ${spots.at.size} dovetails") else "The cut face with ${spots.at.size} connectors" }
            .pointerInput(box, swap) {
                detectTapGestures { p ->
                    val k = scale(size.width.toFloat(), size.height.toFloat(), 12.dp.toPx())
                    val x = (p.x - size.width / 2f) / k + (box[0] + box[2]) / 2; val y = (size.height / 2f - p.y) / k + (box[1] + box[3]) / 2
                    if (now.cut.axis == 1) tap(y, x, 16.dp.toPx() / k) else tap(x, y, 16.dp.toPx() / k)
                }
            }
    ) {
        val k = scale(size.width, size.height, 12.dp.toPx())
        fun at(x: Float, y: Float) = Offset(size.width / 2 + (x - (box[0] + box[2]) / 2) * k, size.height / 2 - (y - (box[1] + box[3]) / 2) * k)
        val path = Path().apply { fillType = PathFillType.EvenOdd }
        for (ring in spots.face) {
            for (i in 0 until ring.size / 2) at(ring[i * 2 + h], ring[i * 2 + 1 - h]).let { if (i == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) }
            path.close()
        }
        drawPath(path, face); drawPath(path, line, style = Stroke(1.5.dp.toPx()))
        spots.at.forEachIndexed { i, _ ->
            val ring = spots.outline(i)
            val peg = Path()
            for (n in 0 until ring.size / 2) at(ring[n * 2 + h], ring[n * 2 + 1 - h]).let { if (n == 0) peg.moveTo(it.x, it.y) else peg.lineTo(it.x, it.y) }
            peg.close()
            val c = if (spots.fits.getOrElse(i) { true }) good else bad
            drawPath(peg, c.copy(alpha = 0.55f)); drawPath(peg, c, style = Stroke(2.dp.toPx()))
        }
    }
}

/** Pieces that came in one file, separated: as models of their own, or as parts that stay together. */
@Composable
private fun TakeApart(s: AppState, o: PlacedObject) {
    SectionLabel("Separate its pieces")
    Text(if (o.parts.size > 1) "Its ${o.parts.size} parts become models of their own, or every loose piece in it becomes a part." else "For a file with several loose pieces in it, or an assembly.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = { s.splitSelected(true) }, Modifier.weight(1f), contentPadding = PaddingValues(vertical = 12.dp, horizontal = 8.dp)) { Text("Into models") }
        FilledTonalButton(onClick = { s.splitSelected(false) }, Modifier.weight(1f), contentPadding = PaddingValues(vertical = 12.dp, horizontal = 8.dp)) { Text("Into parts") }
    }
    Hint("Models can be moved and printed separately. Parts stay together as one model, each with a filament of its own if you like.")
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = onChange).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null)
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

// ---------------------------------------------------------------- variable layer height

/** What the engine answered for a recipe: the profile as z, height pairs and what it adds up to. */
private class LayerPlan(val profile: FloatArray, val layers: Int, val plainLayers: Int, val firstH: Float, val minH: Float, val maxH: Float, val plainH: Float, val height: Float)

@Composable
private fun LayersTool(s: AppState, o: PlacedObject) {
    val saved = o.layers
    // switched off by a slip and on again, it is as it was: a drawing isn't lost to one tap
    var before by remember(o.id) { mutableStateOf<LayerRecipe?>(null) }
    Row(
        Modifier.fillMaxWidth().toggleable(saved != null, role = Role.Switch) { if (!it) before = saved; s.setLayers(o.id, if (it) before ?: LayerRecipe() else null) }.heightIn(min = 56.dp).padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Variable layer height", style = MaterialTheme.typography.bodyLarge)
            // by hand the room goes to the graph
            if (saved?.byHand != true) Text("Thin layers where detail counts, thick ones where it doesn't", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(saved != null, null)
    }
    if (saved == null) {
        Hint("Off: every layer of this model has the layer height of the process.")
        return
    }
    // sliders move a local copy; the plate is told when the finger lifts
    var recipe by remember(o.id, saved) { mutableStateOf(saved) }
    var plan by remember(o.id) { mutableStateOf<LayerPlan?>(null) }
    var problem by remember(o.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(o.id, recipe, o.xf, s.processPreset) {
        delay(120) // while a slider is moving, only the value it stops on is worked out
        val r = runCatching { s.layerProfile(o, recipe) }.getOrNull()
        if (r == null || !r.optBoolean("ok")) { problem = r?.optString("error")?.ifEmpty { null } ?: "Couldn't work out the layers"; return@LaunchedEffect }
        val a = r.getJSONArray("profile")
        plan = LayerPlan(FloatArray(a.length()) { a.getDouble(it).toFloat() }, r.optInt("layers"), r.optInt("plainLayers"), r.optDouble("firstHeight", 0.0).toFloat(),
            r.optDouble("minHeight", 0.0).toFloat(), r.optDouble("maxHeight", 0.0).toFloat(), r.optDouble("layerHeight", 0.0).toFloat(), r.optDouble("height", 0.0).toFloat())
        problem = null
    }
    val p = plan
    fun change(to: LayerRecipe) { recipe = to; s.setLayers(o.id, to) }
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        listOf("From the shape", "By hand").forEachIndexed { i, label ->
            // drawing starts from what is there, or goes on where it was left
            SegmentedButton(selected = recipe.byHand == (i == 1), onClick = {
                if (recipe.byHand != (i == 1)) change(if (i == 0) recipe.copy(byHand = false) else recipe.copy(byHand = true, hand = recipe.hand ?: p?.profile))
            }, shape = SegmentedButtonDefaults.itemShape(i, 2), icon = {}) { Text(label, maxLines = 1) }
        }
    }
    if (recipe.byHand && p != null) HandLayers(s, o, recipe, p) { change(it) }
    else if (p != null) {
        LayerGraph(p, Modifier.fillMaxWidth().height(132.dp).padding(top = 8.dp))
        LayerCount(p)
    } else if (problem == null) Box(Modifier.fillMaxWidth().height(132.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp) }
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }

    if (!recipe.byHand) RecipeControls(recipe, { recipe = it }) { s.setLayers(o.id, recipe) }
    LayerLimits(s)
}

/** How many layers that makes, against the even ones of the process. */
@Composable
private fun LayerCount(p: LayerPlan) {
    val diff = p.layers - p.plainLayers; val plain = "at a fixed %.2f mm".format(p.plainH)
    Text("${p.layers} layers, " + when { diff > 0 -> "$diff more than $plain"; diff < 0 -> "${-diff} fewer than $plain"; else -> "the same as $plain" },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
}

/**
 * Layer heights drawn with a finger on their graph. A tap only picks a height on the model (the 3D view shows it as a
 * plane through it), a drag draws; the two sliders do the same with numbers, for a place or a layer height to the hundredth.
 */
@Composable
private fun HandLayers(s: AppState, o: PlacedObject, recipe: LayerRecipe, p: LayerPlan, onChange: (LayerRecipe) -> Unit) {
    val top = p.height
    if (top <= 0f || p.maxH - p.minH < 0.005f) { Hint("This printer has a single layer height to offer: there is nothing to draw."); return }
    // what is on screen, ahead of what is saved while a finger is down
    var grid by remember(o.id, recipe.hand, top) { mutableStateOf(LayerCurve.grid(recipe.hand ?: p.profile, top)) }
    val now by rememberUpdatedState(recipe)
    val undo = remember(o.id) { mutableStateListOf<FloatArray?>() }
    var stroke by remember(o.id) { mutableStateOf<LayerStroke?>(null) }
    var spot by remember(o.id) { mutableFloatStateOf(top / 2) }
    var reach by remember(o.id) { mutableFloatStateOf((top / 10).coerceIn(1f, 20f)) }
    val at = spot.coerceIn(0f, top)
    fun save(g: FloatArray) { undo.add(now.hand); onChange(now.copy(byHand = true, hand = LayerCurve.packed(g, top))) }
    fun draw(z: Float, h: Float) {
        val k = stroke ?: LayerStroke(grid, top, reach, p.minH, p.maxH).also { stroke = it }
        grid = k.to(z, h); spot = z
    }
    fun lift() { if (stroke != null) { stroke = null; save(grid) } }

    LaunchedEffect(o.id, at) { s.cutPlan = CutPlan(2, at, near = true) }
    DisposableEffect(Unit) { onDispose { s.cutPlan = null } }

    val low = max(0f, p.minH - (p.maxH - p.minH) * 0.12f); val high = p.maxH + (p.maxH - p.minH) * 0.12f
    val current by rememberUpdatedState(::draw); val done by rememberUpdatedState(::lift)
    // the graph is what this is about: it comes into view by itself, with its buttons
    val seen = remember { BringIntoViewRequester() }
    LaunchedEffect(Unit) { delay(80); seen.bringIntoView() }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(seen)) {
        Text("%.1f mm up: layers of %.2f mm".format(at, LayerCurve.on(grid, at, top)), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 10.dp))
        LayerGraph(p, Modifier.fillMaxWidth().height(138.dp).padding(top = 6.dp), LayerCurve.pairs(grid, top), low, high, at, Modifier.pointerInput(o.id, top, low, high) {
            awaitEachGesture {
                fun z(x: Float) = (x / size.width).coerceIn(0f, 1f) * top
                // to the hundredth of a millimetre, which is as fine as a printer moves
                fun h(y: Float) = ((low + (1 - y / size.height) * (high - low)) * 100).roundToInt() / 100f
                // from the first touch on it is the graph's: the sheet must not scroll or close under a finger that draws
                val down = awaitFirstDown(requireUnconsumed = false); down.consume()
                spot = z(down.position.x)
                var drawing = false
                while (true) {
                    val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (!c.pressed) { c.consume(); break }
                    if (!drawing && (c.position - down.position).getDistance() > viewConfiguration.touchSlop) { drawing = true; current(z(down.position.x), h(down.position.y)) }
                    if (drawing) current(z(c.position.x), h(c.position.y))
                    c.consume()
                }
                if (drawing) done()
            }
        })
        LayerCount(p)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { val was = undo.removeAt(undo.size - 1); onChange(now.copy(hand = was)) }, enabled = undo.isNotEmpty()) { Text("Undo") }
            TextButton(onClick = { save(LayerCurve.smooth(grid, top, reach)) }) { Text("Smooth") }
            TextButton(onClick = { save(FloatArray(grid.size) { p.plainH.coerceIn(p.minH, p.maxH) }) }) { Text("Make even") }
        }
    }
    LabeledSlider("At", at, 0f..top, "mm") { spot = it.coerceIn(0f, top) }
    LabeledSlider("Layer", LayerCurve.on(grid, at, top), p.minH..p.maxH, "mm", onDone = { lift() }, step = 0.01f, format = { "%.2f".format(it) }) { draw(at, it) }
    LabeledSlider("Reach", reach, 0.5f..max(1f, min(top / 2, 50f)), "mm") { reach = it.coerceIn(0.2f, top) }
    Hint("Drag on the graph to draw: up for thicker layers, down for finer ones. Tap it to pick a height, which shows on the model. Reach is how far a change fades out above and below." +
        (if (p.firstH > 0f) " The first layer keeps its own height." else "") + (if (o.ranges.any { "layer_height" in it.settings }) " The layer heights of this model's height ranges wait until this is off." else ""))
}

@Composable
private fun RecipeControls(recipe: LayerRecipe, onMove: (LayerRecipe) -> Unit, onDone: () -> Unit) {
    fun set(r: LayerRecipe) { onMove(r); onDone() }
    SectionLabel("Detail")
    Slider(recipe.quality, { onMove(recipe.copy(quality = it)) }, Modifier.semantics { contentDescription = "Detail, from finer to faster" },
        valueRange = 0f..1f, onValueChangeFinished = onDone)
    Row {
        Text("Finer", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Faster", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Row(
        Modifier.fillMaxWidth().toggleable(recipe.smooth, role = Role.Switch) { set(recipe.copy(smooth = it)) }.heightIn(min = 48.dp).padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Smooth the changes", style = MaterialTheme.typography.bodyMedium)
            Text("Layer height shifts gradually instead of in steps", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(recipe.smooth, null)
    }
    if (recipe.smooth) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Reach", Modifier.width(56.dp), style = MaterialTheme.typography.labelLarge)
            Slider(recipe.radius.toFloat(), { onMove(recipe.copy(radius = it.roundToInt().coerceIn(1, 10))) }, Modifier.weight(1f).semantics { contentDescription = "How far the smoothing reaches" },
                valueRange = 1f..10f, steps = 8, onValueChangeFinished = onDone)
            Text("${recipe.radius}", Modifier.width(32.dp).padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium)
        }
        CheckRow("Never thicken the thinnest layers", recipe.keepMin) { set(recipe.copy(keepMin = it)) }
    }
}

/** What Orca can't do together with layers of different heights, said here and not only at slicing. */
@Composable
private fun LayerLimits(s: AppState) {
    // Orca refuses variable layers next to organic tree supports, its default kind of tree: say so here, not at slicing
    var organic by remember { mutableStateOf(false) }
    val edits = s.overrides["print"]!!
    LaunchedEffect(s.processPreset, s.presetRev, edits["enable_support"], edits["support_type"], edits["support_style"]) {
        val p = runCatching { s.presetOptions("print") }.getOrNull() ?: return@LaunchedEffect
        fun value(key: String) = edits[key] ?: p.optString(key)
        organic = value("enable_support") == "1" && value("support_type").startsWith("tree") && value("support_style").let { it == "organic" || it == "default" }
    }
    if (organic) Column {
        Text("Orca can't slice variable layers together with organic tree supports, which are on for this print.", color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        TextButton(onClick = { s.commitPlate(); s.processPage = "supports"; s.sheet = Sheet.Process }) { Text("Supports settings") }
    }
    if (s.tower != null && s.objects.size > 1) Hint("This plate prints a prime tower, and Orca then needs every model on it to have the very same layers, which only copies of one model get. Slice this model on a plate of its own, or switch the prime tower off under Multi-material.")
}

/** Layer height along the height of the model: bottom at the left, top at the right, the fixed layer height dashed. */
@Composable
private fun LayerGraph(
    p: LayerPlan, modifier: Modifier, profile: FloatArray = p.profile, low: Float = 0f, high: Float = max(p.maxH, p.plainH) * 1.08f, mark: Float? = null, touch: Modifier = Modifier,
) {
    val line = MaterialTheme.colorScheme.primary
    val fill = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
    val grid = MaterialTheme.colorScheme.outlineVariant
    val ref = MaterialTheme.colorScheme.onSurfaceVariant
    val top = high; val marked = MaterialTheme.colorScheme.onSurface
    Column(modifier.semantics { contentDescription = "Layer height from %.2f to %.2f millimetres along the model's %.0f millimetres of height".format(profile.minHeight(), profile.maxHeight(), p.height) }) {
        Row(Modifier.weight(1f)) {
            Column(Modifier.width(40.dp).fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
                Text("%.2f".format(top), style = MaterialTheme.typography.labelSmall, color = ref)
                Text("mm", style = MaterialTheme.typography.labelSmall, color = ref)
                Text(if (low > 0f) "%.2f".format(low) else "0", style = MaterialTheme.typography.labelSmall, color = ref)
            }
            Canvas(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).then(touch)) {
                val w = size.width; val h = size.height
                if (p.height <= 0f || top <= 0f || profile.size < 4) return@Canvas
                fun x(z: Float) = (z / p.height).coerceIn(0f, 1f) * w
                fun y(v: Float) = h - ((v - low) / (top - low)).coerceIn(0f, 1f) * h
                for (f in listOf(0.25f, 0.5f, 0.75f)) drawLine(grid, Offset(0f, h * f), Offset(w, h * f), 1f)
                val curve = Path(); val area = Path()
                area.moveTo(x(profile[0]), h)
                var i = 0
                while (i + 1 < profile.size) {
                    val px = x(profile[i]); val py = y(profile[i + 1])
                    if (i == 0) curve.moveTo(px, py) else curve.lineTo(px, py)
                    area.lineTo(px, py)
                    i += 2
                }
                area.lineTo(x(profile[profile.size - 2]), h); area.close()
                drawPath(area, fill)
                drawPath(curve, line, style = Stroke(width = 2.dp.toPx()))
                // what the process would use everywhere
                drawLine(ref, Offset(0f, y(p.plainH)), Offset(w, y(p.plainH)), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)))
                if (mark != null) {
                    drawLine(marked, Offset(x(mark), 0f), Offset(x(mark), h), 1.5.dp.toPx())
                    drawCircle(marked, 5.dp.toPx(), Offset(x(mark), y(LayerCurve.at(profile, mark))))
                }
            }
        }
        Row(Modifier.padding(start = 40.dp, top = 2.dp)) {
            Text("Bottom", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = ref)
            Text("Top · %.1f mm".format(p.height), style = MaterialTheme.typography.labelSmall, color = ref)
        }
    }
}

private fun FloatArray.minHeight(): Float { var m = Float.MAX_VALUE; var i = 1; while (i < size) { if (this[i] < m) m = this[i]; i += 2 }; return if (m == Float.MAX_VALUE) 0f else m }
private fun FloatArray.maxHeight(): Float { var m = 0f; var i = 1; while (i < size) { if (this[i] > m) m = this[i]; i += 2 }; return m }

// ---------------------------------------------------------------- filament

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilamentTool(s: AppState, o: PlacedObject) {
    // nothing stays lit up in the 3D view once the tool is left or another model is picked
    DisposableEffect(o.id) { onDispose { s.focusPart = null; s.focusPaint = null } }
    val partPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) s.importPart(uri) }

    SectionLabel(if (o.multi) "The model prints with" else if (s.slots.size > 1) "Print this model with" else "Filament")
    s.slots.forEachIndexed { i, f ->
        val on = o.filament == i
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).selectable(on, role = Role.RadioButton) { s.setFilament(o.id, i) }.heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(on, null, Modifier.padding(horizontal = 8.dp))
            SlotDot(i, f.color, 28.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(slotName(s, i), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val users = s.slotUsers(i)
                // no model prints with it, yet a setting may send supports, the tower or a kind of line to it
                Text(when { users == 0 && i in s.settingSlots -> "Supports or features"; users == 0 -> "Not used on this plate"; users == 1 -> "1 model"; else -> "$users models" },
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (s.slots.size == 1) Hint(if (o.multi) "One filament is loaded. Add another to print the parts of this model in different colours or materials."
        else "One filament is loaded. Add another to print this model in a second colour or material.")

    if (o.parts.size > 1) {
        SectionLabel("Its ${o.parts.size} parts")
        o.parts.forEachIndexed { i, part ->
            val own = o.partSlot(i).takeIf { it in s.slots.indices }
            SlotChoiceRow(
                s, title = part.name, slot = own ?: o.filament,
                note = if (own == null) "The model's filament" else slotName(s, own),
                fallback = "The model's filament", fallbackSlot = o.filament, chosen = own,
                onOpen = { open -> s.focusPaint = null; s.focusPart = if (open) i else null },
            ) { s.setPartSlot(o.id, i, it ?: -1) }
        }
    }
    if (o.paints.isNotEmpty()) {
        SectionLabel(if (o.paints.size == 1) "The colour painted on it" else "The ${o.paints.size} colours painted on it")
        o.paints.forEachIndexed { i, k ->
            val own = o.paintSlot(i).takeIf { it in s.slots.indices }
            SlotChoiceRow(
                s, title = "Painted colour $k", slot = own,
                note = if (own == null) "Not used: prints like the rest of its part" else slotName(s, own),
                fallback = "Don't use this colour", fallbackSlot = null, chosen = own,
                onOpen = { open -> s.focusPart = null; s.focusPaint = if (open) k else null },
            ) { s.setPaintSlot(o.id, i, it ?: -1) }
        }
        Hint("Each colour painted on the model prints with the filament chosen here.")
    }
    // painting needs a second filament to show; with one loaded, the hint above already says to add another
    if (s.slots.size > 1) TextButton(onClick = { s.startPaint(o.id, PaintKind.Colour) }) {
        Icon(Icons.Outlined.Brush, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (o.paints.isEmpty()) "Paint colours on it" else "Change what is painted")
    }

    Spacer(Modifier.height(4.dp))
    // wraps on a narrow phone instead of running off its edge
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (s.slots.size < AppState.MAX_SLOTS) FilledTonalButton(onClick = { s.addSlot(); if (!o.multi) s.setFilament(o.id, s.slots.size - 1) }, contentPadding = PaddingValues(horizontal = 14.dp)) {
            Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (o.multi) "Add a filament" else "Add a filament for it")
        }
        TextButton(onClick = { s.commitPlate(); s.activeSlot = o.filament.coerceIn(0, s.slots.size - 1); s.sheet = Sheet.Filament }) {
            Icon(Icons.Outlined.Tune, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Colours and materials")
        }
    }
    TextButton(onClick = { partPicker.launch(arrayOf("*/*")) }) {
        Icon(Icons.Outlined.AddBox, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add a part from a file")
    }
    Hint(if (o.parts.size > 1) "A file added here becomes one more part of this model, placed where the file itself puts it."
        else "For a design exported in pieces, one file per colour: add the other files here. They become parts of this model, each with its own filament, placed where the files themselves put them.")
}

/**
 * One thing on a model that takes a filament of its own: a part, or a colour painted on it. The row says which
 * filament it has; tapping it lists the loaded filaments, and while that list is open the thing is lit up in the 3D
 * view ([onOpen]), so it can be told which part or which colour the row is about. [chosen] is the slot picked for
 * it, null while it goes with [fallback]; [slot] is the one it actually prints with, if any.
 */
@Composable
private fun SlotChoiceRow(
    s: AppState, title: String, slot: Int?, note: String, fallback: String, fallbackSlot: Int?, chosen: Int?,
    onOpen: (Boolean) -> Unit, onPick: (Int?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    fun show(on: Boolean) { open = on; onOpen(on) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.DropdownList, onClickLabel = "Choose the filament") { show(true) }
            .heightIn(min = 52.dp).padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 8.dp)) {
                if (slot != null && slot in s.slots.indices) SlotDot(slot, s.slots[slot].color, 28.dp)
                else Icon(Icons.Outlined.Block, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(Icons.Filled.ArrowDropDown, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DropdownMenu(open, onDismissRequest = { show(false) }) {
                @Composable fun mark(on: Boolean) { if (on) Icon(Icons.Filled.Check, "Chosen", Modifier.size(20.dp)) else Spacer(Modifier.size(20.dp)) }
                DropdownMenuItem(
                    text = { Text(fallback) },
                    leadingIcon = {
                        if (fallbackSlot != null && fallbackSlot in s.slots.indices) SlotDot(fallbackSlot, s.slots[fallbackSlot].color, 24.dp)
                        else Icon(Icons.Outlined.Block, null, Modifier.size(24.dp))
                    },
                    trailingIcon = { mark(chosen == null) },
                    onClick = { show(false); onPick(null) },
                )
                HorizontalDivider()
                s.slots.forEachIndexed { i, f ->
                    DropdownMenuItem(
                        text = { Text(slotName(s, i), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = { SlotDot(i, f.color, 24.dp) },
                        trailingIcon = { mark(chosen == i) },
                        onClick = { show(false); onPick(i) },
                    )
                }
            }
        }
    }
}

@Composable
fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 6.dp))
}
