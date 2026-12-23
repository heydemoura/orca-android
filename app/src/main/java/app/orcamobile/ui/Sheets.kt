package app.orcamobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import app.orcamobile.AppState
import app.orcamobile.PrinterModel
import app.orcamobile.UserPrinter
import app.orcamobile.Sheet
import app.orcamobile.strings
import app.orcamobile.net.HostConfig
import app.orcamobile.net.HostType
import app.orcamobile.net.PrinterDiscovery
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheets(s: AppState, messages: SnackbarHostState) {
    // the shape in hand has a panel of its own, which leaves the model above it within reach (see ShapePanel)
    if (s.sheet == Sheet.None || s.sheet == Sheet.Shape) return
    val side = sideways()
    // with the phone on its side the tools of a model are in the panel beside it (see PlateSideways)
    if (side && s.sheet == Sheet.Object) return
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = { if (s.sheet == Sheet.Object) s.commitPlate(); s.sheet = Sheet.None; s.processPage = null },
        sheetState = state,
        // height is what a phone on its side has least of
        dragHandle = { SheetHandle() },
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        // the model stays fully visible while it is being edited
        scrimColor = if (s.sheet == Sheet.Object) androidx.compose.ui.graphics.Color.Transparent else BottomSheetDefaults.ScrimColor,
    ) {
        Box(if (side) Modifier.clearOfSides() else Modifier) {
            when (s.sheet) {
                Sheet.Setup -> PrinterPicker(s)
                Sheet.Printer -> PresetSheet(s, "printer")
                Sheet.Filament -> PresetSheet(s, "filament")
                Sheet.Process -> PresetSheet(s, "print")
                Sheet.Connection -> ConnectionSheet(s)
                Sheet.Object -> ObjectSheet(s)
                Sheet.ModelSettings -> ModelSettingsSheet(s)
                Sheet.Art -> ArtSheet(s)
                Sheet.Calibration -> CalibrationSheet(s)
                Sheet.Projects -> ProjectsSheet(s)
                Sheet.Backup -> BackupSheet(s)
                Sheet.About -> AboutSheet(s)
                Sheet.Sliced -> SlicedSheet(s)
                Sheet.Plates -> PlatesSheet(s)
                Sheet.Presets -> OwnPresetsSheet(s)
                Sheet.Shape, Sheet.None -> {}
            }
            // what the app has to say while a sheet is open is said on the sheet: the screen's own place for it is behind it
            SnackbarHost(messages, Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** The handle of a sheet; a slim one where there is little height. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SheetHandle() {
    if (sideways()) Box(Modifier.padding(vertical = 9.dp).size(32.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.onSurfaceVariant))
    else BottomSheetDefaults.DragHandle()
}

@Composable
fun SheetTitle(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null) {
    if (typingSideways()) return
    Row(Modifier.fillMaxWidth().padding(start = if (onBack == null) 20.dp else 4.dp, end = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        Column {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SearchField(q: String, onChange: (String) -> Unit, hint: String) {
    OutlinedTextField(
        q, onChange, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        placeholder = { Text(hint) }, leadingIcon = { Icon(Icons.Filled.Search, null) }, singleLine = true,
        shape = RoundedCornerShape(16.dp)
    )
}

// ---------------------------------------------------------------- printer picker

@Composable
fun PrinterPicker(s: AppState) {
    var vendor by remember { mutableStateOf<String?>(null) }
    var model by remember { mutableStateOf<PrinterModel?>(null) }
    var models by remember { mutableStateOf<List<PrinterModel>>(emptyList()) }
    var q by remember { mutableStateOf("") }
    LaunchedEffect(vendor) { models = vendor?.let { s.printerModels(it) } ?: emptyList(); q = "" }
    DisposableEffect(Unit) { onDispose { s.doneBrowsing() } }
    // printers of the user's own, saved here or brought in from the desktop, whatever brand they are built on
    var mine by remember { mutableStateOf<List<UserPrinter>>(emptyList()) }
    LaunchedEffect(s.presetRev, s.importReport, s.coreReady) { if (s.coreReady) mine = s.userPrinters() }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { s.importPresets(it) }
    val backup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) s.openBackup(it) }
    Column(Modifier.fillMaxHeight(0.92f)) {
        when {
            vendor == null -> {
                SheetTitle("Choose your printer", "Profiles come straight from OrcaSlicer ${s.coreStatus.substringAfter("OrcaSlicer ", "")}")
                SearchField(q, { q = it }, "Search brands")
                val shown = remember(s.vendors.toList(), q) {
                    s.vendors.filter { vendorLabel(it).contains(q, true) || it.contains(q, true) }
                        .sortedWith(compareBy({ popularVendors.indexOf(it).let { i -> if (i < 0) Int.MAX_VALUE else i } }, { vendorLabel(it).lowercase() }))
                }
                val own = mine.filter { it.name.contains(q, true) }
                // the user's printers are read a moment after the list is first drawn: they go on top, and the list with them
                val listState = rememberLazyListState()
                LaunchedEffect(own.size) { listState.scrollToItem(0) }
                LazyColumn(Modifier.weight(1f), state = listState) {
                    // someone who has the printer set up on a computer wants this before the brands; once it has been
                    // used, their printers are what is on top and it goes to the foot of the list
                    if (mine.isEmpty() && q.isEmpty()) item {
                        ImportPresetsRow { importer.launch(arrayOf("*/*")) }
                        // the first thing on a new phone, for someone who comes from another
                        if (s.printerPreset.isEmpty()) ListRow("Coming from another phone?", "Bring in a backup made there", Icons.Outlined.SettingsBackupRestore) { backup.launch(arrayOf("*/*")) }
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    }
                    if (own.isNotEmpty()) {
                        item { ListHeader("Yours") }
                        items(own) { p ->
                            ListRow(p.name, if (p.parent.isEmpty()) "Made from scratch" else "Built on ${p.parent}", Icons.Outlined.Print, selected = p.name == s.printerPreset) {
                                s.selectUserPrinter(p.name, p.vendor); s.sheet = Sheet.None
                            }
                        }
                        item { ListHeader("All brands") }
                    }
                    items(shown) { v -> ListRow(vendorLabel(v), vendorHints[v], Icons.Outlined.Factory) { vendor = v } }
                    if (mine.isNotEmpty() && q.isEmpty()) item { HorizontalDivider(Modifier.padding(vertical = 8.dp)); ImportPresetsRow { importer.launch(arrayOf("*/*")) } }
                }
            }
            model == null -> {
                SheetTitle(vendorLabel(vendor!!), "${models.size} printers", onBack = { vendor = null })
                SearchField(q, { q = it }, "Search models")
                LazyColumn(Modifier.weight(1f)) {
                    items(models.filter { it.name.contains(q, true) }) { m ->
                        ListRow(m.name, m.nozzles.joinToString(" · ") { "$it mm" }, Icons.Outlined.Print) {
                            if (m.presets.size == 1) { s.selectPrinter(m.vendor, m.presets[0]); s.sheet = Sheet.None } else model = m
                        }
                    }
                }
            }
            else -> {
                SheetTitle(model!!.name, "Pick the nozzle you have installed", onBack = { model = null })
                LazyColumn(Modifier.weight(1f)) {
                    items(model!!.presets) { p ->
                        ListRow(p, null, Icons.Outlined.Adjust) { s.selectPrinter(model!!.vendor, p); s.sheet = Sheet.None }
                    }
                }
            }
        }
    }
}

/** Orca's profile folders use short vendor ids; these read better. */
fun vendorLabel(id: String) = when (id) { "BBL" -> "Bambu Lab"; "Custom" -> "Generic printer"; else -> id }
private val popularVendors = listOf("BBL", "Creality", "Prusa", "Elegoo", "Anycubic", "Qidi", "Sovol", "Voron", "Custom")
private val vendorHints = mapOf("Custom" to "Klipper, Marlin or RepRapFirmware machine that isn't listed")

@Composable
fun ListRow(title: String, subtitle: String?, icon: androidx.compose.ui.graphics.vector.ImageVector, selected: Boolean = false, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = subtitle?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        leadingContent = { Icon(icon, null, tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = { if (selected) Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.primary) else Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick)
    )
}

// ---------------------------------------------------------------- preset sheets

/** A titled group of Orca option keys. "@bed" stands for the bed temperatures of the build plate in use. */
data class QuickGroup(val title: String, val keys: List<String>)

/** The settings phone users touch most, per preset type. Everything else is under "All settings". */
val quickGroups = mapOf(
    "print" to listOf(
        QuickGroup("Quality", listOf("layer_height", "initial_layer_print_height", "seam_position")),
        QuickGroup("Strength", listOf("wall_loops", "top_shell_layers", "bottom_shell_layers", "sparse_infill_density", "sparse_infill_pattern")),
        QuickGroup("Bed adhesion", listOf("brim_type", "brim_width", "skirt_loops")),
        QuickGroup("Speed", listOf("initial_layer_speed", "outer_wall_speed", "inner_wall_speed", "sparse_infill_speed", "travel_speed")),
        QuickGroup("Special", listOf("spiral_mode", "ironing_type")),
    ),
    "filament" to listOf(
        QuickGroup("Temperature", listOf("nozzle_temperature_initial_layer", "nozzle_temperature", "@bed")),
        QuickGroup("Flow", listOf("filament_flow_ratio", "filament_max_volumetric_speed", "enable_pressure_advance", "pressure_advance")),
        QuickGroup("Cooling", listOf("close_fan_the_first_x_layers", "fan_min_speed", "fan_max_speed")),
        QuickGroup("Spool", listOf("filament_diameter", "filament_density", "filament_cost")),
    ),
    "printer" to listOf(
        QuickGroup("Build volume", listOf("@bedsize", "printable_height")),
        QuickGroup("Extruder", listOf("nozzle_diameter", "retraction_length", "retraction_speed", "z_hop")),
        QuickGroup("Firmware", listOf("gcode_flavor", "machine_start_gcode", "machine_end_gcode")),
    ),
)

/** Orca's labels assume its desktop layout (two "First layer" boxes under different headings); these stand alone. */
val friendlyLabels = mapOf(
    "nozzle_temperature_initial_layer" to "Nozzle, first layer",
    "nozzle_temperature" to "Nozzle, other layers",
    "initial_layer_print_height" to "First layer height",
    "wall_loops" to "Walls",
    "top_shell_layers" to "Top layers",
    "bottom_shell_layers" to "Bottom layers",
    "sparse_infill_density" to "Infill density",
    "sparse_infill_pattern" to "Infill pattern",
    "enable_support" to "Supports",
    "support_type" to "Support type",
    "support_threshold_angle" to "Overhang angle that needs support",
    "support_on_build_plate_only" to "Only from the build plate",
    "brim_type" to "Brim",
    "initial_layer_speed" to "First layer",
    "outer_wall_speed" to "Outer wall",
    "inner_wall_speed" to "Inner wall",
    "sparse_infill_speed" to "Infill",
    "travel_speed" to "Travel",
    "spiral_mode" to "Vase mode",
    "ironing_type" to "Ironing",
    "fuzzy_skin" to "Fuzzy skin",
    "filament_flow_ratio" to "Flow ratio",
    "filament_max_volumetric_speed" to "Max volumetric speed",
    "enable_pressure_advance" to "Pressure advance",
    "pressure_advance" to "Pressure advance value",
    "close_fan_the_first_x_layers" to "No fan for the first",
    "fan_min_speed" to "Fan, slowest",
    "fan_max_speed" to "Fan, fastest",
    "filament_diameter" to "Diameter",
    "filament_density" to "Density",
    "filament_cost" to "Price",
    "printable_height" to "Height",
    "nozzle_diameter" to "Nozzle diameter",
    "retraction_length" to "Retraction length",
    "retraction_speed" to "Retraction speed",
    "z_hop" to "Z hop",
    "gcode_flavor" to "G-code flavour",
    "machine_start_gcode" to "Start G-code",
    "machine_end_gcode" to "End G-code",
)

@Composable
fun PresetSheet(s: AppState, type: String) {
    // opened straight on one of the process pages (from the prime tower on the plate): Back leads to the settings
    var tab by remember { mutableIntStateOf(if (type == "print" && s.processPage != null) 1 else 0) }
    var showAll by remember { mutableStateOf(false) }
    val title = when (type) { "printer" -> "Printer"; "filament" -> if (s.slots.size > 1) "Filaments" else "Filament"; else -> "Process" }
    Column(Modifier.fillMaxHeight(0.94f)) {
        if (showAll) {
            AllSettings(s, type) { showAll = false }
            return@Column
        }
        val page = if (type == "print") featurePages[s.processPage] else null
        if (page != null) {
            FeaturePageView(s, page) { s.processPage = null }
            return@Column
        }
        val current = s.presetName(type)
        SheetTitle(title, if (type == "filament" && s.slots.size > 1) "Filament ${s.activeSlot + 1} · $current" else current)
        val typing = typingSideways()
        if (type == "filament" && !typing) SlotBar(s)
        val tabs = if (type == "printer") listOf("Settings", "Change") else listOf("Presets", "Settings")
        if (!typing) TabRow(selectedTabIndex = tab, containerColor = androidx.compose.ui.graphics.Color.Transparent) {
            tabs.forEachIndexed { i, t ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) },
                    selectedContentColor = MaterialTheme.colorScheme.primary, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val showList = (type != "printer" && tab == 0)
        if (type == "printer" && tab == 1) { s.sheet = Sheet.Setup; return@Column }
        if (showList) {
            var q by remember { mutableStateOf("") }
            val list = if (type == "filament") s.filaments else s.processes
            val own = if (type == "filament") s.ownFilaments else s.ownProcesses
            val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { s.importPresets(it) }
            // a preset picked while there are edits on the one in use: asked about first
            var pending by remember { mutableStateOf<String?>(null) }
            fun pick(p: String, keepEdits: Boolean) {
                if (type == "filament") s.selectFilament(p, keepEdits) else s.selectProcess(p, keepEdits)
                tab = 1
            }
            SearchField(q, { q = it }, if (type == "filament") "Search filaments (PLA, PETG…)" else "Search processes")
            val shown = list.filter { it.contains(q, true) }
            val (mine, orcas) = shown.partition { it in own }
            val icon = if (type == "filament") Icons.Outlined.Circle else Icons.Outlined.Layers
            val onPick = { p: String ->
                if (p == s.presetName(type)) tab = 1
                else if (s.overrides[type]!!.isNotEmpty()) pending = p
                else pick(p, false)
            }
            // presets that have just come in from a file are at the top: so is the list, to show them
            val listState = rememberLazyListState()
            LaunchedEffect(own.size) { listState.scrollToItem(0) }
            LazyColumn(Modifier.weight(1f), state = listState) {
                if (mine.isNotEmpty()) {
                    item { ListHeader("Yours") }
                    items(mine) { p -> PresetRow(s, type, p, icon, own = true, selected = p == s.presetName(type)) { onPick(p) } }
                    item { ListHeader("OrcaSlicer's") }
                }
                items(orcas) { p -> PresetRow(s, type, p, icon, own = false, selected = p == s.presetName(type)) { onPick(p) } }
                if (q.isEmpty()) item { HorizontalDivider(Modifier.padding(vertical = 8.dp)); ImportPresetsRow { importer.launch(arrayOf("*/*")) } }
            }
            pending?.let { to ->
                CarryEditsDialog(s.overrides[type]!!.size, s.presetName(type), to,
                    onCarry = { pending = null; pick(to, true) }, onDrop = { pending = null; pick(to, false) }, onCancel = { pending = null })
            }
        } else {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                if (type == "printer") PrinterSummary(s)
                if (type == "print") ProcessFeatures(s)
                if (s.multiBed && type != "print") PlatePicker(s)
                val bedKeys = s.bedTempKeys()
                val bedLabels = mapOf(bedKeys[0] to "Bed, first layer", bedKeys[1] to "Bed, other layers")
                OptionsEditor(s, type, quickGroups[type]!!.map { g -> g.copy(keys = g.keys.flatMap { if (it == "@bed") bedKeys else listOf(it) }) }, friendlyLabels + bedLabels)
                TextButton(onClick = { showAll = true }, modifier = Modifier.padding(horizontal = 12.dp)) {
                    Icon(Icons.Outlined.Tune, null); Spacer(Modifier.width(6.dp)); Text("All ${title.lowercase()} settings")
                }
                Spacer(Modifier.height(24.dp))
            }
            EditsBar(s, type)
        }
    }
}

@Composable
fun PrinterSummary(s: AppState) {
    Surface(Modifier.fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Print, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(s.printerPreset, style = MaterialTheme.typography.titleSmall)
                if (s.printerOwn) Text(
                    if (s.printerParent.isEmpty()) "Yours, made from scratch" else "Yours, built on ${s.printerParent}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Text("Bed ${s.bed.w.toInt()} × ${s.bed.d.toInt()} × ${s.bed.h.toInt()} mm", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if (s.host.configured) "${s.host.type.label} · ${s.host.url}" else "Not connected", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { s.sheet = Sheet.Connection }) { Text("Connection") }
        }
    }
    if (s.printerOwn) {
        var confirmDelete by remember { mutableStateOf(false) }
        var renaming by remember { mutableStateOf(false) }
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        Row(Modifier.padding(horizontal = 12.dp)) {
            TextButton(onClick = { scope.launch { sharePreset(ctx, s, "printer", s.printerPreset) } }) { Icon(Icons.Outlined.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Share") }
            TextButton(onClick = { renaming = true }) { Icon(Icons.Outlined.Edit, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Rename") }
            TextButton(onClick = { confirmDelete = true }) { Icon(Icons.Outlined.Delete, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Delete") }
        }
        if (confirmDelete) DeletePresetDialog(s, "printer", s.printerPreset) { confirmDelete = false }
        if (renaming) RenamePresetDialog(s, "printer", s.printerPreset) { renaming = false }
    }
}

/** Bed width and depth: handy for the generic printer profiles and for modded machines. */
@Composable
fun BedSizeEditor(s: AppState) {
    val focus = LocalFocusManager.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Bed size", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = if (s.overrides["printer"]!!.containsKey("printable_area")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
        listOf("X" to s.bed.w, "Y" to s.bed.d).forEachIndexed { i, (label, v) ->
            val shown = if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()
            var text by remember(shown) { mutableStateOf(shown) }
            fun commit() {
                val f = text.replace(',', '.').toFloatOrNull()
                if (f == null || f < 10f) { text = shown; return }
                if (f != v) s.setBedSize(if (i == 0) f else s.bed.w, if (i == 1) f else s.bed.d)
            }
            if (i == 1) Spacer(Modifier.width(8.dp))
            OutlinedTextField(text, { text = it }, Modifier.width(104.dp).onFocusChanged { if (!it.isFocused) commit() }, singleLine = true,
                prefix = { Text("$label ", style = MaterialTheme.typography.labelSmall) }, suffix = { Text("mm", style = MaterialTheme.typography.labelSmall) },
                textStyle = MaterialTheme.typography.bodyMedium, shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }))
        }
    }
}

/** The kinds of build plate Orca knows, each with its name. */
internal suspend fun bedChoices(s: AppState): List<Pair<String, String>> {
    val d = s.optionDefs(listOf("curr_bed_type")).optJSONObject("curr_bed_type")
    val v = d?.optJSONArray("enum_values").strings(); val l = d?.optJSONArray("enum_labels").strings()
    return v.mapIndexed { i, x -> x to (l.getOrNull(i)?.ifEmpty { null } ?: x) }.filter { it.first != "Default Plate" }
}

/** Orca stores a bed temperature per plate type; this picks the plate that's on the printer. */
@Composable
fun PlatePicker(s: AppState) {
    var choices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    LaunchedEffect(Unit) { choices = bedChoices(s) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Build plate", style = MaterialTheme.typography.bodyMedium)
            Text("Decides which bed temperature is used", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ChoicePicker(choices.ifEmpty { listOf(s.bedType to s.bedType) }, s.bedType) {
            s.setOverride("project", "curr_bed_type", if (it == s.defaultBedType) null else it)
        }
    }
}

// ---------------------------------------------------------------- connection

@Composable
fun ConnectionSheet(s: AppState) {
    var type by remember { mutableStateOf(if (s.host.configured) s.host.type else s.suggestedHostType()) }
    var url by remember { mutableStateOf(s.host.url) }
    var key by remember { mutableStateOf(s.host.apiKey) }
    var pw by remember { mutableStateOf(s.host.password) }
    var user by remember { mutableStateOf(s.host.user) }
    var byName by remember { mutableStateOf(s.host.user.isNotBlank()) }
    // only what the chosen way of signing in uses is kept
    fun typed() = when {
        type == HostType.PrusaLink && byName -> HostConfig(type, url, "", pw, user.trim())
        type == HostType.PrusaLink -> HostConfig(type, url, key)
        else -> HostConfig(type, url, key, pw)
    }
    val signed = type != HostType.PrusaLink || !byName || user.isNotBlank()
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp).verticalScroll(rememberScrollState())) {
        Text("Printer connection", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text("Where Orca Mobile sends G-code on your network.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val ctx = LocalContext.current
        val discovery = remember { PrinterDiscovery(ctx) }
        DisposableEffect(Unit) { discovery.start(); onDispose { discovery.stop() } }
        if (discovery.found.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text("Found on your network", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            discovery.found.forEach { p ->
                ListRow(p.name, "${p.type.label} · ${p.url}", Icons.Outlined.Router, selected = url == p.url) { type = p.type; url = p.url; result = null }
            }
        }
        Spacer(Modifier.height(16.dp))
        HostType.entries.forEach { t ->
            Row(Modifier.fillMaxWidth().clickable { type = t }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = type == t, onClick = { type = t })
                Text(t.label)
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("Address") }, placeholder = { Text(type.hint) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        Spacer(Modifier.height(8.dp))
        if (type == HostType.Bambu) {
            OutlinedTextField(pw, { pw = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Access code") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false))
            Text("On the printer's screen, in its network settings: turn on LAN Only Mode, then Developer Mode. Without the second, newer firmware takes orders only from Bambu's own apps. The address and the access code are shown there too.",
                Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else if (type == HostType.Duet) {
            OutlinedTextField(pw, { pw = it }, Modifier.fillMaxWidth(), label = { Text("Password (blank = reprap)") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
        } else {
            if (type == HostType.PrusaLink) Row(Modifier.selectableGroup().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!byName, { byName = false; result = null }, label = { Text("API key") })
                // the name every Prusa printer has, unless it was changed on a Raspberry Pi
                FilterChip(byName, { byName = true; result = null; if (user.isBlank()) user = "maker" }, label = { Text("Name and password") })
            }
            if (type == HostType.PrusaLink && byName) {
                OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("User name") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false))
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(pw, { pw = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Text("Both are on the printer's screen, under Settings, Network, PrusaLink.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text(if (type == HostType.Moonraker) "API key (optional)" else "API key") }, singleLine = true)
        }
        Spacer(Modifier.height(16.dp))
        result?.let { (ok, msg) ->
            Text((if (ok) "✓ " else "✗ ") + msg, color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = url.isNotBlank() && signed && !testing, onClick = {
                testing = true; result = null
                scope.launch {
                    val r = s.testHost(typed())
                    result = r.fold({ true to it }, { false to (it.message ?: "Failed") })
                    testing = false
                }
            }) { if (testing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Test") }
            Button(enabled = signed, onClick = { s.saveHost(typed()); s.sheet = Sheet.None }, modifier = Modifier.weight(1f)) { Text("Save") }
        }
    }
}

// ---------------------------------------------------------------- shared bits

@Composable
fun SectionLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 18.dp, bottom = 6.dp))
}

/**
 * A slider with the same value as a number beside it. The slider acts as it moves; a typed number is applied when
 * the keyboard is closed or the field is left, so half-typed values ("1" on the way to "150") never reach the model.
 * [onDone] is called once the value has settled. With a [step], the slider moves in steps of that size (a typed
 * number is taken as it is); [format] is how the number is written.
 */
@Composable
fun LabeledSlider(
    label: String, value: Float, range: ClosedFloatingPointRange<Float>, unit: String, onDone: () -> Unit = {},
    step: Float = 0f, format: (Float) -> String = { "%.1f".format(it) }, onChange: (Float) -> Unit,
) {
    val shown = format(value)
    var text by remember(shown) { mutableStateOf(shown) }
    val focus = LocalFocusManager.current
    fun commit() {
        // the field also hears "not focused" when it first shows: its rounded number must not replace the exact one then
        if (text == shown) return
        val v = text.trim().replace(',', '.').toFloatOrNull()
        if (v == null) { text = shown; return }
        if (v != value) { onChange(v); onDone() }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(52.dp), style = MaterialTheme.typography.labelLarge)
        Slider(value.coerceIn(range), { onChange(if (step > 0f) Math.round(it / step) * step else it) }, Modifier.weight(1f).semantics { contentDescription = label },
            valueRange = range, onValueChangeFinished = onDone)
        OutlinedTextField(text, { text = it }, Modifier.width(112.dp).padding(start = 8.dp).onFocusChanged { if (!it.isFocused) commit() }, singleLine = true,
            suffix = { Text(unit, style = MaterialTheme.typography.labelSmall) }, textStyle = MaterialTheme.typography.bodyMedium, shape = RoundedCornerShape(12.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }))
    }
}
