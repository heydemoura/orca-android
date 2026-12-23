package app.orcamobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Brush
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Height
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.FormatColorFill
import androidx.compose.material.icons.outlined.FormatColorReset
import androidx.compose.material.icons.outlined.Foundation
import androidx.compose.material.icons.outlined._3dRotation
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.PaintKind
import app.orcamobile.PaintSession
import app.orcamobile.PaintTool
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The paint screen: what lies over the 3D view while a model is painted. The model is alone on the plate; a finger
 * on it paints, a finger beside it turns the view. Nothing reaches the plate until Done.
 */
@Composable
fun PaintOverlay(s: AppState, p: PaintSession) {
    val o = s.objects.firstOrNull { it.id == p.objectId }
    var confirmLeave by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var gaps by remember { mutableStateOf(false) }
    val top = o?.size()?.get(2) ?: 0f
    fun leave() { if (p.changed) confirmLeave = true else s.finishPaint(false) }
    BackHandler { leave() }

    // while a height is typed only what belongs to it stays above the keyboard, so the model can still be seen
    var screen by remember { mutableStateOf(0) }
    var panel by remember { mutableStateOf(0) }
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Box(Modifier.fillMaxSize().onSizeChanged { screen = it.height; if (panel > 0) p.cover = panel / it.height.toFloat() }) {
        val side = sideways()
        if (side) SideEffect { p.cover = 0f }
        val head: @Composable (Modifier) -> Unit = { m -> Row(
            m.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { leave() }) { Icon(Icons.Filled.Close, "Stop painting") }
            // beside the view there is no room for the name; the model itself is in sight
            if (side) Spacer(Modifier.weight(1f)) else Column(Modifier.weight(1f)) {
                Text("Paint", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(o?.name ?: "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { s.paintEdit("undo") }, enabled = p.undo > 0) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo") }
            IconButton(onClick = { s.paintEdit("redo") }, enabled = p.redo > 0) { Icon(Icons.AutoMirrored.Filled.Redo, "Redo") }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    if (p.kind == PaintKind.Supports && p.mark != 0) DropdownMenuItem(
                        text = { Text(if (p.mark == 1) "Support every overhang" else "Block supports on every overhang") },
                        leadingIcon = { Icon(Icons.Outlined.Foundation, null) },
                        onClick = { menu = false; s.paintOverhangs(OVERHANG_ANGLE) })
                    DropdownMenuItem(
                        text = { Text(if (p.section == null) "Look inside" else "Close the model") },
                        leadingIcon = { Icon(Icons.Outlined.ContentCut, null) },
                        onClick = { menu = false; s.paintLookInside(p.section == null) })
                    DropdownMenuItem(
                        text = { Text("Fill small gaps") },
                        leadingIcon = { Icon(Icons.Outlined.AutoFixHigh, null) },
                        enabled = p.has.getOrElse(p.kind.ordinal) { false },
                        onClick = { menu = false; gaps = true })
                    DropdownMenuItem(
                        text = { Text(when (p.kind) { PaintKind.Colour -> "Remove all painted colours"; PaintKind.Supports -> "Remove all painted supports"
                            PaintKind.Seam -> "Remove the painted seam"; PaintKind.Fuzzy -> "Remove all painted fuzzy skin" }) },
                        leadingIcon = { Icon(Icons.Outlined.DeleteSweep, null) },
                        enabled = p.has.getOrElse(p.kind.ordinal) { false },
                        onClick = { menu = false; s.paintEdit("clear") })
                }
            }
            Button(onClick = { s.finishPaint(true) }, contentPadding = PaddingValues(horizontal = 18.dp)) { Text("Done", fontWeight = FontWeight.SemiBold) }
        } }
        val controls: @Composable ColumnScope.() -> Unit = {
                if (!typing) KindTabs(s, p)
                if (!typing) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (!typing) Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 60.dp), contentAlignment = Alignment.CenterStart) { Marks(s, p) }
                if (!typing) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
                        PaintTool.entries.forEachIndexed { i, t ->
                            SegmentedButton(selected = p.tool == t, onClick = { p.tool = t }, shape = SegmentedButtonDefaults.itemShape(i, PaintTool.entries.size),
                                icon = { Icon(when (t) { PaintTool.Brush -> Icons.Outlined.Brush; PaintTool.Fill -> Icons.Outlined.FormatColorFill; PaintTool.Height -> Icons.Outlined.Height }, null, Modifier.size(18.dp)) }) { Text(t.label, maxLines = 1, softWrap = false) }
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    FilledTonalIconToggleButton(checked = p.moveView, onCheckedChange = { p.moveView = it }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Outlined._3dRotation, if (p.moveView) "One finger turns the view: tap to paint again" else "Turn the view with one finger")
                    }
                }
                if (p.tool == PaintTool.Height) Band(s, p, top)
                else Row(Modifier.padding(start = 16.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (p.tool == PaintTool.Brush) {
                        Text("Size", Modifier.width(44.dp), style = MaterialTheme.typography.labelLarge)
                        Slider(p.radius, { p.radius = (it * 10f).roundToInt() / 10f }, Modifier.weight(1f).semantics { contentDescription = "Brush size" }, valueRange = 0.5f..8f)
                        Text("%.1f mm".format(p.radius * 2f), Modifier.width(64.dp), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End, maxLines = 1)
                        Spacer(Modifier.width(8.dp))
                        FilterChip(p.flat, { p.flat = !p.flat }, label = { Text("Flat") })
                    } else {
                        Text("Reach", Modifier.width(44.dp), style = MaterialTheme.typography.labelLarge)
                        Slider(p.angle, { p.angle = (it / 5f).roundToInt() * 5f }, Modifier.weight(1f).semantics { contentDescription = "How sharp an edge stops the fill" }, valueRange = 5f..90f, steps = 16)
                        Text(if (p.angle >= 89.5f) "All" else "${p.angle.roundToInt()}°", Modifier.width(64.dp), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End, maxLines = 1)
                    }
                }
                p.section?.takeIf { !typing }?.let { c ->
                    Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Cut", Modifier.width(44.dp), style = MaterialTheme.typography.labelLarge)
                        Slider(c.depth, { p.section = c.copy(depth = it) }, Modifier.weight(1f).semantics { contentDescription = "How deep the model is cut open" }, valueRange = 0f..1f)
                        IconButton(onClick = { s.paintLookInside(true) }) { Icon(Icons.Outlined.CenterFocusStrong, "Cut across the way I look at it now") }
                        IconButton(onClick = { s.paintLookInside(false) }) { Icon(Icons.Filled.Close, "Close the model") }
                    }
                }
                if (!typing) Text(
                    when {
                        p.moveView -> "Painting is paused: one finger turns the view now."
                        p.kind == PaintKind.Colour && s.slots.size < 2 -> "One filament is loaded. Add another with + to paint in a second colour."
                        p.tool == PaintTool.Fill && p.angle >= 89.5f -> "Tap an area: the fill spreads over everything joined to it."
                        p.tool == PaintTool.Fill -> "Tap an area: the fill spreads until an edge sharper than ${p.angle.roundToInt()}°."
                        p.tool == PaintTool.Height -> "Drag on the model to move the striped band, then tap ${if (p.mark == 0) "Erase" else "Paint"}."
                        p.flat -> "Drag on the model to paint only what faces you. Round an edge, turn the view."
                        else -> "Drag on the model to paint. Beside it, one finger turns the view; two fingers move and zoom."
                    },
                    Modifier.padding(horizontal = 16.dp).heightIn(min = 32.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (side) 3 else 2
                )
        }
        if (side) SidePanel {
            head(Modifier)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 4.dp, bottom = 8.dp), content = controls)
        } else {
            TopScrim()
            head(Modifier.windowInsetsPadding(WindowInsets.statusBars))
            Surface(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { panel = it.height; if (screen > 0) p.cover = it.height / screen.toFloat() },
                color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 3.dp
            ) {
                Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)).padding(top = 4.dp, bottom = 8.dp), content = controls)
            }
        }
    }

    if (gaps) GapsDialog({ gaps = false }) { gaps = false; s.paintGaps(it) }
    if (confirmLeave) AlertDialog(
        onDismissRequest = { confirmLeave = false },
        title = { Text("Leave without keeping the paint?") },
        text = { Text("The model goes back to how it was before you started painting.") },
        confirmButton = { TextButton(onClick = { confirmLeave = false; s.finishPaint(false) }) { Text("Discard") } },
        dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Keep painting") } },
    )
}

/** The height tool: a band all the way round the model, by its two ends on a slider or typed in, and the button that paints it. */
@Composable
private fun Band(s: AppState, p: PaintSession, top: Float) {
    fun snap(v: Float) = if (v > top - 0.05f) top else (v * 10f).roundToInt() / 10f
    Column(Modifier.padding(horizontal = 16.dp)) {
        RangeSlider(p.from.coerceIn(0f, top)..p.to.coerceIn(p.from.coerceIn(0f, top), top), { r -> p.from = snap(r.start); p.to = snap(r.endInclusive) },
            Modifier.semantics { contentDescription = "Heights to paint between" }, valueRange = 0f..max(top, 0.1f))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // an end typed beyond the other one takes it along: the band stays as high as it was
            HeightField("From", p.from, Modifier.weight(1f)) { v -> val h = p.to - p.from; p.from = v.coerceIn(0f, top); if (p.to <= p.from) p.to = min(top, p.from + h) }
            HeightField("To", p.to, Modifier.weight(1f)) { v -> val h = p.to - p.from; p.to = v.coerceIn(0f, top); if (p.from >= p.to) p.from = max(0f, p.to - h) }
            // a height still being typed is taken when the field is left, and the tap on the button leaves it
            val focus = LocalFocusManager.current
            FilledTonalButton(onClick = { focus.clearFocus(); s.paintBand() }, enabled = p.to > p.from, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (p.mark == 0) "Erase" else "Paint") }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** A height in millimetres above the plate; applied when the keyboard is closed or the field is left. */
@Composable
private fun HeightField(label: String, value: Float, modifier: Modifier, onSet: (Float) -> Unit) {
    val shown = "%.2f".format(value).let { if (it.endsWith("0")) it.dropLast(1) else it }
    var text by remember(shown) { mutableStateOf(shown) }
    val focus = LocalFocusManager.current
    fun commit() {
        if (text == shown) return
        val v = text.trim().replace(',', '.').toFloatOrNull()
        text = shown
        if (v != null && v >= 0f) onSet(v)
    }
    OutlinedTextField(text, { text = it }, modifier.onFocusChanged { if (!it.isFocused) commit() }, singleLine = true,
        label = { Text(label) }, suffix = { Text("mm", style = MaterialTheme.typography.labelSmall) }, shape = RoundedCornerShape(12.dp),
        textStyle = MaterialTheme.typography.bodyMedium,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }))
}

/** How small a gap has to be to be filled, before it is. */
@Composable
private fun GapsDialog(onDismiss: () -> Unit, onFill: (Float) -> Unit) {
    var area by remember { mutableStateOf(1f) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Fill small gaps") },
        text = {
            Column {
                Text("Specks and holes in the paint take the colour of what is around them.")
                Spacer(Modifier.height(16.dp))
                Text("Smaller than %.1f mm²".format(area), style = MaterialTheme.typography.labelLarge)
                Slider(area, { area = (it * 5f).roundToInt() / 5f }, Modifier.semantics { contentDescription = "Largest gap to fill" }, valueRange = 0.2f..5f)
            }
        },
        confirmButton = { TextButton(onClick = { onFill(area) }) { Text("Fill") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Overhangs flatter than this are what "every overhang" marks: Orca's own threshold for automatic supports. */
private const val OVERHANG_ANGLE = 30f

/** The four kinds of paint, each the full width of its share so all of them fit a narrow phone. A dot says a kind has paint. */
@Composable
private fun KindTabs(s: AppState, p: PaintSession) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        for (k in PaintKind.entries) {
            val on = p.kind == k
            Column(
                Modifier.weight(1f).selectable(on, role = Role.Tab) { s.setPaintKind(k) }.heightIn(min = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(k.label, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false,
                        color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                    if (p.has.getOrElse(k.ordinal) { false }) {
                        Spacer(Modifier.width(4.dp))
                        Box(Modifier.size(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.tertiary).semantics { contentDescription = "has paint" })
                    }
                }
                Spacer(Modifier.height(6.dp))
                Box(Modifier.width(36.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(if (on) MaterialTheme.colorScheme.primary else Color.Transparent))
            }
        }
    }
}

/** What the finger leaves: a filament for colours; "here", "not here" or nothing for the rest. */
@Composable
private fun Marks(s: AppState, p: PaintSession) {
    val kind = p.kind
    fun pick(mark: Int) { p.marks[kind.ordinal] = mark }
    if (kind == PaintKind.Colour) {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            s.slots.forEachIndexed { i, f ->
                MarkButton(p.mark == i + 1, "Paint with filament ${i + 1}, ${slotName(s, i)}", { pick(i + 1) }) { SlotDot(i, f.color, 32.dp) }
            }
            MarkButton(p.mark == 0, "Erase colour", { pick(0) }) { Icon(Icons.Outlined.FormatColorReset, null) }
            if (s.slots.size < AppState.MAX_SLOTS) IconButton(onClick = { s.addSlot(); pick(s.slots.size) }, modifier = Modifier.size(48.dp)) { Icon(Icons.Filled.Add, "Add a filament to paint with") }
        }
        return
    }
    val on = Color(if (kind == PaintKind.Fuzzy) PaintColors.FUZZY else PaintColors.ON)
    val choices = when (kind) {
        PaintKind.Supports -> listOf(Triple(1, "Support", on), Triple(2, if (sideways()) "Block" else "No support", Color(PaintColors.OFF)), Triple(0, "Erase", null))
        PaintKind.Seam -> listOf(Triple(1, "Seam here", on), Triple(2, "Not here", Color(PaintColors.OFF)), Triple(0, "Erase", null))
        else -> listOf(Triple(1, "Fuzzy", on), Triple(0, "Erase", null))
    }
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        choices.forEachIndexed { i, (mark, label, color) ->
            SegmentedButton(selected = p.mark == mark, onClick = { pick(mark) }, shape = SegmentedButtonDefaults.itemShape(i, choices.size),
                icon = {
                    if (color != null) Box(Modifier.requiredSize(14.dp).clip(CircleShape).background(color))
                    else Icon(Icons.Outlined.FormatColorReset, null, Modifier.size(18.dp))
                }) { Text(label, maxLines = 1, softWrap = false) }
        }
    }
}

@Composable
private fun MarkButton(selected: Boolean, label: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).selectable(selected, role = Role.RadioButton, onClick = onClick)
            .then(if (selected) Modifier.border(2.5.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) { content() }
}
