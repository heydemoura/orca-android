package app.orcamobile.ui

import android.content.Intent
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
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
import app.orcamobile.ProjectSort
import app.orcamobile.ProjectStore
import app.orcamobile.Sheet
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
    var q by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf<String?>(null) }
    var moving by remember { mutableStateOf<List<ProjectInfo>?>(null) }
    var folderTask by remember { mutableStateOf<FolderTask?>(null) }
    val others = sorted(s.projects.filter { it.id != s.projectId }, s.projectSort)
    // a folder that has lost its last project is gone
    val inside = folder?.takeIf { it in s.projectFolders }
    BackHandler(inside != null) { folder = null }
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
        if (inside != null) {
            FolderView(s, inside, sorted(s.projects.filter { it.folder == inside }, s.projectSort), onBack = { folder = null }, onTask = { folderTask = FolderTask(inside, it) }) { p ->
                ProjectRow(s, p, onOpen = { if (p.id == s.projectId) folder = null else leaveFor(p) }, onRename = { naming = Naming(p.id, p.name) }, onMove = { moving = listOf(p) }, onDuplicate = { s.duplicateProject(p.id) }, onDelete = { deleting = p })
            }
            return@Column
        }
        val query = q.trim()
        // with the keyboard up there is little room: during a search the list is all there is
        SheetTitle("Projects", if (query.isEmpty()) "Plates with their models, filaments and settings, kept under a name" else null)
        val finds = if (query.isEmpty()) emptyList() else others.filter { p -> p.name.contains(query, true) || p.folder.contains(query, true) || p.printer.contains(query, true) }
        if (others.size > 5 || q.isNotEmpty()) SearchField(q, { q = it }, "Search projects")
        val list = rememberLazyListState()
        LaunchedEffect(query) { list.scrollToItem(0) }
        LazyColumn(Modifier.weight(1f), state = list) {
            if (query.isEmpty()) item {
                PlateCard(s, open,
                    onSave = { naming = Naming(null, s.suggestProjectName()) },
                    onShare = { share() }, onKeep = { keep() },
                    onRename = { open?.let { naming = Naming(it.id, it.name) } },
                    onMove = { open?.let { moving = listOf(it) } },
                    onDuplicate = { open?.let { s.duplicateProject(it.id) } },
                    onDelete = { deleting = open })
            }
            if (query.isEmpty()) item {
                ListItem(
                    headlineContent = { Text("New project") },
                    supportingContent = { Text("An empty plate. The printer, the filaments and the settings stay as they are.") },
                    leadingContent = { Icon(Icons.Filled.Add, null, tint = MaterialTheme.colorScheme.primary) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(enabled = open != null || s.modelsTotal > 0 || s.platesShown) { leaveFor(null) },
                )
            }
            if (query.isEmpty() && (others.isNotEmpty() || s.projectFolders.isNotEmpty())) item { ListTop(s, "On this phone", others.size > 1) }
            if (query.isEmpty()) items(s.projectFolders, key = { "folder/$it" }) { f ->
                FolderRow(s, f, s.projects.count { it.folder == f }, onOpen = { folder = f }, onTask = { folderTask = FolderTask(f, it) })
            }
            else if (finds.isEmpty()) item {
                Text("No project has “$query” in its name, its folder or its printer.", Modifier.padding(horizontal = 20.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // a search goes through the folders too, and says which one a project is in
            items(if (query.isEmpty()) others.filter { it.folder.isEmpty() } else finds, key = { it.id }) { p ->
                ProjectRow(s, p, inFolder = query.isNotEmpty(), onOpen = { leaveFor(p) }, onRename = { naming = Naming(p.id, p.name) }, onMove = { moving = listOf(p) }, onDuplicate = { s.duplicateProject(p.id) }, onDelete = { deleting = p })
            }
            if (query.isEmpty()) item { HorizontalDivider(Modifier.padding(vertical = 8.dp)); ListRow("Backup", "All projects and presets in one file", Icons.Outlined.SettingsBackupRestore) { s.sheet = Sheet.Backup } }
            item { Spacer(Modifier.navigationBarsPadding().height(72.dp)) }
        }
    }

    naming?.let { n ->
        NameDialog(s, n, onDone = { naming = null })
    }
    moving?.let { ps -> FolderDialog(s, ps) { moving = null } }
    folderTask?.let { t -> FolderTaskDialog(s, t, onMoved = { if (folder == t.name) folder = it }) { folderTask = null } }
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

private fun sorted(of: List<ProjectInfo>, by: ProjectSort) = when (by) {
    ProjectSort.Changed -> of.sortedByDescending { it.modified }
    ProjectSort.Name -> of.sortedBy { it.name.lowercase() }
    ProjectSort.Created -> of.sortedByDescending { it.created }
    ProjectSort.Printer -> of.sortedWith(compareBy<ProjectInfo> { it.printer.lowercase() }.thenByDescending { it.modified })
}

/** The heading over the saved projects, with the order they are in. */
@Composable
private fun ListTop(s: AppState, title: String, sortable: Boolean) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { ListHeader(title) }
        if (sortable) Box {
            TextButton(onClick = { menu = true }) { Icon(Icons.Outlined.SwapVert, "Sorted by", Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(s.projectSort.label) }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                for (by in ProjectSort.entries) DropdownMenuItem(text = { Text(by.label) }, onClick = { menu = false; s.sortProjects(by) },
                    trailingIcon = { if (by == s.projectSort) Icon(Icons.Outlined.Check, "Chosen", tint = MaterialTheme.colorScheme.primary) })
            }
        }
    }
}

/** What is asked for a folder: another name, or for its projects to be taken out of it. */
private class FolderTask(val name: String, val rename: Boolean)

@Composable
private fun FolderMenu(name: String, onTask: (Boolean) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More for the folder $name") }
        DropdownMenu(menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = { menu = false; onTask(true) })
            DropdownMenuItem(text = { Text("Take the projects out") }, leadingIcon = { Icon(Icons.Outlined.FolderOff, null) }, onClick = { menu = false; onTask(false) })
        }
    }
}

@Composable
private fun FolderRow(s: AppState, name: String, count: Int, onOpen: () -> Unit, onTask: (Boolean) -> Unit) {
    val holdsOpen = s.project?.folder == name
    ListItem(
        headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text((if (count == 1) "1 project" else "$count projects") + if (holdsOpen) " · one is open" else "") },
        leadingContent = {
            Box(Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        },
        trailingContent = { FolderMenu(name, onTask) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClickLabel = "Open the folder $name", onClick = onOpen),
    )
}

@Composable
private fun ColumnScope.FolderView(s: AppState, name: String, of: List<ProjectInfo>, onBack: () -> Unit, onTask: (Boolean) -> Unit, row: @Composable (ProjectInfo) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { SheetTitle(name, if (of.size == 1) "1 project" else "${of.size} projects", onBack) }
        FolderMenu(name, onTask)
        Spacer(Modifier.width(8.dp))
    }
    LazyColumn(Modifier.weight(1f), state = rememberLazyListState()) {
        if (of.size > 1) item { ListTop(s, "In this folder", true) }
        items(of, key = { it.id }) { row(it) }
        item { Spacer(Modifier.navigationBarsPadding().height(72.dp)) }
    }
}

/** Where [ps] go: one of the folders there are, a new one, or none. */
@Composable
private fun FolderDialog(s: AppState, ps: List<ProjectInfo>, onDone: () -> Unit) {
    val now = ps.map { it.folder }.distinct().singleOrNull()
    val folders = s.projectFolders
    var making by remember { mutableStateOf(folders.isEmpty()) }
    var name by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(making) { if (making) { delay(120); runCatching { focus.requestFocus() } } }
    fun put(f: String) { onDone(); s.moveProjects(ps.map { it.id }, f) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(if (making) "New folder" else "Move ${ps.singleOrNull()?.name ?: "${ps.size} projects"}") },
        text = {
            if (making) OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Name of the folder") }, singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) put(name) }))
            else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(listOf("") + folders) { f ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).selectable(f == now) { if (f == now) onDone() else put(f) }.heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (f.isEmpty()) Icons.Outlined.FolderOff else Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(f.ifEmpty { "No folder" }, Modifier.weight(1f).padding(horizontal = 14.dp), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (f == now) Icon(Icons.Outlined.Check, "It is here", tint = MaterialTheme.colorScheme.primary)
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { making = true }.heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.CreateNewFolder, null, tint = MaterialTheme.colorScheme.primary)
                        Text("New folder", Modifier.padding(horizontal = 14.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        },
        confirmButton = { if (making) TextButton(enabled = name.isNotBlank(), onClick = { put(name) }) { Text("Move here") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/** Another name for a folder (one that is taken joins the two), or its projects taken out of it. */
@Composable
private fun FolderTaskDialog(s: AppState, t: FolderTask, onMoved: (String?) -> Unit, onDone: () -> Unit) {
    val ids = s.projects.filter { it.folder == t.name }.map { it.id }
    var field by remember { mutableStateOf(TextFieldValue(t.name, TextRange(0, t.name.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (t.rename) { delay(120); runCatching { focus.requestFocus() } } }
    val typed = field.text.trim().take(60)
    val joins = typed != t.name && typed in s.projectFolders
    fun confirm() { if (t.rename && typed.isEmpty()) return; onDone(); val to = if (t.rename) typed else ""; onMoved(to.ifEmpty { null }); s.moveProjects(ids, to) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(if (t.rename) "Rename the folder" else "Take the projects out of ${t.name}?") },
        text = {
            if (t.rename) OutlinedTextField(field, { field = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Name") }, singleLine = true,
                supportingText = { Text(if (joins) "There is a folder with this name: the projects go in with those there." else "") },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { confirm() }))
            else Text((if (ids.size == 1) "Its project goes" else "Its ${ids.size} projects go") + " back among the others, and the folder is gone. Nothing is deleted.")
        },
        confirmButton = { TextButton(enabled = !t.rename || typed.isNotEmpty(), onClick = { confirm() }) { Text(if (!t.rename) "Take them out" else if (joins) "Join" else "Rename") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/** What is on the plate right now: the open project, or a plate that can become one. */
@Composable
private fun PlateCard(
    s: AppState, open: ProjectInfo?, onSave: () -> Unit, onShare: () -> Unit, onKeep: () -> Unit,
    onRename: () -> Unit, onMove: () -> Unit, onDuplicate: () -> Unit, onDelete: () -> Unit,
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
                        DropdownMenuItem(text = { Text("Move to a folder") }, leadingIcon = { Icon(Icons.Outlined.DriveFileMove, null) }, onClick = { menu = false; onMove() })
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
private fun ProjectRow(s: AppState, p: ProjectInfo, inFolder: Boolean = false, onOpen: () -> Unit, onRename: () -> Unit, onMove: () -> Unit, onDuplicate: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(p.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                Text(if (p.id == s.projectId) "Open now · " + p.modelsText else p.modelsText + " · " + ProjectStore.ago(p.modified), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (inFolder && p.folder.isNotEmpty()) Text("In ${p.folder}", maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                    DropdownMenuItem(text = { Text("Move to a folder") }, leadingIcon = { Icon(Icons.Outlined.DriveFileMove, null) }, onClick = { menu = false; onMove() })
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
