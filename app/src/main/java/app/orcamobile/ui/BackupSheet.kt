package app.orcamobile.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.orcamobile.AppState
import app.orcamobile.BackupOffer
import app.orcamobile.BackupPlan
import app.orcamobile.BackupReport
import app.orcamobile.Kept
import app.orcamobile.ProjectStore

// Backup: every project and preset in one file, to keep somewhere safe or to take to another phone, and the way back
// in. What a backup holds is shown before anything of it is taken.

private fun count(n: Int, one: String, many: String = one + "s") = if (n == 1) "1 $one" else "$n $many"
private fun size(bytes: Long) = if (bytes < 1_000_000) "${(bytes / 1000).coerceAtLeast(1)} KB" else if (bytes < 1_000_000_000) "${bytes / 1_000_000} MB" else String.format(java.util.Locale.ENGLISH, "%.1f GB", bytes / 1e9)
private fun date(at: Long) = java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.ENGLISH).format(java.util.Date(at))

@Composable
fun BackupSheet(s: AppState) {
    DisposableEffect(Unit) { onDispose { s.dropBackup() } }
    Column(Modifier.fillMaxHeight(0.92f)) {
        val offer = s.backupOffer
        if (offer != null) OfferPage(s, offer) else MakePage(s)
    }
}

/** What is going on, or what went wrong. */
@Composable
private fun Going(s: AppState) {
    val part = s.backupPart
    if (part != null) Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.busy.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (part >= 0f) TextButton(onClick = { s.stopBackup() }) { Text("Stop") }
        }
        if (part > 0f) LinearProgressIndicator(progress = { part }, modifier = Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    else s.backupProblem?.let {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
            Icon(Icons.Outlined.ErrorOutline, null, tint = MaterialTheme.colorScheme.error); Spacer(Modifier.width(12.dp))
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun SwitchRow(title: String, text: String, on: Boolean, enabled: Boolean = true, side: androidx.compose.ui.unit.Dp = 20.dp, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(horizontal = side, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(16.dp))
        Switch(on, null, enabled = enabled)
    }
}

@Composable
private fun ColumnScope.MakePage(s: AppState) {
    val ctx = LocalContext.current
    val working = s.backupPart != null
    var plan by remember { mutableStateOf<BackupPlan?>(null) }
    LaunchedEffect(s.coreReady, s.plateReady, working) { if (s.coreReady && s.plateReady && !working) plan = s.backupPlan() }
    var connection by remember { mutableStateOf(false) }
    val keeper = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { if (it != null) s.saveBackup(connection, it) }
    val opener = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) s.openBackup(it) }
    SheetTitle("Backup", "Your projects and presets in one file, to keep safe or to take to another phone")
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        Going(s)
        val p = plan
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth()) {
            Column(Modifier.padding(vertical = 14.dp)) {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Text("In the file", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    val empty = p != null && p.projects == 0 && p.presets == 0 && p.plate == null
                    val projects = (p?.projects ?: 0) + if (p?.plate != null) 1 else 0
                    Text(if (p == null) "Looking…" else if (empty) "Nothing to back up yet" else listOfNotNull(count(projects, "project"), count(p.presets, "preset"), p.fonts.takeIf { it > 0 }?.let { count(it, "font") }).joinToString(" · "),
                        style = MaterialTheme.typography.titleMedium)
                    if (p != null && !empty) Text("With their models, about ${size(p.bytes)} before it is packed." +
                        (p.plate?.let { " What is on the plate isn't saved as a project: it goes in as “$it”." } ?: ""),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (p?.connection == true) Box(Modifier.padding(top = 6.dp)) {
                    SwitchRow("Printer address and password", if (connection) "Anyone who gets the file can read them. Keep it to yourself." else "Left out: they have to be typed in again on another phone.", connection, !working, 16.dp) { connection = it }
                }
                val ready = p != null && s.busy == null && !s.slicing && (p.projects > 0 || p.presets > 0 || p.plate != null)
                Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { keeper.launch(s.backupName()) }, enabled = ready, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp)) {
                        Icon(Icons.Outlined.SaveAlt, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Save", maxLines = 1)
                    }
                    FilledTonalButton(onClick = {
                        s.shareBackup(connection) { f ->
                            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share the backup"))
                        }
                    }, enabled = ready, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp)) {
                        Icon(Icons.Outlined.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Share", maxLines = 1)
                    }
                }
                Text(if (s.slicing) "Wait for the slice to finish first." else if (s.backupAt == 0L) "No backup has been made on this phone yet." else "Last one made ${ProjectStore.ago(s.backupAt)}.",
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AutoCard(s, working)
        ListRow("Bring a backup in", "You see what is in it first", Icons.Outlined.SettingsBackupRestore) { if (s.busy == null && !s.slicing) opener.launch(arrayOf("*/*")) }
        Spacer(Modifier.navigationBarsPadding().height(24.dp))
    }
}

/** Backups the app makes by itself: where they go and how often. */
@Composable
private fun AutoCard(s: AppState, working: Boolean) {
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { if (it != null) s.pickAutoFolder(it) }
    val free = !working && s.busy == null && !s.slicing
    val on = s.autoEvery > 0 && s.autoFolder.isNotEmpty()
    fun pick() { runCatching { folder.launch(null) }.onFailure { s.toast = "This phone has no app to pick a folder with" } }
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth()) {
        Column(Modifier.padding(vertical = 6.dp)) {
            SwitchRow("Automatic backups", if (on) "When you leave the app and one is due" else "Into a folder you pick", on, free, 16.dp) { if (!it) s.backUpEvery(0) else if (s.autoFolder.isEmpty()) pick() else s.backUpEvery(1) }
            if (on) Column(Modifier.padding(horizontal = 16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((days, label) in listOf(1 to "Every day", 7 to "Every week")) FilterChip(s.autoEvery == days, { s.backUpEvery(days) }, { Text(label) })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.width(12.dp))
                    Text(s.autoFolderName(), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { pick() }, enabled = free) { Text("Change") }
                }
                if (s.autoProblem.isNotEmpty()) Text(s.autoProblem, Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                Text((if (s.autoAt > 0) "Up to date ${ProjectStore.ago(s.autoAt)}. " else "") + "The last ${app.orcamobile.AUTO_KEPT} are kept, without the printer's address and password.",
                    Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** What a backup holds, and what of it is to come in. */
@Composable
private fun ColumnScope.OfferPage(s: AppState, o: BackupOffer) {
    val working = s.backupPart != null
    BackHandler(!working) { s.dropBackup() }
    var ids by remember(o) { mutableStateOf(o.projects.filter { it.kept != Kept.Same }.map { it.info.id }.toSet()) }
    val fresh = o.presets.count { it.kept == Kept.New }
    val differ = o.presets.count { it.kept == Kept.Differs }
    var presets by remember(o) { mutableStateOf(fresh + differ > 0) }
    var replace by remember(o) { mutableStateOf(false) }
    var connection by remember(o) { mutableStateOf(o.host != null && !s.host.configured) }
    val choices = o.projects.filter { it.kept != Kept.Same }
    SheetTitle("Bring a backup in", if (o.made > 0) "Made on ${date(o.made)}" else null, onBack = { if (!working) s.dropBackup() })
    LazyColumn(Modifier.weight(1f)) {
        if (o.broken > 0) item { Text("${count(o.broken, "thing")} in this file can't be read and stay${if (o.broken == 1) "s" else ""} out.", Modifier.padding(horizontal = 20.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        if (o.projects.isEmpty() && o.presets.isEmpty() && o.host == null) item { Text("There is nothing in this backup.", Modifier.padding(horizontal = 20.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium) }
        if (o.projects.isNotEmpty()) item {
            Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { ListHeader("Projects · ${o.projects.size}") }
                if (choices.size > 1) TextButton(enabled = !working, onClick = { ids = if (ids.size == choices.size) emptySet() else choices.map { it.info.id }.toSet() }) { Text(if (ids.size == choices.size) "None" else "All") }
            }
        }
        items(o.projects, key = { it.info.id }) { p ->
            val same = p.kept == Kept.Same
            val on = p.info.id in ids
            Row(Modifier.fillMaxWidth().toggleable(on, enabled = !same && !working, role = Role.Checkbox) { ids = if (it) ids + p.info.id else ids - p.info.id }.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(p.info.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (same) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                    Text(when (p.kept) {
                        Kept.Same -> "On this phone already"
                        Kept.Differs -> "Differs from the one here. Comes in beside it."
                        Kept.New -> p.info.modelsText + (if (p.info.folder.isNotEmpty()) " · in ${app.orcamobile.Folders.label(p.info.folder)}" else "") + " · " + ProjectStore.ago(p.info.modified)
                    }, style = MaterialTheme.typography.bodySmall, color = if (p.kept == Kept.Differs) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(12.dp))
                if (same) Icon(Icons.Outlined.Check, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) else Checkbox(on, null, enabled = !working)
            }
        }
        if (o.presets.isNotEmpty()) {
            item { ListHeader("Presets · ${o.presets.size}") }
            val new = o.presets.filter { it.kept == Kept.New }.map { it.name }.distinct()
            if (fresh + differ == 0) item { Text("They are all on this phone already.", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (fresh > 0) item { SwitchRow(if (fresh == 1) "1 this phone doesn't have" else "$fresh this phone doesn't have", new.take(4).joinToString(", ") + if (new.size > 4) " and ${new.size - 4} more" else "", presets, !working) { presets = it } }
            if (differ > 0) item {
                val names = o.presets.filter { it.kept == Kept.Differs }.map { it.name }.distinct()
                SwitchRow(if (differ == 1) "Replace 1 that differs here" else "Replace $differ that differ here",
                    names.take(4).joinToString(", ") + (if (names.size > 4) " and ${names.size - 4} more" else "") + if (replace) ". This phone's go." else ". This phone's stay.", replace, !working) { replace = it }
            }
        }
        o.host?.let { h ->
            item { ListHeader("Printer connection") }
            item { SwitchRow(h.optString("url").ifEmpty { "Address and password" }, if (s.host.configured) "Takes the place of the connection on this phone." else "With its password or key, as it was set up on the other phone.", connection, !working) { connection = it } }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
    Going(s)
    val anything = ids.isNotEmpty() || presets && fresh > 0 || replace && differ > 0 || connection && o.host != null
    Button(onClick = { s.restoreBackup(ids, presets && fresh > 0, replace, connection) }, enabled = anything && s.busy == null && !s.slicing,
        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp), contentPadding = PaddingValues(vertical = 14.dp)) {
        Text(if (anything) "Bring in" else "Nothing to bring in")
    }
}

/** What came in, in full: which projects have another name now, and what stayed out and why. */
@Composable
fun BackupReportDialog(s: AppState, r: BackupReport) {
    val close = { s.backupReport = null }
    AlertDialog(
        onDismissRequest = close,
        icon = { Icon(Icons.Outlined.FileDownloadDone, null, tint = MaterialTheme.colorScheme.primary) },
        title = { Text("The backup is in") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(listOfNotNull(r.projects.size.takeIf { it > 0 }?.let { count(it, "project") }, r.presets.takeIf { it > 0 }?.let { count(it, "preset") }, "the printer connection".takeIf { r.connection })
                    .let { l -> if (l.size > 1) l.dropLast(1).joinToString(", ") + " and " + l.last() else l.firstOrNull() ?: "nothing new" }.replaceFirstChar { it.uppercase() } + " came in.")
                if (r.renamed.isNotEmpty()) {
                    Text("Under another name", Modifier.padding(top = 12.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    for ((from, to) in r.renamed.take(12)) Text("$from is “$to” here", style = MaterialTheme.typography.bodyMedium)
                    if (r.renamed.size > 12) Text("and ${r.renamed.size - 12} more", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (r.left.isNotEmpty()) {
                    Text("Missing", Modifier.padding(top = 12.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.tertiary)
                    for ((label, reason) in r.left.take(12)) {
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                        Text(reason, Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (r.left.size > 12) Text("and ${r.left.size - 12} more", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("OK") } },
    )
}
