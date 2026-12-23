package app.orcamobile.ui

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.net.HeatLimits
import app.orcamobile.net.JobFile
import app.orcamobile.net.Can
import app.orcamobile.net.Printer
import app.orcamobile.net.PrinterStatus
import app.orcamobile.net.RemoteFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt

// What can be changed on a printer from its page: temperatures, fan, speed and flow, the height of the nozzle
// while it prints and the place of the head while it doesn't, and the files it holds.

enum class HeatSpot(val label: String) { Nozzle("Nozzle"), Bed("Bed"), Chamber("Chamber") }

/** Temperatures people set by hand, for the materials they name them after. */
private val PRESETS = mapOf(
    HeatSpot.Nozzle to listOf("PLA" to 210, "PETG" to 240, "ABS" to 250),
    HeatSpot.Bed to listOf("PLA" to 60, "PETG" to 75, "ABS" to 100),
    HeatSpot.Chamber to listOf("ABS" to 50),
)

/** A temperature for the nozzle, the bed or the chamber: a common one with a tap, any other typed, or off. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HeatDialog(spot: HeatSpot, st: PrinterStatus, moon: Printer, onClose: () -> Unit, onSet: (Int) -> Unit) {
    var limits by remember { mutableStateOf<HeatLimits?>(null) }
    LaunchedEffect(moon) { limits = withContext(Dispatchers.IO) { moon.limits() } }
    val heat = when (spot) { HeatSpot.Nozzle -> st.nozzle; HeatSpot.Bed -> st.bed; HeatSpot.Chamber -> st.chamber }
    var text by remember { mutableStateOf(heat?.target?.takeIf { it > 0f }?.roundToInt()?.toString().orEmpty()) }
    val top = limits?.let { when (spot) { HeatSpot.Nozzle -> it.nozzle; HeatSpot.Bed -> it.bed; HeatSpot.Chamber -> it.chamber ?: 60 } }
    val wanted = text.trim().toIntOrNull()
    val fits = wanted != null && wanted >= 0 && top != null && wanted <= top
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("${spot.label} temperature") },
        text = {
            Column {
                if (st.printing) Text("A print is under way: it goes on at the temperature you set, until its own G-code sets another.", Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(text, { if (it.length <= 3) text = it.filter { c -> c.isDigit() } }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Heat to") }, suffix = { Text("°C") },
                    isError = text.isNotEmpty() && top != null && !fits, supportingText = { Text(if (top == null) "Asking the printer for its limit" else if (limits?.told == false) "Up to $top °C from here: the printer doesn't say how hot it may get" else "This printer goes up to $top °C") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { if (fits) onSet(wanted!!) }))
                FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((name, t) in PRESETS.getValue(spot)) if (top == null || t <= top) FilterChip(wanted == t, { text = t.toString() }, label = { Text("$name $t°") })
                }
            }
        },
        confirmButton = { Button(onClick = { onSet(wanted!!) }, enabled = fits) { Text("Set") } },
        dismissButton = {
            Row {
                if (heat?.heating == true) TextButton(onClick = { onSet(0) }) { Text("Turn off") }
                TextButton(onClick = onClose) { Text("Cancel") }
            }
        },
    )
}

/** Fan, speed, flow and light; the nozzle's height while it prints, the head's place while it doesn't. Folded away until it is wanted. */
@Composable
internal fun ControlsCard(st: PrinterStatus, moon: Printer, pending: String?, onCommand: (String, () -> Unit) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    Card {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClickLabel = if (open) "Fold away" else "Open") { open = !open }.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Tune, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Controls", style = MaterialTheme.typography.titleSmall)
                Text(listOfNotNull("Fan".takeIf { Can.Fan in moon.can }, "speed".takeIf { st.active && Can.Speed in moon.can }, "flow".takeIf { st.active && Can.Flow in moon.can },
                    "nozzle height".takeIf { st.active && st.zOffset != null }, "light".takeIf { st.light != null }, "move the head".takeIf { !st.active && Can.Move in moon.can }).joinToString(", "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
        }
        if (!open) return@Card
        val idle = pending == null
        if (Can.Fan in moon.can && (st.fan != null || moon.guesses)) Dial("Part fan", st.fan?.let { (it * 100).roundToInt() }, 0, 0..100, 5, idle) { v -> onCommand("fan") { moon.setFan(v / 100f) } }
        if (st.active) {
            val paces = moon.paces
            if (paces != null) Paces(paces, st.speed?.let { (it * 100).roundToInt() }, idle) { v -> onCommand("speed") { moon.setSpeed(v) } }
            else if (Can.Speed in moon.can && (st.speed != null || moon.guesses)) Dial("Speed", st.speed?.let { (it * 100).roundToInt() }, 100, moon.speeds, 5, idle) { v -> onCommand("speed") { moon.setSpeed(v) } }
            if (Can.Flow in moon.can && (st.flow != null || moon.guesses)) Dial("Flow", st.flow?.let { (it * 100).roundToInt() }, 100, moon.flows, 1, idle) { v -> onCommand("flow") { moon.setFlow(v) } }
            st.zOffset?.takeIf { Can.NozzleHeight in moon.can }?.let { z ->
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Nozzle height", style = MaterialTheme.typography.bodyMedium)
                        Text(if (abs(z) < 0.0005f) "As calibrated" else "%+.3f mm".format(z), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(onClick = { onCommand("z") { moon.nudgeZ(-0.02f) } }, enabled = idle, contentPadding = PaddingValues(horizontal = 14.dp), modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Nozzle 0.02 mm nearer to the bed" }) { Text("−0.02") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = { onCommand("z") { moon.nudgeZ(0.02f) } }, enabled = idle, contentPadding = PaddingValues(horizontal = 14.dp), modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Nozzle 0.02 mm away from the bed" }) { Text("+0.02") }
                }
            }
        }
        st.light?.let { on ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).toggleable(on, enabled = idle, role = Role.Switch) { v -> onCommand("light") { moon.setLight(v) } }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Light", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(on, null, enabled = idle)
            }
        }
        if (moon.guesses && (st.fan == null || (st.active && (st.speed == null || st.flow == null)))) Text("A dash means the printer doesn't say what it is set to now. It can still be changed.",
            Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!st.active && Can.Move in moon.can) MovePad(st, moon, pending, onCommand)
        // where nothing can be cut off from here, the printer's own switch has to do
        if (Can.Stop in moon.can) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
        if (Can.Stop in moon.can) TextButton(onClick = { confirmStop = true }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Icon(Icons.Outlined.Dangerous, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Emergency stop")
        }
    }
    if (confirmStop) AlertDialog(
        onDismissRequest = { confirmStop = false },
        icon = { Icon(Icons.Outlined.Dangerous, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text("Stop everything now?") },
        text = { Text("The motors and heaters are cut at once, wherever the head is. " + (if (st.active) "The print is lost. " else "") + moon.afterStop) },
        confirmButton = { Button(onClick = { confirmStop = false; onCommand("stop") { moon.emergencyStop() } }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)) { Text("Stop now") } },
        dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Cancel") } },
    )
}

/** A share in percent on a slider: told to the printer when the finger lifts, and showing the printer's own value until then ([rest] and a dash while that isn't known). */
@Composable
private fun Dial(label: String, now: Int?, rest: Int, range: IntRange, step: Int, enabled: Boolean, onSet: (Int) -> Unit) {
    var held by remember { mutableStateOf<Int?>(null) }
    // the printer's answer has caught up with what was asked of it
    LaunchedEffect(now, enabled) { if (enabled) held = null }
    val shown = held ?: now ?: rest
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(72.dp), style = MaterialTheme.typography.bodyMedium)
        Slider(shown.coerceIn(range).toFloat(), { held = ((it / step).roundToInt() * step).coerceIn(range) }, Modifier.weight(1f).semantics { contentDescription = label }, enabled = enabled,
            valueRange = range.first.toFloat()..range.last.toFloat(), onValueChangeFinished = { held?.let { if (it != now) onSet(it) else held = null } })
        Text(if (held == null && now == null) "–" else "$shown %", Modifier.width(60.dp), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.End, maxLines = 1)
    }
}

/** The speeds of a printer that has a few of them by name. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Paces(all: List<Pair<String, Int>>, now: Int?, enabled: Boolean, onSet: (Int) -> Unit) {
    Text("Speed", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyMedium)
    FlowRow(Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((name, percent) in all) FilterChip(now != null && abs(now - percent) < 8, { onSet(percent) }, label = { Text(name) }, enabled = enabled)
    }
}

/** The head, moved by hand: the way it goes on the plate, seen from the front, with the height beside it. */
@Composable
private fun MovePad(st: PrinterStatus, moon: Printer, pending: String?, onCommand: (String, () -> Unit) -> Unit) {
    var step by rememberSaveable { mutableFloatStateOf(10f) }
    val idle = pending == null
    // a printer that doesn't say whether it is homed is moved all the same, with a warning in its place
    val homed = st.homed ?: "xyz"
    val flat = homed.contains('x') && homed.contains('y')
    val high = homed.contains('z')
    fun go(axis: Char, mm: Float) = onCommand("move") { moon.move(axis, mm) }
    Text("Move the head", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyMedium)
    Text(
        if (pending == "home") "Finding its zero points…"
        else if (st.homed == null) "The app can't see where the head is. Home first, then move in small steps, and make sure nothing is in the way."
        else if (!flat || !high) "The printer has to be homed first. Make sure nothing is in the way."
        else st.position?.let { "X %.1f · Y %.1f · Z %.1f mm".format(it[0], it[1], it[2]) } ?: "",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        listOf(0.1f, 1f, 10f, 50f).forEachIndexed { i, mm ->
            SegmentedButton(selected = step == mm, onClick = { step = mm }, shape = SegmentedButtonDefaults.itemShape(i, 4), icon = {}) { Text(if (mm < 1f) "0.1 mm" else "${mm.toInt()} mm", maxLines = 1, softWrap = false) }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            PadButton(Icons.Outlined.KeyboardArrowUp, "Head to the back", idle && flat) { go('y', step) }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                PadButton(Icons.Outlined.KeyboardArrowLeft, "Head to the left", idle && flat) { go('x', -step) }
                PadButton(Icons.Outlined.Home, "Home all axes", idle, strong = true) { onCommand("home") { moon.home() } }
                PadButton(Icons.Outlined.KeyboardArrowRight, "Head to the right", idle && flat) { go('x', step) }
            }
            PadButton(Icons.Outlined.KeyboardArrowDown, "Head to the front", idle && flat) { go('y', -step) }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            PadButton(Icons.Outlined.KeyboardArrowUp, "More room between nozzle and bed", idle && high) { go('z', step) }
            Text("Nozzle\nto bed", Modifier.height(48.dp).wrapContentHeight(), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            PadButton(Icons.Outlined.KeyboardArrowDown, "Less room between nozzle and bed", idle && high) { go('z', -step) }
        }
    }
    TextButton(onClick = { onCommand("motors") { moon.motorsOff() } }, enabled = idle && homed.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) { Text("Let go of the motors") }
}

@Composable
private fun PadButton(icon: ImageVector, label: String, enabled: Boolean, strong: Boolean = false, onClick: () -> Unit) {
    if (strong) FilledIconButton(onClick, Modifier.size(52.dp), enabled = enabled, shape = RoundedCornerShape(16.dp)) { Icon(icon, label) }
    else FilledTonalIconButton(onClick, Modifier.size(52.dp), enabled = enabled, shape = RoundedCornerShape(16.dp)) { Icon(icon, label) }
}

/** The G-code files on the printer, the newest first: print one again, or delete it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemoteFilesSheet(moon: Printer, busy: Boolean, ready: Boolean, onClose: () -> Unit, onPrint: (RemoteFile) -> Unit) {
    var list by remember { mutableStateOf<Result<List<RemoteFile>>?>(null) }
    var again by remember { mutableIntStateOf(0) }
    var q by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf<RemoteFile?>(null) }
    var deleting by remember { mutableStateOf<RemoteFile?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(again) { list = withContext(Dispatchers.IO) { runCatching { moon.files() } } }
    ModalBottomSheet(onDismissRequest = onClose, dragHandle = { SheetHandle() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxHeight(0.9f)) {
            val all = list?.getOrNull()
            SheetTitle("Files on the printer", if (all == null) moon.address else if (all.size == 1) "1 file" else "${all.size} files")
            problem?.let { Text(it, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            when {
                list == null -> Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp); Spacer(Modifier.width(14.dp)); Text("Asking the printer")
                }
                all == null -> Column(Modifier.padding(horizontal = 20.dp)) {
                    Text(list?.exceptionOrNull()?.message ?: "The printer didn't answer")
                    FilledTonalButton(onClick = { list = null; again++ }, Modifier.padding(top = 12.dp)) { Text("Try again") }
                }
                all.isEmpty() -> Text("There are no G-code files on it. A plate sent with Upload or Print shows up here.", Modifier.padding(horizontal = 20.dp))
                else -> {
                    if (all.size > 8) SearchField(q, { q = it }, "Search files")
                    val shown = all.filter { it.name.contains(q.trim(), true) }
                    val context = LocalContext.current
                    val date = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
                    LazyColumn(Modifier.weight(1f)) {
                        items(shown, key = { it.path }) { f ->
                            ListItem(
                                headlineContent = { Text(f.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(listOfNotNull(f.modified.takeIf { it > 0 }?.let { date.format(Date((it * 1000).toLong())) }, Formatter.formatShortFileSize(context, f.size)).joinToString(" · "), maxLines = 1) },
                                trailingContent = { IconButton(onClick = { deleting = f }) { Icon(Icons.Outlined.Delete, "Delete ${f.name}") } },
                                colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                                modifier = Modifier.clickable(onClickLabel = "Print") { chosen = f },
                            )
                        }
                    }
                }
            }
        }
    }
    chosen?.let { f ->
        var facts by remember(f) { mutableStateOf<JobFile?>(null) }
        LaunchedEffect(f) { facts = withContext(Dispatchers.IO) { moon.file(f.path) } }
        val can = ready && !busy
        AlertDialog(
            onDismissRequest = { chosen = null },
            icon = { Icon(if (can) Icons.Filled.PlayArrow else Icons.Outlined.Info, null) },
            title = { Text(if (can) "Print this file?" else if (busy) "The printer is busy" else "The printer isn't ready") },
            text = {
                Column {
                    Text(f.name.substringAfterLast('/'), fontWeight = FontWeight.SemiBold)
                    val known = listOfNotNull(facts?.estimate?.let { "About ${span(it)}" }, facts?.layers?.let { "$it layers" })
                    if (known.isNotEmpty()) Text(known.joinToString(" · "), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if (can) "The printer starts right away: it heats up and moves. Make sure the bed is clear and the right filament is loaded." else "It can be printed once the printer has nothing else to do.", Modifier.padding(top = 10.dp))
                }
            },
            confirmButton = { if (can) Button(onClick = { chosen = null; onPrint(f) }) { Text("Start print") } else TextButton(onClick = { chosen = null }) { Text("OK") } },
            dismissButton = if (can) ({ TextButton(onClick = { chosen = null }) { Text("Cancel") } }) else null,
        )
    }
    deleting?.let { f ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this file?") },
            text = { Text("${f.name.substringAfterLast('/')} is deleted from the printer. The model on this phone, if it was sliced here, stays.") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    scope.launch {
                        problem = withContext(Dispatchers.IO) { runCatching { moon.delete(f.path) } }.exceptionOrNull()?.let { it.message ?: "The printer didn't delete it" }
                        again++
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}
