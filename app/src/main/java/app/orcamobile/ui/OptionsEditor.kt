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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.orcamobile.AppState
import app.orcamobile.strings
import org.json.JSONObject

/** One editable option: value from the preset plus metadata from Orca's ConfigDef. */
data class Opt(
    val key: String, val label: String, val category: String, val tooltip: String, val type: String,
    val sidetext: String, val enumValues: List<String>, val enumLabels: List<String>, val presetValue: String,
    val multiline: Boolean = false,
    /** Smallest value Orca accepts, when it sets one. */
    val min: Double? = null,
) {
    val isVector get() = type.endsWith("s") && type != "none"
    val isPercent get() = type == "percent" || type == "percents"
    val isNumeric get() = type in setOf("float", "floats", "int", "ints", "percent", "percents")
    val isBool get() = type == "bool" || type == "bools"
    /** A closed list of choices. Numbers and text can carry a few named values too ("Auto"), but still take any value. */
    val isChoice get() = enumValues.isNotEmpty() && (type == "enum" || type == "enums")
}

internal fun parseOpts(values: JSONObject, defs: JSONObject, keys: List<String>, fullLabels: Boolean = false): List<Opt> = keys.mapNotNull { k ->
    val d = defs.optJSONObject(k) ?: return@mapNotNull null
    if (!values.has(k)) return@mapNotNull null
    // Orca's short label only makes sense under its desktop group heading; the full label stands alone
    val short = d.optString("label"); val full = d.optString("full_label")
    Opt(k, (if (fullLabels) full.ifEmpty { short } else short.ifEmpty { full }).ifEmpty { k }, d.optString("category").ifEmpty { "Other" },
        d.optString("tooltip"), d.optString("type"), d.optString("sidetext"),
        d.optJSONArray("enum_values").strings(), d.optJSONArray("enum_labels").strings(), values.optString(k),
        multiline = d.optBoolean("multiline") || k.endsWith("_gcode") || k.endsWith("_notes"),
        min = if (d.has("min")) d.optDouble("min") else null)
}

/** What the user sees for a serialized Orca value: the first slot of per-variant vectors, without quotes, escapes or %. */
fun displayValue(o: Opt, raw: String): String {
    var v = raw
    when {
        o.type == "strings" -> return firstString(raw)
        o.type == "string" -> return unescapeC(raw)
        o.type == "points" -> return raw
        o.isVector -> v = raw.substringBefore(',')
    }
    v = v.trim()
    if (v == "nil") return ""
    if (o.isPercent) v = v.removeSuffix("%")
    return v
}

/** Orca writes strings C-style: a real newline is the two characters backslash-n. */
internal fun unescapeC(s: String): String {
    if (!s.contains('\\')) return s
    val sb = StringBuilder(s.length); var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c == '\\' && i + 1 < s.length) { when (val n = s[i + 1]) { 'n' -> sb.append('\n'); 'r' -> {}; else -> sb.append(n) }; i += 2 } else { sb.append(c); i++ }
    }
    return sb.toString()
}

private fun escapeC(s: String, quotes: Boolean = false) = buildString(s.length + 8) {
    for (c in s) when {
        c == '\\' -> append("\\\\")
        c == '\n' -> append("\\n")
        c == '\r' -> {}
        c == '"' && quotes -> append("\\\"")
        else -> append(c)
    }
}

/** First element of Orca's `"a";"b"` string-vector serialization. */
private fun firstString(raw: String): String {
    val s = raw.trim()
    if (!s.startsWith("\"")) return unescapeC(s.substringBefore(';'))
    val sb = StringBuilder(); var i = 1
    while (i < s.length) {
        val c = s[i]
        if (c == '\\' && i + 1 < s.length) { when (val n = s[i + 1]) { 'n' -> sb.append('\n'); 'r' -> {}; else -> sb.append(n) }; i += 2; continue }
        if (c == '"') break
        sb.append(c); i++
    }
    return sb.toString()
}

/** Turn what the user typed back into something Orca's deserializer accepts. */
internal fun storedValue(o: Opt, typed: String): String = when {
    o.type == "strings" -> "\"" + escapeC(typed, quotes = true) + "\""
    o.type == "string" -> escapeC(typed)
    o.isPercent -> typed.trim().replace(',', '.').let { if (it.isNotEmpty() && !it.endsWith("%")) "$it%" else it }
    o.isNumeric -> typed.trim().replace(',', '.')
    else -> typed.trim()
}

/** Sectioned editor for a curated set of options; keys the preset doesn't have are skipped. */
@Composable
fun OptionsEditor(s: AppState, type: String, groups: List<QuickGroup>, labels: Map<String, String> = emptyMap()) {
    val keys = groups.flatMap { it.keys }.filter { !it.startsWith("@") }
    var opts by remember(type, s.presetName(type), keys) { mutableStateOf<Map<String, Opt>?>(null) }
    LaunchedEffect(type, s.presetName(type), keys, s.presetRev) {
        val values = s.presetOptions(type)
        val defs = s.optionDefs(keys)
        opts = parseOpts(values, defs, keys).associate { o -> o.key to (labels[o.key]?.let { o.copy(label = it) } ?: o) }
    }
    val map = opts
    if (map == null) { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return }
    Column(Modifier.padding(horizontal = 8.dp)) {
        for (g in groups) {
            val rows = g.keys.filter { it == "@bedsize" || map.containsKey(it) }
            if (rows.isEmpty()) continue
            Text(g.title, Modifier.padding(start = 8.dp, top = 14.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            for (k in rows) if (k == "@bedsize") BedSizeEditor(s) else OptionRow(s, type, map[k]!!)
        }
    }
}

@Composable
fun AllSettings(s: AppState, type: String, onBack: () -> Unit) {
    var opts by remember(type) { mutableStateOf<List<Opt>?>(null) }
    var q by remember { mutableStateOf("") }
    var cat by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(type, s.presetName(type), s.presetRev) {
        val values = s.presetOptions(type)
        val keys = values.keys().asSequence().toList()
        val defs = s.optionDefs(keys)
        opts = parseOpts(values, defs, keys, fullLabels = true)
            .filter { it.type != "none" && it.type != "points" && it.label != it.key && !hiddenKeys.contains(it.key) }
            .sortedWith(compareBy({ categoryRank(it.category) }, { it.category }, { it.label }))
    }
    Column(Modifier.fillMaxSize()) {
        SheetTitle("All settings", s.presetName(type), onBack = onBack)
        SearchField(q, { q = it }, "Search ${opts?.size ?: ""} settings")
        val list = opts
        if (list == null) { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
        val cats = remember(list) { list.map { it.category }.distinct() }
        if (cats.size > 1) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(cat == null, { cat = null }, label = { Text("All") })
            cats.forEach { c -> FilterChip(cat == c, { cat = if (cat == c) null else c }, label = { Text(c) }) }
        }
        val shown = list.filter { (cat == null || it.category == cat) && (q.isBlank() || it.label.contains(q, true) || it.key.contains(q, true)) }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            items(shown, key = { it.key }) { o -> OptionRow(s, type, o, showCategory = true) }
            if (shown.isEmpty()) item { Text("Nothing matches “$q”.", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            item { Spacer(Modifier.height(24.dp)) }
        }
        EditsBar(s, type)
    }
}

/** Orca's own tab order first, the rest alphabetically after. */
private val categoryOrder = listOf("Quality", "Strength", "Speed", "Support", "Multimaterial", "Others", "Basic information", "Cooling", "Extruders", "Machine limits")
internal fun categoryRank(c: String) = categoryOrder.indexOf(c).let { if (it < 0) categoryOrder.size else it }

/** Bookkeeping keys that aren't settings a person edits. */
private val hiddenKeys = setOf(
    "name", "from", "type", "version", "setting_id", "filament_id", "instantiation", "filament_settings_id", "print_settings_id",
    "printer_settings_id", "inherits", "filament_extruder_variant", "printer_extruder_variant", "printer_extruder_id",
    "print_extruder_variant", "print_extruder_id", "extruder_variant_list", "upward_compatible_machine", "printer_model", "printer_variant",
    "default_print_profile", "default_filament_profile", "bed_custom_model", "bed_custom_texture", "thumbnails", "printable_area",
)

/** [hide] lists choices of a pick-list that make no sense right now; the one in use is always kept. */
@Composable
fun OptionRow(s: AppState, type: String, o: Opt, showCategory: Boolean = false, hide: Set<String> = emptySet(), relabel: Map<String, String> = emptyMap()) =
    OptionField(s, o, s.overrides[type]!![o.key], slot = type == "print" && o.key in AppState.SLOT_KEYS, showCategory = showCategory, hide = hide, relabel = relabel) { s.setOverride(type, o.key, it) }

/**
 * One setting with the control that suits its kind. [ov] is its value where that isn't [Opt.presetValue], the one it
 * falls back to; [onSet] takes a new value, or null to fall back. [slot]: its value is the number of a filament.
 * [own]: the row is a setting a model, a part or a modifier has of its own. It is there because it was given one, so
 * nothing marks it as changed, and what undoes it takes it away.
 */
@Composable
fun OptionField(
    s: AppState, o: Opt, ov: String?, slot: Boolean = false, showCategory: Boolean = false, hide: Set<String> = emptySet(), relabel: Map<String, String> = emptyMap(),
    own: Boolean = false, onSet: (String?) -> Unit,
) {
    val shownValue = displayValue(o, ov ?: o.presetValue)
    val presetIsNil = displayValue(o, o.presetValue).isEmpty() && o.presetValue.trim().startsWith("nil")
    val marked = ov != null && !own
    var help by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable(enabled = o.tooltip.isNotBlank()) { help = !help }) {
                Text(o.label, style = MaterialTheme.typography.bodyMedium, fontWeight = if (marked) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (marked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (showCategory) Text("${o.category} · ${o.key}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (marked) IconButton(onClick = { onSet(null) }) { Icon(Icons.AutoMirrored.Outlined.Undo, "Back to the preset value", Modifier.size(18.dp)) }
            Box(Modifier.widthIn(min = 96.dp, max = 210.dp), contentAlignment = Alignment.CenterEnd) {
                when {
                    o.multiline -> {
                        var editing by remember { mutableStateOf(false) }
                        val lines = shownValue.trimEnd().let { t -> if (t.isEmpty()) 0 else t.count { it == '\n' } + 1 }
                        OutlinedButton(onClick = { editing = true }, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                            Icon(Icons.Outlined.Code, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp))
                            Text(if (lines == 0) "Empty" else if (lines == 1) "1 line" else "$lines lines", style = MaterialTheme.typography.bodyMedium)
                        }
                        if (editing) TextEditorDialog(o.label, shownValue, onDismiss = { editing = false }) { editing = false; if (it != shownValue) onSet(storedValue(o, it)) }
                    }
                    // a setting that names a filament by its number
                    slot -> SlotChoice(s, shownValue, allowDefault = (o.min ?: 0.0) <= 0.0) { onSet(it) }
                    o.isBool && presetIsNil -> ChoicePicker(listOf("" to "Printer default", "1" to "On", "0" to "Off"), ov ?: "") { onSet(it.ifEmpty { null }) }
                    o.isBool -> Switch(shownValue == "1", { onSet(if (it) "1" else "0") })
                    o.isChoice -> ChoicePicker(
                        o.enumValues.mapIndexed { i, v -> v to (relabel[v] ?: o.enumLabels.getOrNull(i)?.ifEmpty { null } ?: v) }.filter { it.first !in hide || it.first == shownValue }, shownValue
                    ) { onSet(it) }
                    else -> {
                        // values Orca gives a name to ("Auto", "Same as top"); the field still takes any other
                        val named = o.enumValues.mapIndexed { i, v -> v to (o.enumLabels.getOrNull(i)?.ifEmpty { null } ?: v) }
                        var menu by remember { mutableStateOf(false) }
                        var text by remember(shownValue) { mutableStateOf(shownValue) }
                        fun commit() {
                            if (text == shownValue) return
                            if (text.isBlank() && presetIsNil) onSet(null)
                            else if (text.isNotBlank() || !o.isNumeric) onSet(storedValue(o, text))
                            else text = shownValue
                        }
                        val suffix = when { o.isPercent -> "%"; o.sidetext.isNotBlank() && o.sidetext.length <= 7 -> o.sidetext; else -> null }
                        val narrow = o.isNumeric || o.type.startsWith("floatOrPercent") || o.type.startsWith("floatsOrPercent")
                        val name = named.firstOrNull { it.first == shownValue && it.second != shownValue }?.second
                        OutlinedTextField(
                            text, { text = it },
                            Modifier.width(if (!narrow) 210.dp else if (named.isEmpty()) 132.dp else 164.dp).onFocusChanged { if (!it.isFocused) commit() },
                            singleLine = true,
                            placeholder = if (presetIsNil) ({ Text("default", style = MaterialTheme.typography.bodySmall) }) else null,
                            suffix = suffix?.let { { Text(it, style = MaterialTheme.typography.labelSmall) } },
                            supportingText = name?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                            trailingIcon = if (named.isEmpty()) null else ({
                                IconButton(onClick = { focus.clearFocus(); menu = true }) { Icon(Icons.Filled.ArrowDropDown, "Usual values") }
                                DropdownMenu(menu, { menu = false }) {
                                    named.forEach { (v, l) -> DropdownMenuItem(text = { Text(l) }, onClick = { menu = false; if (v != shownValue) onSet(storedValue(o, v)) }) }
                                }
                            }),
                            textStyle = MaterialTheme.typography.bodyMedium,
                            keyboardOptions = KeyboardOptions(keyboardType = if (o.isNumeric) KeyboardType.Decimal else KeyboardType.Ascii, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }),
                            shape = RoundedCornerShape(12.dp),
                        )
                    }
                }
            }
            // after the value, where a thumb reaches it: on a preset's row it sits before, and is rarely there
            if (own) IconButton(onClick = { focus.clearFocus(); onSet(null) }) { Icon(Icons.Outlined.Close, "Take this setting away", Modifier.size(18.dp)) }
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

@Composable
fun ChoicePicker(choices: List<Pair<String, String>>, value: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = choices.firstOrNull { it.first == value }?.second ?: value
    Box {
        OutlinedButton(onClick = { open = true }, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        }
        DropdownMenu(open, { open = false }) {
            choices.forEach { (v, l) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; onPick(v) }) }
        }
    }
}

/** Full-screen editor for start/end G-code and other multi-line text. */
@Composable
fun TextEditorDialog(title: String, initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, "Discard changes") }
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { onSave(text) }) { Text("Save") }
                }
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp).padding(bottom = 12.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                    shape = RoundedCornerShape(12.dp))
            }
        }
    }
}
