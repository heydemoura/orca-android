package app.orcamobile.ui

import android.content.Intent
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.orcamobile.AppState
import app.orcamobile.ProjectInfo
import app.orcamobile.ProjectStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

// Projects: a plate kept under a name with its models, filaments and settings. The plate on screen is either
// one of them, written as it changes, or a plate that isn't saved as a project yet (see "projects" in AppState).

/** A name is being asked for: for the plate as a new project ([id] null), or for a project that gets another one. */
private class Naming(val id: String?, val start: String, val then: (() -> Unit)? = null)

/** The plate isn't saved as a project and is about to make way for [target], or for an empty plate when that is null. */
private class Leaving(val target: ProjectInfo?)

@Composable
fun ProjectsSheet(s: AppState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // the open project's row says what the plate holds now, and shows it
    LaunchedEffect(Unit) { s.settleProject() }
    var naming by remember { mutableStateOf<Naming?>(null) }
    var deleting by remember { mutableStateOf<ProjectInfo?>(null) }
    var leaving by remember { mutableStateOf<Leaving?>(null) }
    var exported by remember { mutableStateOf<File?>(null) }
    val keeper = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("model/3mf")) { uri ->
        val f = exported
        if (uri != null && f != null) s.saveCopy(f, uri)
    }
    val open = s.project
    val others = s.projects.filter { it.id != s.projectId }.sortedByDescending { it.modified }
    val unsaved = open == null && s.modelsTotal > 0

    fun go(target: ProjectInfo?) { if (target == null) s.newProject() else s.openProject(target.id) }
    fun leaveFor(target: ProjectInfo?) { if (unsaved) leaving = Leaving(target) else go(target) }
    fun share() = scope.launch {
        val f = s.exportProject() ?: return@launch
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        ctx.startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("model/3mf").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share project"))
    }
    fun keep() = scope.launch {
        val f = s.exportProject() ?: return@launch
        exported = f
        keeper.launch(f.name)
    }

    Column(Modifier.fillMaxHeight(0.92f)) {
        SheetTitle("Projects", "Plates with their models, filaments and settings, kept under a name")
        LazyColumn(Modifier.weight(1f)) {
            item {
                PlateCard(s, open,
                    onSave = { naming = Naming(null, s.suggestProjectName()) },
                    onShare = { share() }, onKeep = { keep() },
                    onRename = { open?.let { naming = Naming(it.id, it.name) } },
                    onDuplicate = { open?.let { s.duplicateProject(it.id) } },
                    onDelete = { deleting = open })
            }
            item {
                ListItem(
                    headlineContent = { Text("New project") },
                    supportingContent = { Text("An empty plate. The printer, the filaments and the settings stay as they are.") },
                    leadingContent = { Icon(Icons.Filled.Add, null, tint = MaterialTheme.colorScheme.primary) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(enabled = open != null || s.modelsTotal > 0 || s.plates.size > 1) { leaveFor(null) },
                )
            }
            if (others.isNotEmpty()) item { ListHeader(if (open == null) "Saved on this phone" else "Your other projects") }
            items(others, key = { it.id }) { p ->
                ProjectRow(s, p, onOpen = { leaveFor(p) }, onRename = { naming = Naming(p.id, p.name) }, onDuplicate = { s.duplicateProject(p.id) }, onDelete = { deleting = p })
            }
            item { Spacer(Modifier.navigationBarsPadding().height(72.dp)) }
        }
    }

    naming?.let { n ->
        NameDialog(s, n, onDone = { naming = null })
    }
    deleting?.let { p ->
        val isOpen = p.id == s.projectId
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${p.name}?") },
            text = {
                Text("The project is removed from this phone. " +
                    if (isOpen) "What is on the plate stays there, as a plate that isn't saved as a project." else "Models that nothing else uses go with it.")
            },
            confirmButton = { TextButton(onClick = { deleting = null; s.deleteProject(p.id) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
    leaving?.let { l ->
        val n = s.modelsTotal
        val several = s.plates.size > 1
        AlertDialog(
            onDismissRequest = { leaving = null },
            title = { Text(if (several) "Save these plates first?" else "Save this plate first?") },
            text = {
                Text((if (several) "The ${s.plates.size} plates have ${if (n == 1) "a model" else "$n models"} on them and aren't" else "The plate has ${if (n == 1) "a model" else "$n models"} on it and isn't") + " saved as a project. " +
                    (if (l.target == null) "A new project starts with an empty plate" else "Opening ${l.target.name} takes ${if (several) "their" else "its"} place") +
                    ": without saving, what was done on ${if (several) "them" else "it"} is gone.")
            },
            confirmButton = { TextButton(onClick = { leaving = null; naming = Naming(null, s.suggestProjectName()) { go(l.target) } }) { Text("Save as a project") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { leaving = null }) { Text("Cancel") }
                    TextButton(onClick = { leaving = null; go(l.target) }) { Text("Don't save") }
                }
            },
        )
    }
}

/** What is on the plate right now: the open project, or a plate that can become one. */
@Composable
private fun PlateCard(
    s: AppState, open: ProjectInfo?, onSave: () -> Unit, onShare: () -> Unit, onKeep: () -> Unit,
    onRename: () -> Unit, onDuplicate: () -> Unit, onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val n = s.modelsTotal
    val models = if (s.plates.size > 1) ProjectStore.modelsText(n, s.plates.size) else when (n) { 0 -> "Nothing on it yet"; 1 -> "1 model"; else -> "$n models" }
    val working = s.busy != null
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = if (open != null) 4.dp else 16.dp, top = 14.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProjectPicture(s, open?.id, 72.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (open != null) "Open now" else if (s.plates.size > 1) "On the plates" else "On the plate", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text(open?.name ?: "Not saved as a project", style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(if (open != null) "$models · saved as you go" else models,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (open != null) Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More for ${open.name}") }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = { menu = false; onRename() })
                        DropdownMenuItem(text = { Text("Duplicate") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, onClick = { menu = false; onDuplicate() })
                        DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) }, onClick = { menu = false; onDelete() })
                    }
                }
            }
            Column(Modifier.padding(end = if (open != null) 12.dp else 0.dp)) {
                if (open == null) {
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onSave, enabled = !working, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
                        Icon(Icons.Outlined.Save, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Save as a project")
                    }
                    Text("It keeps ${if (s.plates.size > 1) "these plates" else "this plate"} under a name, to come back to. Every change after that is saved as you make it.",
                        Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                HorizontalDivider(Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Text("As a 3MF file, which OrcaSlicer on a computer opens as a project:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = onShare, enabled = n > 0 && !working, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp)) {
                        Icon(Icons.Outlined.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Share", maxLines = 1)
                    }
                    OutlinedButton(onClick = onKeep, enabled = n > 0 && !working, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp)) {
                        Icon(Icons.Outlined.SaveAlt, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Save to phone", maxLines = 1)
                    }
                }
                // the sheet covers the place where the app says it is busy
                if (working) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                    Text(s.busy.orEmpty(), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ProjectRow(s: AppState, p: ProjectInfo, onOpen: () -> Unit, onRename: () -> Unit, onDuplicate: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(p.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                Text(p.modelsText + " · " + ProjectStore.ago(p.modified), maxLines = 1, overflow = TextOverflow.Ellipsis)
                // which printer it was made for matters when that isn't the one in use
                if (p.printer.isNotBlank() && p.printer != s.printerPreset)
                    Text("For ${p.printer}", maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.tertiary)
            }
        },
        leadingContent = { ProjectPicture(s, p.id, 56.dp) },
        trailingContent = {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More for ${p.name}") }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Open") }, leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) }, onClick = { menu = false; onOpen() })
                    DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = { menu = false; onRename() })
                    DropdownMenuItem(text = { Text("Duplicate") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, onClick = { menu = false; onDuplicate() })
                    DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) }, onClick = { menu = false; onDelete() })
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClickLabel = "Open ${p.name}", onClick = onOpen),
    )
}

/**
 * A project's picture: its plate as the engine draws it, each model in the colour of its filament. An empty plate,
 * and a plate that isn't a project ([id] null), show a mark in its place.
 */
@Composable
fun ProjectPicture(s: AppState, id: String?, size: Dp) {
    val rev = s.pictureRev
    val image by produceState<ImageBitmap?>(null, id, rev) {
        value = if (id == null) null else withContext(Dispatchers.IO) { runCatching { BitmapFactory.decodeFile(s.projectPicture(id).absolutePath)?.asImageBitmap() }.getOrNull() }
    }
    // a backdrop that neither a white nor a black filament disappears on
    val back = if (isSystemInDarkTheme()) MaterialTheme.colorScheme.surfaceBright else MaterialTheme.colorScheme.surfaceContainerHighest
    Box(Modifier.size(size).clip(RoundedCornerShape(14.dp)).background(back), contentAlignment = Alignment.Center) {
        val shown = image
        if (shown != null) Image(shown, null, Modifier.fillMaxSize().padding(4.dp))
        else Icon(Icons.Outlined.ViewInAr, null, Modifier.size(size * 0.42f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun NameDialog(s: AppState, n: Naming, onDone: () -> Unit) {
    // the name comes selected, with the keyboard up: typing replaces it, Save keeps it
    var field by remember { mutableStateOf(TextFieldValue(n.start, TextRange(0, n.start.length))) }
    var failed by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(120); runCatching { focus.requestFocus() } }
    val typed = field.text.trim()
    val taken = typed.isNotEmpty() && s.projectNameTaken(typed, n.id)
    val same = n.id != null && typed == n.start
    fun confirm() {
        if (typed.isEmpty() || taken) return
        if (same) { onDone(); return }
        val ok = if (n.id == null) s.saveAsProject(typed) else s.renameProject(n.id, typed)
        if (!ok) { failed = true; return }
        onDone()
        n.then?.invoke()
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(if (n.id == null) "Save as a project" else "Rename the project") },
        text = {
            Column {
                if (n.id == null) {
                    Text((if (s.plates.size > 1) "The plates with their models, filaments, printer and settings are kept under this name. From then on they are saved as you change them."
                          else "The plate with its models, filaments, printer and settings is kept under this name. From then on it is saved as you change it."),
                        style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                }
                OutlinedTextField(field, { field = it; failed = false }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Name") }, singleLine = true, isError = taken || failed,
                    supportingText = { Text(if (taken) "You have a project with this name." else if (failed) "It couldn't be saved." else "") },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { confirm() }))
            }
        },
        confirmButton = { TextButton(enabled = typed.isNotEmpty() && !taken, onClick = { confirm() }) { Text(if (n.id == null) "Save" else "Rename") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}
