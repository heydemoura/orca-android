package app.orcamobile.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState

/** Where the app's source is: the AGPL asks that everyone who gets the app can get it. */
const val SOURCE_URL = "https://github.com/heydemoura/orca-android"

/** One row of `assets/licenses/index.tsv`: a piece of software inside the app and the file with its license. */
class Notice(val name: String, val version: String, val license: String, val file: String, val url: String, val holders: String)

private fun readNotices(ctx: android.content.Context): List<Notice> =
    ctx.assets.open("licenses/index.tsv").bufferedReader().readLines().filter { it.isNotBlank() }.map {
        val c = it.split('\t')
        Notice(c[0], c[1], c[2], c[3], c[4], c[5])
    }

/**
 * License files are wrapped at about 75 columns for a terminal; on a phone those breaks land mid-sentence. Lines of
 * one paragraph are joined again, and breaks are kept where a line is blank, indented, or starts a list item.
 */
private fun reflowLicense(text: String): String {
    val item = Regex("""^([-*•]|\(?[0-9a-zA-Z]{1,3}[.)])\s""")
    val out = StringBuilder()
    var lastIndent = -1  // indent of the line before, -1 after a blank line
    for (raw in text.replace("\r", "").replace("\t", "    ").lines()) {
        val t = raw.trimEnd()
        if (t.isBlank()) { if (lastIndent >= 0) out.append("\n\n"); lastIndent = -1; continue }
        val indent = t.length - t.trimStart().length
        val body = t.trimStart()
        // same margin as the line before (or the first line's own indent undone): the same paragraph
        val joins = lastIndent >= 0 && !item.containsMatchIn(body) && (indent == lastIndent || indent in 0 until lastIndent && lastIndent - indent <= 4)
        if (joins) out.append(' ').append(body)
        else { if (lastIndent >= 0) out.append('\n'); out.append(if (lastIndent < 0 && indent > 8) body else t) }
        lastIndent = indent
    }
    return out.toString().trim()
}

/** What the app is, whose work it is built on, its license and the licenses of everything inside it. */
@Composable
fun AboutSheet(s: AppState) {
    val ctx = LocalContext.current
    val notices = remember { readNotices(ctx) }
    var reading by remember { mutableStateOf<Pair<String, String>?>(null) }
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull().orEmpty() }
    fun open(url: String) = runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    fun read(title: String, file: String) {
        reading = title to reflowLicense(ctx.assets.open("licenses/$file").bufferedReader().readText())
    }

    reading?.let { (title, text) ->
        Column(Modifier.fillMaxHeight(0.92f)) {
            SheetTitle(title, onBack = { reading = null })
            LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                item {
                    SelectionContainer {
                        Text(text, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxHeight(0.92f)) {
        SheetTitle("About Orca Mobile", if (version.isEmpty()) null else "Version $version")
        LazyColumn(Modifier.weight(1f)) {
            item {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("An Android port of OrcaSlicer 2.5.4: its slicing engine and its printer, filament and process profiles, " +
                        "by SoftFever and the OrcaSlicer contributors. OrcaSlicer is based on Bambu Studio by Bambu Lab, " +
                        "PrusaSlicer by Prusa Research and Slic3r by Alessandro Ranellucci and the RepRap community.",
                        style = MaterialTheme.typography.bodyMedium)
                    Text("Orca Mobile is free software: you can redistribute it and/or modify it under the terms of the " +
                        "GNU Affero General Public License, version 3 or (at your option) any later version. " +
                        "It comes with ABSOLUTELY NO WARRANTY.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item {
                ListItem(
                    headlineContent = { Text("Source code") },
                    supportingContent = { Text(SOURCE_URL.removePrefix("https://")) },
                    leadingContent = { Icon(Icons.Outlined.Code, null, tint = MaterialTheme.colorScheme.primary) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { open(SOURCE_URL) },
                )
            }
            item {
                ListItem(
                    headlineContent = { Text("License") },
                    supportingContent = { Text("GNU Affero General Public License v3.0") },
                    leadingContent = { Icon(Icons.Outlined.Description, null, tint = MaterialTheme.colorScheme.primary) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { read("GNU AGPL v3.0", "AGPL-3.0.txt") },
                )
            }
            item { ListHeader("Software inside the app") }
            items(notices) { n ->
                ListItem(
                    headlineContent = { Text(n.name) },
                    supportingContent = {
                        Text("${n.license} · ${n.version}\n${n.holders}", maxLines = 3)
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { read(n.name, n.file) },
                )
            }
        }
    }
}
