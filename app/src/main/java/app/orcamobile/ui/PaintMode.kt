package app.orcamobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Brush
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.PaintKind
import app.orcamobile.PaintSession
import app.orcamobile.PaintTool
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
    fun leave() { if (p.changed) confirmLeave = true else s.finishPaint(false) }
    BackHandler { leave() }

    Box(Modifier.fillMaxSize()) {
        TopScrim()
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).padding(start = 4.dp, end = 12.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { leave() }) { Icon(Icons.Filled.Close, "Stop painting") }
            Column(Modifier.weight(1f)) {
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
                        text = { Text(when (p.kind) { PaintKind.Colour -> "Remove all painted colours"; PaintKind.Supports -> "Remove all painted supports"
                            PaintKind.Seam -> "Remove the painted seam"; PaintKind.Fuzzy -> "Remove all painted fuzzy skin" }) },
                        leadingIcon = { Icon(Icons.Outlined.DeleteSweep, null) },
                        enabled = p.has.getOrElse(p.kind.ordinal) { false },
                        onClick = { menu = false; s.paintEdit("clear") })
                }
            }
            Button(onClick = { s.finishPaint(true) }, contentPadding = PaddingValues(horizontal = 18.dp)) { Text("Done", fontWeight = FontWeight.SemiBold) }
        }

        Surface(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 3.dp
        ) {
            Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(top = 4.dp, bottom = 8.dp)) {
                KindTabs(s, p)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 60.dp), contentAlignment = Alignment.CenterStart) { Marks(s, p) }
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
                        PaintTool.entries.forEachIndexed { i, t ->
                            SegmentedButton(selected = p.tool == t, onClick = { p.tool = t }, shape = SegmentedButtonDefaults.itemShape(i, PaintTool.entries.size),
                                icon = { Icon(if (t == PaintTool.Brush) Icons.Outlined.Brush else Icons.Outlined.FormatColorFill, null, Modifier.size(18.dp)) }) { Text(t.label) }
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    FilledTonalIconToggleButton(checked = p.moveView, onCheckedChange = { p.moveView = it }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Outlined._3dRotation, if (p.moveView) "One finger turns the view: tap to paint again" else "Turn the view with one finger")
                    }
                }
                Row(Modifier.padding(start = 16.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (p.tool == PaintTool.Brush) {
                        Text("Size", Modifier.width(44.dp), style = MaterialTheme.typography.labelLarge)
                        Slider(p.radius, { p.radius = (it * 10f).roundToInt() / 10f }, Modifier.weight(1f).semantics { contentDescription = "Brush size" }, valueRange = 0.5f..8f)
                        Text("%.1f mm".format(p.radius * 2f), Modifier.width(64.dp), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End, maxLines = 1)
                    } else {
                        Text("Reach", Modifier.width(44.dp), style = MaterialTheme.typography.labelLarge)
                        Slider(p.angle, { p.angle = (it / 5f).roundToInt() * 5f }, Modifier.weight(1f).semantics { contentDescription = "How sharp an edge stops the fill" }, valueRange = 5f..90f, steps = 16)
                        Text(if (p.angle >= 89.5f) "All" else "${p.angle.roundToInt()}°", Modifier.width(64.dp), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End, maxLines = 1)
                    }
                }
                Text(
                    when {
                        p.moveView -> "Painting is paused: one finger turns the view now."
                        p.kind == PaintKind.Colour && s.slots.size < 2 -> "One filament is loaded. Add another with + to paint in a second colour."
                        p.tool == PaintTool.Fill && p.angle >= 89.5f -> "Tap an area: the fill spreads over everything joined to it."
                        p.tool == PaintTool.Fill -> "Tap an area: the fill spreads until an edge sharper than ${p.angle.roundToInt()}°."
                        else -> "Drag on the model to paint. Beside it, one finger turns the view; two fingers move and zoom."
                    },
                    Modifier.padding(horizontal = 16.dp).heightIn(min = 32.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2
                )
            }
        }
    }

    if (confirmLeave) AlertDialog(
        onDismissRequest = { confirmLeave = false },
        title = { Text("Leave without keeping the paint?") },
        text = { Text("The model goes back to how it was before you started painting.") },
        confirmButton = { TextButton(onClick = { confirmLeave = false; s.finishPaint(false) }) { Text("Discard") } },
        dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Keep painting") } },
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
        PaintKind.Supports -> listOf(Triple(1, "Support", on), Triple(2, "No support", Color(PaintColors.OFF)), Triple(0, "Erase", null))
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
