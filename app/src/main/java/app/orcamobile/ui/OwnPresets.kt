package app.orcamobile.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.OwnPreset
import app.orcamobile.Sheet
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Every preset of the user's in one list, whatever printer it is for. The lists of filaments and processes show only
// what suits the printer in use, as on the desktop; here is where the others can be looked at, renamed and deleted.

private fun iconOf(type: String): ImageVector = when (type) { "printer" -> Icons.Outlined.Print; "filament" -> Icons.Outlined.Circle; else -> Icons.Outlined.Layers }

private fun inUse(s: AppState, p: OwnPreset) = when (p.type) {
    "printer" -> s.printerPreset == p.name
    "filament" -> s.slots.any { it.preset == p.name }
    else -> s.processPreset == p.name
}

/** Whether it can be chosen right now: printers always, the others when they suit the printer in use. */
private fun suits(s: AppState, p: OwnPreset) = p.known && when (p.type) { "printer" -> true; "filament" -> p.name in s.ownFilaments; else -> p.name in s.ownProcesses }

private fun builtOn(p: OwnPreset) = when {
    p.parent.isEmpty() -> "Made from scratch"
    !p.known -> "Can't be used: ${p.parent} isn't there"
    else -> "Built on ${p.parent}"
}

@Composable
fun OwnPresetsSheet(s: AppState) {
    var all by remember { mutableStateOf<List<OwnPreset>?>(null) }
    var q by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf<Pair<String, String>?>(null) }
    LaunchedEffect(s.presetRev, s.importReport, s.coreReady, s.busy == null) { if (s.coreReady && s.busy == null) all = s.ownPresets() }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { s.importPresets(it) }
    val open = all?.firstOrNull { it.type == shown?.first && it.name == shown?.second }
    BackHandler(open != null) { shown = null }
    val list = rememberLazyListState()
    Column(Modifier.fillMaxHeight(0.92f)) {
        if (open != null) { OwnPresetPage(s, open, onBack = { shown = null }, onRenamed = { shown = open.type to it; if (!it.contains(q.trim(), true)) q = "" }); return@Column }
        val mine = all
        SheetTitle("Your presets", "Saved here or brought in, whatever printer they are for")
        if (mine != null && mine.size > 5) SearchField(q, { q = it }, "Search your presets")
        // a printer's name finds what was made for it as well
        val hits = mine.orEmpty().filter { p -> q.isBlank() || p.name.contains(q.trim(), true) || p.parent.contains(q.trim(), true) || p.printers.any { it.contains(q.trim(), true) } }
        LazyColumn(Modifier.weight(1f), state = list) {
            if (mine != null && mine.isEmpty()) item {
                Text("You have none yet. Change a setting of a printer, a filament or a process and tap Save, or bring in the ones from your computer.",
                    Modifier.padding(horizontal = 20.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (mine != null && mine.isNotEmpty() && hits.isEmpty()) item {
                Text("None of your presets has “${q.trim()}” in its name or its printer's.", Modifier.padding(horizontal = 20.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            for ((type, title) in listOf("printer" to "Printers", "filament" to "Filaments", "print" to "Processes")) {
                val of = hits.filter { it.type == type }
                if (of.isEmpty()) continue
                item(key = "head-$type") { ListHeader("$title · ${of.size}") }
                items(of, key = { it.type + "/" + it.name }) { p ->
                    // found by its old name: the search is dropped so that the renamed one stays in sight
                    OwnPresetRow(s, p, onRenamed = { if (!it.contains(q.trim(), true)) q = "" }) { shown = p.type to p.name }
                }
            }
            if (q.isBlank() && mine != null) item { HorizontalDivider(Modifier.padding(vertical = 8.dp)); ImportPresetsRow { importer.launch(arrayOf("*/*")) } }
            item { Spacer(Modifier.navigationBarsPadding().height(72.dp)) }
        }
    }
}

@Composable
private fun OwnPresetRow(s: AppState, p: OwnPreset, onRenamed: (String) -> Unit, onClick: () -> Unit) {
    val used = inUse(s, p)
    ListItem(
        headlineContent = { Text(p.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(builtOn(p), maxLines = if (p.known) 1 else 3, overflow = TextOverflow.Ellipsis, color = if (p.known) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error) },
        leadingContent = { Icon(iconOf(p.type), null, tint = if (used) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (used) Icon(Icons.Filled.Check, "In use", tint = MaterialTheme.colorScheme.primary)
                OwnPresetMenu(s, p, onRenamed)
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun OwnPresetMenu(s: AppState, p: OwnPreset, onRenamed: (String) -> Unit = {}) {
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    Box {
        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More for ${p.name}") }
        DropdownMenu(menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = { menu = false; renaming = true })
            DropdownMenuItem(text = { Text("Share") }, leadingIcon = { Icon(Icons.Outlined.Share, null) }, onClick = { menu = false; scope.launch { sharePreset(ctx, s, p.type, p.name) } })
            DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) }, onClick = { menu = false; deleting = true })
        }
    }
    if (renaming) RenamePresetDialog(s, p.type, p.name, onRenamed) { renaming = false }
    if (deleting) DeletePresetDialog(s, p.type, p.name, scratch = p.parent.isEmpty()) { deleting = false }
}

/** One preset: what it is built on, the printers it is for and what it sets. */
@Composable
private fun ColumnScope.OwnPresetPage(s: AppState, p: OwnPreset, onBack: () -> Unit, onRenamed: (String) -> Unit) {
    val settings by produceState<List<Pair<String, String>>?>(null, p.type, p.name, s.presetRev) { value = s.ownPresetSettings(p) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { SheetTitle(p.name, builtOn(p), onBack) }
        OwnPresetMenu(s, p, onRenamed)
        Spacer(Modifier.width(8.dp))
    }
    val used = inUse(s, p); val fits = suits(s, p)
    var carry by remember { mutableStateOf(false) }
    fun use(keepEdits: Boolean) { carry = false; if (s.useOwnPreset(p, keepEdits)) s.sheet = Sheet.None }
    if (carry) CarryEditsDialog(s.overrides[p.type]!!.size, s.presetName(p.type), p.name, onCarry = { use(true) }, onDrop = { use(false) }, onCancel = { carry = false })
    LazyColumn(Modifier.weight(1f)) {
        if (p.type != "printer" && p.printers.isNotEmpty()) item {
            Text("For " + p.printers.take(6).joinToString(", ") + if (p.printers.size > 6) " and ${p.printers.size - 6} more" else "",
                Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
        }
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                if (used) Text("In use now", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                else if (fits) Button(onClick = { if (p.type != "printer" && s.overrides[p.type]!!.isNotEmpty()) carry = true else use(false) }) {
                    Text(when (p.type) { "printer" -> "Use this printer"; "filament" -> if (s.slots.size > 1) "Use as filament ${s.activeSlot + 1}" else "Use this filament"; else -> "Use this process" })
                }
                else Text(if (p.known) "It isn't made for the printer in use. Choose a printer it suits first."
                    else "It only holds what it changes. Bring in ${p.parent} as well and it can be used.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val list = settings
        if (list != null) {
            item { ListHeader(when {
                list.isEmpty() -> "It sets nothing of its own"
                p.parent.isEmpty() -> "Its settings · ${list.size}"
                else -> "What it changes · ${list.size}"
            }) }
            items(list) { (label, value) ->
                // a short value stands beside its name, a long one (G-code, notes) below it
                if (value.length <= 22 && '\n' !in value) Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 7.dp)) {
                    Text(label, Modifier.weight(1f).padding(end = 12.dp), style = MaterialTheme.typography.bodyMedium)
                    Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                } else Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 7.dp)) {
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                    Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 8, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        item { Spacer(Modifier.navigationBarsPadding().height(48.dp)) }
    }
}

@Composable
fun RenamePresetDialog(s: AppState, type: String, name: String, onRenamed: (String) -> Unit = {}, onDone: () -> Unit) {
    var field by remember { mutableStateOf(TextFieldValue(name, TextRange(0, name.length))) }
    var failed by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(120); runCatching { focus.requestFocus() } }
    val scope = rememberCoroutineScope()
    val typed = field.text.trim()
    val bad = typed.firstOrNull { it in BAD_NAME_CHARS }
    val problem = if (bad != null) "A name can't have $bad in it." else failed
    fun confirm() {
        if (typed.isEmpty() || problem != null || working) return
        if (typed == name) { onDone(); return }
        working = true
        scope.launch { val e = s.renamePreset(type, name, typed); working = false; if (e == null) { onRenamed(typed); onDone() } else failed = e }
    }
    AlertDialog(
        onDismissRequest = { if (!working) onDone() },
        title = { Text("Rename the ${presetKind(type)}") },
        text = {
            Column {
                Text("Your projects and presets that use it follow.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(field, { field = it; failed = null }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Name") }, singleLine = true, isError = problem != null, enabled = !working,
                    supportingText = { Text(problem ?: "") },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { confirm() }))
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(enabled = typed.isNotEmpty() && problem == null && !working, onClick = { confirm() }) { Text("Rename") } },
        dismissButton = { TextButton(enabled = !working, onClick = onDone) { Text("Cancel") } },
    )
}
