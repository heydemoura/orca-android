package app.orcamobile.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.ProjectFilament
import app.orcamobile.ProjectFile
import app.orcamobile.ProjectOffer
import app.orcamobile.ProjectPart
import org.json.JSONObject
import kotlin.math.abs

// The settings a 3MF project was saved with (see offerProject in AppState). The desktop takes them whole, printer
// included. Here the printer is the user's and stays: the dialog shows what would come over for it, and asks.

/** A changed setting the way a person reads it: its full name and its value in words. */
private class Change(val label: String, val value: String)

internal fun readable(o: Opt, raw: String): String {
    val v = displayValue(o, raw)
    return when {
        o.key in AppState.SLOT_KEYS -> if (v == "0" || v.isEmpty()) "Default" else "Filament $v"
        o.isBool -> when (v) { "1" -> "On"; "0" -> "Off"; else -> "Printer default" }
        o.isChoice -> o.enumLabels.getOrNull(o.enumValues.indexOf(v))?.ifEmpty { null } ?: v
        v.isEmpty() -> "Printer default"
        o.isPercent -> "$v%"
        // a length or a speed that may be given as a share of another instead: the unit belongs to the plain number
        o.type.endsWith("OrPercent") || o.type.endsWith("OrPercents") -> if (v.endsWith("%")) v else "$v ${o.sidetext.substringBefore(" or ")}".trim()
        o.isNumeric && o.sidetext.isNotBlank() && o.sidetext.length <= 7 -> "$v ${o.sidetext}"
        // a number or a text Orca has a name for ("Auto")
        else -> o.enumLabels.getOrNull(o.enumValues.indexOf(v))?.ifEmpty { null } ?: v.lineSequence().firstOrNull().orEmpty()
    }
}

/**
 * Orca names many settings for the heading they sit under on the desktop: "Outer wall" under Speed, "Type" under
 * Support. In a list of their own they need the rest of the name.
 */
internal fun standalone(o: Opt): String {
    val l = o.label
    fun has(word: String) = l.contains(word, ignoreCase = true)
    val tail = listOf("_speed" to "speed", "_acceleration" to "acceleration", "_jerk" to "jerk", "_line_width" to "line width", "_flow_ratio" to "flow ratio")
        .firstOrNull { o.key.endsWith(it.first) }?.second
    return when {
        // the four overhang speeds are named "10%" to "75%": how much of the line hangs over, from that much up
        o.key.startsWith("overhang_") && o.key.endsWith("_4_speed") -> "Overhang speed from $l"
        // one word says too little alone ("Enable", "Type", "Density"): the setting's own name, spelled out, says it
        !l.trim().contains(' ') && o.key.contains('_') -> o.key.replace('_', ' ').replaceFirstChar { it.uppercase() }
        tail != null && !has(tail.substringBefore(' ')) -> "$l $tail"
        o.key.startsWith("support_") && !has("support") -> "Support " + l.replaceFirstChar { c -> if (l.length > 1 && l[1].isUpperCase()) c else c.lowercaseChar() }
        o.key.startsWith("prime_tower_") && !has("tower") -> "Prime tower " + l.replaceFirstChar { it.lowercaseChar() }
        o.key.startsWith("ironing_") && !has("ironing") -> "Ironing " + l.replaceFirstChar { it.lowercaseChar() }
        o.key.startsWith("fuzzy_skin_") && !has("fuzzy") -> "Fuzzy skin " + l.replaceFirstChar { it.lowercaseChar() }
        else -> l
    }
}

private suspend fun changesOf(s: AppState, edits: Map<String, String>): List<Change> {
    if (edits.isEmpty()) return emptyList()
    val keys = edits.keys.toList()
    val known = parseOpts(JSONObject(edits as Map<*, *>), s.optionDefs(keys), keys, fullLabels = true)
    return known.map { Change(standalone(it), readable(it, it.presetValue)) }.sortedBy { it.label.lowercase() }
}

@Composable
private fun ChangeLines(changes: List<Change>?, count: Int, limit: Int) {
    if (count == 0) return
    if (changes == null) { Text(if (count == 1) "1 setting changed" else "$count settings changed", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant); return }
    for (c in changes.take(limit)) Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
        Text(c.label, Modifier.weight(1f).padding(end = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(c.value, Modifier.widthIn(max = 132.dp), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (changes.size > limit) Text("and ${changes.size - limit} more", Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The heading of one half of the offer. With both halves there, each can be left out. */
@Composable
private fun PartHeader(title: String, checked: Boolean, choice: Boolean, onCheck: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        if (choice) Checkbox(checked, onCheck, Modifier.size(32.dp))
    }
}

/** The preset that stands in for one of the project's, and under it the project's own name for it when that is another. */
@Composable
private fun PresetLines(p: ProjectPart, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(p.preset, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (p.name.isNotEmpty() && p.name != p.preset)
            Text("In the project: ${p.name}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

private fun mm(v: Double) = if (v == v.toInt().toDouble()) v.toInt().toString() else v.toString().trimEnd('0')

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProjectOfferDialog(s: AppState, o: ProjectOffer) {
    val close = { s.projectOffer = null }
    val takesProcess = remember(o) { s.projectChangesProcess(o) }
    // every filament of the file is shown once one of them changes: the others are part of the picture
    val filaments = remember(o) { if (o.filaments.any { s.projectChangesFilament(it) }) o.filaments else emptyList() }
    // filaments that come to the same preset with the same changes are said once: many projects print all in one
    val groups = remember(o) { filaments.filter { it.slot in s.slots.indices }.groupBy { Triple(it.part.preset, it.part.name, it.part.edits) }.values.toList() }
    var useProcess by remember(o) { mutableStateOf(takesProcess) }
    var useFilaments by remember(o) { mutableStateOf(filaments.isNotEmpty()) }
    val scroll = rememberScrollState()
    val both = takesProcess && filaments.isNotEmpty()
    // the settings by the names the settings pages give them; counts stand in until they are read
    var processChanges by remember(o) { mutableStateOf<List<Change>?>(null) }
    var filamentChanges by remember(o) { mutableStateOf<Map<Int, List<Change>>>(emptyMap()) }
    LaunchedEffect(o) {
        processChanges = changesOf(s, o.process.edits)
        filamentChanges = filaments.associate { it.slot to changesOf(s, it.part.edits) }
    }
    val replaced = remember(o) { s.projectDropsEdits(o) }
    val notes = buildList {
        if (o.nozzle > 0 && o.ownNozzle > 0 && abs(o.nozzle - o.ownNozzle) > 0.01)
            add("It was set up for a ${mm(o.nozzle)} mm nozzle and this printer has ${mm(o.ownNozzle)} mm: line widths and layer height may need another look.")
        for (f in o.filaments) f.noPreset?.let { add(it) }
        val left = listOfNotNull(
            if (o.leftGcode > 0) "custom G-code the author changed" else null,
            if (o.leftUnknown == 1) "1 setting this version of Orca doesn't have" else if (o.leftUnknown > 1) "${o.leftUnknown} settings this version of Orca doesn't have" else null)
        if (left.isNotEmpty()) add("Left out: ${left.joinToString(" and ")}.")
        if (o.sameModel && o.leftPrinter > 0)
            add(if (o.leftPrinter == 1) "The project also changed 1 setting of the printer. That one stays as you have it." else "The project also changed ${o.leftPrinter} settings of the printer. Those stay as you have them.")
        // what the models themselves carry is theirs whatever is decided here
        if (o.own.any) add("${if (o.models == 1) "The model" else "The models"} came with ${o.own.words(o.models)}. That stays with ${if (o.models == 1) "it" else "them"} either way: select ${if (o.models == 1) "it" else "one"} and tap the sliders to see.")
        if (o.own.profiles > 0) add("The layer heights drawn by hand on the desktop don't fit several models read as one, and were left out.")
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Use the project's settings?", style = MaterialTheme.typography.titleLarge) },
        text = {
            // lines above and below tell that there is more to scroll to
            Column {
            if (scroll.canScrollBackward) HorizontalDivider()
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)) {
                Text(when {
                    o.sameModel -> "${o.file} was saved with settings of its own, for your printer model."
                    o.madeFor.isNotBlank() -> "${o.file} was saved for another printer, ${o.madeFor}. Your printer stays as it is: this is what the author set for the print, fitted to it."
                    else -> "${o.file} was saved with settings of its own. Your printer stays as it is."
                }, style = MaterialTheme.typography.bodyMedium)
                if (takesProcess) {
                    PartHeader("Process", useProcess, both) { useProcess = it }
                    PresetLines(o.process)
                    ChangeLines(processChanges, o.process.edits.size, 10)
                    o.bedType?.let { ChangeLines(listOf(Change("Build plate", it)), 1, 1) }
                    if (replaced > 0) Text(if (replaced == 1) "Your unsaved change to the process makes way for it." else "Your $replaced unsaved changes to the process make way for it.",
                        Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                }
                if (filaments.isNotEmpty()) {
                    PartHeader(if (filaments.size == 1) "Filament" else "Filaments", useFilaments, both) { useFilaments = it }
                    fun colour(f: ProjectFilament) = if (o.colours && f.color != 0) f.color else s.slots.getOrNull(f.slot)?.color ?: 0
                    for (group in groups) {
                        val f = group.first()
                        if (group.size == 1) Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
                            SlotDot(f.slot, colour(f), 24.dp)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f).padding(top = 2.dp)) {
                                PresetLines(f.part)
                                ChangeLines(filamentChanges[f.slot], f.part.edits.size, 4)
                            }
                        } else Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (m in group) SlotDot(m.slot, colour(m), 24.dp)
                            }
                            PresetLines(f.part, Modifier.padding(top = 6.dp))
                            ChangeLines(filamentChanges[f.slot], f.part.edits.size, 4)
                        }
                    }
                }
                for (n in notes) Text(n, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (scroll.canScrollForward) HorizontalDivider()
            }
        },
        confirmButton = { TextButton(enabled = useProcess || useFilaments, onClick = { s.applyProject(o, useProcess, useFilaments) }) { Text(if (both && !(useProcess && useFilaments)) "Use what is ticked" else "Use them") } },
        dismissButton = { TextButton(onClick = close) { Text("Not now") } },
    )
}

/** A project was opened while there are models on the plates: whether it takes their place or joins them. */
@Composable
fun PendingProjectDialog(s: AppState, p: ProjectFile) {
    val here = s.project
    AlertDialog(
        onDismissRequest = { s.openPending(null) },
        title = { Text("Open ${p.name.substringBeforeLast('.')}?") },
        text = { Text("It is a project with settings and plates of its own. " + if (here != null) "Opened by itself, it takes the place of “${here.name}”, which stays saved among your projects."
            else "Opened by itself, it takes the place of what is on the plates now. That isn't saved as a project and would be gone.") },
        confirmButton = { TextButton(onClick = { s.openPending(true) }) { Text("Open it by itself") } },
        dismissButton = { TextButton(onClick = { s.openPending(false) }) { Text("Add to these plates") } },
    )
}
