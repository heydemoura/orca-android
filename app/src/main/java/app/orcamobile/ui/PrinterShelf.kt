package app.orcamobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.net.FilamentBox
import app.orcamobile.net.KeptSpool
import app.orcamobile.net.Printer
import app.orcamobile.net.Spool
import app.orcamobile.net.SpoolShelf
import java.util.Locale
import kotlin.math.roundToInt

/** Spoolman's spools and the one in use, as asked of the printer; [trouble] says why there are none. */
internal class Shelf(val state: SpoolShelf, val spools: List<KeptSpool>, val trouble: String?) {
    val used: KeptSpool? get() = state.active?.let { id -> spools.firstOrNull { it.id == id } }

    companion object {
        /** Null for a printer without a spool manager. Blocking. */
        fun of(printer: Printer): Shelf? {
            val st = printer.shelf() ?: return null
            if (!st.connected) return Shelf(st, emptyList(), "The printer can't reach Spoolman right now.")
            val r = runCatching { printer.keptSpools() }
            return Shelf(st, r.getOrDefault(emptyList()), r.exceptionOrNull()?.let { it.message ?: "Spoolman didn't answer" })
        }
    }
}

/** "640 g", "1.25 kg". */
internal fun grams(g: Double): String = if (g < 999.5) "${g.roundToInt()} g" else String.format(Locale.getDefault(), "%.2f", g / 1000).trimEnd('0').trimEnd('.', ',') + " kg"

private fun left(s: KeptSpool): String? = s.left?.let { l -> grams(l.coerceAtLeast(0.0)) + " left" + (s.full?.takeIf { it > 0 }?.let { " of " + grams(it) } ?: "") }

/** The spool the printer's prints are counted against, and what is left of it. [alone]: the printer has no filament box, whose spools would go on the plate instead. */
@Composable
internal fun ShelfCard(s: AppState, shelf: Shelf, busy: Boolean, alone: Boolean, onChoose: () -> Unit, onAskAgain: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val spool = shelf.used
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Spool in use", style = MaterialTheme.typography.titleSmall)
                Text("Spoolman", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            IconButton(onClick = onAskAgain) { Icon(Icons.Outlined.Refresh, "Ask Spoolman again") }
        }
        when {
            shelf.trouble != null -> Text(shelf.trouble, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
            shelf.state.active == null -> Text("None is chosen, so what is printed isn't taken off any spool.", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
            spool == null -> Text("Spool ${shelf.state.active}, which is no longer in Spoolman's list.", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
            else -> Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                SpoolDot(spool.color, loaded = true, size = 36.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(spool.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(spool.material.ifEmpty { null }, left(spool)).joinToString(" · "), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    if (spool.left != null && spool.full != null && spool.full > 0) LinearProgressIndicator(progress = { (spool.left / spool.full).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.padding(top = 8.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)))
                }
            }
        }
        if (shelf.trouble == null) {
            FilledTonalButton(onClick = onChoose, enabled = !busy, modifier = Modifier.padding(top = 12.dp).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
                Text(if (shelf.state.active == null) "Choose a spool" else "Change the spool")
            }
            if (alone && spool != null && spool.material.isNotEmpty()) OutlinedButton(
                onClick = { s.offerSpools(FilamentBox(FilamentBox.SPOOLMAN, 1, listOf(Spool(0, "", spool.material, spool.color)))) },
                enabled = !s.spoolAsking, modifier = Modifier.padding(top = 4.dp).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
                Icon(Icons.Outlined.Sync, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Use it on the plate")
            }
        }
    }
}

/** Spoolman's spools to choose from. A tap tells the printer which one it holds. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShelfSheet(shelf: Shelf, onClose: () -> Unit, onUse: (Int?) -> Unit) {
    var q by remember { mutableStateOf("") }
    val all = remember(shelf) { shelf.spools.sortedWith(compareBy({ it.id != shelf.state.active }, { it.title.lowercase() }, { it.id })) }
    ModalBottomSheet(onDismissRequest = onClose, dragHandle = { SheetHandle() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxHeight(0.9f)) {
            SheetTitle("Which spool is on the printer?", "What is printed is taken off it in Spoolman")
            if (all.size > 8) SearchField(q, { q = it }, "Name, material, place or number")
            LazyColumn(Modifier.weight(1f)) {
                val words = q.trim().split(' ').filter { it.isNotEmpty() }
                if (words.isEmpty()) item { ShelfRow("No spool", "Prints aren't counted", null, false, shelf.state.active == null) { onUse(null) } }
                val shown = all.filter { k -> words.all { w -> "${k.title} ${k.material} ${k.place} #${k.id}".contains(w, true) } }
                items(shown, key = { it.id }) { k ->
                    ShelfRow(k.title, listOfNotNull(k.material.takeIf { it.isNotEmpty() && it != k.title }, left(k), k.place.ifEmpty { null }, "#${k.id}").joinToString(" · "), k.color, true, k.id == shelf.state.active) { onUse(k.id) }
                }
                if (shown.isEmpty()) item { Text(if (all.isEmpty()) "Spoolman has no spools yet. They are added on its own web page." else "No spool matches.", Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) }
            }
        }
    }
}

@Composable
private fun ShelfRow(title: String, detail: String, color: Int?, spool: Boolean, on: Boolean, onClick: () -> Unit) = ListItem(
    leadingContent = { SpoolDot(color, loaded = spool, size = 28.dp) },
    headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    supportingContent = { Text(detail, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    trailingContent = if (on) ({ Icon(Icons.Filled.Check, "In use", tint = MaterialTheme.colorScheme.primary) }) else null,
    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    modifier = Modifier.clickable(onClick = onClick),
)
