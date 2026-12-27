package app.orcamobile.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.orcamobile.AppState
import app.orcamobile.PrintWatch
import app.orcamobile.Sheet
import app.orcamobile.SpoolOffer
import app.orcamobile.SpoolPlan
import app.orcamobile.net.CameraTurn
import app.orcamobile.net.Can
import app.orcamobile.net.Eye
import app.orcamobile.net.FilamentBox
import app.orcamobile.net.Film
import app.orcamobile.net.Heat
import app.orcamobile.net.JobFile
import app.orcamobile.net.Printer
import app.orcamobile.net.PrinterStatus
import app.orcamobile.net.Side
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

/**
 * What the printer is doing, on a page of its own: the desktop's Device tab, cut down to what is looked at from a
 * phone. The job with its picture, how far it is and when it will be done, the temperatures, pause and cancel,
 * the camera, and the spools the printer holds. It asks the printer every two seconds while it is on screen and
 * not at all otherwise.
 */
@Composable
fun PrinterScreen(s: AppState) {
    BackHandler { s.closeDevice() }
    // the connection was taken away from here
    LaunchedEffect(s.pageHost.configured) { if (!s.pageHost.configured) s.closeDevice() }
    val moon = remember(s.pageHost) { Printer.of(s.pageHost) }
    var answer by remember(moon) { mutableStateOf<Result<PrinterStatus>?>(null) }
    var file by remember(moon) { mutableStateOf<JobFile?>(null) }
    var box by remember(moon) { mutableStateOf<FilamentBox?>(null) }
    var eyes by remember(moon) { mutableStateOf(emptyList<Eye>()) }
    var eyesAsked by remember(moon) { mutableIntStateOf(0) }
    var boxAsked by remember(moon) { mutableIntStateOf(0) }
    // goes up when a command was given, so the page asks again at once instead of at its next turn
    var kick by remember(moon) { mutableIntStateOf(0) }
    var pending by remember(moon) { mutableStateOf<String?>(null) }
    // the name the printer gave last, kept while it doesn't answer
    var name by remember(moon) { mutableStateOf("") }
    var confirmCancel by remember { mutableStateOf(false) }
    // why the printer can't go on with the paused print, once it was asked to
    var noResume by remember(moon) { mutableStateOf<String?>(null) }
    var heating by remember { mutableStateOf<HeatSpot?>(null) }
    var files by remember { mutableStateOf(false) }
    var macros by remember { mutableStateOf(false) }
    var past by remember { mutableStateOf(false) }
    var console by remember { mutableStateOf(false) }
    var bench by rememberSaveable { mutableStateOf(false) }
    var shelf by remember(moon) { mutableStateOf<Shelf?>(null) }
    var shelfAsked by remember(moon) { mutableIntStateOf(0) }
    var choosing by remember { mutableStateOf(false) }
    val context = LocalContext.current
    // whether prints are followed in the notifications (see PrintWatch, PrintLive)
    var told by remember { mutableStateOf(PrintWatch.wanted(context)) }
    var allowed by remember { mutableIntStateOf(0) }
    val mayNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) allowed++ else { told = false; PrintWatch.want(context, false); s.toast = "Notifications are off for this app. They can be allowed in Android's settings." }
    }
    fun tellMe(on: Boolean) {
        told = on; PrintWatch.want(context, on)
        if (on && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            mayNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current

    LaunchedEffect(moon, kick) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var tries = 0
            while (true) {
                val r = withContext(Dispatchers.IO) { runCatching { moon.status() } }
                answer = r
                r.getOrNull()?.name?.takeIf { it.isNotEmpty() }?.let { name = it }
                val job = r.getOrNull()?.takeIf { it.ready }?.file.orEmpty()
                if (job.isEmpty()) { if (r.isSuccess) file = null }
                else if (file?.name != job || (file?.picture == null && tries < 6)) {
                    // a file that has just arrived is read by the printer a moment later: its picture is asked for a few times
                    tries = if (file?.name != job) 0 else tries + 1
                    file = withContext(Dispatchers.IO) { moon.file(job) } ?: JobFile(job, null, null, null)
                }
                delay(if (r.isSuccess) 2000 else 4000)
            }
        }
    }
    val st = answer?.getOrNull()
    val ready = st?.ready == true
    // a print started from anywhere is watched once it has been seen here
    val watched = st?.takeIf { it.active }?.file.orEmpty()
    LaunchedEffect(watched, told, allowed) { if (told && watched.isNotEmpty()) PrintWatch.begin(context.applicationContext, s.pageHost, watched) }
    LaunchedEffect(moon, ready, boxAsked) {
        if (!ready) return@LaunchedEffect
        while (true) {
            val now = withContext(Dispatchers.IO) { runCatching { moon.filaments() }.getOrNull() }
            // one that says what is in the nozzle is asked again and again: that changes
            if (now != null || box?.feeding == null) box = now
            if (box?.feeding == null) break
            delay(2500)
        }
    }
    // Spoolman doesn't need the printer to be ready either; what is left on the spool is asked again when a print begins or ends
    LaunchedEffect(moon, st != null, watched, shelfAsked) {
        if (st != null) withContext(Dispatchers.IO) { runCatching { Shelf.of(moon) } }.onSuccess { shelf = it }
    }
    // the camera doesn't need the printer to be ready: it is there to look at one that has stopped, too
    val answered = st != null
    LaunchedEffect(moon, answered, eyesAsked) {
        if (answered) withContext(Dispatchers.IO) { runCatching { moon.cameras() } }.onSuccess { new ->
            // those that are as they were stay the same ones: their picture goes on
            if (new.map { it.id } != eyes.map { it.id }) eyes = new
        }
    }
    fun command(word: String, done: (Boolean) -> Unit = {}, run: () -> Unit) {
        pending = word
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching(run) }
            r.exceptionOrNull()?.let { s.toast = it.message ?: "The printer didn't take that" }
            if (r.isSuccess && (word == "cancel" || word == "stop")) PrintWatch.forget(context.applicationContext)
            pending = null; kick++; done(r.isSuccess)
        }
    }

    /** Asks the printer first whether it can go on from where its head stands; what it can't do is explained instead of tried. */
    fun resume() {
        pending = "resume"
        scope.launch {
            val why = withContext(Dispatchers.IO) { runCatching { moon.cantResume() }.getOrNull() }
            if (why != null) { pending = null; noResume = why } else command("resume") { moon.resume() }
        }
    }

    /** A macro can take many minutes: the rest of the page stays usable meanwhile, and only its failing is told. */
    fun letRun(name: String, run: () -> Unit) {
        s.toast = "$name was sent to the printer"
        scope.launch {
            withContext(Dispatchers.IO) { runCatching(run) }.exceptionOrNull()?.let { s.toast = it.message ?: "The printer didn't take that" }
            kick++
        }
    }

    // by hand only what isn't at a job: once a print begins, or the printer stops, its own page says more
    LaunchedEffect(st?.active, st?.ready) { if (st != null && (st.active || !st.ready)) bench = false }
    if (bench && st != null) {
        ControlPage(moon, name, st, pending, kick, { s.toast = it }, onBack = { bench = false }) { word, done, run -> command(word, done, run) }
        return
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).windowInsetsPadding(WindowInsets.statusBars).clearOfSides()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { s.closeDevice() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Column(Modifier.weight(1f)) {
                Text(name.ifEmpty { "Printer" }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(moon.address, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { s.sheet = Sheet.Connection }) { Icon(Icons.Outlined.Settings, "Connection settings") }
        }
        val job: @Composable () -> Unit = {
            Card {
                when {
                    answer == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                        Spacer(Modifier.width(14.dp))
                        Text("Asking ${moon.address} what it is doing", style = MaterialTheme.typography.bodyMedium)
                    }
                    st == null -> Trouble(Icons.Outlined.CloudOff, "No answer from the printer", answer?.exceptionOrNull()?.message ?: "${moon.address} didn't answer.",
                        "This page keeps asking, and shows the printer as soon as it is back.")
                    !st.ready -> {
                        val why = st.stopped
                        Trouble(if (st.health == "startup") Icons.Outlined.HourglassEmpty else Icons.Outlined.ErrorOutline, why?.title ?: "The printer isn't ready", reflow(st.healthMessage), why?.after.orEmpty())
                        why?.fix?.let { fix ->
                            FilledTonalButton(onClick = { command("restart") { moon.recover() } }, enabled = pending == null,
                                modifier = Modifier.padding(top = 12.dp).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
                                Icon(Icons.Outlined.RestartAlt, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(if (pending == "restart") why.fixing else fix)
                            }
                        }
                    }
                    else -> JobCard(st, file, pending,
                        onPause = { command("pause") { moon.pause() } },
                        onResume = { resume() },
                        onCancel = { confirmCancel = true },
                        told = told, onTell = { on -> tellMe(on) })
                }
            }
        }
        val controls: @Composable () -> Unit = {
            if (st != null && st.ready) {
                Temperatures(st, Can.Heat in moon.can) { heating = it }
                if (!st.active && Can.Move in moon.can) ListRow("Control the printer", controlWords(moon), Icons.Outlined.OpenWith) { bench = true }
                else if (moon.can.any { it != Can.Heat && it != Can.Macros && it != Can.History && it != Can.Console } || st.light != null) ControlsCard(st, moon, pending) { word, run -> command(word, run = run) }
            }
            if (st != null) ListRow("Files on the printer", "Print one again, or make room", Icons.Outlined.Folder) { files = true }
            if (st?.ready == true && Can.Macros in moon.can) ListRow("Macros", "Run one by hand", Icons.Outlined.Bolt) { macros = true }
            if (st != null && Can.Console in moon.can) ListRow("Console", "Send G-code, read the answers", Icons.Outlined.Terminal) { console = true }
            if (st != null && Can.History in moon.can) ListRow("Print history", "How past prints ended", Icons.Outlined.History) { past = true }
        }
        val around: @Composable () -> Unit = {
            if (eyes.isNotEmpty()) CameraCard(eyes, moon.address) { eyesAsked++ }
            box?.let { b -> SpoolsCard(s, b, if (st?.ready == true && !st.active && pending == null) ({ place, side -> command("feed") { if (place == null) moon.unloadFilament(side) else moon.loadFilament(place, side) }; boxAsked++ }) else null) { boxAsked++ } }
            shelf?.let { ShelfCard(s, it, busy = pending != null, alone = box == null, onChoose = { choosing = true }) { shelfAsked++ } }
        }
        val page: @Composable () -> Unit = {
            val ctx = LocalContext.current
            moon.webPage?.let { page -> ListRow("The printer's own web page", page, Icons.AutoMirrored.Outlined.OpenInNew) {
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page))) }.onFailure { s.toast = "No app here opens web pages" }
            } }
        }
        val space = Arrangement.spacedBy(12.dp)
        val column = Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(top = 4.dp, bottom = 24.dp)
        // on its side a phone shows the job and the camera at the left, what can be done at the right
        if (sideways() && st != null) Row(Modifier.weight(1f).padding(horizontal = 16.dp), horizontalArrangement = space) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).then(column), verticalArrangement = space) { job(); around() }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).then(column), verticalArrangement = space) { controls(); page() }
        }
        else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).then(column), verticalArrangement = space) { job(); controls(); around(); page() }
    }
    val target = heating
    if (target != null && st != null && st.ready) HeatDialog(target, st, moon, onClose = { heating = null }) { degrees ->
        heating = null
        command("heat") { when (target) { HeatSpot.Nozzle -> moon.setNozzle(degrees); HeatSpot.Bed -> moon.setBed(degrees); HeatSpot.Chamber -> moon.setChamber(degrees) } }
    }
    if (files) RemoteFilesSheet(moon, busy = st?.active == true, ready = st?.ready == true, onClose = { files = false }) { f ->
        files = false
        command("start") { moon.start(f.path); PrintWatch.begin(context.applicationContext, s.pageHost, f.name, fresh = true) }
    }
    if (macros) MacrosSheet(moon, printing = st?.active == true, onClose = { macros = false }) { m, values -> macros = false; letRun(m.name) { moon.run(m, values) } }
    if (past) HistorySheet(moon) { past = false }
    if (console) ConsoleSheet(moon, printing = st?.active == true) { console = false; kick++ }
    if (choosing) shelf?.let { sh -> ShelfSheet(sh, onClose = { choosing = false }) { id ->
        choosing = false
        if (id != sh.state.active) command("spool") { try { moon.useSpool(id) } finally { shelfAsked++ } }
    } }
    noResume?.let { why ->
        AlertDialog(
            onDismissRequest = { noResume = null },
            icon = { Icon(Icons.Outlined.WarningAmber, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("This print can't be resumed") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(why)
                    Text("Resume on the printer's own screen may make the same move. Cancel the print, put right what paused it and start it again.")
                }
            },
            confirmButton = { Button(onClick = { noResume = null; command("cancel") { moon.cancel() } }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)) { Text("Cancel the print") } },
            dismissButton = { TextButton(onClick = { noResume = null }) { Text("Not now") } },
        )
    }
    if (confirmCancel) AlertDialog(
        onDismissRequest = { confirmCancel = false },
        icon = { Icon(Icons.Outlined.Cancel, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text("Cancel this print?") },
        text = { Text("The printer stops and the job is over: it can't be picked up where it was. What has been printed stays on the bed.") },
        confirmButton = { Button(onClick = { confirmCancel = false; command("cancel") { moon.cancel() } }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)) { Text("Cancel the print") } },
        dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("Keep printing") } },
    )
}

@Composable
internal fun Card(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), content = content)
    }
}

@Composable
private fun Trouble(icon: ImageVector, title: String, detail: String, after: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.error)
        Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
    }
    if (detail.isNotBlank()) Text(detail, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyMedium)
    Text(after, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * Klipper breaks its messages into short lines for a terminal. Here the first line (what happened) stays on its own and the
 * lines after it run on until a sentence ends, so the text fills the card instead of breaking mid-sentence.
 */
internal fun reflow(message: String): String {
    val lines = message.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val out = StringBuilder()
    lines.forEachIndexed { i, line ->
        if (i > 0) out.append(if (i == 1 || lines[i - 1].last() in ".!?:") '\n' else ' ')
        out.append(line)
    }
    return out.toString()
}

internal fun span(seconds: Double): String = PrintWatch.span(seconds)

internal fun remaining(st: PrinterStatus, file: JobFile?): Double? = PrintWatch.remaining(st, file?.estimate)

@Composable
private fun JobCard(st: PrinterStatus, file: JobFile?, pending: String?, onPause: () -> Unit, onResume: () -> Unit, onCancel: () -> Unit, told: Boolean, onTell: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val (word, tint) = when (st.job) {
        "printing" -> "Printing" to colors.primary
        "paused" -> "Paused" to colors.tertiary
        "complete" -> "Finished" to colors.primary
        "cancelled" -> "Cancelled" to colors.onSurface
        "ended" -> "Print over" to colors.onSurface
        "error" -> "Stopped by an error" to colors.error
        else -> "Ready" to colors.onSurface
    }
    val shown = st.file.isNotEmpty() && st.job != "standby"
    val picture = remember(file?.picture) { file?.picture?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(88.dp).clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainerHighest), contentAlignment = Alignment.Center) {
            if (shown && picture != null) Image(picture, "Picture of the print", Modifier.fillMaxSize().padding(4.dp), contentScale = ContentScale.Fit)
            else Icon(if (shown) Icons.Outlined.ViewInAr else Icons.Outlined.Print, null, Modifier.size(36.dp), tint = colors.onSurfaceVariant)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(word, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, color = tint)
            if (shown) Text(st.file.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            else Text("Nothing is printing.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
    if (!shown) {
        if (st.jobMessage.isNotEmpty()) Text(st.jobMessage, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium)
        Text("A plate sent from here with Print shows on this page while it prints.", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        return
    }
    val progress = if (st.job == "complete") 1f else st.progress
    if (progress != null && (st.active || st.job == "complete")) {
        Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp)).semantics { contentDescription = "How far the print is" })
            Spacer(Modifier.width(12.dp))
            Text("${(progress * 100).toInt()} %", style = MaterialTheme.typography.titleMedium)
        }
    }
    val lines = buildList {
        val layers = st.layers ?: file?.layers
        when (st.job) {
            "printing", "paused" -> {
                if (st.layer != null && layers != null) add("Layer ${st.layer.coerceAtMost(layers)} of $layers")
                val left = remaining(st, file)
                if (left != null) add(
                    if (st.printing) "About ${span(left)} left, done around ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(System.currentTimeMillis() + (left * 1000).toLong()))}"
                    else "About ${span(left)} of printing left"
                )
                if (st.printSeconds >= 60) add("Printing for ${span(st.printSeconds)}")
            }
            "complete" -> listOfNotNull((st.totalSeconds.takeIf { it > 0 } ?: st.printSeconds).takeIf { it > 0 }?.let { "Took ${span(it)}" }, layers?.let { "$it layers" }).joinToString(" · ").let { if (it.isNotEmpty()) add(it) }
            "ended" -> add("The printer doesn't say whether it was finished or stopped.")
            "cancelled" -> if (st.printSeconds >= 60) add("Stopped after ${span(st.printSeconds)}")
        }
        if (st.jobMessage.isNotEmpty()) add(st.jobMessage)
    }
    if (lines.isNotEmpty()) Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (l in lines) Text(l, style = MaterialTheme.typography.bodyMedium, color = if (st.job == "error") colors.error else colors.onSurface)
    }
    if (!st.active) Complaints(st)
    if (st.active) {
        val more = buildList {
            st.fan?.let { add("Fan ${(it * 100).roundToInt()} %") }
            st.speed?.takeIf { kotlin.math.abs(it - 1f) > 0.005f }?.let { add("Speed ${(it * 100).roundToInt()} %") }
        }
        if (more.isNotEmpty()) Text(more.joinToString(" · "), Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Complaints(st)
        Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val idle = pending == null
            if (st.paused) Button(onClick = onResume, enabled = idle, modifier = Modifier.weight(1.3f), contentPadding = PaddingValues(vertical = 14.dp)) {
                Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text(if (pending == "resume") "Resuming…" else "Resume", fontWeight = FontWeight.SemiBold)
            } else FilledTonalButton(onClick = onPause, enabled = idle, modifier = Modifier.weight(1.3f), contentPadding = PaddingValues(vertical = 14.dp)) {
                Icon(Icons.Filled.Pause, null); Spacer(Modifier.width(6.dp)); Text(if (pending == "pause") "Pausing…" else "Pause", fontWeight = FontWeight.SemiBold)
            }
            OutlinedButton(onClick = onCancel, enabled = idle, modifier = Modifier.weight(1f), contentPadding = PaddingValues(vertical = 14.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error)) {
                Text(if (pending == "cancel") "Cancelling…" else "Cancel")
            }
        }
        Row(Modifier.padding(top = 8.dp).fillMaxWidth().clip(RoundedCornerShape(4.dp)).toggleable(told, role = Role.Switch, onValueChange = onTell).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Follow it in the notifications", style = MaterialTheme.typography.bodyMedium)
                Text("How far it is, and when it ends, pauses or fails. Also with the app closed, on this Wi-Fi.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            Spacer(Modifier.width(12.dp))
            Switch(told, null)
        }
    }
}

/**
 * What the printer complained of since the job began. A pause the printer made by itself has a reason, and it is on
 * the printer's console, not in the job's own note: shown right above what can be done about the print.
 */
@Composable
private fun Complaints(st: PrinterStatus) {
    if (st.complaints.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(top = 12.dp)) {
        val tint = if (st.job == "error") colors.error else colors.tertiary
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.WarningAmber, null, Modifier.size(20.dp), tint = tint)
            Spacer(Modifier.width(8.dp))
            Text(if (st.complaints.size == 1) "The printer says" else "The printer said, the latest last", style = MaterialTheme.typography.titleSmall, color = tint)
        }
        val clock = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
        for (c in st.complaints) Row(Modifier.padding(top = 6.dp)) {
            if (c.time > 0) Text(clock.format(Date((c.time * 1000).toLong())), Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Text(c.text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun Temperatures(st: PrinterStatus, settable: Boolean, onSet: (HeatSpot) -> Unit) {
    val heats = listOfNotNull(st.nozzle?.let { HeatSpot.Nozzle to it }, st.bed?.let { HeatSpot.Bed to it }, st.chamber?.let { HeatSpot.Chamber to it })
    if (heats.isEmpty()) return
    Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        for ((spot, heat) in heats) {
            // a chamber's fan has a target too, but it cools: only what heats is set from here
            val canSet = settable && if (spot == HeatSpot.Chamber) st.chamberHeats else true
            HeatTile(spot.label, heat, Modifier.weight(1f).fillMaxHeight(), if (canSet) ({ onSet(spot) }) else null)
        }
    }
}

@Composable
private fun HeatTile(label: String, heat: Heat, modifier: Modifier, onSet: (() -> Unit)?) {
    Surface(modifier.clip(RoundedCornerShape(16.dp)).then(if (onSet != null) Modifier.clickable(onClickLabel = "Set the temperature", role = Role.Button, onClick = onSet) else Modifier), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Thermostat, null, Modifier.size(14.dp), tint = if (heat.heating) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(4.dp))
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (onSet != null) Icon(Icons.Outlined.Edit, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("%.0f °C".format(heat.now), style = MaterialTheme.typography.titleMedium, maxLines = 1)
            val target = heat.target
            Text(if (target == null) "" else if (target > 0f) "set to %.0f °C".format(target) else "off", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

/** The camera, live where it can be (else a picture every second and a half), for as long as it is asked for and the page is on screen. */
@Composable
private fun CameraCard(eyes: List<Eye>, printer: String, onAskAgain: () -> Unit) {
    var on by rememberSaveable { mutableStateOf(false) }
    // the one looked at last on this printer, by its place among those of the same name
    val kept = LocalContext.current.getSharedPreferences("cameras", Context.MODE_PRIVATE)
    var chosen by remember(printer) { mutableStateOf(kept.getString(printer, null)) }
    fun mark(i: Int) = eyes[i].name + "#" + eyes.take(i).count { it.name == eyes[i].name }
    val at = eyes.indices.firstOrNull { mark(it) == chosen } ?: 0
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Videocam, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(if (eyes.size > 1) "Cameras" else "Camera", style = MaterialTheme.typography.titleSmall)
                if (eyes.size > 1 && !on) Text(eyes.indices.joinToString(" · ") { eyeName(eyes, it) }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // how they are set up may have been changed since the page was opened
            Switch(on, { on = it; if (it) onAskAgain() }, Modifier.semantics { contentDescription = "Show the camera" })
        }
        if (on) {
            if (eyes.size > 1) FlowRow(Modifier.padding(top = 4.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (i in eyes.indices) FilterChip(i == at, { chosen = mark(i); kept.edit().putString(printer, mark(i)).apply() }, label = { Text(eyeName(eyes, i), maxLines = 1, overflow = TextOverflow.Ellipsis) })
            }
            key(eyes[at]) { Picture(eyes[at], if (eyes.size > 1) eyeName(eyes, at) else "The printer's camera") }
        }
    }
}

private fun eyeName(eyes: List<Eye>, i: Int): String = eyes[i].name.trim().ifEmpty { if (eyes.size == 1) "Camera" else "Camera ${i + 1}" }

/** What [eye] sees, for as long as this is on screen. [called]: what it is for those who can't see it. */
@Composable
private fun Picture(eye: Eye, called: String) {
    var frame by remember(eye) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(eye) { mutableStateOf(false) }
    var live by remember(eye) { mutableStateOf(true) }
    var lastWide by remember(eye) { mutableFloatStateOf(16f / 9) }
    // pictures that didn't come in a row: after a few, the one on screen is old and is shown as such
    var missed by remember(eye) { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    // video for a browser's engine: null until the printer was asked, and given up for plain pictures when it doesn't come
    var film by remember(eye) { mutableStateOf<Film?>(null) }
    var asked by remember(eye) { mutableStateOf(false) }
    var news by remember(eye) { mutableStateOf<FilmNews?>(null) }
    var seen by remember { mutableStateOf(true) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { seen = true; try { awaitCancellation() } finally { seen = false } }
    }
    LaunchedEffect(eye) {
        film = withContext(Dispatchers.IO) { runCatching { eye.film() }.getOrNull() }; asked = true
    }
    val plain = asked && (film == null || news == FilmNews.Failed)
    if (plain) LaunchedEffect(eye) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val picture = withContext(Dispatchers.IO) { eye.snapshot()?.let { decodeFrame(it, eye.turn) } }
                if (picture != null && live) {
                    frame = picture; failed = false; missed = 0
                    // moving pictures for as long as the camera sends them; one that only gives single ones is asked for those from then on
                    val job = coroutineContext[Job]
                    var last = 0L
                    val streamed = withContext(Dispatchers.IO) {
                        eye.stream { bytes ->
                            val now = System.currentTimeMillis()
                            // more than ten pictures a second only warm the phone
                            if (now - last >= 100) decodeFrame(bytes, eye.turn)?.let { last = now; frame = it }
                            job?.isActive != false
                        }
                    }
                    if (!streamed) live = false
                    continue
                }
                if (picture != null) { frame = picture; failed = false; missed = 0 } else { missed++; if (frame == null) failed = true }
                delay(1500)
            }
        }
    }
    Column {
        val picture = frame
        val old = missed >= 3
        val now = film
        if (now != null && news != FilmNews.Failed) {
            val wide = (news as? FilmNews.Playing)?.wide ?: lastWide
            if (news is FilmNews.Playing) lastWide = wide
            if (seen) FilmView(now, eye.turn, Modifier.padding(top = 10.dp).fillMaxWidth().aspectRatio(wide).clip(RoundedCornerShape(12.dp)).semantics { contentDescription = called }) { news = it }
            if (news !is FilmNews.Playing) Text(if (news == null) "Waiting for the first picture" else "The camera stopped answering. Trying to reach it again.", Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = if (news == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
            return@Column
        }
        if (picture != null) {
            Image(picture, called, Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).alpha(if (old) 0.45f else 1f), contentScale = ContentScale.FillWidth)
            if (old) Text("The camera stopped answering. This is the last picture it sent.", Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        else Text(if (failed) "No picture came from the camera." else "Waiting for the first picture", Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A camera frame no wider than a phone needs it, turned the way the camera is mounted. */
private fun decodeFrame(bytes: ByteArray, turn: CameraTurn): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= 960) sample *= 2
    val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    if (turn.none) return b.asImageBitmap()
    val m = Matrix().apply { postRotate(turn.degrees.toFloat()); postScale(if (turn.mirrored) -1f else 1f, if (turn.upsideDown) -1f else 1f) }
    Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true).asImageBitmap()
}.getOrNull()

@Composable
private fun SpoolsCard(s: AppState, box: FilamentBox, onFeed: ((Int?, Int?) -> Unit)?, onAskAgain: () -> Unit) {
    val feeding = box.feeding
    val mayFeed = feeding != null && !feeding.busy && onFeed != null
    // the place that was tapped; -1: what came from the holder
    var asked by remember { mutableStateOf<Int?>(null) }
    asked?.let { place ->
        val held = if (place < 0) feeding?.held?.firstOrNull { it.other } else feeding?.holding(place)
        val out = held != null
        val either = !out && feeding?.two == true && box.side(place) == Side.EITHER
        val into = if (out) held else if (either) null else feeding?.of(box.side(place))
        val it = if (place < 0) "what is in the nozzle" else "${box.label(place)} · ${box.at(place)?.material.orEmpty()}"
        AlertDialog(
            onDismissRequest = { asked = null },
            title = { Text(if (out) "Unload $it?" else "Load $it?") },
            text = {
                Text("The printer does this now: stay near it. ${if (feeding?.two == true && into != null) into.nozzle.replaceFirstChar { it.uppercase() } else "The nozzle"} heats up, " + (if (out) "and the filament is cut and pulled back." else
                    (into?.place?.let { "${box.label(it)} is cut and pulled back, " } ?: if (into?.other == true) "the filament from the holder has to be pulled out, " else if (either) "what is in it is cut and pulled back, " else "") + "and ${box.label(place)} is fed in.") + " It takes a minute or two." +
                    if (either) " This box can feed both nozzles: choose one." else "")
            },
            confirmButton = {
                if (either) Row { for (side in listOf(Side.LEFT, Side.RIGHT)) TextButton(enabled = mayFeed, onClick = { asked = null; onFeed?.invoke(place, side) }) { Text(if (side == Side.LEFT) "Left" else "Right") } }
                else TextButton(enabled = mayFeed, onClick = { asked = null; onFeed?.invoke(if (out) null else place, into?.side) }) { Text(if (out) "Unload" else "Load") }
            },
            dismissButton = { TextButton(onClick = { asked = null }) { Text("Cancel") } },
        )
    }
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Filaments in the printer", style = MaterialTheme.typography.titleSmall)
                val loaded = box.spools.count { !it.unsure }; val unsure = box.spools.size - loaded
                Text("${box.kind} · " + (if (loaded == 0 && unsure == 0) "nothing loaded" else if (loaded == 1) "1 spool" else "$loaded spools") +
                    (if (unsure == 1) ", 1 place not known" else if (unsure > 1) ", $unsure places not known" else ""),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onAskAgain) { Icon(Icons.Outlined.Refresh, "Ask the printer again") }
        }
        // four to a row, as a filament box holds them, so every place shows at any width without scrolling sideways
        Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (first in 0 until box.places step 4) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (place in first until first + 4) {
                    if (place >= box.places) { Spacer(Modifier.weight(1f)); continue }
                    val spool = box.at(place)
                    val inUse = feeding?.holding(place) != null
                    val side = box.side(place)
                    // the holder's place comes after the box's: what is on it is put in by hand
                    // a place the printer can't name isn't loaded from here: its own screen is where that is put right
                    val feeds = mayFeed && spool != null && (inUse || !spool.unsure && place in box.fed && (feeding?.two != true || side != null))
                    Surface(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).then(if (feeds) Modifier.clickable(onClickLabel = if (inUse) "Unload it" else "Load it", role = Role.Button) { asked = place } else Modifier),
                        shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, border = if (inUse) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null) {
                        Column(Modifier.padding(horizontal = 4.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            SpoolDot(spool?.color, loaded = spool != null, size = 26.dp, unsure = spool?.unsure == true)
                            Text(box.label(place), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (spool?.unsure == true) "not known" else spool?.material?.ifEmpty { "loaded" } ?: "empty", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (side != null) Text(if (side == Side.EITHER) "both nozzles" else Side.name(side), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        if (feeding != null) Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (feeding.busy) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)) }
            Text(when {
                feeding.busy -> "The printer is changing its filament."
                feeding.two -> feeding.held.joinToString(" ") { h ->
                    "${Side.name(h.side).replaceFirstChar { it.uppercase() }} nozzle: " + (if (h.place != null) box.label(h.place) else if (h.other) "from the holder" else "empty") + "."
                } + if (mayFeed && box.spools.isNotEmpty()) " Tap a place to load or unload it." else ""
                feeding.held[0].place != null -> "${box.label(feeding.held[0].place!!)} is in the nozzle." + if (mayFeed) " Tap it to unload it, or another to load that." else ""
                feeding.held[0].other -> "The filament in the nozzle came from the holder."
                else -> "Nothing is in the nozzle." + if (mayFeed && box.spools.isNotEmpty()) " Tap a place to load it." else ""
            }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // with two holders the printer isn't told which of them is meant: that is for its own screen
            if (!feeding.two && feeding.held[0].other && mayFeed) TextButton(onClick = { asked = -1 }) { Text("Unload") }
        }
        if (box.spools.any { !it.unsure }) {
            FilledTonalButton(onClick = { s.offerSpools(box) }, enabled = !s.spoolAsking, modifier = Modifier.padding(top = 12.dp).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
                Icon(Icons.Outlined.Sync, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Use them on the plate")
            }
            Text("Each place becomes the plate's filament of the same number, with a preset for its material and the spool's colour.",
                Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A spool's colour as the printer reports it; a ring for a place with nothing in it, a grey dot for a colour it doesn't say, a question mark for a place it can't name ([unsure]). */
@Composable
internal fun SpoolDot(color: Int?, loaded: Boolean, size: androidx.compose.ui.unit.Dp = 24.dp, unsure: Boolean = false) {
    val outline = MaterialTheme.colorScheme.outline
    val filled = loaded && !unsure
    Box(
        Modifier.size(size).clip(CircleShape)
            .background(if (!filled) Color.Transparent else if (color != null) Color(color) else MaterialTheme.colorScheme.surfaceVariant)
            .border(if (filled) 1.dp else 1.5.dp, outline, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        // a place the printer can't name: neither a spool's colour nor an empty ring would be true
        if (unsure) Icon(Icons.Outlined.QuestionMark, null, Modifier.size(size * 0.56f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** What taking the printer's spools comes to, slot by slot, before anything changes. */
@Composable
fun SpoolsDialog(s: AppState, offer: SpoolOffer) {
    val box = offer.box
    val top = offer.plan.filter { it.spool?.unsure == false }.maxOfOrNull { it.place } ?: -1
    AlertDialog(
        onDismissRequest = { s.spoolOffer = null },
        icon = { Icon(Icons.Outlined.Sync, null) },
        title = { Text(if (box.kind == FilamentBox.SPOOLMAN) "Use this spool on the plate?" else "Use the printer's filaments?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (box.kind == FilamentBox.SPOOLMAN) Text("The spool in use becomes the plate's first filament.")
                else Text("${box.kind}. Each place becomes the plate's filament of the same number, so a model prints from the spool it was given.")
                for (p in offer.plan) {
                    if (p.place > top && p.place >= s.slots.size) continue   // nothing there and no slot to speak of
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SpoolDot(p.spool?.color, loaded = p.spool != null, size = 28.dp, unsure = p.spool?.unsure == true)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("${box.label(p.place)} · ${if (p.spool?.unsure == true) "not known" else p.spool?.material ?: "empty"}", style = MaterialTheme.typography.titleSmall)
                            Text(spoolWords(s, p, top), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (s.slots.size > box.places) Text(if (box.kind == FilamentBox.SPOOLMAN) "The plate's other filaments stay as they are." else
                    (if (s.slots.size == box.places + 1) "Filament ${s.slots.size} has" else "Filaments ${box.places + 1} to ${s.slots.size} have") + " no place in the printer and stay as they are.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { Button(onClick = { s.spoolOffer = null; s.useSpools(offer) }) { Text(if (box.kind == FilamentBox.SPOOLMAN) "Use it" else "Use them") } },
        dismissButton = { TextButton(onClick = { s.spoolOffer = null }) { Text("Cancel") } },
    )
}

private fun spoolWords(s: AppState, p: SpoolPlan, top: Int): String {
    val n = p.place + 1
    val exists = p.place < s.slots.size
    val mine = s.slots.getOrNull(p.place)?.preset.orEmpty()
    return when {
        p.spool == null -> if (exists) "Filament $n stays as it is." else "Filament $n is added so that the numbers stay in step."
        p.spool.unsure -> if (exists) "The printer can't say what is there: filament $n stays as it is." else "The printer can't say what is there: filament $n is added so that the numbers stay in step."
        p.kind == "kept" -> "Filament $n keeps ${AppState.shortName(mine)} and takes the spool's colour."
        p.kind == "picked" && exists -> "Filament $n: ${AppState.shortName(p.preset)} in place of ${AppState.shortName(mine)}" +
            (if (s.slots[p.place].overrides.isNotEmpty()) ", whose edited settings go with it." else ".")
        p.kind == "picked" -> "Filament $n is added: ${AppState.shortName(p.preset)}."
        exists -> "No preset for ${p.spool.material} suits this printer: filament $n keeps ${AppState.shortName(mine)} and takes the colour."
        else -> "No preset for ${p.spool.material} suits this printer: filament $n is added with the first filament's."
    }
}
