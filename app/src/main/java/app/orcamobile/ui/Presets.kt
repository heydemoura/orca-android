package app.orcamobile.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.orcamobile.AppState
import app.orcamobile.ImportReport
import app.orcamobile.Sheet
import kotlinx.coroutines.launch

// The user's own presets: what they saved here and what they brought in from desktop OrcaSlicer. They are the
// same files the desktop keeps (see "the user's own presets" in orcacore.cpp).

/** What a kind of preset is called in a sentence. */
fun presetKind(type: String) = when (type) { "printer" -> "printer"; "filament" -> "filament"; else -> "process" }

internal const val BAD_NAME_CHARS = "<>[]:/\\|?*\""

/** A name for a copy of [preset] that none of the user's presets has yet. A copy of a copy is the next copy, not "Copy - Copy". */
private fun copyName(preset: String, taken: Collection<String>): String {
    val base = AppState.shortName(preset).replace(Regex(" - Copy( \\d+)?$"), "") + " - Copy"
    if (base !in taken && base != preset) return base
    var n = 2
    while ("$base $n" in taken || "$base $n" == preset) n++
    return "$base $n"
}

/** Sends one of the user's presets to another app, as the JSON file the desktop's "Import configs" takes. */
suspend fun sharePreset(ctx: Context, s: AppState, type: String, name: String) {
    val f = s.exportPreset(type, name) ?: return
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    ctx.startActivity(Intent.createChooser(
        Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share preset"))
}

/**
 * The bar at the foot of a settings page while there are edits on top of the preset. They are used as they are;
 * this is where they turn into a preset that can be picked again, or go into the user's own preset they were made
 * on. It sits below the settings, not among them: a bar that came and went above would move them under the finger.
 */
@Composable
fun EditsBar(s: AppState, type: String) {
    val edits = s.overrides[type] ?: return
    if (edits.isEmpty()) return
    val name = s.presetName(type)
    val mine = s.isOwn(type, name)
    var saveAs by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, tonalElevation = 3.dp) {
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (edits.size == 1) "1 setting changed" else "${edits.size} settings changed", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Used for slicing, not saved yet", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = { edits.keys.toList().forEach { s.setOverride(type, it, null) } }) { Text("Undo all") }
            Spacer(Modifier.width(4.dp))
            Box {
                // a preset of the user's own can take the edits itself; any preset can be the start of a new one
                Button(enabled = !saving, onClick = { if (mine) menu = true else saveAs = true }) { Text("Save") }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Save to $name") }, leadingIcon = { Icon(Icons.Outlined.Save, null) }, onClick = {
                        menu = false; saving = true
                        scope.launch { s.savePreset(type, name)?.let { s.toast = it }; saving = false }
                    })
                    DropdownMenuItem(text = { Text("Save as a new preset") }, leadingIcon = { Icon(Icons.Outlined.AddCircleOutline, null) }, onClick = { menu = false; saveAs = true })
                }
            }
        }
    }
    if (saveAs) SavePresetDialog(s, type) { saveAs = false }
}

@Composable
fun SavePresetDialog(s: AppState, type: String, onDone: () -> Unit) {
    val current = s.presetName(type)
    val orcas = when (type) { "filament" -> s.filaments.filter { it !in s.ownFilaments }; "print" -> s.processes.filter { it !in s.ownProcesses }; else -> emptyList() }
    // the user's printers aren't in a list that is at hand, as their filaments and processes are: they are asked for
    var printers by remember { mutableStateOf<Set<String>>(emptySet()) }
    val own = when (type) { "filament" -> s.ownFilaments; "print" -> s.ownProcesses; else -> printers }
    var name by remember { mutableStateOf(copyName(current, own)) }
    var typedIn by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (type != "printer") return@LaunchedEffect
        printers = s.userPrinters().map { it.name }.toSet()
        if (!typedIn) name = copyName(current, printers)
    }
    var failed by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val typed = name.trim()
    val bad = typed.firstOrNull { it in BAD_NAME_CHARS }
    val replaces = typed != current && typed in own
    val problem = when {
        bad != null -> "A name can't have $bad in it."
        typed in orcas || (type == "printer" && typed == current && !s.printerOwn) -> "That is one of OrcaSlicer's own presets."
        else -> failed
    }
    fun save() {
        if (typed.isEmpty() || problem != null || saving) return
        saving = true
        scope.launch { val e = s.savePreset(type, typed); saving = false; if (e == null) onDone() else failed = e }
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Save as a preset of yours") },
        text = {
            Column {
                val n = s.overrides[type]?.size ?: 0
                Text("$current with your ${if (n == 1) "change" else "$n changes"} becomes a ${presetKind(type)} preset you can pick again.",
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(name, { name = it; typedIn = true; failed = null }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true, isError = problem != null,
                    supportingText = { Text(problem ?: if (replaces) "You have a preset with this name. It will be replaced." else "") },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { save() }))
            }
        },
        confirmButton = { TextButton(enabled = typed.isNotEmpty() && problem == null && !saving, onClick = { save() }) { Text(if (replaces) "Replace" else "Save") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/** Asks before a preset of the user's is deleted, saying what on the plate goes back to which preset. */
@Composable
fun DeletePresetDialog(s: AppState, type: String, name: String, scratch: Boolean = false, onDone: () -> Unit) {
    val users = when (type) {
        "filament" -> s.slots.withIndex().filter { it.value.preset == name }.map { "Filament ${it.index + 1}" }
        "print" -> if (s.processPreset == name) listOf("This plate") else emptyList()
        else -> if (s.printerPreset == name) listOf("This plate") else emptyList()
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Delete $name?") },
        text = {
            Text("The preset is removed from this phone. " + when {
                users.isEmpty() && type == "printer" && scratch -> "The filaments and processes made for it alone go with it. Nothing on the plate uses it."
                users.isEmpty() -> "Nothing on the plate uses it."
                type == "printer" && s.printerParent.isEmpty() -> "The filaments and processes made for it alone go with it. It is the printer in use: another one has to be chosen afterwards."
                type == "printer" -> "It is the printer in use: the plate goes back to ${s.printerParent}."
                else -> "${users.joinToString(" and ")} ${if (users.size == 1) "uses" else "use"} it and ${if (users.size == 1) "goes" else "go"} back to the preset it was built on, " +
                    "or to the printer's usual one if it was made from scratch."
            })
        },
        confirmButton = { TextButton(onClick = { onDone(); s.deletePreset(type, name) }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/** One preset in a list. Those of the user's own carry a menu to share, rename or delete them. */
@Composable
fun PresetRow(s: AppState, type: String, name: String, icon: ImageVector, own: Boolean, selected: Boolean, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    ListItem(
        headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        leadingContent = { Icon(icon, null, tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selected) Icon(Icons.Filled.Check, "In use", tint = MaterialTheme.colorScheme.primary)
                if (own) Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More for $name") }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Share") }, leadingIcon = { Icon(Icons.Outlined.Share, null) }, onClick = { menu = false; scope.launch { sharePreset(ctx, s, type, name) } })
                        DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = { menu = false; renaming = true })
                        DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) }, onClick = { menu = false; confirmDelete = true })
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
    if (confirmDelete) DeletePresetDialog(s, type, name) { confirmDelete = false }
    if (renaming) RenamePresetDialog(s, type, name) { renaming = false }
}

@Composable
fun ListHeader(text: String) {
    Text(text, Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

/** The way in for presets made on the desktop. */
@Composable
fun ImportPresetsRow(onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text("Bring in presets from a file") },
        supportingContent = { Text("Exported from OrcaSlicer on a computer: .json, .orca_printer, .orca_filament or .zip") },
        leadingContent = { Icon(Icons.Outlined.FileOpen, null, tint = MaterialTheme.colorScheme.primary) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

/** Picking another preset while there are edits on the one in use: they can come along, as the desktop offers. */
@Composable
fun CarryEditsDialog(count: Int, from: String, to: String, onCarry: () -> Unit, onDrop: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (count == 1) "Take your change along?" else "Take your $count changes along?") },
        text = {
            Text(if (count == 1) "It was made on $from and isn't saved in a preset. It can carry over to $to, or be dropped."
            else "They were made on $from and aren't saved in a preset. They can carry over to $to, or be dropped.")
        },
        confirmButton = { TextButton(onClick = onCarry) { Text("Take along") } },
        dismissButton = { Row { TextButton(onClick = onCancel) { Text("Cancel") }; TextButton(onClick = onDrop) { Text("Drop") } } },
    )
}

/** What an import did, in full: a snackbar couldn't say which presets came in and which didn't, nor why. */
@Composable
fun ImportReportDialog(s: AppState, r: ImportReport) {
    val close = { s.importReport = null }
    val got = r.imported
    val printers = got.filter { it.type == "printer" }
    val rest = got.filter { it.type != "printer" }
    // filaments and processes built on another vendor's presets can't show among those of the printer in use
    val away = rest.filter { it.vendor.isNotEmpty() && s.printerVendor.isNotEmpty() && it.vendor != s.printerVendor }
    val note = buildString {
        if (printers.size == 1) append("${printers[0].name} is at the top of the printer list, under “Yours”.")
        else if (printers.size > 1) append("The printers are at the top of the printer list, under “Yours”.")
        if (rest.isNotEmpty()) {
            if (isNotEmpty()) append(' ')
            val one = rest.size == 1
            append(when {
                rest.all { it.type == "filament" } -> if (one) "The filament shows" else "The filaments show"
                rest.all { it.type == "print" } -> if (one) "The process shows" else "The processes show"
                else -> "Filaments and processes show"
            })
            append(" under “Yours”")
            val brands = away.map { vendorLabel(it.vendor) }.distinct().joinToString(" or ")
            append(when {
                away.isEmpty() -> " for the printers ${if (one) "it suits" else "they suit"}."
                away.size == rest.size -> " once a $brands printer ${if (one) "it suits" else "they suit"} is the one chosen."
                else -> " for the printers they suit: those made for $brands, once such a printer is the one chosen."
            })
        }
    }
    val use = printers.singleOrNull()?.takeIf { it.name != s.printerPreset }
    AlertDialog(
        onDismissRequest = close,
        icon = { Icon(if (got.isEmpty()) Icons.Outlined.ErrorOutline else Icons.Outlined.FileDownloadDone, null, tint = if (got.isEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) },
        title = { Text(when { got.isEmpty() -> "No presets came in"; got.size == 1 -> "1 preset brought in"; else -> "${got.size} presets brought in" }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((type, title) in listOf("printer" to "Printers", "filament" to "Filaments", "print" to "Processes")) {
                    val of = got.filter { it.type == type }
                    if (of.isEmpty()) continue
                    Text(title, Modifier.padding(top = 8.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    for (p in of.take(40)) Text(p.name, style = MaterialTheme.typography.bodyMedium)
                    if (of.size > 40) Text("and ${of.size - 40} more", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (note.isNotEmpty()) Text(note, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (r.skipped.isNotEmpty()) {
                    Text(if (got.isEmpty()) "Why" else "Left out", Modifier.padding(top = 12.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.tertiary)
                    for ((label, reason) in r.skipped.take(12)) {
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                        Text(reason, Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (r.skipped.size > 12) Text("and ${r.skipped.size - 12} more", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            if (use != null) TextButton(onClick = { close(); s.selectUserPrinter(use.name, use.vendor); s.sheet = Sheet.None }) { Text("Use ${use.name}") }
            else TextButton(onClick = close) { Text("OK") }
        },
        dismissButton = if (use != null) ({ TextButton(onClick = close) { Text("Not now") } }) else null,
    )
}
