package app.orcamobile.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState

/**
 * A filament slot as a numbered colour dot. The number is what tells slots apart: two spools can have nearly the
 * same colour, and not everyone sees colours the same way.
 */
@Composable
fun SlotDot(index: Int, color: Int, size: Dp = 24.dp, modifier: Modifier = Modifier) {
    val c = Color(color)
    val ink = if (c.luminance() > 0.42f) Color(0xFF14181B) else Color.White
    val font = with(LocalDensity.current) { (size * 0.5f).toSp() }
    Box(
        modifier.size(size).clip(CircleShape).background(c).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
            .semantics { contentDescription = "Filament ${index + 1}" },
        contentAlignment = Alignment.Center
    ) {
        Text("${index + 1}", color = ink, fontSize = font, lineHeight = font, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
    }
}

/** What a slot is called in lists: its preset without the printer part. */
fun slotName(s: AppState, i: Int) = AppState.shortName(s.slots.getOrNull(i)?.preset ?: "").ifEmpty { "Filament ${i + 1}" }

/**
 * The filaments loaded on the printer, as a row to pick the one the sheet below edits, with the two things that
 * belong to a slot rather than to its preset: its colour, and taking it off again.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SlotBar(s: AppState) {
    var colorFor by remember { mutableStateOf<Int?>(null) }
    var confirmRemove by remember { mutableStateOf<Int?>(null) }
    val active = s.activeSlot.coerceIn(0, s.slots.size - 1)
    val scroll = rememberScrollState()
    // a slot that was just added is at the far end: bring it into view
    LaunchedEffect(s.slots.size, active) { if (active == s.slots.size - 1 && active > 0) { withFrameNanos { }; scroll.animateScrollTo(scroll.maxValue) } }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        s.slots.forEachIndexed { i, f ->
            val on = i == active
            Surface(
                onClick = { s.activeSlot = i }, shape = RoundedCornerShape(14.dp),
                color = if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = if (on) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                modifier = Modifier.semantics { selected = on; role = Role.Tab },
            ) {
                Row(Modifier.heightIn(min = 48.dp).padding(start = 10.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    SlotDot(i, f.color, 26.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(slotName(s, i), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 150.dp))
                }
            }
        }
        if (s.slots.size < AppState.MAX_SLOTS) OutlinedButton(
            onClick = { s.addSlot() }, modifier = Modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(14.dp),
            contentPadding = PaddingValues(horizontal = 14.dp)
        ) {
            Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add filament")
        }
    }
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        TextButton(onClick = { colorFor = active }) {
            Box(Modifier.size(18.dp).clip(CircleShape).background(Color(s.slots[active].color)).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))
            Spacer(Modifier.width(8.dp)); Text("Colour")
        }
        if (s.slots.size > 1) TextButton(onClick = {
            // nothing is lost by removing a slot no model uses and nobody edited
            if (s.slotUsers(active) + s.slotUsersElsewhere(active) > 0 || s.slots[active].overrides.isNotEmpty()) confirmRemove = active else s.removeSlot(active)
        }) {
            Icon(Icons.Outlined.Delete, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Remove")
        }
        // which nozzle prints it is a plate's own choice: the settings of the plate on screen have it
        if (s.twoNozzles) TextButton(onClick = { s.showNozzles() }) {
            Icon(Icons.AutoMirrored.Outlined.CallSplit, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Nozzles")
        }
        // a Klipper printer with a filament box (a CFS, a Happy Hare unit, lanes) can say what it holds
        if (s.asksSpools) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { s.offerSpools() }, enabled = !s.spoolAsking) {
                if (s.spoolAsking) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Outlined.Sync, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp)); Text("From the printer", maxLines = 1, softWrap = false)
            }
        }
    }
    colorFor?.let { i ->
        if (i in s.slots.indices) ColorDialog("Colour of filament ${i + 1}", s.slots[i].color, onDismiss = { colorFor = null }) { s.setSlotColor(i, it); colorFor = null }
    }
    confirmRemove?.let { i ->
        // the models on the plates that aren't on screen lose it just the same
        val elsewhere = s.slotUsersElsewhere(i)
        val users = s.slotUsers(i) + elsewhere
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            title = { Text("Remove filament ${i + 1}?") },
            text = {
                Text(buildString {
                    // a model whose own filament this is goes to the first one; a part or a painted colour goes back to its model's
                    val own = s.objects.count { it.filament == i } + s.slotUsersElsewhere(i, own = true)
                    if (own > 0) append(if (own == 1) "The model that prints with it goes back to filament ${if (i == 0) 2 else 1}. " else "The $own models that print with it go back to filament ${if (i == 0) 2 else 1}. ")
                    if (users > own) append("Parts and painted colours that use it print with the filament of their model instead. ")
                    if (s.slots.getOrNull(i)?.overrides?.isNotEmpty() == true) append("Its edited settings are dropped. ")
                    append("The filaments after it move up one number.")
                    if (elsewhere > 0) append(" That goes for every plate of the project.")
                })
            },
            confirmButton = { Button(onClick = { s.removeSlot(i); confirmRemove = null }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text("Keep") } },
        )
    }
}

/** Spool colours to pick from with one tap; anything else comes from the sliders or a hex code. */
private val swatches = listOf(
    "White" to 0xFFF4F4F2, "Light grey" to 0xFFDCE0E4, "Grey" to 0xFF9AA3AD, "Black" to 0xFF2B2D31, "Silver" to 0xFFB8BEC6, "Beige" to 0xFFD9C3A0,
    "Red" to 0xFFE5484D, "Orange" to 0xFFF2994A, "Yellow" to 0xFFF2C94C, "Gold" to 0xFFC9A227, "Green" to 0xFF2E9E4F, "Teal" to 0xFF1BA39C,
    "Sky blue" to 0xFF6FCBEB, "Blue" to 0xFF2F6FDE, "Dark blue" to 0xFF1F3A6E, "Purple" to 0xFF8E4EC6, "Pink" to 0xFFE86CA8, "Brown" to 0xFF7A5A44,
).map { it.first to it.second.toInt() }

private fun hsvOf(color: Int) = FloatArray(3).also { android.graphics.Color.colorToHSV(color, it) }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColorDialog(title: String, initial: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    var color by remember { mutableIntStateOf(initial or 0xFF000000.toInt()) }
    // kept beside the colour so the hue survives a trip through grey, where a colour alone has none
    var hsv by remember { mutableStateOf(hsvOf(initial)) }
    var hex by remember(color) { mutableStateOf(AppState.colorHex(color)) }
    val focus = LocalFocusManager.current
    fun set(c: Int) { color = c or 0xFF000000.toInt(); hsv = hsvOf(c) }
    fun setHsv(h: Float, sat: Float, v: Float) { hsv = floatArrayOf(h, sat, v); color = android.graphics.Color.HSVToColor(hsv) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(52.dp).clip(RoundedCornerShape(14.dp)).background(Color(color)).border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp)))
                    Spacer(Modifier.width(12.dp))
                    OutlinedTextField(
                        hex, { t ->
                            hex = t.take(7)
                            val digits = t.trim().removePrefix("#")
                            if (digits.length == 6) digits.toIntOrNull(16)?.let { set(it) }
                        },
                        Modifier.weight(1f), label = { Text("Hex code") }, singleLine = true, shape = RoundedCornerShape(12.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    )
                }
                Spacer(Modifier.height(12.dp))
                FlowRow {
                    for ((name, c) in swatches) {
                        val on = c == color
                        Box(
                            Modifier.size(44.dp).clip(CircleShape).clickable(onClickLabel = name, role = Role.RadioButton) { set(c) }
                                .semantics { contentDescription = name; selected = on },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                Modifier.size(32.dp).clip(CircleShape).background(Color(c))
                                    .border(if (on) 2.dp else 1.dp, if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                if (on) Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = if (Color(c).luminance() > 0.42f) Color(0xFF14181B) else Color.White)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                ColorSlider("Hue", hsv[0], 0f..360f) { setHsv(it, hsv[1], hsv[2]) }
                ColorSlider("Saturation", hsv[1] * 100f, 0f..100f) { setHsv(hsv[0], it / 100f, hsv[2]) }
                ColorSlider("Brightness", hsv[2] * 100f, 0f..100f) { setHsv(hsv[0], hsv[1], it / 100f) }
                Text("Orca works out how much to purge between two filaments from their colours, so it is worth matching the spool.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            }
        },
        confirmButton = { Button(onClick = { onPick(color) }) { Text("Use colour") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ColorSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(84.dp), style = MaterialTheme.typography.labelLarge)
        Slider(value.coerceIn(range), onChange, Modifier.weight(1f).semantics { contentDescription = label }, valueRange = range)
    }
}

/**
 * Picks a filament slot for a setting that names one by number ("print supports with filament 2"). Zero is Orca's
 * "Default": whatever filament the model itself prints with.
 */
@Composable
fun SlotChoice(s: AppState, value: String, allowDefault: Boolean, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val n = value.trim().toIntOrNull() ?: 0
    Box {
        OutlinedButton(onClick = { open = true }, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
            if (n in 1..s.slots.size) {
                SlotDot(n - 1, s.slots[n - 1].color, 20.dp)
                Spacer(Modifier.width(8.dp))
                Text(slotName(s, n - 1), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            } else Text(if (n <= 0) "Default" else "Filament $n (not loaded)", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        }
        DropdownMenu(open, { open = false }) {
            if (allowDefault) DropdownMenuItem(text = { Text("Default") }, onClick = { open = false; onPick("0") })
            s.slots.forEachIndexed { i, f ->
                DropdownMenuItem(leadingIcon = { SlotDot(i, f.color, 22.dp) }, text = { Text(slotName(s, i)) }, onClick = { open = false; onPick("${i + 1}") })
            }
        }
    }
}

/**
 * How much filament is pushed out at each change, for every pair of slots. The numbers are Orca's own, worked out
 * from the two colours; tapping one sets it by hand.
 */
@Composable
fun FlushTable(s: AppState) {
    val n = s.slots.size
    var edit by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    if (s.flush.size != n * n) {
        Text("Working out the volumes…", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val cell = 64.dp
    Column(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // the corner names both directions: columns are where a change ends up, rows where it starts
            Column(Modifier.width(cell).height(40.dp), verticalArrangement = Arrangement.Center) {
                Text("to →", Modifier.align(Alignment.End).padding(end = 8.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Text("↓ from", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            for (to in 0 until n) Box(Modifier.width(cell).height(40.dp), contentAlignment = Alignment.Center) { SlotDot(to, s.slots[to].color) }
        }
        for (from in 0 until n) Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(cell).height(48.dp), contentAlignment = Alignment.CenterStart) { SlotDot(from, s.slots[from].color) }
            for (to in 0 until n) {
                if (from == to) Box(Modifier.width(cell).height(48.dp), contentAlignment = Alignment.Center) { Text("–", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                else {
                    val edited = s.flushEdits[s.flushKey(from, to)]
                    val v = edited ?: s.autoFlush(from, to) ?: 0f
                    Box(
                        Modifier.width(cell).height(48.dp).clip(RoundedCornerShape(10.dp))
                            .clickable(onClickLabel = "Change the volume from filament ${from + 1} to filament ${to + 1}") { edit = from to to },
                        contentAlignment = Alignment.Center
                    ) {
                        // a volume set by hand carries a mark and is bold: not told apart by colour alone
                        Text("%.0f".format(v) + if (edited != null) "*" else "", style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (edited != null) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (edited != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
    Text(
        "mm³ pushed out when the row's filament makes way for the column's. Tap a number to set your own" +
            (if (s.flushEdits.isNotEmpty()) "; the ones marked * are yours." else "."),
        Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    edit?.let { (from, to) ->
        val auto = s.autoFlush(from, to) ?: 0f
        val edited = s.flushEdits[s.flushKey(from, to)]
        var text by remember(from, to) { mutableStateOf("%.0f".format(edited ?: auto)) }
        val typed = text.trim().replace(',', '.').toFloatOrNull()
        AlertDialog(
            onDismissRequest = { edit = null },
            title = { Text("From filament ${from + 1} to ${to + 1}") },
            text = {
                Column {
                    OutlinedTextField(text, { text = it }, singleLine = true, label = { Text("Purge volume") }, suffix = { Text("mm³") },
                        isError = typed == null || typed < 0f || typed > 20000f,
                        supportingText = { Text("Orca's own value for these two colours is %.0f mm³.".format(auto)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), shape = RoundedCornerShape(12.dp))
                    if (edited != null) TextButton(onClick = { s.setFlush(from, to, null); edit = null }) { Text("Go back to Orca's value") }
                }
            },
            confirmButton = { Button(enabled = typed != null && typed in 0f..20000f, onClick = { s.setFlush(from, to, typed?.takeIf { kotlin.math.abs(it - auto) >= 0.5f }); edit = null }) { Text("Set") } },
            dismissButton = { TextButton(onClick = { edit = null }) { Text("Cancel") } },
        )
    }
}
