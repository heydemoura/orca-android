package app.orcamobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.strings
import org.json.JSONObject

/** One editable option: value from the preset (or override) plus metadata from Orca's ConfigDef. */
data class Opt(
    val key: String, val label: String, val category: String, val tooltip: String, val type: String,
    val sidetext: String, val enumValues: List<String>, val enumLabels: List<String>, val presetValue: String,
)

private fun parseOpts(values: JSONObject, defs: JSONObject, keys: List<String>): List<Opt> = keys.mapNotNull { k ->
    val d = defs.optJSONObject(k) ?: return@mapNotNull null
    if (!values.has(k)) return@mapNotNull null
    Opt(k, d.optString("label", k).ifEmpty { d.optString("full_label", k) }, d.optString("category", "Other").ifEmpty { "Other" },
        d.optString("tooltip"), d.optString("type"), d.optString("sidetext"),
        d.optJSONArray("enum_values").strings(), d.optJSONArray("enum_labels").strings(), values.optString(k))
}

@Composable
fun OptionsEditor(s: AppState, type: String, keys: List<String>) {
    var opts by remember(type, s.presetName(type)) { mutableStateOf<List<Opt>?>(null) }
    LaunchedEffect(type, s.presetName(type)) {
        val values = s.presetOptions(type)
        val defs = s.optionDefs(keys)
        opts = parseOpts(values, defs, keys)
    }
    val list = opts
    if (list == null) { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return }
    Column(Modifier.padding(horizontal = 8.dp)) { list.forEach { OptionRow(s, type, it) } }
}

@Composable
fun AllSettings(s: AppState, type: String, onBack: () -> Unit) {
    var opts by remember(type) { mutableStateOf<List<Opt>?>(null) }
    var q by remember { mutableStateOf("") }
    var cat by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(type, s.presetName(type)) {
        val values = s.presetOptions(type)
        val keys = values.keys().asSequence().toList()
        val defs = s.optionDefs(keys)
        opts = parseOpts(values, defs, keys).filter { it.type != "none" && it.label.isNotBlank() && !it.key.endsWith("_gcode") || it.key in setOf("machine_start_gcode", "machine_end_gcode") }
            .sortedWith(compareBy({ it.category }, { it.label }))
    }
    Column(Modifier.fillMaxSize()) {
        SheetTitle("All settings", s.presetName(type), onBack = onBack)
        SearchField(q, { q = it }, "Search ${opts?.size ?: ""} settings")
        val list = opts
        if (list == null) { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
        val cats = list.map { it.category }.distinct()
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).horizontalScrollCompat(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(cat == null, { cat = null }, label = { Text("All") })
            cats.forEach { c -> FilterChip(cat == c, { cat = if (cat == c) null else c }, label = { Text(c) }) }
        }
        val shown = list.filter { (cat == null || it.category == cat) && (q.isBlank() || it.label.contains(q, true) || it.key.contains(q, true)) }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            var last = ""
            items(shown, key = { it.key }) { o ->
                OptionRow(s, type, o, showCategory = cat == null && q.isBlank())
            }
        }
    }
}

@Composable
private fun Modifier.horizontalScrollCompat(): Modifier = this.then(Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()))

@Composable
fun OptionRow(s: AppState, type: String, o: Opt, showCategory: Boolean = false) {
    val ov = s.overrides[type]!![o.key]
    val value = ov ?: o.presetValue
    var help by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable { help = !help }) {
                Text(o.label, style = MaterialTheme.typography.bodyMedium, fontWeight = if (ov != null) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (ov != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (showCategory) Text(o.category, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (ov != null) IconButton(onClick = { s.setOverride(type, o.key, null) }) { Icon(Icons.AutoMirrored.Outlined.Undo, "Reset", Modifier.size(18.dp)) }
            Box(Modifier.widthIn(min = 110.dp, max = 200.dp), contentAlignment = Alignment.CenterEnd) {
                when {
                    o.type == "bool" || o.type == "bools" -> {
                        val on = value.split(',').firstOrNull()?.trim() == "1"
                        Switch(on, { s.setOverride(type, o.key, if (it) "1" else "0") })
                    }
                    o.enumValues.isNotEmpty() -> EnumPicker(o, value) { s.setOverride(type, o.key, it) }
                    else -> {
                        val numeric = o.type in setOf("float", "floats", "int", "ints", "percent", "percents", "floatOrPercent", "floatsOrPercents")
                        val first = if (o.type.endsWith("s") && o.type != "string") value.split(',').first() else value
                        var text by remember(first) { mutableStateOf(first) }
                        OutlinedTextField(
                            text, { text = it }, Modifier.width(if (numeric) 128.dp else 200.dp),
                            singleLine = o.type != "string" || !o.key.endsWith("gcode"),
                            suffix = if (o.sidetext.isNotBlank() && o.sidetext.length < 8) ({ Text(o.sidetext, style = MaterialTheme.typography.labelSmall) }) else null,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Decimal else KeyboardType.Text, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = {
                                focus.clearFocus()
                                if (text != first) s.setOverride(type, o.key, text)
                            }),
                            shape = RoundedCornerShape(12.dp),
                        )
                    }
                }
            }
        }
        if (help && o.tooltip.isNotBlank()) {
            Row(Modifier.padding(top = 4.dp)) {
                Icon(Icons.Outlined.Info, null, Modifier.size(14.dp).padding(top = 2.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
                Text(o.tooltip, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EnumPicker(o: Opt, value: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val idx = o.enumValues.indexOf(value)
    val label = if (idx >= 0) o.enumLabels.getOrNull(idx)?.ifEmpty { null } ?: value else value
    Box {
        OutlinedButton(onClick = { open = true }, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        }
        DropdownMenu(open, { open = false }) {
            o.enumValues.forEachIndexed { i, v ->
                DropdownMenuItem(text = { Text(o.enumLabels.getOrNull(i)?.ifEmpty { null } ?: v) }, onClick = { open = false; onPick(v) })
            }
        }
    }
}
