package app.orcamobile.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.orcamobile.AppState
import app.orcamobile.Screen
import app.orcamobile.Sheet
import kotlinx.coroutines.delay

@Composable
fun AppRoot(s: AppState) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(s.toast) {
        s.toast?.let { snackbar.showSnackbar(it); s.toast = null }
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0),
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when (s.screen) {
                Screen.Plate -> PlateScreen(s)
                Screen.Preview -> PreviewScreen(s)
            }
            if (s.slicing) SlicingOverlay(s)
        }
    }
    Sheets(s)
}

// ------------------------------------------------------------------ Plate

@Composable
fun PlateScreen(s: AppState) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { s.importUri(it) }
    }
    Box(Modifier.fillMaxSize()) {
        Viewer3D(s, preview = false, modifier = Modifier.fillMaxSize())

        Column(Modifier.fillMaxWidth().align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.statusBars)) {
            TopBar(s)
            PresetStrip(s)
        }

        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val sel = s.objects.firstOrNull { it.id == s.selectedId }
            AnimatedVisibility(sel != null, enter = fadeIn() + slideInVertically { it / 2 }, exit = fadeOut() + slideOutVertically { it / 2 }) {
                if (sel != null) ObjectToolbar(s, sel.id, sel.name)
            }
            if (s.objects.isEmpty() && s.coreReady) EmptyHint { picker.launch(arrayOf("*/*")) }
            BottomActions(
                count = s.objects.size,
                onAdd = { picker.launch(arrayOf("*/*")) },
                onSlice = { s.slice() },
                sliceEnabled = s.objects.isNotEmpty() && s.coreReady && s.printerPreset.isNotEmpty(),
                hasResult = !s.dirtySinceSlice && s.gcodeFile != null,
                onPreview = { s.screen = Screen.Preview },
            )
        }
    }
}

@Composable
fun TopBar(s: AppState) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Orca Mobile", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(s.coreStatus, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val connected = s.host.configured
        IconButton(onClick = { s.sheet = Sheet.Connection }) {
            Icon(if (connected) Icons.Filled.Wifi else Icons.Outlined.WifiOff, "Printer connection",
                tint = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Arrange plate") }, leadingIcon = { Icon(Icons.Outlined.GridView, null) }, onClick = { menu = false; s.arrange() })
                DropdownMenuItem(text = { Text("Clear plate") }, leadingIcon = { Icon(Icons.Outlined.DeleteSweep, null) }, onClick = { menu = false; s.clearPlate() })
                DropdownMenuItem(text = { Text("Change printer") }, leadingIcon = { Icon(Icons.Outlined.Print, null) }, onClick = { menu = false; s.sheet = Sheet.Setup })
            }
        }
    }
}

@Composable
fun PresetStrip(s: AppState) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PresetChip(Icons.Outlined.Print, "Printer", s.printerPreset.ifEmpty { "Choose printer" }) { s.sheet = if (s.printerPreset.isEmpty()) Sheet.Setup else Sheet.Printer }
        PresetChip(Icons.Outlined.Circle, "Filament", s.filamentPreset.ifEmpty { "—" }, s.overrides["filament"]!!.isNotEmpty()) { s.sheet = Sheet.Filament }
        PresetChip(Icons.Outlined.Layers, "Process", s.processPreset.ifEmpty { "—" }, s.overrides["print"]!!.isNotEmpty()) { s.sheet = Sheet.Process }
    }
}

@Composable
fun PresetChip(icon: ImageVector, label: String, value: String, modified: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick, shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
        tonalElevation = 2.dp,
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 230.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Column {
                Text(label + if (modified) " · edited" else "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                Text("Add an STL from your phone, Drive or Downloads. Drag with one finger to orbit, pinch to zoom, two fingers to pan.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun BottomActions(count: Int, onAdd: () -> Unit, onSlice: () -> Unit, sliceEnabled: Boolean, hasResult: Boolean, onPreview: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 3.dp) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = onAdd, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
                Icon(Icons.Filled.Add, null); Spacer(Modifier.width(6.dp)); Text("Add model")
            }
            Spacer(Modifier.width(8.dp))
            Text(if (count == 1) "1 object" else "$count objects", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            if (hasResult) {
                IconButton(onClick = onPreview) { Icon(Icons.Outlined.Visibility, "Show preview") }
            }
            Button(onClick = onSlice, enabled = sliceEnabled, contentPadding = PaddingValues(horizontal = 22.dp, vertical = 14.dp)) {
                Icon(Icons.Filled.ContentCut, null); Spacer(Modifier.width(8.dp)); Text("Slice", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun ObjectToolbar(s: AppState, id: Long, name: String) {
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, tonalElevation = 4.dp, modifier = Modifier.padding(12.dp)) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text(name, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(start = 8.dp, top = 2.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                ToolBtn(Icons.Outlined.Tune, "Edit") { s.sheet = Sheet.Object }
                ToolBtn(Icons.Outlined.RotateRight, "Rotate") { s.update(id) { it.copy(rotZ = (it.rotZ + 90f) % 360f) }; s.commitPlate() }
                ToolBtn(Icons.Outlined.ContentCopy, "Copy") { s.duplicate(id) }
                ToolBtn(Icons.Outlined.CenterFocusStrong, "Center") { s.update(id) { it.copy(x = s.bed.originX + s.bed.w / 2, y = s.bed.originY + s.bed.d / 2) }; s.commitPlate() }
                ToolBtn(Icons.Outlined.Delete, "Delete") { s.delete(id) }
            }
            Text("Long-press the model, then drag to move it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, bottom = 2.dp))
        }
    }
}

@Composable
fun ToolBtn(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, label, Modifier.size(22.dp))
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun SlicingOverlay(s: AppState) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)).clickable(enabled = true) {}, contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.padding(32.dp)) {
            Column(Modifier.padding(24.dp).widthIn(min = 260.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Slicing", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(16.dp))
                LinearProgressIndicator(progress = { s.sliceProgress / 100f }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Text("${s.sliceProgress}% · ${s.sliceMessage}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = { s.cancelSlice() }) { Text("Cancel") }
            }
        }
    }
}

// ------------------------------------------------------------------ Preview

@Composable
fun PreviewScreen(s: AppState) {
    BackHandler { s.screen = Screen.Plate }
    val tp = s.toolpaths
    val layers = tp?.layerZ?.size ?: 0
    var top by remember(tp) { mutableIntStateOf(layers - 1) }
    var legend by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    Box(Modifier.fillMaxSize()) {
        Viewer3D(s, preview = true, maxLayer = top, modifier = Modifier.fillMaxSize())

        Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { s.screen = Screen.Plate }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to plate") }
            Column(Modifier.weight(1f)) {
                Text("Preview", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(s.gcodeFile?.name ?: "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            IconButton(onClick = { legend = !legend }) { Icon(Icons.Outlined.Palette, "Legend") }
        }

        if (legend) Legend(Modifier.align(Alignment.TopStart).windowInsetsPadding(WindowInsets.statusBars).padding(top = 60.dp, start = 12.dp))

        if (layers > 1) LayerSlider(
            value = top, max = layers - 1, z = tp!!.layerZ.getOrElse(top) { 0f },
            onChange = { top = it },
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp, top = 80.dp, bottom = 240.dp)
        )

        Surface(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 3.dp
        ) {
            Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(16.dp)) {
                val st = s.stats
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Stat(Icons.Outlined.Schedule, "Time", st?.printTime ?: "—", Modifier.weight(1f))
                    Stat(Icons.Outlined.Scale, "Filament", st?.filamentGrams?.let { "$it g" } ?: "—", Modifier.weight(1f))
                    Stat(Icons.Outlined.Layers, "Layers", "${st?.layers ?: 0}", Modifier.weight(0.8f))
                }
                if (s.sliceWarnings.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("⚠ " + s.sliceWarnings.first(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(12.dp))
                if (s.uploading) {
                    LinearProgressIndicator(progress = { s.uploadProgress }, Modifier.fillMaxWidth())
                    Text("Sending to printer… ${(s.uploadProgress * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp))
                } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {
                        val f = s.gcodeFile ?: return@IconButton
                        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/x.gcode").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share G-code"))
                    }) { Icon(Icons.Outlined.Share, "Share G-code") }
                    OutlinedButton(onClick = { s.send(false) }, Modifier.weight(1f), contentPadding = PaddingValues(vertical = 14.dp)) {
                        Icon(Icons.Outlined.Upload, null); Spacer(Modifier.width(6.dp)); Text("Upload")
                    }
                    Button(onClick = { s.send(true) }, Modifier.weight(1.3f), contentPadding = PaddingValues(vertical = 14.dp)) {
                        Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Print", fontWeight = FontWeight.SemiBold)
                    }
                }
                if (!s.host.configured) Text("No printer connection yet — tap Print to set one up.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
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
fun LayerSlider(value: Int, max: Int, z: Float, onChange: (Int) -> Unit, modifier: Modifier) {
    Column(modifier.width(64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("${value + 1}", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                Text("%.2f".format(z), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        IconButton(onClick = { onChange((value + 1).coerceAtMost(max)) }) { Icon(Icons.Filled.KeyboardArrowUp, "Layer up") }
        VerticalSlider(value, max, onChange, Modifier.weight(1f))
        IconButton(onClick = { onChange((value - 1).coerceAtLeast(0)) }) { Icon(Icons.Filled.KeyboardArrowDown, "Layer down") }
    }
}

@Composable
fun VerticalSlider(value: Int, max: Int, onChange: (Int) -> Unit, modifier: Modifier) {
    BoxWithConstraints(modifier.width(48.dp), contentAlignment = Alignment.Center) {
        val len = this.maxHeight
        Slider(
            value = value.toFloat(), onValueChange = { onChange(it.toInt()) }, valueRange = 0f..max.toFloat(),
            modifier = Modifier.requiredWidth(len).graphicsRotate(-90f)
        )
    }
}

fun Modifier.graphicsRotate(deg: Float) = this.graphicsLayer { rotationZ = deg }

@Composable
fun Legend(modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.95f)) {
        Column(Modifier.padding(12.dp)) {
            for ((name, c) in app.orcamobile.model.Gcode.featureColors) {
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
