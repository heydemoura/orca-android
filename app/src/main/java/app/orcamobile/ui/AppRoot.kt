package app.orcamobile.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.orcamobile.AppState
import app.orcamobile.Screen
import app.orcamobile.Sheet
import app.orcamobile.Tower
import app.orcamobile.model.PlacedObject
import app.orcamobile.net.HostType
import app.orcamobile.net.PrintHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun AppRoot(s: AppState) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(s.toast) {
        s.toast?.let {
            val undo = s.toastUndo?.takeIf { u -> u.first == it }?.second
            // one with a button stays longer: there is something to decide
            if (undo == null) snackbar.showSnackbar(it)
            else if (snackbar.showSnackbar(it, "Undo", withDismissAction = true, duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) (s.toastUndo?.takeIf { u -> u.first == it }?.second ?: undo)()
            s.toast = null
        }
    }
    // A slice or an upload goes on with the screen off or another app in front (see Work). While it is being
    // watched the screen stays lit, and Android (13 on) is asked, once, whether the app may show how far the job
    // is and how it ended as notifications.
    val view = LocalView.current
    val working = s.slicing || s.slicingAll != null || s.uploading
    DisposableEffect(working) { view.keepScreenOn = working; onDispose { view.keepScreenOn = false } }
    val context = LocalContext.current
    val mayNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(s.slicing) {
        if (s.slicing && Build.VERSION.SDK_INT >= 33 && !s.askedNotifications &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            s.askedNotifications = true
            mayNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val side = sideways()
    Scaffold(
        // a sheet covers the foot of the screen: while one is open it shows the messages itself (see Sheets)
        snackbarHost = { if (s.sheet == Sheet.None || s.sheet == Sheet.Shape || side && s.sheet == Sheet.Object) SnackbarHost(snackbar, if (s.screen == Screen.Device) Modifier else Modifier.besidePanel()) },
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0),
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when (s.screen) {
                Screen.Plate -> PlateScreen(s)
                Screen.Preview -> PreviewScreen(s)
                Screen.Device -> PrinterScreen(s)
                Screen.Assembly -> AssemblyScreen(s)
            }
            if (s.sheet == Sheet.Shape && !side) ShapePanel(s, Modifier.align(Alignment.BottomCenter))
            if (s.slicing || s.slicingAll != null) SlicingOverlay(s)
            s.busy?.let { BusyOverlay(it) }
        }
    }
    Sheets(s, snackbar)
    s.sliceProblem?.let { SliceProblemDialog(s, it) }
    if (s.pendingFiles.size > 1) JoinFilesDialog(s)
    s.pendingProject?.let { PendingProjectDialog(s, it) }
    s.pendingDrawing?.let { DrawingDialog(s, it) }
    s.importReport?.let { ImportReportDialog(s, it) }
    s.backupReport?.let { BackupReportDialog(s, it) }
    s.spoolOffer?.let { SpoolsDialog(s, it) }
    // one question at a time: the report of an import first, the project's settings after it
    if (s.importReport == null && s.pendingFiles.size <= 1) s.projectOffer?.let { ProjectOfferDialog(s, it) }
}

/** Why Orca wouldn't slice, in full; a snackbar would cut it short and be gone before it is read. */
@Composable
private fun SliceProblemDialog(s: AppState, p: app.orcamobile.SliceProblem) {
    val mixed = p.kind == "mixed_temps"
    AlertDialog(
        onDismissRequest = { s.sliceProblem = null },
        icon = { Icon(Icons.Outlined.ErrorOutline, null, tint = if (mixed) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error) },
        title = { Text(p.title ?: if (mixed) "These filaments print at different heats" else "Orca can't slice this plate") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(p.message)
                if (p.kind == "reach") Text(if (s.twoNozzles) "Move it in from the edge of the plate, or give the filament the other nozzle." else "Move it in from the edge of the plate.", Modifier.padding(top = 12.dp))
                if (mixed) Text("Slicing anyway switches this check off for the next slices too. It is under Process, Multi-material.",
                    Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            if (mixed) TextButton(onClick = { s.sliceProblem = null; s.allowMixedTemps(true); s.slice() }) { Text("Slice anyway") }
            else TextButton(onClick = { s.sliceProblem = null }) { Text("OK") }
        },
        dismissButton = when {
            mixed -> ({ TextButton(onClick = { s.sliceProblem = null }) { Text("Cancel") } })
            p.kind == "reach" && s.twoNozzles -> ({ TextButton(onClick = { s.sliceProblem = null; s.showNozzles() }) { Text("Nozzles") } })
            else -> null
        },
    )
}

/** A drawing in several colours: one piece, or a part for each colour. */
@Composable
private fun DrawingDialog(s: AppState, d: app.orcamobile.DrawingOffer) {
    var leave by remember(d) { mutableStateOf(emptySet<Int>()) }
    val left = d.inks.size - leave.size
    AlertDialog(
        onDismissRequest = { s.dropDrawing() },
        title = { Text("${d.name} has ${d.inks.size} colours") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("In its colours, each one becomes a part with a filament of its own. As one piece, it all prints in one.")
                InkChoice(d.inks, leave) { leave = it }
            }
        },
        confirmButton = { Button(onClick = { s.importDrawing(true, leave) }, enabled = left > 0) { Text("In its colours") } },
        dismissButton = { TextButton(onClick = { s.importDrawing(false, leave) }, enabled = left > 0) { Text("One piece") } },
    )
}

/**
 * Several files were picked at once. Whether they are separate models or the pieces of one (a body and its
 * lettering, each exported to its own file) is something only the person who picked them knows.
 */
@Composable
private fun JoinFilesDialog(s: AppState) {
    val files = s.pendingFiles
    AlertDialog(
        onDismissRequest = { s.pendingFiles = emptyList() },
        title = { Text("${files.size} files: one model or ${files.size}?") },
        text = {
            Text("Separate models each get their own place on the plate.\n\nAs one model, the files are its parts and stay fitted together the way " +
                "they were drawn, each with its own filament. That suits a design exported in pieces, one per colour.")
        },
        confirmButton = { Button(onClick = { s.pendingFiles = emptyList(); s.importJoined(files) }) { Text("One model") } },
        dismissButton = { TextButton(onClick = { s.pendingFiles = emptyList(); files.forEach { s.importUri(it) } }) { Text("Separate models") } },
    )
}

/** What Orca warned about while slicing: the first one at a glance, all of them in full on a tap. */
@Composable
private fun SliceWarnings(warnings: List<String>) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.padding(top = 4.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Read in full") { open = true }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Outlined.WarningAmber, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.tertiary)
        Spacer(Modifier.width(8.dp))
        Text(warnings.first(), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (warnings.size > 1) Text("+${warnings.size - 1}", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.tertiary)
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        icon = { Icon(Icons.Outlined.WarningAmber, null, tint = MaterialTheme.colorScheme.tertiary) },
        title = { Text(if (warnings.size == 1) "Orca's warning" else "${warnings.size} warnings from Orca") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                for (w in warnings) Text(w)
                Text("The G-code was made all the same. Whether to print it is yours to judge.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("OK") } },
    )
}

// ------------------------------------------------------------------ Plate

@Composable
fun PlateScreen(s: AppState) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> s.importPicked(uris) }
    Box(Modifier.fillMaxSize()) {
        Viewer3D(s, preview = false, modifier = Modifier.fillMaxSize().besidePanel())
        // painting takes the whole screen: the plate's own bars would only invite a slice of a model half painted
        s.paint?.let { PaintOverlay(s, it); return@Box }
        if (sideways()) { PlateSideways(s) { picker.launch(arrayOf("*/*")) }; return@Box }
        TopScrim()

        Column(Modifier.fillMaxWidth().align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.statusBars)) {
            TopBar(s)
            PresetStrip(s)
        }

        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val sel = s.objects.firstOrNull { it.id == s.selectedId }
            val tower = if (sel == null && s.towerSelected) s.tower else null
            AnimatedVisibility(sel != null && !s.carrying, enter = fadeIn() + slideInVertically { it / 2 }, exit = fadeOut() + slideOutVertically { it / 2 }) {
                if (sel != null) ObjectToolbar(s, sel)
            }
            AnimatedVisibility(tower != null, enter = fadeIn() + slideInVertically { it / 2 }, exit = fadeOut() + slideOutVertically { it / 2 }) {
                if (tower != null) TowerToolbar(s, tower)
            }
            // not while the plate is still coming back: at start-up, and when another plate or project takes the screen
            if (s.objects.isEmpty() && s.coreReady && s.plateReady) EmptyHint { picker.launch(arrayOf("*/*")) }
            // the plates of the project, once it has several; a selected model's tools take their place while it is selected
            if (s.platesShown && (sel == null && tower == null || s.carrying)) PlateStrip(s)
            PlateActions(s, { picker.launch(arrayOf("*/*")) })
        }
    }
}

/** The plate with the phone on its side: the plates of the project under the view, everything else in the panel. */
@Composable
private fun BoxScope.PlateSideways(s: AppState, onAdd: () -> Unit) {
    val sel = s.objects.firstOrNull { it.id == s.selectedId }
    val tower = if (sel == null && s.towerSelected) s.tower else null
    Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().besidePanel().clearOfEdges(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (s.objects.isEmpty() && s.coreReady && s.plateReady) EmptyHint(onAdd)
        if (s.platesShown) PlateStrip(s)
    }
    SidePanel {
        when {
            // the tools of a model stand beside it, where upright they are a sheet below it
            s.sheet == Sheet.Object -> { BackHandler { s.commitPlate(); s.sheet = Sheet.None }; ObjectSheet(s, side = true) }
            s.sheet == Sheet.Shape -> ShapePanelSide(s)
            else -> {
                TopBar(s)
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    if (sel != null) ObjectToolbar(s, sel)
                    if (tower != null) TowerToolbar(s, tower)
                    PresetStrip(s, stacked = true)
                }
                PlateActions(s, onAdd, side = true)
            }
        }
    }
}

@Composable
private fun PlateActions(s: AppState, onAdd: () -> Unit, side: Boolean = false) = BottomActions(
    count = s.objects.size,
    onAdd = onAdd,
    onSlice = { s.slice() },
    sliceEnabled = s.objects.isNotEmpty() && s.coreReady && s.printerPreset.isNotEmpty(),
    hasResult = !s.dirtySinceSlice && s.gcodeFile != null,
    onPreview = { s.showPreview() },
    side = side,
)

@Composable
fun TopBar(s: AppState) {
    var menu by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear the plate?") },
        text = { Text("All ${s.objects.size} models come off " + (if (s.plates.size > 1) s.plateName(s.plateAt) else "the plate") + ", with the changes made to them here. Filaments and settings are kept.") },
        confirmButton = { TextButton(onClick = { confirmClear = false; s.clearPlate() }) { Text("Clear plate") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
    )
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        // The title is the open project's name, and the way to the projects. While the engine is still loading, or
        // has something to say, the line under it says that.
        val project = s.project
        Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Projects") { s.sheet = Sheet.Projects }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f, fill = false)) {
                Text(project?.name ?: "Orca Mobile", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (project != null && s.coreReady) "Project · saved as you go" else s.coreStatus, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Filled.ArrowDropDown, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val connected = s.host.configured
        // a printer that can be asked what it is doing gets its page; any other, the settings of its connection
        IconButton(onClick = { s.openDevice() }) {
            Icon(if (connected) Icons.Filled.Wifi else Icons.Outlined.WifiOff, if (s.canWatch) "The printer" else "Printer connection",
                tint = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
            // where it doesn't fit it ends in the middle of a row, which says that it goes on
            val room = LocalConfiguration.current.screenHeightDp - 24
            DropdownMenu(menu, onDismissRequest = { menu = false }, modifier = if (sideways()) Modifier.heightIn(max = (16 + 48 * ((room / 48f - 0.5f).toInt() + 0.5f)).dp) else Modifier) {
                DropdownMenuItem(text = { Text("Projects") }, leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) }, onClick = { menu = false; s.sheet = Sheet.Projects })
                DropdownMenuItem(text = { Text("Add text") }, leadingIcon = { Icon(Icons.Outlined.TextFields, null) }, enabled = s.coreReady && s.plateReady, onClick = { menu = false; s.openText(null) })
                DropdownMenuItem(text = { Text("Arrange plate") }, leadingIcon = { Icon(Icons.Outlined.GridView, null) }, onClick = { menu = false; s.arrange() })
                // one model is quick to add again; a plate of several is asked about first, as nothing brings it back
                DropdownMenuItem(text = { Text("Clear plate") }, leadingIcon = { Icon(Icons.Outlined.DeleteSweep, null) }, enabled = s.objects.isNotEmpty(),
                    onClick = { menu = false; if (s.objects.size > 1) confirmClear = true else s.clearPlate() })
                if (s.plates.size > 1) DropdownMenuItem(text = { Text("Slice all plates") }, leadingIcon = { Icon(Icons.Outlined.DynamicFeed, null) },
                    enabled = s.coreReady && s.printerPreset.isNotEmpty() && s.modelsTotal > 0, onClick = { menu = false; s.sliceAll() })
                DropdownMenuItem(text = { Text("Plates") }, leadingIcon = { Icon(Icons.Outlined.Dashboard, null) }, enabled = s.coreReady && s.plateReady, onClick = { menu = false; s.sheet = Sheet.Plates })
                DropdownMenuItem(text = { Text("Assembly") }, leadingIcon = { Icon(Icons.Outlined.ViewInAr, null) }, enabled = s.coreReady && s.plateReady && s.modelsTotal > 0, onClick = { menu = false; s.openAssembly() })
                DropdownMenuItem(text = { Text("Measure") }, leadingIcon = { Icon(Icons.Outlined.Straighten, null) }, enabled = s.coreReady && s.plateReady && s.modelsTotal > 0, onClick = { menu = false; s.openAssembly(measure = true) })
                DropdownMenuItem(text = { Text("Add a plate") }, leadingIcon = { Icon(Icons.Outlined.LibraryAdd, null) }, enabled = s.coreReady, onClick = { menu = false; s.addPlate() })
                DropdownMenuItem(text = { Text("Calibration") }, leadingIcon = { Icon(Icons.Outlined.Straighten, null) }, enabled = s.coreReady && s.printerPreset.isNotEmpty(),
                    onClick = { menu = false; s.openCalibration() })
                DropdownMenuItem(text = { Text("Change printer") }, leadingIcon = { Icon(Icons.Outlined.Print, null) }, onClick = { menu = false; s.sheet = Sheet.Setup })
                DropdownMenuItem(text = { Text("Your presets") }, leadingIcon = { Icon(Icons.Outlined.Tune, null) }, enabled = s.coreReady, onClick = { menu = false; s.sheet = Sheet.Presets })
                DropdownMenuItem(text = { Text("Backup") }, leadingIcon = { Icon(Icons.Outlined.SettingsBackupRestore, null) }, enabled = s.coreReady && s.plateReady, onClick = { menu = false; s.sheet = Sheet.Backup })
                DropdownMenuItem(text = { Text("About Orca Mobile") }, leadingIcon = { Icon(Icons.Outlined.Info, null) }, onClick = { menu = false; s.sheet = Sheet.About })
            }
        }
    }
}

@Composable
fun PresetStrip(s: AppState, stacked: Boolean = false) {
    if (stacked) Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { PresetChips(s, Modifier.fillMaxWidth()) }
    else Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) { PresetChips(s, Modifier.widthIn(max = 254.dp)) }
}

/** The printer, the filaments and the process, each the way to its own sheet. */
@Composable
private fun PresetChips(s: AppState, modifier: Modifier) {
        PresetChip(Icons.Outlined.Print, "Printer", s.printerPreset.ifEmpty { "Choose printer" }, s.overrides["printer"]!!.isNotEmpty(), modifier) { s.sheet = if (s.printerPreset.isEmpty()) Sheet.Setup else Sheet.Printer }
        val slots = s.slots
        val edited = slots.any { it.overrides.isNotEmpty() }
        if (slots.size == 1) PresetChip("Filament", edited, modifier = modifier, onClick = { s.sheet = Sheet.Filament },
            leading = { Box(Modifier.size(18.dp).clip(CircleShape).background(Color(slots[0].color)).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)) }) {
            Text(slots[0].preset.ifEmpty { "—" }, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // several filaments: each one as its numbered colour dot
        else PresetChip("Filaments", edited, modifier = modifier, onClick = { s.sheet = Sheet.Filament }, leading = null) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                slots.take(6).forEachIndexed { i, f -> SlotDot(i, f.color, 20.dp) }
                if (slots.size > 6) Text("+${slots.size - 6}", style = MaterialTheme.typography.bodyMedium)
            }
        }
        PresetChip(Icons.Outlined.Layers, "Process", s.processPreset.ifEmpty { "—" }, s.overrides["print"]!!.isNotEmpty(), modifier) { s.processPage = null; s.sheet = Sheet.Process }
}

@Composable
fun PresetChip(icon: ImageVector, label: String, value: String, modified: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) =
    PresetChip(label, modified, onClick, modifier, leading = { Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) }) {
        Text(value, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }

@Composable
fun PresetChip(label: String, modified: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, leading: (@Composable () -> Unit)?, value: @Composable () -> Unit) {
    Surface(
        onClick = onClick, modifier = modifier, shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
        tonalElevation = 2.dp,
    ) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (leading != null) { leading(); Spacer(Modifier.width(8.dp)) }
            Column {
                Text(label + if (modified) " · edited" else "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                value()
            }
        }
    }
}

@Composable
fun EmptyHint(onAdd: () -> Unit) {
    Surface(onClick = onAdd, shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.9f), modifier = Modifier.padding(16.dp)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.ViewInAr, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Your plate is empty", style = MaterialTheme.typography.titleSmall)
                Text("Add an STL, STEP, 3MF, OBJ or SVG from your phone, Drive or Downloads. Drag with one finger to orbit, pinch to zoom, two fingers to pan.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun BottomActions(count: Int, onAdd: () -> Unit, onSlice: () -> Unit, sliceEnabled: Boolean, hasResult: Boolean, onPreview: () -> Unit, side: Boolean = false) {
    // in the panel at the side it is the foot of the panel, narrower, and has no edge of its own
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = if (side) RectangleShape else RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 3.dp) {
        // the bar's surface runs under the system navigation bar; only its content keeps clear of it
        Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(horizontal = 16.dp, vertical = if (side) 8.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = onAdd, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
                Icon(Icons.Filled.Add, null); Spacer(Modifier.width(6.dp)); Text(if (side && hasResult) "Add" else "Add model")
            }
            Spacer(Modifier.width(8.dp))
            // The count is the one thing in this bar that can go: on a narrow phone, once the preview button is there
            // too, it would be squeezed into a column of letters. It is shown only when it fits on one line.
            var countFits by remember { mutableStateOf(true) }
            Text(if (count == 1) "1 object" else "$count objects", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, softWrap = false, onTextLayout = { countFits = !it.hasVisualOverflow },
                modifier = Modifier.weight(1f).alpha(if (countFits) 1f else 0f))
            if (hasResult) {
                IconButton(onClick = onPreview) { Icon(Icons.Outlined.Visibility, "Show preview") }
            }
            Button(onClick = onSlice, enabled = sliceEnabled, contentPadding = PaddingValues(horizontal = 22.dp, vertical = 14.dp)) {
                Icon(Icons.Filled.ContentCut, null); Spacer(Modifier.width(8.dp)); Text("Slice", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** What can be done with the selected model: its tools, and the two that need no sheet. */
@Composable
fun ObjectToolbar(s: AppState, o: PlacedObject) {
    Surface(
        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, tonalElevation = 4.dp,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 480.dp).fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 6.dp, vertical = 6.dp)) {
            if (s.artToPlace != null) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 10.dp)) {
                    Icon(Icons.Outlined.TouchApp, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text("Tap the place on the model where it goes", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { s.cancelArt() }) { Text("Cancel") }
                }
                return@Column
            }
            if (s.layFlatMode) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 10.dp)) {
                    Icon(Icons.Outlined.TouchApp, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text("Tap the face that should sit on the bed", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { s.layFlatMode = false }) { Text("Cancel") }
                }
                return@Column
            }
            val size = o.size()
            Row(verticalAlignment = Alignment.CenterVertically) {
                BoxWithConstraints(Modifier.weight(1f).padding(start = 10.dp)) {
                    // beside four buttons a narrow phone has room for the size alone
                    val roomy = maxWidth >= 200.dp
                    Column {
                        Text(o.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (s.isOutside(o)) Text(if (roomy) "Doesn't fit the plate here" else "Doesn't fit", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, maxLines = 1)
                        else Text((if (roomy) "%.0f × %.0f × %.0f mm · long-press to drag" else "%.0f×%.0f×%.0f mm").format(size[0], size[1], size[2]), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = { s.startPaint(o.id) }) {
                    BadgedBox(badge = { if (o.painted) Badge(containerColor = MaterialTheme.colorScheme.tertiary) }) {
                        Icon(Icons.Outlined.Brush, if (o.painted) "Paint this model (it has paint)" else "Paint this model")
                    }
                }
                IconButton(onClick = { s.openModelSettings() }) {
                    BadgedBox(badge = { if (o.hasOwn) Badge(containerColor = MaterialTheme.colorScheme.tertiary) }) {
                        Icon(Icons.Outlined.Tune, if (o.hasOwn) "Settings of this model alone (it has some)" else "Settings of this model alone")
                    }
                }
                IconButton(onClick = { s.duplicate(o.id) }) { Icon(Icons.Outlined.ContentCopy, "Copy this model") }
                IconButton(onClick = { s.delete(o.id) }) { Icon(Icons.Outlined.Delete, "Remove this model") }
            }
            ToolRow(s, o, selected = null) { s.objectTab = it; s.sheet = Sheet.Object }
        }
    }
}

/** The prime tower was tapped on the plate: what it is, how to move it, and the way to its settings. */
@Composable
fun TowerToolbar(s: AppState, t: Tower) {
    Surface(
        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, tonalElevation = 4.dp,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 480.dp).fillMaxWidth()
    ) {
        Row(Modifier.padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Prime tower · %.0f × %.0f mm".format(t.w, t.d), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Each filament is primed here after a change. Long-press it, then drag to move it.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { s.processPage = multiPage.id; s.sheet = Sheet.Process }) { Text("Settings") }
        }
    }
}

@Composable
fun SlicingOverlay(s: AppState) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)).clickable(enabled = true) {}, contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.padding(32.dp)) {
            Column(Modifier.padding(24.dp).widthIn(min = 260.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val all = s.slicingAll
                Text(if (s.sliceStopping) "Stopping" else if (all != null) "Slicing ${all.name}" else "Slicing", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (all != null && all.of > 1) Text("Plate ${all.at} of ${all.of}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                if (s.sliceStopping) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { s.sliceProgress / 100f }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Text(if (s.sliceStopping) "The step under way has to finish first" else "${s.sliceProgress}% · ${s.sliceMessage}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                Spacer(Modifier.height(12.dp))
                // the button keeps its place while it has nothing to do, so the card doesn't jump
                TextButton(onClick = { s.cancelSlice() }, enabled = s.sliceStoppable && !s.sliceStopping) { Text("Cancel") }
            }
        }
    }
}

@Composable
fun BusyOverlay(message: String) {
    // What is over in a blink (a small plate coming back on screen) shows nothing: the screen would only flicker.
    // Touches are held back from the first moment all the same.
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(200); shown = true }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (shown) 0.35f else 0f)).clickable(enabled = true, indication = null, interactionSource = remember { MutableInteractionSource() }) {},
        contentAlignment = Alignment.Center) {
        if (shown) Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                Spacer(Modifier.width(14.dp))
                Text(message, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

// ------------------------------------------------------------------ Preview

@Composable
fun PreviewScreen(s: AppState) {
    BackHandler { s.leavePreview() }
    val tp = s.toolpaths
    val layers = tp?.layerZ?.size ?: 0
    var top by remember(tp) { mutableIntStateOf(layers - 1) }
    var scrubbing by remember { mutableStateOf(false) }
    var legend by remember { mutableStateOf(false) }
    var confirmPrint by remember { mutableStateOf(false) }
    val share = rememberCoroutineScope()
    val ctx = LocalContext.current
    Box(Modifier.fillMaxSize()) {
        Viewer3D(s, preview = true, maxLayer = top, scrubbing = scrubbing, modifier = Modifier.fillMaxSize().besidePanel())
        val side = sideways()
        if (!side) TopScrim()

        val head: @Composable (Modifier) -> Unit = { m -> Row(m.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { s.leavePreview() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to plate") }
            Column(Modifier.weight(1f)) {
                Text("Preview", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(s.gcodeFile?.name ?: "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            }
            IconButton(onClick = { legend = !legend }) { Icon(Icons.Outlined.Palette, "What the colours mean") }
        } }
        if (!side) head(Modifier.windowInsetsPadding(WindowInsets.statusBars))

        if (legend) Legend(s, if (side) Modifier.align(Alignment.TopStart).clearOfEdges().padding(12.dp) else Modifier.align(Alignment.TopStart).windowInsetsPadding(WindowInsets.statusBars).padding(top = 60.dp, start = 12.dp))

        if (layers > 1) LayerSlider(
            value = top, max = layers - 1, z = tp!!.layerZ.getOrElse(top) { 0f },
            onChange = { top = it }, onScrub = { scrubbing = it },
            modifier = if (side) Modifier.align(Alignment.CenterEnd).besidePanel().clearOfEdges().padding(end = 6.dp, top = 8.dp, bottom = 8.dp)
                else Modifier.align(Alignment.CenterEnd).padding(end = 6.dp, top = 80.dp, bottom = 240.dp)
        )

        val result: @Composable ColumnScope.() -> Unit = {
                val st = s.stats
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    // hours and minutes are what fits at the side
                    Stat(Icons.Outlined.Schedule, "Time", st?.printTime?.let { if (side && 'h' in it && it.endsWith("s")) it.substringBeforeLast(' ') else it } ?: "—", Modifier.weight(1f))
                    Stat(Icons.Outlined.Scale, "Filament", st?.filamentGrams?.let { "$it g" } ?: "—", Modifier.weight(1f))
                    Stat(Icons.Outlined.Layers, "Layers", "${st?.layers ?: 0}", Modifier.weight(0.8f))
                }
                val used = s.usage.filter { it.used }
                if (used.size > 1) {
                    // what each filament takes, and how much of it never reaches the models
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        for (u in used) Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                SlotDot(u.slot, s.slots.getOrNull(u.slot)?.color ?: 0xFF9AA3AD.toInt(), 20.dp)
                                Spacer(Modifier.width(6.dp))
                                Text("%.1f g".format(u.grams) + when (u.nozzle) { 1 -> " · Left"; 2 -> " · Right"; else -> "" }, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                            }
                        }
                    }
                    val waste = used.sumOf { it.wasteGrams }
                    Text((if (s.toolChanges == 1) "1 filament change" else "${s.toolChanges} filament changes") + (if (waste >= 0.05) " · %.1f g of it goes into the prime tower and purging".format(waste) else ""),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                }
                if (s.sliceWarnings.isNotEmpty()) SliceWarnings(s.sliceWarnings)
                if (tp?.truncated == true) {
                    Spacer(Modifier.height(8.dp))
                    Text("This is a very large print: the preview shows its first %,d moves. The file sent to the printer is complete.".format(tp.count), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
        }
        val sending: @Composable ColumnScope.() -> Unit = {
                if (s.uploading) {
                    // all of it sent is not yet all of it received: the printer still has to take it in and answer
                    if (s.uploadProgress < 1f) LinearProgressIndicator(progress = { s.uploadProgress }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (s.uploadProgress < 1f) "Sending to printer… ${(s.uploadProgress * 100).toInt()}%" else "Waiting for the printer's answer…", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp))
                } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {
                        share.launch {
                            val f = s.shareable() ?: return@launch
                            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                            val type = if (f.name.endsWith(".3mf")) "model/3mf" else "text/x.gcode"
                            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share G-code"))
                        }
                    }) { Icon(Icons.Outlined.Share, "Share G-code") }
                    OutlinedButton(onClick = { s.send(false) }, Modifier.weight(1f), contentPadding = PaddingValues(vertical = 14.dp)) {
                        Icon(Icons.Outlined.Upload, null); Spacer(Modifier.width(6.dp)); Text("Upload")
                    }
                    // a print heats and moves a machine that may be in another room: it starts only after a second, explicit tap
                    Button(onClick = { if (s.host.configured) confirmPrint = true else s.send(true) }, Modifier.weight(1.3f), contentPadding = PaddingValues(vertical = 14.dp)) {
                        Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Print", fontWeight = FontWeight.SemiBold)
                    }
                }
                val status = s.sendStatus
                val where = s.host.url.removePrefix("http://").removePrefix("https://").trimEnd('/')
                if (status != null) Row(Modifier.padding(top = if (s.canWatch) 2.dp else 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.CheckCircle, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(6.dp))
                    Text(status, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    // what the printer makes of it is on its own page
                    if (s.canWatch) TextButton(onClick = { s.openDevice() }) { Text("Watch") }
                } else if (s.host.configured && !s.uploading) Row(
                    Modifier.padding(top = 4.dp).clip(RoundedCornerShape(8.dp)).clickable { s.sheet = Sheet.Connection }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Router, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                    Text("Sends to $where", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(8.dp))
                    Text("Change", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                } else if (!s.host.configured) Text("No printer connection yet. Tap Print to set one up.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        }
        if (side) SidePanel {
            head(Modifier)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp), content = result)
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp), content = sending)
        }
        else Surface(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 3.dp
        ) {
            Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(16.dp)) { result(); Spacer(Modifier.height(12.dp)); sending() }
        }
    }
    if (confirmPrint) PrintDialog(s) { confirmPrint = false }
}

/**
 * Last stop before a print is started. The printer is asked what it is doing first: one that is in the middle of a
 * job, or not able to print, is offered the file for later instead of a print it can't take.
 */
@Composable
private fun PrintDialog(s: AppState, onClose: () -> Unit) {
    val where = s.host.url.removePrefix("http://").removePrefix("https://").trimEnd('/')
    val file = s.gcodeFile?.name ?: "The file"
    val host = remember { PrintHost(s.host) }
    var attempt by remember { mutableStateOf(0) }
    // null while the printer is being asked
    var answer by remember { mutableStateOf<Result<PrintHost.State?>?>(null) }
    // where the spools in the printer's filament box differ from what the plate was sliced for
    var spools by remember { mutableStateOf<List<String>>(emptyList()) }
    // a Bambu Lab printer has to be told which of its spools each filament comes from
    val bambu = s.host.type == HostType.Bambu
    var plan by remember { mutableStateOf<BambuPlan?>(null) }
    LaunchedEffect(attempt) {
        answer = null
        var asked = withContext(Dispatchers.IO) { runCatching { host.state() } }
        if (bambu && asked.getOrNull() is PrintHost.State.Ready)
            runCatching { BambuPlan.of(s) }.onSuccess { plan = it }.onFailure { asked = Result.failure(it) }
        else spools = if (asked.getOrNull() is PrintHost.State.Ready) s.spoolNotes() else emptyList()
        answer = asked
    }
    val a = answer
    val state = a?.getOrNull()
    val failure = a?.exceptionOrNull()
    val uploadOnly = state is PrintHost.State.Busy || state is PrintHost.State.NotReady
    AlertDialog(
        onDismissRequest = onClose,
        icon = { Icon(if (uploadOnly || failure != null) Icons.Outlined.Info else Icons.Filled.PlayArrow, null) },
        title = {
            Text(when {
                a == null -> "Checking the printer"
                failure is OtherPlate -> "This plate is for another printer"
                failure != null -> "No answer from the printer"
                state is PrintHost.State.Busy -> "The printer is busy"
                state is PrintHost.State.NotReady -> "The printer isn't ready"
                else -> "Start this print?"
            })
        },
        text = {
            when {
                a == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("Asking $where what it is doing")
                }
                failure != null -> Text(failure.message ?: "$where didn't answer.")
                state is PrintHost.State.Busy -> {
                    val doing = if (state.paused) "has a paused print" else "is printing another job"
                    val done = state.progress?.let { " (${(it * 100).roundToInt()} % done)" } ?: ""
                    Text("$where $doing$done. You can upload $file now and start it from the printer when that one is finished.")
                }
                state is PrintHost.State.NotReady -> Text("$where can't print right now: ${state.why}. You can upload $file now and start it once the printer is back.")
                else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("$file goes to $where and the printer starts right away: it heats up and moves. Make sure the bed is clear.")
                    if (spools.isNotEmpty()) {
                        Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.WarningAmber, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.tertiary)
                            Spacer(Modifier.width(8.dp))
                            Text("Look at the printer's spools first", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.tertiary)
                        }
                        for (line in spools) Text(line, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
                    }
                    plan?.let { BambuChoices(it) }
                }
            }
        },
        confirmButton = {
            when {
                a == null -> Button(onClick = {}, enabled = false) { Text("Start print") }
                failure is OtherPlate -> Button(onClick = onClose) { Text("OK") }
                failure != null -> Button(onClick = { attempt++ }) { Text("Try again") }
                uploadOnly -> Button(onClick = { onClose(); s.send(false) }) { Text("Upload only") }
                else -> Button(onClick = { onClose(); plan?.keep(s); s.send(true, plan?.job()) }, enabled = plan?.complete != false) { Text("Start print") }
            }
        },
        dismissButton = { if (failure !is OtherPlate) TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

/** Fades the 3D view out under the title and chips, so they stay readable when a model is behind them. */
@Composable
fun BoxScope.TopScrim() {
    val bg = MaterialTheme.colorScheme.background
    Box(
        Modifier.align(Alignment.TopCenter).fillMaxWidth()
            .background(Brush.verticalGradient(listOf(bg.copy(alpha = 0.9f), bg.copy(alpha = 0.5f), Color.Transparent)))
            .windowInsetsPadding(WindowInsets.statusBars).height(116.dp)
    )
}

@Composable
fun Stat(icon: ImageVector, label: String, value: String, modifier: Modifier = Modifier) {
    Surface(modifier, shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(4.dp))
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(value, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun LayerSlider(value: Int, max: Int, z: Float, onChange: (Int) -> Unit, onScrub: (Boolean) -> Unit, modifier: Modifier) {
    Column(modifier.width(64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("${value + 1}", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                Text("%.2f".format(z), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        IconButton(onClick = { onChange((value + 1).coerceAtMost(max)) }) { Icon(Icons.Filled.KeyboardArrowUp, "Layer up") }
        VerticalSlider(value, max, { onScrub(true); onChange(it) }, { onScrub(false) }, Modifier.weight(1f))
        IconButton(onClick = { onChange((value - 1).coerceAtLeast(0)) }) { Icon(Icons.Filled.KeyboardArrowDown, "Layer down") }
    }
}

@Composable
fun VerticalSlider(value: Int, max: Int, onChange: (Int) -> Unit, onDone: () -> Unit, modifier: Modifier) {
    BoxWithConstraints(modifier.width(48.dp), contentAlignment = Alignment.Center) {
        val len = this.maxHeight
        Slider(
            value = value.toFloat(), onValueChange = { onChange(it.roundToInt()) }, onValueChangeFinished = onDone, valueRange = 0f..max.toFloat(),
            modifier = Modifier.requiredWidth(len).graphicsRotate(-90f)
        )
    }
}

fun Modifier.graphicsRotate(deg: Float) = this.graphicsLayer { rotationZ = deg }

/** What the colours of the preview mean. A print with several filaments can be coloured by line type or by filament. */
@Composable
fun Legend(s: AppState, modifier: Modifier) {
    val tp = s.toolpaths
    val several = (tp?.tools ?: 1) > 1
    Surface(modifier.widthIn(max = 280.dp), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.95f)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
            if (several) {
                SingleChoiceSegmentedButtonRow {
                    SegmentedButton(selected = !s.colorByFilament, onClick = { s.colorByFilament = false }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("Line type") }
                    SegmentedButton(selected = s.colorByFilament, onClick = { s.colorByFilament = true }, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("Filament") }
                }
                Spacer(Modifier.height(8.dp))
            }
            if (several && s.colorByFilament && tp != null) {
                // a file sliced here knows its slots; one opened from elsewhere only has numbers and colours
                val known = s.usage.isNotEmpty()
                for (i in tp.usedTools) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 3.dp)) {
                    SlotDot(i, tp.palette[i], 20.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(if (known && i < s.slots.size) slotName(s, i) else "Filament ${i + 1}", style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else for ((name, c) in app.orcamobile.model.Gcode.featureColors) {
                if (name == "Brim" || name == "Support transition") continue
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                    Box(Modifier.size(12.dp).clip(CircleShape).background(Color(c)))
                    Spacer(Modifier.width(8.dp))
                    Text(name, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
