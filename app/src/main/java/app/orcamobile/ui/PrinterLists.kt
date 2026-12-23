package app.orcamobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.net.Macro
import app.orcamobile.net.MacroText
import app.orcamobile.net.PastPrint
import app.orcamobile.net.Printer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

// What a printer keeps lists of besides its files: the macros in its configuration, and the prints it has made.

/** A list the printer is asked for when the sheet opens: waiting, no answer and nothing there are said in its place. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> AskedSheet(title: String, printer: Printer, ask: () -> List<T>, count: (Int) -> String, nothing: String, onClose: () -> Unit, content: @Composable ColumnScope.(List<T>) -> Unit) {
    var list by remember { mutableStateOf<Result<List<T>>?>(null) }
    var again by remember { mutableIntStateOf(0) }
    LaunchedEffect(again) { list = withContext(Dispatchers.IO) { runCatching(ask) } }
    ModalBottomSheet(onDismissRequest = onClose, dragHandle = { SheetHandle() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxHeight(0.9f)) {
            val all = list?.getOrNull()
            SheetTitle(title, if (all == null) printer.address else count(all.size))
            when {
                list == null -> Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp); Spacer(Modifier.width(14.dp)); Text("Asking the printer")
                }
                all == null -> Column(Modifier.padding(horizontal = 20.dp)) {
                    Text(list?.exceptionOrNull()?.message ?: "The printer didn't answer")
                    FilledTonalButton(onClick = { list = null; again++ }, Modifier.padding(top = 12.dp)) { Text("Try again") }
                }
                all.isEmpty() -> Text(nothing, Modifier.padding(horizontal = 20.dp))
                else -> content(all)
            }
        }
    }
}

/** The macros of the printer's own configuration. One runs only after a second tap: what it does is known to the printer alone. */
@Composable
internal fun MacrosSheet(printer: Printer, printing: Boolean, onClose: () -> Unit, onRun: (Macro, Map<String, String>) -> Unit) {
    var q by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf<Macro?>(null) }
    // what the chosen one takes, where that is asked for one at a time
    var asking by remember { mutableStateOf(false) }
    var unread by remember { mutableStateOf(false) }
    LaunchedEffect(chosen?.path) {
        val m = chosen; unread = false
        if (m == null || !printer.explains) return@LaunchedEffect
        asking = true
        try { withContext(Dispatchers.IO) { runCatching { printer.explained(m) } }.onSuccess { if (chosen?.path == it.path) chosen = it }.onFailure { unread = true } } finally { asking = false }
    }
    AskedSheet("Macros", printer, { printer.macros().orEmpty() }, { if (it == 1) "1 macro" else "$it macros" }, "The printer's configuration has no macros to run by hand.", onClose) { all ->
        if (all.size > 8) SearchField(q, { q = it }, "Search macros")
        LazyColumn(Modifier.weight(1f)) {
            items(all.filter { it.name.contains(q.trim(), true) || it.about.contains(q.trim(), true) }, key = { it.path }) { m ->
                ListItem(
                    headlineContent = { Text(m.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = if (m.about.isEmpty()) null else ({ Text(m.about, maxLines = 3, overflow = TextOverflow.Ellipsis) }),
                    trailingContent = { Icon(Icons.Filled.PlayArrow, null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(onClickLabel = "Run") { chosen = m },
                )
            }
        }
    }
    chosen?.let { m ->
        val given = remember(m.path) { mutableStateMapOf<String, String>() }
        AlertDialog(
            onDismissRequest = { chosen = null },
            icon = { Icon(Icons.Filled.PlayArrow, null) },
            title = { Text("Run ${m.name}?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (m.about.isNotEmpty()) Text(m.about, fontWeight = FontWeight.SemiBold)
                    Text((if (printing) "A print is under way, and this may spoil it. " else "") + "The printer may heat up or move right away." +
                        (if (m.values.isEmpty()) "" else " What is left empty is up to the macro."), Modifier.padding(top = if (m.about.isEmpty()) 0.dp else 10.dp))
                    if (asking) Text("Reading which values it takes", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (unread) Text("The macro couldn't be read. If it takes values, it runs without them.", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    for (v in m.values) {
                        val text = given[v.name].orEmpty(); val bad = !MacroText.takes(text)
                        OutlinedTextField(text, { given[v.name] = it }, Modifier.fillMaxWidth().padding(top = 10.dp), label = { Text(v.name) }, singleLine = true, isError = bad,
                            supportingText = { Text(when {
                                bad -> "The printer can't take # ; * \" or \\ here"
                                !v.default.isNullOrEmpty() -> "Empty: ${v.default}"
                                v.reckoned -> "Empty: the macro works it out"
                                else -> "No default given"
                            }) },
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Next))
                    }
                }
            },
            confirmButton = { Button(onClick = { chosen = null; onRun(m, m.values.associate { it.name to given[it.name].orEmpty() }) }, enabled = !asking && given.values.all { MacroText.takes(it) }) { Text("Run") } },
            dismissButton = { TextButton(onClick = { chosen = null }) { Text("Cancel") } },
        )
    }
}

/** The prints the printer remembers, the latest first. */
@Composable
internal fun HistorySheet(printer: Printer, onClose: () -> Unit) {
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    AskedSheet("Print history", printer, { printer.history().orEmpty() }, { if (it == 1) "The last print" else "The last $it prints" }, "The printer remembers no prints yet.", onClose) { all ->
        LazyColumn(Modifier.weight(1f)) {
            items(all) { p -> PastRow(p, date) }
        }
    }
}

@Composable
private fun PastRow(p: PastPrint, date: DateFormat) {
    val colors = MaterialTheme.colorScheme
    val (word, icon, tint) = when (p.end) {
        PastPrint.End.Finished -> Triple("Finished", Icons.Outlined.CheckCircle, colors.primary)
        PastPrint.End.Cancelled -> Triple("Cancelled", Icons.Outlined.Cancel, colors.onSurfaceVariant)
        PastPrint.End.Failed -> Triple("Failed", Icons.Outlined.ErrorOutline, colors.error)
        PastPrint.End.Running -> Triple("Printing now", Icons.Filled.PlayArrow, colors.primary)
    }
    ListItem(
        leadingContent = { Icon(icon, null, tint = tint) },
        headlineContent = { Text(p.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(listOfNotNull(word, p.seconds.takeIf { it >= 60 }?.let { span(it) }, p.filamentMm?.takeIf { it >= 10 }?.let { "%.1f m of filament".format(it / 1000) }).joinToString(" · ") +
                (p.began.takeIf { it > 0 }?.let { "\n" + date.format(Date((it * 1000).toLong())) } ?: ""))
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}
