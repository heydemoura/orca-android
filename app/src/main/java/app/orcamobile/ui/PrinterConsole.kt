package app.orcamobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.net.ConsoleLine
import app.orcamobile.net.PrintHostException
import app.orcamobile.net.Printer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The printer's console: what was sent to it and what it said, the latest at the bottom, and a line to type G-code in.
 * The printer's own commands are offered while one is typed. It is asked for news every second and a half while open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConsoleSheet(printer: Printer, printing: Boolean, onClose: () -> Unit) {
    var lines by remember { mutableStateOf<List<ConsoleLine>?>(null) }
    var known by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var typed by remember { mutableStateOf(TextFieldValue("")) }
    var asked by remember { mutableStateOf<String?>(null) }   // waits for a yes before it is sent
    var trouble by remember { mutableStateOf<String?>(null) }
    var silent by remember { mutableStateOf<String?>(null) }
    var waiting by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { known = withContext(Dispatchers.IO) { runCatching { printer.commands() }.getOrDefault(emptyMap()) } }
    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) { runCatching { printer.console() } }.onSuccess { lines = it; silent = null }.onFailure { silent = it.message ?: "The printer didn't answer" }
            delay(1500)
        }
    }
    fun send(line: String) {
        trouble = null; waiting++
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { printer.send(line) } }
            waiting--
            // what the printer itself has against a command is in its console already
            r.exceptionOrNull()?.let { if ((it as? PrintHostException)?.code != 400) trouble = it.message ?: "The printer didn't take that" }
            withContext(Dispatchers.IO) { runCatching { printer.console() } }.onSuccess { lines = it }
        }
    }
    fun enter() {
        val line = typed.text.trim()
        if (line.isEmpty()) return
        if (printing || line.equals("M112", true)) asked = line else { typed = TextFieldValue(""); send(line) }
    }
    fun type(text: String) { typed = TextFieldValue(text, TextRange(text.length)) }

    ModalBottomSheet(onDismissRequest = onClose, dragHandle = { SheetHandle() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxHeight(0.9f).imePadding()) {
            SheetTitle("Console", printer.address)
            val all = lines
            when {
                all == null && silent == null -> Row(Modifier.weight(1f).padding(20.dp)) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp); Spacer(Modifier.width(14.dp)); Text("Asking the printer")
                }
                all.isNullOrEmpty() -> Text(silent ?: "Nothing has been said yet.", Modifier.weight(1f).padding(horizontal = 20.dp))
                else -> LazyColumn(Modifier.weight(1f).fillMaxWidth(), reverseLayout = true, contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)) {
                    items(all.asReversed()) { l -> Line(l) { type(l.text) } }
                }
            }
            if (waiting > 0) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
            (trouble ?: silent?.takeIf { !all.isNullOrEmpty() })?.let { Text(it, Modifier.padding(horizontal = 20.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            val offered = remember(typed.text, known) { offers(typed.text, known.keys) }
            if (offered.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (c in offered) SuggestionChip(onClick = { type("$c ") }, label = { Text(c, fontFamily = FontFamily.Monospace) })
                }
            }
            known[typed.text.trim().substringBefore(' ').uppercase()]?.takeIf { it.isNotEmpty() }?.let {
                Text(it, Modifier.padding(horizontal = 20.dp, vertical = 2.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(typed, { typed = it }, Modifier.weight(1f), placeholder = { Text("G-code or a macro") }, singleLine = true, shape = RoundedCornerShape(16.dp),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { enter() }))
                IconButton(onClick = { enter() }, enabled = typed.text.isNotBlank(), modifier = Modifier.size(52.dp)) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            }
        }
    }
    asked?.let { line ->
        val stop = line.equals("M112", true)
        AlertDialog(
            onDismissRequest = { asked = null },
            icon = { Icon(Icons.Outlined.Terminal, null) },
            title = { Text(if (stop) "Stop everything now?" else "Send this during a print?") },
            text = {
                Column {
                    Text(line, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                    Text(if (stop) "The motors and heaters are cut at once, wherever the head is. " + (if (printing) "The print is lost. " else "") + printer.afterStop
                        else "The printer carries it out in the middle of the job. A move, a temperature or a macro can spoil the print.", Modifier.padding(top = 10.dp))
                }
            },
            confirmButton = { Button(onClick = { asked = null; typed = TextFieldValue(""); send(line) }) { Text(if (stop) "Stop" else "Send") } },
            dismissButton = { TextButton(onClick = { asked = null }) { Text("Cancel") } },
        )
    }
}

/** The commands that start with what is typed, then those that have it in them; none once a command is complete or has a value. */
private fun offers(typed: String, known: Set<String>): List<String> {
    val t = typed.trimStart().uppercase()
    if (t.length < 2 || ' ' in t || t in known) return emptyList()
    return known.filter { it.contains(t) && !it.startsWith("_") }.sortedWith(compareBy({ !it.startsWith(t) }, { it })).take(12)
}

@Composable
private fun Line(l: ConsoleLine, onReuse: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    if (l.kind == ConsoleLine.Kind.Sent) Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Type it again", onClick = onReuse).padding(top = 10.dp, bottom = 2.dp)) {
        Text("› ", style = style, color = colors.primary); Text(l.text, style = style, fontWeight = FontWeight.SemiBold, color = colors.primary)
    } else SelectionContainer {
        Text(l.text, Modifier.fillMaxWidth().padding(vertical = 2.dp), style = style, color = if (l.kind == ConsoleLine.Kind.Error) colors.error else colors.onSurface)
    }
}
