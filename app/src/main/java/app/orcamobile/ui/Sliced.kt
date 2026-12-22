package app.orcamobile.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState

/** What came of every plate of the project: time and filament of those that are sliced, why the others aren't, and all of them to the printer. */
@Composable
fun SlicedSheet(s: AppState) {
    val filled = s.plates.indices.filter { s.plateModels(it) > 0 }
    val done = filled.filter { s.plates[it].id in s.results }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        val grams = done.sumOf { s.results[s.plates[it].id]?.usage?.sumOf { u -> u.grams } ?: 0.0 }
        SheetTitle("Sliced plates", (if (done.size == filled.size) "All of them are ready" else "${done.size} of ${filled.size} are ready") + if (grams > 0) " · %.0f g of filament".format(grams) else "")
        for (i in filled) {
            val r = s.results[s.plates[i].id]
            val refused = s.refusals[s.plates[i].id]
            ListItem(
                headlineContent = { Text(s.plateName(i), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold) },
                supportingContent = {
                    Column {
                        when {
                            r != null -> {
                                Text(listOfNotNull(r.stats.printTime?.takeIf { it.isNotBlank() }, r.stats.filamentGrams?.takeIf { it.isNotBlank() }?.let { "$it g" }, "${r.stats.layers} layers").joinToString(" · "))
                                if (r.warnings.isNotEmpty()) Text(if (r.warnings.size == 1) "Orca has a warning: see the preview" else "Orca has ${r.warnings.size} warnings: see the preview", color = MaterialTheme.colorScheme.tertiary)
                                r.sent?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                            }
                            refused != null -> Text(refused, color = MaterialTheme.colorScheme.error)
                            else -> Text("Not sliced")
                        }
                    }
                },
                leadingContent = {
                    if (r != null) Icon(Icons.Outlined.CheckCircle, "Sliced", tint = MaterialTheme.colorScheme.primary)
                    else Icon(if (refused != null) Icons.Outlined.ErrorOutline else Icons.Outlined.Layers, if (refused != null) "Not sliced: Orca refused it" else "Not sliced", tint = if (refused != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                },
                trailingContent = { TextButton(onClick = { s.openPlate(i, preview = r != null) }, enabled = !s.uploading) { Text(if (r != null) "Preview" else "Show") } },
                colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
            )
        }
        Column(Modifier.padding(horizontal = 20.dp).padding(top = 12.dp)) {
            val batch = s.sendingAll
            val left = done.count { s.results[s.plates[it].id]?.sent == null }
            if (batch != null) {
                LinearProgressIndicator(progress = { ((batch.at - 1 + s.uploadProgress) / batch.of).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                Text("Sending ${batch.name}" + if (batch.of > 1) ", ${batch.at} of ${batch.of}" else "", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
            } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (done.size < filled.size) OutlinedButton(onClick = { s.sliceAll() }, Modifier.weight(1f), enabled = !s.uploading, contentPadding = PaddingValues(vertical = 14.dp)) { Text("Slice the rest") }
                if (done.isNotEmpty()) Button(onClick = { s.sendAll() }, Modifier.weight(1f), enabled = left > 0 && !s.uploading, contentPadding = PaddingValues(vertical = 14.dp)) {
                    Icon(Icons.Outlined.Upload, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text(if (left == 0) "All uploaded" else if (left == 1) "Upload 1 plate" else "Upload $left plates")
                }
            }
            if (done.isNotEmpty()) Hint("Uploading puts the files on the printer without starting them. Print one from its preview, or from the printer once the bed is clear.")
        }
    }
}
