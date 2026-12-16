package app.orcamobile.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material.icons.outlined.Waves
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.Calib
import app.orcamobile.CalibFacts
import app.orcamobile.CalibTest
import app.orcamobile.CalibValues
import app.orcamobile.Sheet

/**
 * The desktop's Calibration menu as a sheet: the tests in the order Orca runs them, then one page per test with the
 * values it is made from, the button that slices it, and the place where the finished print turns into a setting.
 */
@Composable
fun CalibrationSheet(s: AppState) {
    val test = CalibTest.entries.firstOrNull { it.id == s.calibPage }
    Column(Modifier.fillMaxHeight(0.94f)) {
        if (test == null) CalibList(s) else CalibPage(s, test)
    }
}

private fun icon(t: CalibTest): ImageVector = when (t) {
    CalibTest.Temp -> Icons.Outlined.Thermostat
    CalibTest.Flow -> Icons.Outlined.WaterDrop
    CalibTest.Pa -> Icons.Outlined.Compress
    CalibTest.Retraction -> Icons.Outlined.SwapVert
    CalibTest.MaxFlow -> Icons.Outlined.Speed
    CalibTest.Vfa -> Icons.Outlined.Waves
}

@Composable
private fun ColumnScope.CalibList(s: AppState) {
    SheetTitle("Calibration", "Test prints that find a filament's best values")
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        for (t in CalibTest.entries) {
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = "Open ${t.title}") { s.calibPage = t.id }.heightIn(min = 72.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(icon(t), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.title, style = MaterialTheme.typography.bodyLarge)
                    Text(t.about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Box(Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
            Hint2("Each test is a print of its own, sliced with the printer, the process and the filament in use. Your plate stays as it is. " +
                "The order above is the one Orca runs them in: a later test builds on what an earlier one found.")
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** What the test prints and what it is for. */
private fun intro(t: CalibTest) = when (t) {
    CalibTest.Temp -> "A tower of blocks, each printed 5 °C colder than the one below and marked with its temperature. Too hot shows as strings and sagging overhangs, too cold as rough layers that break apart."
    CalibTest.Flow -> "A set of small tiles, each printed with a slightly different amount of plastic and marked with its number. The right amount leaves a top that is closed and smooth to the touch."
    CalibTest.Pa -> "Pressure advance makes up for plastic that keeps coming when the nozzle slows down and lags when it speeds up. The right value gives sharp corners and lines of even width."
    CalibTest.Retraction -> "Two posts the nozzle travels between on every layer. The pull-back before each travel grows by one step with every millimetre of height, until no strings are left between the posts."
    CalibTest.MaxFlow -> "A single wall printed as one spiral, faster with every millimetre. Where the nozzle can't melt the filament fast enough any more, the wall turns dull and rough or lines go missing."
    CalibTest.Vfa -> "A tower whose outer wall is printed faster band by band. Fine upright ripples at some speeds come from the printer's belts and motors: the test shows which speeds to keep outer walls away from."
}

/** How the finished print is read. */
private fun howToRead(t: CalibTest, v: CalibValues) = when (t) {
    CalibTest.Temp -> "Pick the block that looks best all round: clean overhangs and bridges, no strings, and layers that hold when you try to break them apart."
    CalibTest.Flow -> "Run a finger over the tops and pick the tile that is smooth and closed. Ridges mean too much plastic, gaps between the lines too little."
    CalibTest.Pa -> when (v.method) {
        "tower" -> "Look at the tower's corners. Find the height where they are sharpest, with no bulge and no thinning, and measure it up from the plate."
        "line" -> "Every line starts slowly, runs fast in the middle and ends slowly. Pick the one whose width stays the same through both changes and read its value in the box beside the lines: every other line has it written."
        else -> "Pick the corner that is sharpest, with lines that stay even through the bend, and read the value written beside it: every other corner has one."
    }
    CalibTest.Retraction -> "Find the lowest point from which no strings run between the posts, and measure it up from the plate."
    CalibTest.MaxFlow -> "Find the height where the wall starts to fail: a dull or rough surface, thin or missing lines. Measure it up from the plate."
    CalibTest.Vfa -> "Hold the tower against the light. The lowest band was printed at ${Calib.num(v.start)} mm/s and each band above it ${Calib.num(v.step)} mm/s faster. " +
        "Outer walls look best at the speeds of the clean bands: set the outer wall speed under Process to one of them."
}

/** What the filament has in use for the thing a test is about. */
private fun inUse(t: CalibTest, f: CalibFacts): String? = when (t) {
    CalibTest.Temp -> "Prints at ${f.temp} °C now" + (if (f.tempLow in 1 until f.tempHigh) ". Its preset recommends ${f.tempLow} to ${f.tempHigh} °C." else ".")
    CalibTest.Flow -> "Flow ratio now: ${Calib.num(f.flow)}."
    CalibTest.Pa -> if (f.paOn) "Pressure advance now: ${Calib.num(f.pa, 4)}." else "This filament sets no pressure advance now: the printer uses its own value."
    CalibTest.Retraction -> "Retraction now: ${Calib.num(f.retraction, 2)} mm."
    CalibTest.MaxFlow -> if (f.maxFlow > 0) "Max volumetric speed now: ${Calib.num(f.maxFlow, 1)} mm³/s." else null
    CalibTest.Vfa -> null
}

@Composable
private fun ColumnScope.CalibPage(s: AppState, test: CalibTest) {
    val slot = s.calibSlot.coerceIn(0, s.slots.size - 1)
    val filament = s.slots[slot]
    val several = s.slots.size > 1
    val name = if (several) "Filament ${slot + 1}" else slotName(s, slot)
    var facts by remember { mutableStateOf<CalibFacts?>(null) }
    var unread by remember { mutableStateOf(false) }
    // a result put to use changes what the filament says: asked again whenever its edits change
    val edits = filament.overrides.toMap()
    LaunchedEffect(slot, filament.preset, edits) { val got = s.calibFacts(slot); if (got != null) facts = got; unread = got == null }

    SheetTitle(test.title, if (several) "Filament ${slot + 1} · ${slotName(s, slot)}" else slotName(s, slot), onBack = { s.calibPage = null })
    val f = facts
    if (f == null) {
        if (unread) Text("The settings in use couldn't be read. Check the printer, the process and the filament, then open the test again.",
            Modifier.padding(horizontal = 20.dp, vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        else Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    // The range of a temperature test is the material's, so each material keeps its own while the app runs. What the
    // test was last sliced with comes back as the start, where it was sliced for the same material.
    val formKey = if (test == CalibTest.Temp) "${test.id}:${f.type}" else test.id
    val rec = s.calibRecords[test.id]
    val v = s.calibForms[formKey] ?: rec?.values?.takeIf { test != CalibTest.Temp || rec.material == f.type } ?: Calib.defaults(test, f)
    // goes up when the values change by something other than typing, so the fields show them
    var retyped by remember { mutableIntStateOf(0) }
    fun set(next: CalibValues, fields: Boolean = false) { s.calibForms[formKey] = next; if (fields) retyped++ }
    val fieldsKey = Triple(formKey, retyped, slot)
    val methods = Calib.methods(test)

    val wrong = Calib.problem(test, v)
    val tall = if (wrong == null) Calib.height(test, v, f) else 0.0
    val tooTall = tall > f.bedH + 0.01
    val canSlice = wrong == null && !tooTall && !f.belt && s.coreReady

    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Text(intro(test), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        inUse(test, f)?.let { Text(it, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (f.belt) Text("The calibration tests aren't adapted to belt printers in this app yet.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)

        if (several) {
            SectionLabel("Filament to test")
            SlotPicker(s, slot) { s.calibSlot = it }
        }

        if (methods.isNotEmpty()) {
            SectionLabel(if (test == CalibTest.Flow) "Which print" else "Which test")
            Choices(methods.map { it.id to it.label }, v.method) { set(Calib.withMethod(test, v, it), fields = true) }
            if (test == CalibTest.Pa) Text(methods.firstOrNull { it.id == v.method }?.about.orEmpty(), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (test != CalibTest.Flow) {
            SectionLabel("Values")
            if (test == CalibTest.Pa) {
                // the desktop asks for the extruder too: all it changes is the range the test starts from
                Choices(listOf("0" to "Direct drive", "1" to "Bowden"), if (v.bowden) "1" else "0") { set(Calib.withExtruder(v, it == "1"), fields = true) }
                Spacer(Modifier.height(8.dp))
            }
            val unit = when (test) { CalibTest.Temp -> "°C"; CalibTest.Retraction -> "mm"; CalibTest.MaxFlow -> "mm³/s"; CalibTest.Vfa -> "mm/s"; else -> "" }
            val decimals = if (test == CalibTest.Pa) 4 else if (test == CalibTest.Temp) 0 else 2
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberBox(if (test == CalibTest.Temp) "Hottest" else "From", v.start, unit, decimals, fieldsKey, Modifier.weight(1f)) { set(v.copy(start = it)) }
                NumberBox(if (test == CalibTest.Temp) "Coldest" else "To", v.end, unit, decimals, fieldsKey, Modifier.weight(1f)) { set(v.copy(end = it)) }
                if (test != CalibTest.Temp) NumberBox("Step", v.step, unit, decimals, fieldsKey, Modifier.weight(1f)) { set(v.copy(step = it)) }
            }
        }
        val said = when {
            wrong != null -> wrong
            tooTall -> "This test would be ${Calib.num(tall, 0)} mm tall, and the printer prints up to ${Calib.num(f.bedH, 0)} mm. A shorter range makes a smaller test."
            else -> null
        }
        Text(said ?: Calib.summary(test, v, f), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall,
            color = if (said != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (test != CalibTest.Flow && v != Calib.defaults(test, f, v.method, v.bowden))
            TextButton(onClick = { set(Calib.defaults(test, f, v.method, v.bowden).copy(resize = v.resize, numbers = v.numbers), fields = true) }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("Back to Orca's values") }

        // sized for the nozzle or as drawn: only a question where the two differ
        if ((test == CalibTest.Temp || test == CalibTest.Vfa) && kotlin.math.abs(f.nozzle - 0.4) > 0.005)
            AppSwitchRow("Size it for the nozzle", "The tower and its layers are scaled to the ${Calib.num(f.nozzle, 2)} mm nozzle. Off prints it as drawn, for a 0.4 mm one.", v.resize) { set(v.copy(resize = it)) }
        if (test == CalibTest.Flow)
            AppSwitchRow("Straight lines on top", "Off draws the tiles' tops as a spiral, which is what Orca reads the test by. On draws them the way most prints have theirs.", v.monotonic) { set(v.copy(monotonic = it)) }
        if (test == CalibTest.Pa && v.method == "line")
            AppSwitchRow("Write the values", "Every other line gets its value printed beside it.", v.numbers) { set(v.copy(numbers = it)) }

        SectionLabel("Reading the print")
        Text(howToRead(test, rec?.values ?: v), style = MaterialTheme.typography.bodyMedium)
        val kind = if (rec != null) Calib.reading(test, rec.values) else Calib.reading(test, v)
        if (kind.isNotEmpty()) {
            if (rec == null) Hint("Once the test is sliced here, this is where its result becomes a setting of the filament.")
            else ResultEntry(s, test, rec, kind, slot, name)
        }
        Spacer(Modifier.height(28.dp))
    }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, tonalElevation = 3.dp) {
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            // the test that was just sliced is still there to look at
            if (s.calibSliced == test.id && !s.dirtySinceSlice && s.gcodeFile != null)
                OutlinedButton(onClick = { s.sheet = Sheet.None; s.showPreview() }, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
                    Icon(Icons.Outlined.Visibility, null); Spacer(Modifier.width(6.dp)); Text("Preview")
                }
            Button(onClick = { s.sliceCalibration(test, v, slot, f) }, Modifier.weight(1f), enabled = canSlice, contentPadding = PaddingValues(vertical = 14.dp)) {
                Icon(Icons.Filled.ContentCut, null); Spacer(Modifier.width(8.dp)); Text("Slice the test")
            }
        }
    }
}

/** Where the finished print turns into a setting: the reading goes in, and one tap puts what it comes to on the filament. */
@Composable
private fun ResultEntry(s: AppState, test: CalibTest, rec: Calib.Record, kind: String, slot: Int, name: String) {
    var reading by remember(rec) { mutableStateOf(Double.NaN) }
    val other = rec.preset.isNotEmpty() && rec.preset != s.slots[slot].preset
    Text("Worked out for the test as it was sliced last: ${Calib.range(test, rec.values)}" + (if (other) ", for ${AppState.shortName(rec.preset)}." else "."),
        Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = if (other) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(8.dp))
    when (kind) {
        "choice" -> Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, value) in Calib.choices(test, rec)) FilterChip(reading == value, { reading = value }, label = { Text(label) })
        }
        "height" -> NumberBox("Height from the plate", reading, "mm", 1, rec, Modifier.width(200.dp)) { reading = it }
        else -> NumberBox("Value read off the print", reading, "", 4, rec, Modifier.width(200.dp)) { reading = it }
    }
    val result = Calib.result(test, rec, reading, name)
    if (kind == "height" && !reading.isNaN() && result == null)
        Text("The test is ${Calib.num(rec.height, 1)} mm tall: the height has to lie within it.", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    Spacer(Modifier.height(10.dp))
    FilledTonalButton(onClick = { result?.let { s.applyCalib(slot, it) } }, enabled = result != null) {
        Text(if (result == null) "Use the result" else if (s.slots.size > 1) "Use ${result.words} for filament ${slot + 1}" else "Use ${result.words}")
    }
    if (test == CalibTest.MaxFlow) Hint("That is the speed at which the wall failed. Orca's guide suggests staying 5 to 10 % under it where looks matter: the value can be changed under Filament.")
    else Hint("It goes on the filament as an edit, used from the next slice on. Filament is where it can be saved as a preset.")
}

/** A number with its name on the field. A field that holds no number says so with [Double.NaN]. [key]: when it changes, the field shows [value] again. */
@Composable
private fun NumberBox(label: String, value: Double, unit: String, decimals: Int, key: Any, modifier: Modifier = Modifier, onChange: (Double) -> Unit) {
    var text by remember(key) { mutableStateOf(if (value.isNaN()) "" else Calib.num(value, decimals)) }
    val focus = LocalFocusManager.current
    fun parsed(t: String) = t.trim().replace(',', '.').toDoubleOrNull() ?: Double.NaN
    OutlinedTextField(
        text, { text = it; onChange(parsed(it)) }, modifier, singleLine = true,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        suffix = if (unit.isEmpty()) null else ({ Text(unit, style = MaterialTheme.typography.labelSmall) }),
        isError = text.isNotBlank() && parsed(text).isNaN(),
        textStyle = MaterialTheme.typography.bodyMedium, shape = RoundedCornerShape(12.dp),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
    )
}

/** One of a few, as chips that wrap on a narrow screen. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choices(choices: List<Pair<String, String>>, value: String, onPick: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((id, label) in choices) FilterChip(id == value, { if (id != value) onPick(id) }, label = { Text(label) })
    }
}

/** The loaded filaments as a row to pick the one under test. */
@Composable
private fun SlotPicker(s: AppState, selected: Int, onPick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        s.slots.forEachIndexed { i, f ->
            val on = i == selected
            Surface(
                onClick = { onPick(i) }, shape = RoundedCornerShape(14.dp),
                color = if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = if (on) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                modifier = Modifier.semantics { this.selected = on; role = Role.Tab },
            ) {
                Row(Modifier.heightIn(min = 48.dp).padding(start = 10.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    SlotDot(i, f.color, 26.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(slotName(s, i), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 150.dp))
                }
            }
        }
    }
}
