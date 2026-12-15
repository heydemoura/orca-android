package app.orcamobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.PrinterModel
import app.orcamobile.Sheet
import app.orcamobile.net.HostConfig
import app.orcamobile.net.HostType
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheets(s: AppState) {
    if (s.sheet == Sheet.None) return
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = s.sheet != Sheet.Object)
    ModalBottomSheet(
        onDismissRequest = { if (s.sheet == Sheet.Object) s.commitPlate(); s.sheet = Sheet.None },
        sheetState = state,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        when (s.sheet) {
            Sheet.Setup -> PrinterPicker(s)
            Sheet.Printer -> PresetSheet(s, "printer")
            Sheet.Filament -> PresetSheet(s, "filament")
            Sheet.Process -> PresetSheet(s, "print")
            Sheet.Connection -> ConnectionSheet(s)
            Sheet.Object -> ObjectSheet(s)
            Sheet.None -> {}
        }
    }
}

@Composable
fun SheetTitle(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null) {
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
    Column(Modifier.fillMaxHeight(0.92f)) {
        when {
            vendor == null -> {
                SheetTitle("Choose your printer", "Profiles come straight from OrcaSlicer ${s.coreStatus.substringAfter("OrcaSlicer ", "")}")
                SearchField(q, { q = it }, "Search brands")
                LazyColumn(Modifier.weight(1f)) {
                    items(s.vendors.filter { it.contains(q, true) }) { v ->
                        ListRow(v, null, Icons.Outlined.Factory) { vendor = v }
                    }
                }
            }
            model == null -> {
                SheetTitle(vendor!!, "${models.size} printers", onBack = { vendor = null })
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

/** The settings phone users touch most, per preset type (Orca option keys). */
val quickKeys = mapOf(
    "print" to listOf(
        "layer_height", "wall_loops", "top_shell_layers", "bottom_shell_layers", "sparse_infill_density", "sparse_infill_pattern",
        "enable_support", "support_type", "support_on_build_plate_only", "brim_type", "brim_width", "skirt_loops",
        "outer_wall_speed", "inner_wall_speed", "sparse_infill_speed", "seam_position", "ironing_type", "enable_prime_tower",
    ),
    "filament" to listOf(
        "nozzle_temperature_initial_layer", "nozzle_temperature", "hot_plate_temp_initial_layer", "hot_plate_temp",
        "filament_flow_ratio", "filament_max_volumetric_speed", "fan_min_speed", "fan_max_speed",
        "filament_retraction_length", "filament_diameter", "filament_density", "filament_cost",
    ),
    "printer" to listOf(
        "printable_height", "nozzle_diameter", "retraction_length", "retraction_speed", "z_hop", "gcode_flavor",
        "use_relative_e_distances", "machine_max_acceleration_extruding", "machine_max_speed_x",
    ),
)

@Composable
fun PresetSheet(s: AppState, type: String) {
    var tab by remember { mutableIntStateOf(0) }
    var showAll by remember { mutableStateOf(false) }
    val title = when (type) { "printer" -> "Printer"; "filament" -> "Filament"; else -> "Process" }
    Column(Modifier.fillMaxHeight(0.94f)) {
        if (showAll) {
            AllSettings(s, type) { showAll = false }
            return@Column
        }
        SheetTitle(title, s.presetName(type))
        val tabs = if (type == "printer") listOf("Settings", "Change") else listOf("Presets", "Settings")
        TabRow(selectedTabIndex = tab, containerColor = androidx.compose.ui.graphics.Color.Transparent) {
            tabs.forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
        }
        val showList = (type != "printer" && tab == 0)
        if (type == "printer" && tab == 1) { s.sheet = Sheet.Setup; return@Column }
        if (showList) {
            var q by remember { mutableStateOf("") }
            val list = if (type == "filament") s.filaments else s.processes
            SearchField(q, { q = it }, if (type == "filament") "Search filaments (PLA, PETG…)" else "Search processes")
            LazyColumn(Modifier.weight(1f)) {
                items(list.filter { it.contains(q, true) }) { p ->
                    val sel = p == s.presetName(type)
                    ListRow(p, null, if (type == "filament") Icons.Outlined.Circle else Icons.Outlined.Layers, sel) {
                        if (type == "filament") s.selectFilament(p) else s.selectProcess(p)
                        tab = 1
                    }
                }
            }
        } else {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                if (type == "printer") PrinterSummary(s)
                OptionsEditor(s, type, quickKeys[type]!!)
                TextButton(onClick = { showAll = true }, modifier = Modifier.padding(horizontal = 12.dp)) {
                    Icon(Icons.Outlined.Tune, null); Spacer(Modifier.width(6.dp)); Text("All ${title.lowercase()} settings")
                }
                if (s.overrides[type]!!.isNotEmpty()) TextButton(onClick = { s.overrides[type]!!.keys.toList().forEach { s.setOverride(type, it, null) } }, modifier = Modifier.padding(horizontal = 12.dp)) {
                    Icon(Icons.Outlined.Restore, null); Spacer(Modifier.width(6.dp)); Text("Reset ${s.overrides[type]!!.size} edits to preset")
                }
                Spacer(Modifier.height(24.dp))
            }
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
                Text("Bed ${s.bed.w.toInt()} × ${s.bed.d.toInt()} × ${s.bed.h.toInt()} mm", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if (s.host.configured) "${s.host.type.label} · ${s.host.url}" else "Not connected", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { s.sheet = Sheet.Connection }) { Text("Connection") }
        }
    }
}

// ---------------------------------------------------------------- connection

@Composable
fun ConnectionSheet(s: AppState) {
    var type by remember { mutableStateOf(s.host.type) }
    var url by remember { mutableStateOf(s.host.url) }
    var key by remember { mutableStateOf(s.host.apiKey) }
    var pw by remember { mutableStateOf(s.host.password) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp).verticalScroll(rememberScrollState())) {
        Text("Printer connection", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text("Where Orca Mobile sends G-code on your network.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        if (type == HostType.Duet) {
            OutlinedTextField(pw, { pw = it }, Modifier.fillMaxWidth(), label = { Text("Password (blank = reprap)") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
        } else {
            OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text(if (type == HostType.Moonraker) "API key (optional)" else "API key") }, singleLine = true)
        }
        Spacer(Modifier.height(16.dp))
        result?.let { (ok, msg) ->
            Text((if (ok) "✓ " else "✗ ") + msg, color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = url.isNotBlank() && !testing, onClick = {
                testing = true; result = null
                scope.launch {
                    val r = s.testHost(HostConfig(type, url, key, pw))
                    result = r.fold({ true to it }, { false to (it.message ?: "Failed") })
                    testing = false
                }
            }) { if (testing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Test") }
            Button(onClick = { s.saveHost(HostConfig(type, url, key, pw)); s.sheet = Sheet.None }, modifier = Modifier.weight(1f)) { Text("Save") }
        }
    }
}

// ---------------------------------------------------------------- object

@Composable
fun ObjectSheet(s: AppState) {
    val o = s.objects.firstOrNull { it.id == s.selectedId } ?: run { s.sheet = Sheet.None; return }
    val size = o.size()
    Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
        Text(o.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("%.1f × %.1f × %.1f mm · %,d triangles".format(size[0], size[1], size[2], o.mesh.triangleCount), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (size[2] > s.bed.h || size[0] > s.bed.w || size[1] > s.bed.d) Text("Too big for this printer", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(12.dp))
        LabeledSlider("X", o.x, s.bed.originX..s.bed.originX + s.bed.w, "mm") { v -> s.update(o.id) { it.copy(x = v) } }
        LabeledSlider("Y", o.y, s.bed.originY..s.bed.originY + s.bed.d, "mm") { v -> s.update(o.id) { it.copy(y = v) } }
        LabeledSlider("Rotation", o.rotZ, 0f..359f, "°") { v -> s.update(o.id) { it.copy(rotZ = v) } }
        LabeledSlider("Scale", o.scale * 100f, 10f..400f, "%") { v -> s.update(o.id) { it.copy(scale = v / 100f) } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(50, 100, 150, 200).forEach { p -> AssistChip(onClick = { s.update(o.id) { it.copy(scale = p / 100f) } }, label = { Text("$p%") }) }
        }
    }
}

@Composable
fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, unit: String, onChange: (Float) -> Unit) {
    var text by remember(value) { mutableStateOf("%.1f".format(value)) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(72.dp), style = MaterialTheme.typography.labelLarge)
        Slider(value.coerceIn(range), onChange, Modifier.weight(1f), valueRange = range)
        OutlinedTextField(text, { t -> text = t; t.toFloatOrNull()?.let(onChange) }, Modifier.width(96.dp).padding(start = 8.dp), singleLine = true,
            suffix = { Text(unit) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), textStyle = MaterialTheme.typography.bodySmall)
    }
}
