package app.orcamobile.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.orcamobile.net.Bench
import app.orcamobile.net.Can
import app.orcamobile.net.Keeps
import app.orcamobile.net.Printer
import app.orcamobile.net.PrinterStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt

// The printer by hand, while nothing prints: its head moved and homed, its heaters and fans, the height the nozzle
// takes for zero, and the bed measured and shown. The page is only there for a printer that is ready and idle.

private enum class Tab(val label: String) { Move("Move"), Heat("Heat"), Height("Z offset"), Bed("Bed") }

private fun tabs(moon: Printer) = listOfNotNull(Tab.Move, Tab.Heat.takeIf { Can.Heat in moon.can || Can.Fan in moon.can }, Tab.Height.takeIf { Can.NozzleHeight in moon.can }, Tab.Bed.takeIf { Can.Level in moon.can })

internal fun controlWords(moon: Printer): String = tabs(moon).joinToString(", ") { when (it) { Tab.Move -> "Move"; Tab.Heat -> "heat"; Tab.Height -> "Z offset"; Tab.Bed -> "bed levelling" } }

/** What the page's parts need to know and to do. [tell] a command by name; its second argument is called once it is over, with whether it was carried out. */
internal class Hand(val moon: Printer, val st: PrinterStatus, val bench: Bench?, val pending: String?, val busy: Boolean, val tell: (String, (Boolean) -> Unit, () -> Unit) -> Unit) {
    val free: Boolean get() = pending == null && !busy
    fun run(word: String, what: () -> Unit) = tell(word, {}, what)
}

@Composable
internal fun ControlPage(moon: Printer, name: String, st: PrinterStatus, pending: String?, kick: Int, say: (String) -> Unit, onBack: () -> Unit, tell: (String, (Boolean) -> Unit, () -> Unit) -> Unit) {
    val all = tabs(moon)
    var tab by rememberSaveable { mutableStateOf(Tab.Move) }
    var bench by remember(moon) { mutableStateOf<Bench?>(null) }
    // at work for longer than one of our own moves takes to run out: someone or something else has the printer
    var busy by remember(moon) { mutableStateOf(false) }
    var lastTold by remember { mutableLongStateOf(0L) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(pending) { lastTold = System.currentTimeMillis() }
    val now by rememberUpdatedState(pending)
    LaunchedEffect(moon, kick) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                withContext(Dispatchers.IO) { runCatching { moon.bench() } }.onSuccess {
                    bench = it
                    busy = it?.busy == true && now == null && System.currentTimeMillis() - lastTold > 8000
                }
                delay(2000)
            }
        }
    }
    val paper = remember(moon) { PaperTest() }
    val hand = Hand(moon, st, bench, pending, busy, tell)
    fun back() = when {
        paper.step == PaperTest.Step.None || paper.step == PaperTest.Step.Done -> if (paper.step == PaperTest.Step.Done) paper.step = PaperTest.Step.None else onBack()
        paper.step == PaperTest.Step.Homing || pending != null -> say("The printer finishes this move first. Stop halts it at once.")
        else -> paper.stop(hand)
    }
    BackHandler { back() }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).windowInsetsPadding(WindowInsets.statusBars).clearOfSides()) {
        val side = sideways()
        // the paper test has one thing to do at a time, with the nozzle over the plate: nothing else is offered beside it
        val tabbed = paper.step == PaperTest.Step.None && all.size > 1
        val bar: @Composable () -> Unit = {
            PrimaryTabRow(all.indexOf(tab).coerceAtLeast(0), containerColor = MaterialTheme.colorScheme.background, divider = { if (!side) HorizontalDivider() }) {
                for (t in all) Tab(t == tab, { tab = t }, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant) { Text(t.label, Modifier.padding(vertical = 14.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1, softWrap = false) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            // on its side a phone has no height to spare: the tabs take the title's place
            if (side && tabbed) Box(Modifier.weight(1f).padding(horizontal = 12.dp)) { bar() }
            else Column(Modifier.weight(1f)) {
                Text("Control", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(name.ifEmpty { moon.address }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // no question asked first: there is no print to lose here, and a nozzle on its way into the bed doesn't wait
            if (Can.Stop in moon.can) Button(onClick = { say("Emergency stop sent. " + moon.afterStop); tell("stop", {}) { moon.emergencyStop() } }, Modifier.padding(end = 8.dp).heightIn(min = 48.dp).semantics { contentDescription = "Emergency stop" },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError), contentPadding = PaddingValues(horizontal = 16.dp)) {
                Icon(Icons.Outlined.Dangerous, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Stop")
            }
        }
        if (tabbed && !side) bar()
        // stays in sight wherever the page is scrolled to
        AtWork(hand)
        key(tab) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).windowInsetsPadding(WindowInsets.navigationBars).padding(top = 12.dp, bottom = 24.dp).align(Alignment.CenterHorizontally).widthIn(max = if (side && tab == Tab.Move) 960.dp else 640.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (tab) {
                    Tab.Move -> if (side) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) { HeadCard(hand) }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) { BesideHead(hand) }
                    } else { HeadCard(hand); BesideHead(hand) }
                    Tab.Heat -> HeatTab(hand)
                    Tab.Height -> HeightTab(hand, paper)
                    Tab.Bed -> BedTab(hand)
                }
            }
        }
    }
}

/** What takes the printer long enough to wonder about. */
@Composable
private fun AtWork(h: Hand) {
    val words = when (h.pending) {
        "home" -> "Homing"
        "paper" -> "Homing, then bringing the nozzle over the middle of the plate. This takes a minute or two."
        "measure" -> "Measuring the bed. This takes some minutes, and goes on if you leave the app."
        "screws" -> "Measuring the bed at its screws"
        "straighten" -> "Bringing the motors level"
        "keep" -> "Saving. Klipper restarts, which takes up to half a minute."
        null -> if (h.busy) "The printer is at work. The buttons are back once it is done." else return
        else -> return
    }
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp).widthIn(max = 640.dp).fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.5.dp)
            Spacer(Modifier.width(12.dp))
            Text(words, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun Steps(all: List<Float>, now: Float, label: String = "Step, mm", onPick: (Float) -> Unit) {
    Hint(label, Modifier.padding(top = 10.dp))
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 12.dp)) {
        all.forEachIndexed { i, v ->
            SegmentedButton(selected = now == v, onClick = { onPick(v) }, shape = SegmentedButtonDefaults.itemShape(i, all.size), icon = {}) {
                Text((if (v < 1f) v.toString() else "${v.toInt()}"), maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier, warn: Boolean = false) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = if (warn) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)

// ---------------- move ----------------

/** The head, moved by hand: the way it goes on the plate, seen from the front, with the height beside it. */
@Composable
private fun HeadCard(h: Hand) {
    val st = h.st; val moon = h.moon; val bench = h.bench
    var step by rememberSaveable { mutableFloatStateOf(10f) }
    // a printer that doesn't say whether it is homed is moved all the same, with a warning in its place
    val homed = st.homed ?: "xyz"
    val flat = homed.contains('x') && homed.contains('y')
    val high = homed.contains('z')
    /** As far of [step] as there is room for that way; 0 at the end of it. */
    fun room(axis: Int, way: Int): Float {
        val at = bench?.place?.get(axis); val from = bench?.from?.get(axis); val to = bench?.to?.get(axis)
        if (at == null || from == null || to == null) return step
        // by hand not below the bed (that is what the Z offset is for), and in large steps not onto it: the next move sideways would scratch it
        val left = if (way > 0) to - at else if (axis == 2) minOf(at - from, (st.position?.get(2) ?: at) - if (step >= 1f) 1f else 0f) else at - from
        return minOf(step, left).coerceAtLeast(0f).let { if (it < 0.005f) 0f else it }
    }
    @Composable fun Arrow(icon: ImageVector, label: String, axis: Int, way: Int) {
        val mm = room(axis, way)
        PadButton(icon, label, h.free && mm > 0f && if (axis == 2) high else flat) { h.run("move") { moon.move("xyz"[axis], way * mm) } }
    }
    Card {
        val at = st.position
        if (at != null && st.homed != null) Row(Modifier.fillMaxWidth()) {
            for (i in 0..2) Column(Modifier.weight(1f)) {
                Text("XYZ"[i].toString(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if ("xyz"[i] in homed) (if (i == 2) "%.2f" else "%.1f").format(at[i]) else "not homed", style = if ("xyz"[i] in homed) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyMedium, maxLines = 1)
            }
        }
        if (st.homed == null) Hint("The app can't see where the head is. Home first, then move in small steps, and make sure nothing is in the way.")
        else if (!flat || !high) Hint("The printer has to be homed before it can be moved. Make sure the plate is clear.", Modifier.padding(top = 6.dp))
        Steps(listOf(0.1f, 1f, 10f, 50f), step) { step = it }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Arrow(Icons.Outlined.KeyboardArrowUp, "Head to the back", 1, 1)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Arrow(Icons.Outlined.KeyboardArrowLeft, "Head to the left", 0, -1)
                    PadButton(Icons.Outlined.Home, "Home all axes", h.free, strong = true) { h.run("home") { moon.home() } }
                    Arrow(Icons.Outlined.KeyboardArrowRight, "Head to the right", 0, 1)
                }
                Arrow(Icons.Outlined.KeyboardArrowDown, "Head to the front", 1, -1)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Arrow(Icons.Outlined.KeyboardArrowUp, "More room between nozzle and bed", 2, 1)
                Text("Nozzle\nto bed", Modifier.height(56.dp).wrapContentHeight(), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Arrow(Icons.Outlined.KeyboardArrowDown, "Less room between nozzle and bed", 2, -1)
            }
        }
        if (Can.HomeEach in moon.can) Row(Modifier.padding(top = 14.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (a in listOf("x", "y", "z")) OutlinedButton(onClick = { h.run("home") { moon.home(a) } }, enabled = h.free, modifier = Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 4.dp)) { Text("Home ${a.uppercase()}", maxLines = 1) }
        }
        TextButton(onClick = { h.run("motors") { moon.motorsOff() } }, enabled = h.free && homed.isNotEmpty(), modifier = Modifier.padding(top = 4.dp).fillMaxWidth().heightIn(min = 48.dp)) { Text("Let go of the motors") }
    }
}

private fun Hand.isHomed(axes: String) = axes.all { it in (st.homed ?: "xyz") }

/** What else there is to do on the page of the head: a place on the plate, the filament, the light. */
@Composable
private fun BesideHead(h: Hand) {
    val st = h.st; val moon = h.moon
    if (Can.GoTo in moon.can) h.bench?.let { PlateMap(h, it, h.isHomed("xyz")) }
    if (Can.Push in moon.can) PushCard(h)
    st.light?.let { on ->
        Card {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).toggleable(on, enabled = h.free, role = Role.Switch) { v -> h.run("light") { moon.setLight(v) } }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.LightMode, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(10.dp))
                Text("Light", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Switch(on, null, enabled = h.free)
            }
        }
    }
}

/** The plate from above with the head on it. A tap sends the head there. */
@Composable
private fun PlateMap(h: Hand, b: Bench, homed: Boolean) {
    val from = b.from ?: return; val to = b.to ?: return; val at = b.place ?: return
    val wide = to[0] - from[0]; val deep = to[1] - from[1]
    if (wide <= 0f || deep <= 0f) return
    val on = homed && h.free
    fun go(fx: Float, fy: Float) = h.run("move") { h.moon.goTo(from[0] + wide * fx.coerceIn(0f, 1f), from[1] + deep * fy.coerceIn(0f, 1f)) }
    Card {
        Text("Send the head somewhere", style = MaterialTheme.typography.titleSmall)
        Hint(if (homed) "Tap the plate, seen from above. The nozzle is lifted to 5 mm first if it is lower." else "Home the printer first.")
        val colors = MaterialTheme.colorScheme
        val tap by rememberUpdatedState { p: Offset -> if (on) go(p.x, p.y) }
        androidx.compose.foundation.Canvas(Modifier.padding(top = 10.dp).align(Alignment.CenterHorizontally).widthIn(max = 300.dp).fillMaxWidth(0.82f).aspectRatio((wide / deep).coerceIn(0.5f, 2f))
            .semantics { contentDescription = "The plate from above" + if (homed) ". The head is at X %.0f, Y %.0f".format(at[0], at[1]) else "" }
            .pointerInput(Unit) { detectTapGestures { tap(Offset(it.x / size.width, 1f - it.y / size.height)) } }) {
            drawRoundRect(colors.surfaceContainerHighest, cornerRadius = androidx.compose.ui.geometry.CornerRadius(12.dp.toPx()))
            for (i in 1..3) {
                val f = i / 4f
                drawLine(colors.outlineVariant, Offset(size.width * f, 0f), Offset(size.width * f, size.height), 1.dp.toPx())
                drawLine(colors.outlineVariant, Offset(0f, size.height * f), Offset(size.width, size.height * f), 1.dp.toPx())
            }
            if (homed) {
                val p = Offset(((at[0] - from[0]) / wide).coerceIn(0f, 1f) * size.width, (1f - ((at[1] - from[1]) / deep).coerceIn(0f, 1f)) * size.height)
                    .let { Offset(it.x.coerceIn(9.dp.toPx(), size.width - 9.dp.toPx()), it.y.coerceIn(9.dp.toPx(), size.height - 9.dp.toPx())) }
                drawCircle(colors.surfaceContainerHighest, 9.dp.toPx(), p); drawCircle(colors.primary, 7.dp.toPx(), p)
            }
        }
        Hint("Front", Modifier.padding(top = 4.dp).align(Alignment.CenterHorizontally))
        // the same for those who can't aim, or can't see where
        Row(Modifier.padding(top = 6.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, y) in listOf("Back" to 0.95f, "Middle" to 0.5f, "Front" to 0.05f)) OutlinedButton(onClick = { go(0.5f, y) }, enabled = on, modifier = Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 4.dp)) { Text(label, maxLines = 1) }
        }
    }
}

@Composable
private fun PushCard(h: Hand) {
    var much by rememberSaveable { mutableFloatStateOf(10f) }
    val from = h.bench?.softFrom ?: Printer.SOFT_FROM
    val soft = h.bench?.soft ?: h.st.nozzle?.let { it.now >= from } ?: false
    Card {
        Text("Filament", style = MaterialTheme.typography.titleSmall)
        Hint(if (soft) "Pushed out of the nozzle, or pulled back from it." else "The nozzle is too cold: filament moves from $from °C. Heat it under Heat.")
        Steps(listOf(5f, 10f, 25f, 50f), much, "Length, mm") { much = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = { h.run("push") { h.moon.push(-much) } }, enabled = soft && h.free, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Pull back") }
            FilledTonalButton(onClick = { h.run("push") { h.moon.push(much) } }, enabled = soft && h.free, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Push out") }
        }
    }
}

@Composable
private fun PadButton(icon: ImageVector, label: String, enabled: Boolean, strong: Boolean = false, onClick: () -> Unit) {
    if (strong) FilledIconButton(onClick, Modifier.size(56.dp), enabled = enabled, shape = RoundedCornerShape(16.dp)) { Icon(icon, label) }
    else FilledTonalIconButton(onClick, Modifier.size(56.dp), enabled = enabled, shape = RoundedCornerShape(16.dp)) { Icon(icon, label) }
}

// ---------------- heat and air ----------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeatTab(h: Hand) {
    val st = h.st; val moon = h.moon
    var spot by remember { mutableStateOf<HeatSpot?>(null) }
    val hot = st.nozzle?.heating == true || st.bed?.heating == true || (st.chamberHeats && st.chamber?.heating == true)
    Temperatures(st, Can.Heat in moon.can && h.free) { spot = it }
    if (Can.Heat in moon.can) Card {
        Text("Heat up for", style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((name, nozzle, bed) in WARM) FilterChip(st.nozzle?.target?.roundToInt() == nozzle && (st.bed == null || st.bed.target?.roundToInt() == bed), { h.run("heat") { if (st.bed != null) moon.setBed(bed); moon.setNozzle(nozzle) } },
                enabled = h.free, label = { Text(if (st.bed != null) "$name $nozzle° / $bed°" else "$name $nozzle°") })
        }
        Hint(if (hot) "The heaters stay on until you turn them off." else "Nozzle and bed. Tap a temperature above to set one by itself.", Modifier.padding(top = 4.dp), warn = hot)
        OutlinedButton(onClick = { h.run("heat") { moon.heatersOff() } }, enabled = h.free && hot, modifier = Modifier.padding(top = 10.dp).fillMaxWidth().heightIn(min = 48.dp)) { Text("Turn all heaters off") }
    }
    if (Can.Fan in moon.can) Card {
        Text("Fans", style = MaterialTheme.typography.titleSmall)
        val fans = h.bench?.fans
        if (fans.isNullOrEmpty()) Dial("Part fan", st.fan?.let { (it * 100).roundToInt() }, 0, 0..100, 5, h.free, 96.dp) { v -> h.run("fan") { moon.setFan(v / 100f) } }
        else for (f in fans) {
            val now = f.share?.let { (it * 100).roundToInt() }
            if (f.settable) key(f.id) { Dial(f.name, now, 0, 0..100, 5, h.free, 96.dp) { v -> h.run("fan") { moon.setFan(f, v / 100f) } } }
            else Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text(f.name, style = MaterialTheme.typography.bodyMedium); Hint(f.note) }
                Text(if (now == null) "–" else "$now %", style = MaterialTheme.typography.labelLarge)
            }
            if (f.settable && f.note.isNotEmpty()) Hint(f.note)
        }
        if (moon.guesses) Hint("A dash means the printer doesn't say what it is set to now. It can still be changed.", Modifier.padding(top = 4.dp))
    }
    spot?.let { s -> HeatDialog(s, st, moon, onClose = { spot = null }) { d ->
        spot = null
        h.run("heat") { when (s) { HeatSpot.Nozzle -> moon.setNozzle(d); HeatSpot.Bed -> moon.setBed(d); HeatSpot.Chamber -> moon.setChamber(d) } }
    } }
}

/** What the materials are printed at, about: nozzle and bed. */
private val WARM = listOf(Triple("PLA", 210, 60), Triple("PETG", 240, 75), Triple("ABS", 250, 100))

// ---------------- the height of the nozzle ----------------

/** The offset the app set last on a printer that forgets it when it restarts. */
private class KeptHeight(context: Context, private val printer: String) {
    private val prefs = context.getSharedPreferences("heights", Context.MODE_PRIVATE)
    val mm: Float? get() = if (prefs.contains(printer)) prefs.getFloat(printer, 0f) else null
    val day: Long get() = prefs.getLong("$printer at", 0L)
    fun keep(mm: Float) = prefs.edit().putFloat(printer, mm).putLong("$printer at", System.currentTimeMillis()).apply()
    fun forget() = prefs.edit().remove(printer).remove("$printer at").apply()
}

private fun millimetres(z: Float) = if (abs(z) < 0.0005f) "0 mm" else "%+.3f mm".format(z)

@Composable
private fun HeightTab(h: Hand, paper: PaperTest) {
    val z = h.st.zOffset
    val context = LocalContext.current
    val kept = remember(h.moon) { KeptHeight(context, h.moon.address) }
    var memory by remember(h.moon) { mutableStateOf(kept.mm) }
    // only what a restart would lose needs remembering here
    val forgets = h.bench?.keeps == Keeps.Nothing
    fun note(mm: Float) { if (forgets) { if (abs(mm) < 0.0005f) kept.forget() else kept.keep(mm); memory = kept.mm } }
    if (paper.step != PaperTest.Step.None) { PaperCard(h, paper) { note(it) }; return }
    Card {
        Text("Z offset", style = MaterialTheme.typography.titleSmall)
        Text(z?.let { millimetres(it) } ?: "–", Modifier.padding(top = 2.dp), style = MaterialTheme.typography.headlineMedium)
        Hint("How far the nozzle is moved from where the printer thinks the bed is. Less brings it nearer: filament is pressed on harder.")
        if (z != null) {
            Row(Modifier.padding(top = 12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mm in listOf(-0.05f, -0.01f, 0.01f, 0.05f)) OutlinedButton(onClick = { h.tell("z", { ok -> if (ok) note(z + mm) }) { h.moon.shiftZ(mm) } }, enabled = h.free, contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "Nozzle ${abs(mm)} mm ${if (mm < 0) "nearer to the bed" else "away from the bed"}" }) { Text(if (mm < 0) "−${-mm}" else "+$mm", maxLines = 1, softWrap = false) }
            }
            if (abs(z) >= 0.0005f) TextButton(onClick = { h.tell("z", { ok -> if (ok) note(0f) }) { h.moon.clearZ() } }, enabled = h.free, modifier = Modifier.padding(top = 4.dp).fillMaxWidth().heightIn(min = 48.dp)) { Text("Set back to 0") }
        }
        val old = memory
        if (forgets && z != null && abs(z) < 0.0005f && old != null) {
            HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
            Text("The printer has lost the offset you set here${if (kept.day > 0) " on " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(kept.day)) else ""}: ${millimetres(old)}.", style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { h.run("z") { h.moon.shiftZ(old) } }, enabled = h.free, modifier = Modifier.heightIn(min = 48.dp)) { Text("Set it again") }
                TextButton(onClick = { kept.forget(); memory = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Forget it") }
            }
        }
        if (z != null && abs(z) >= 0.0005f) when (h.bench?.keeps) {
            Keeps.Probe, Keeps.Endstop -> {
                Hint("It counts until the printer restarts, unless it is saved. Saving writes it into the printer's configuration and restarts Klipper: the offset then reads 0 again, because the printer's own zero has moved.", Modifier.padding(top = 10.dp))
                FilledTonalButton(onClick = { h.run("keep") { h.moon.keepZ() } }, enabled = h.free, modifier = Modifier.padding(top = 10.dp).fillMaxWidth().heightIn(min = 48.dp)) { Text("Save in the printer") }
            }
            Keeps.Nothing -> Hint("This printer has no place to save it: it counts until the printer is switched off or restarts. The app remembers it, and offers here to set it again.", Modifier.padding(top = 10.dp))
            null -> Unit
        }
    }
    if (Can.PaperTest in h.moon.can) Card {
        Text("Find it with a sheet of paper", style = MaterialTheme.typography.titleSmall)
        Text("The printer homes and brings the nozzle over the middle of the plate. You lower it step by step until a sheet of paper just drags under it, and that height becomes the zero.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
        Hint("Clear the plate and wipe the nozzle first: a drop of plastic on its tip would be measured with it. " + (h.bench?.mesh?.takeIf { it.inUse }?.let { "The bed mesh \"${it.name}\" is in use and counts." } ?: "No bed mesh is in use: measure the bed first if you print with one."), Modifier.padding(top = 8.dp))
        var warm by rememberSaveable { mutableStateOf(true) }
        if (h.st.bed != null) Row(Modifier.padding(top = 8.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).toggleable(warm, role = Role.Switch) { warm = it }.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Heat up first", style = MaterialTheme.typography.bodyMedium)
                Hint("Bed 60 °C, nozzle ${PaperTest.NOZZLE} °C: metal grows when it is hot, and at this heat nothing drips.")
            }
            Spacer(Modifier.width(12.dp)); Switch(warm, null)
        }
        Button(onClick = { paper.begin(h, warm && h.st.bed != null) }, enabled = h.free, modifier = Modifier.padding(top = 12.dp).fillMaxWidth(), contentPadding = PaddingValues(vertical = 14.dp)) { Text("Start") }
    }
}

/** The height of the nozzle found with a sheet of paper, from heating to the offset it comes to. */
internal class PaperTest {
    enum class Step { None, Heating, Homing, Lowering, Done }
    var step by mutableStateOf(Step.None)
    var heated by mutableStateOf(false)
    var before by mutableFloatStateOf(0f)
    var after by mutableFloatStateOf(0f)

    fun begin(h: Hand, warm: Boolean) {
        heated = warm; before = h.st.zOffset ?: 0f
        if (!warm) { home(h); return }
        step = Step.Heating
        h.tell("heat", { ok -> if (!ok) step = Step.None }) { h.moon.setBed(BED); h.moon.setNozzle(NOZZLE) }
    }

    fun home(h: Hand) {
        step = Step.Homing
        h.tell("paper", { ok -> if (step == Step.Homing) step = if (ok) Step.Lowering else Step.None }) { h.moon.paperStart() }
    }

    fun drags(h: Hand, onOffset: (Float) -> Unit) {
        h.tell("z", { ok -> if (ok) { step = Step.Done; onOffset(after) } }) { after = h.moon.paperDone(); if (heated) h.moon.heatersOff() }
    }

    /** Nothing is changed; the nozzle is lifted when it stands over the plate. */
    fun stop(h: Hand) {
        val was = step
        // what the printer is in the middle of can't be called back
        if (was == Step.Homing || h.pending != null) return
        step = Step.None
        if (was == Step.Heating || was == Step.Lowering) h.run("z") { if (was == Step.Lowering) h.moon.paperStop(); if (heated) h.moon.heatersOff() }
    }

    companion object { const val BED = 60; const val NOZZLE = 140 }
}

@Composable
private fun PaperCard(h: Hand, t: PaperTest, onOffset: (Float) -> Unit) {
    var step by rememberSaveable { mutableFloatStateOf(0.1f) }
    val st = h.st
    // a nozzle hot from a print has to cool down first, or it drips
    val warm = (st.nozzle?.now ?: 0f) in PaperTest.NOZZLE - 3f..PaperTest.NOZZLE + 10f && (st.bed?.now ?: 0f) >= PaperTest.BED - 2
    LaunchedEffect(t.step, warm, h.pending) { if (t.step == PaperTest.Step.Heating && warm && h.pending == null) t.home(h) }
    if (t.step == PaperTest.Step.Heating) Temperatures(st, false) {}
    Card {
        when (t.step) {
            PaperTest.Step.Heating -> {
                Text(if ((st.nozzle?.now ?: 0f) > PaperTest.NOZZLE + 10f) "Letting the nozzle cool down" else "Heating up", style = MaterialTheme.typography.titleMedium)
                Text("The printer homes by itself once nozzle and bed are at their temperature. Keep the app open, and have a sheet of ordinary paper ready.", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { t.stop(h) }, enabled = h.pending == null, modifier = Modifier.padding(top = 14.dp).fillMaxWidth().heightIn(min = 48.dp)) { Text("Stop and turn the heaters off") }
            }
            PaperTest.Step.Homing -> {
                Text("On its way to the middle of the plate", style = MaterialTheme.typography.titleMedium)
                Text("Keep your hands off the plate until the nozzle stands still, %.0f mm above it.".format(Printer.PAPER_START), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
            }
            PaperTest.Step.Lowering -> {
                val z = st.position?.get(2) ?: 0f
                Text("Lower the nozzle onto the paper", style = MaterialTheme.typography.titleMedium)
                Text("Slide the paper to and fro under the nozzle while you lower it. Stop when it drags a little but still moves.", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
                Text("%.2f mm".format(z), Modifier.padding(top = 14.dp).align(Alignment.CenterHorizontally), style = MaterialTheme.typography.displaySmall)
                Hint("over the printer's zero", Modifier.align(Alignment.CenterHorizontally))
                Steps(listOf(1f, 0.1f, 0.05f, 0.01f), step) { step = it }
                // a coarse step may not end near the bed, and no step far below it
                val down = z - step >= if (step >= 1f) 0.5f else LOWEST
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { h.run("move") { h.moon.move('z', step) } }, enabled = h.free && z < 20f, modifier = Modifier.weight(1f), contentPadding = PaddingValues(vertical = 16.dp)) { Icon(Icons.Outlined.KeyboardArrowUp, null); Spacer(Modifier.width(4.dp)); Text("Up") }
                    FilledTonalButton(onClick = { h.run("move") { h.moon.move('z', -step) } }, enabled = h.free && down, modifier = Modifier.weight(1f), contentPadding = PaddingValues(vertical = 16.dp)) { Icon(Icons.Outlined.KeyboardArrowDown, null); Spacer(Modifier.width(4.dp)); Text("Down") }
                }
                if (!down) Hint(if (step >= 1f) "This near to the bed, take a smaller step." else "This is far below where the bed should be. Stop here and look at what the printer homes against.", Modifier.padding(top = 8.dp), warn = true)
                Button(onClick = { t.drags(h, onOffset) }, enabled = h.free && z < 1f, modifier = Modifier.padding(top = 14.dp).fillMaxWidth(), contentPadding = PaddingValues(vertical = 14.dp)) { Text("The paper drags: set the offset") }
                TextButton(onClick = { t.stop(h) }, enabled = h.free, modifier = Modifier.padding(top = 4.dp).fillMaxWidth().heightIn(min = 48.dp)) { Text("Stop without changing it") }
            }
            PaperTest.Step.Done -> {
                Text("The Z offset is ${millimetres(t.after)}", style = MaterialTheme.typography.titleMedium)
                Text((if (abs(t.after - t.before) < 0.0005f) "The same as before. " else "Before, it was ${millimetres(t.before)}. ") + (if (t.heated) "The heaters are off again. " else "") + "Take the paper off the plate.", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { t.step = PaperTest.Step.None }, enabled = h.pending == null, modifier = Modifier.padding(top = 14.dp).fillMaxWidth(), contentPadding = PaddingValues(vertical = 14.dp)) { Text("Done") }
            }
            PaperTest.Step.None -> Unit
        }
    }
}

/** As far below the printer's zero as the paper test goes, mm. */
private const val LOWEST = -2f
