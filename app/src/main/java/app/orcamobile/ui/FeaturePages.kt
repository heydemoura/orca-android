package app.orcamobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import app.orcamobile.Sheet
import org.json.JSONObject

/**
 * The settings in force while a page is open: the user's edit if there is one, else the preset's value. This is
 * what Orca's desktop tabs look at to decide which rows to show (ConfigManipulation::toggle_print_fff_options).
 */
class Vals(val s: AppState, private val print: JSONObject, private val printer: JSONObject) {
    /** A process setting. Per-nozzle lists give their first entry. */
    operator fun get(key: String): String = (s.overrides["print"]!![key] ?: print.optString(key)).substringBefore(',').trim()
    fun printer(key: String): String = printerText(key).substringBefore(',').trim()
    /**
     * A printer setting whole, as the text a person would read: G-code runs over many lines and has commas of its own.
     * Orca stores a line break as the two characters backslash-n, which would glue the "n" to the next line's first word.
     */
    fun printerText(key: String): String = unescapeC(s.overrides["printer"]!![key] ?: printer.optString(key))
    fun on(key: String) = this[key] == "1"
    fun int(key: String) = this[key].toIntOrNull() ?: 0
    fun num(key: String) = this[key].removeSuffix("%").toDoubleOrNull() ?: 0.0
    val slots get() = s.slots.size

    /** Several filaments share one nozzle (Orca's "single extruder multi-material"), as on an AMS or CFS. */
    val sharedNozzle get() = printer("single_extruder_multi_material") == "1"
    /** The purge tower of non-Bambu printers, which has the settings the other kind lacks. */
    val tower2 get() = !s.isBbl && printer("wipe_tower_type") != "type1"

    // supports
    val raft get() = int("raft_layers") > 0
    val support get() = on("enable_support") || raft
    val autoSupport get() = this["support_type"].endsWith("(auto)")
    val tree get() = on("enable_support") && this["support_type"].startsWith("tree")
    val organic get() = tree && this["support_style"].let { it == "organic" || it == "default" }
    val plainTree get() = tree && !organic
    val interfaceLayers get() = int("support_interface_top_layers") > 0 || int("support_interface_bottom_layers") > 0
    val canIronSupport get() = raft || (support && int("support_interface_top_layers") > 0)
    val ironSupport get() = canIronSupport && on("support_ironing")

    // multi-material
    val primeTower get() = on("enable_prime_tower")
    val ribTower get() = primeTower && this["wipe_tower_wall_type"] == "rib"

    // fuzzy skin
    // "none" is Orca's "painted only": the settings below it then shape the areas painted on the models
    val fuzzy get() = this["fuzzy_skin"].let { it.isNotEmpty() && it != "disabled_fuzzy" }
    /** A model on the plate has this painted on it (a bit of [app.orcamobile.model.PlacedObject.marks]). */
    fun painted(bit: Int) = s.objects.any { it.marks and bit != 0 }
    val noise get() = this["fuzzy_skin_noise_type"]
}

/** One line of a page: an Orca option of the process (or, with [type], of the printer), or a block of its own. */
class PageRow(
    val key: String,
    val type: String = "print",
    val label: String? = null,
    /** Shown only while this holds; the desktop hides or greys out the same rows. */
    val show: (Vals.() -> Boolean)? = null,
    /** Choices of a list that make no sense right now. */
    val hide: (Vals.() -> Set<String>)? = null,
    /** Other words for some choices of a list. */
    val relabel: Map<String, String> = emptyMap(),
    val note: (Vals.() -> String?)? = null,
    val custom: (@Composable (Vals) -> Unit)? = null,
)

class PageGroup(val title: String, val rows: List<PageRow>, val show: (Vals.() -> Boolean)? = null)

class FeaturePage(
    val id: String, val title: String, val intro: String, val icon: ImageVector, val groups: List<PageGroup>,
    /** Puts right a combination Orca doesn't allow, as its desktop tabs do when a setting changes. */
    val fix: (Vals.() -> Unit)? = null,
    /** Words every label of the page starts with on the desktop, which the page title already says. */
    val dropPrefix: String? = null,
)

/** The commands that make a printer stop and wait for a filament swap. */
private val pauseCommand = Regex("\\b(M600|M0|M25|PAUSE)\\b", RegexOption.IGNORE_CASE)

private val normalStyles = setOf("default", "grid", "snug")
private val treeStyles = setOf("default", "tree_slim", "tree_strong", "tree_hybrid", "organic")

val supportsPage = FeaturePage(
    "supports", "Supports", "Scaffolding printed under overhangs, and rafts under the whole model. Both are broken off after the print.", Icons.Outlined.Foundation,
    listOf(
        PageGroup("Support", listOf(
            PageRow("enable_support"),
            // the two "manual" types support nothing but the areas painted for it on the models
            PageRow("support_type", show = { support }, relabel = mapOf("normal(manual)" to "Normal, painted areas only", "tree(manual)" to "Tree, painted areas only"),
                note = {
                    when {
                        !on("enable_support") || autoSupport -> null
                        painted(1) -> "Supports go only where they are painted on a model."
                        else -> "Nothing is painted for support yet, so none will be printed. Select a model on the plate and tap the brush."
                    }
                }),
            PageRow("support_style", show = { support }, hide = { if (this["support_type"].startsWith("tree")) normalStyles - "default" else treeStyles - "default" }),
            PageRow("support_threshold_angle", show = { support && autoSupport }),
            PageRow("support_threshold_overlap", show = { support && autoSupport && !tree && int("support_threshold_angle") == 0 }),
            PageRow("raft_first_layer_density", show = { support }),
            PageRow("raft_first_layer_expansion", show = { support && (!plainTree || this["support_style"] == "tree_hybrid" || raft) }),
            PageRow("support_on_build_plate_only", show = { support }),
            PageRow("support_critical_regions_only", show = { support && autoSupport && tree }),
            PageRow("support_remove_small_overhang", show = { support }),
        )),
        PageGroup("Raft", listOf(
            PageRow("raft_layers"),
            PageRow("raft_contact_distance", show = { raft && !(support && num("support_top_z_distance") == 0.0) }),
            PageRow("raft_expansion", show = { raft && !(this["support_type"].startsWith("tree") && this["support_style"] in setOf("tree_slim", "tree_strong", "tree_hybrid")) }),
        )),
        PageGroup("Filament for supports", listOf(
            PageRow("@onefilament", show = { slots < 2 }, custom = { v -> MoreFilamentsHint(v.s, "Add a second filament to print supports in another material, one that comes off easily or dissolves.") }),
            PageRow("support_filament", show = { slots > 1 }),
            PageRow("support_interface_filament", show = { slots > 1 && interfaceLayers }),
            PageRow("support_interface_not_for_body", show = { slots > 1 && int("support_interface_filament") != 0 && int("support_filament") == 0 }),
        ), show = { support }),
        PageGroup("Support ironing", listOf(
            PageRow("support_ironing"),
            PageRow("support_ironing_pattern", show = { ironSupport }),
            PageRow("support_ironing_flow", show = { ironSupport }),
            PageRow("support_ironing_spacing", show = { ironSupport }),
        ), show = { canIronSupport }),
        PageGroup("Advanced", listOf(
            PageRow("support_top_z_distance"), PageRow("support_bottom_z_distance"), PageRow("tree_support_wall_count"),
            PageRow("support_base_pattern"), PageRow("support_base_pattern_spacing"), PageRow("support_angle"),
            PageRow("support_interface_top_layers"), PageRow("support_interface_bottom_layers"), PageRow("support_interface_pattern"),
            PageRow("support_interface_spacing", show = { interfaceLayers && !ironSupport }),
            PageRow("support_bottom_interface_spacing", show = { interfaceLayers }),
            PageRow("support_expansion"), PageRow("support_object_xy_distance"), PageRow("support_object_first_layer_gap"),
            PageRow("bridge_no_support", show = { !tree }),
            PageRow("max_bridge_length", show = { tree }),
            PageRow("independent_support_layer_height", show = { !organic }),
        ), show = { support }),
        PageGroup("Tree supports", listOf(
            PageRow("tree_support_tip_diameter", show = { organic }),
            PageRow("tree_support_branch_distance", show = { plainTree }),
            PageRow("tree_support_branch_distance_organic", show = { organic }),
            PageRow("tree_support_top_rate", show = { organic }),
            PageRow("tree_support_branch_diameter", show = { plainTree }),
            PageRow("tree_support_branch_diameter_organic", show = { organic }),
            PageRow("tree_support_branch_diameter_angle", show = { organic }),
            PageRow("tree_support_branch_angle", show = { plainTree }),
            PageRow("tree_support_branch_angle_organic", show = { organic }),
            PageRow("tree_support_angle_slow", show = { organic }),
            PageRow("tree_support_auto_brim", show = { plainTree }),
            PageRow("tree_support_brim_width", show = { plainTree && !on("tree_support_auto_brim") }),
        ), show = { tree }),
    ),
    fix = {
        // a style left over from the other kind of support
        val allowed = if (this["support_type"].startsWith("tree")) treeStyles else normalStyles
        if (this["support_style"] !in allowed) s.setOverride("print", "support_style", "default")
    },
)

val fuzzyPage = FeaturePage(
    "fuzzy", "Fuzzy skin", "A rough, textured surface: the nozzle wobbles as it prints the walls. It hides layer lines and gives grip.", Icons.Outlined.Grain,
    listOf(
        PageGroup("Fuzzy skin", listOf(
            PageRow("fuzzy_skin", label = "Where", relabel = mapOf("none" to "Painted areas only", "disabled_fuzzy" to "Off"),
                note = {
                    when {
                        this["fuzzy_skin"] == "disabled_fuzzy" && painted(4) -> "A model on the plate has fuzzy skin painted on it. Off leaves that out too."
                        this["fuzzy_skin"] == "none" && !painted(4) -> "Nothing is painted fuzzy yet. Select a model on the plate and tap the brush."
                        fuzzy && painted(4) -> "The areas painted on the models are fuzzy as well."
                        else -> null
                    }
                }),
            PageRow("fuzzy_skin_mode", label = "How it is made", show = { fuzzy },
                note = { if (this["fuzzy_skin_mode"] != "displacement" && this["wall_generator"] != "arachne") "This mode needs the Arachne wall generator." else null },
                custom = null),
            PageRow("@arachne", show = { fuzzy && this["fuzzy_skin_mode"] != "displacement" && this["wall_generator"] != "arachne" },
                custom = { v -> TextButton(onClick = { v.s.setOverride("print", "wall_generator", "arachne") }, modifier = Modifier.padding(horizontal = 4.dp)) { Text("Switch the walls to Arachne") } }),
            PageRow("fuzzy_skin_noise_type", show = { fuzzy }),
            PageRow("fuzzy_skin_point_distance", show = { fuzzy }),
            PageRow("fuzzy_skin_thickness", show = { fuzzy }),
            PageRow("fuzzy_skin_scale", show = { fuzzy && noise != "classic" && noise != "ripple" }),
            PageRow("fuzzy_skin_octaves", show = { fuzzy && noise != "classic" && noise != "voronoi" && noise != "ripple" }),
            PageRow("fuzzy_skin_persistence", show = { fuzzy && (noise == "perlin" || noise == "billow") }),
            PageRow("fuzzy_skin_ripples_per_layer", show = { fuzzy && noise == "ripple" }),
            PageRow("fuzzy_skin_ripple_offset", show = { fuzzy && noise == "ripple" }),
            PageRow("fuzzy_skin_layers_between_ripple_offset", show = { fuzzy && noise == "ripple" }),
            PageRow("fuzzy_skin_first_layer", label = "On the first layer too", show = { fuzzy }),
        )),
    ),
    dropPrefix = "Fuzzy skin ",
)

val multiPage = FeaturePage(
    "multi", "Multi-material", "Several filaments in one print: which one prints what, the prime tower, and what happens at each change.", Icons.Outlined.Palette,
    listOf(
        PageGroup("Filaments", listOf(
            PageRow("@slots", custom = { v -> SlotsSummary(v.s) }),
            // the desktop keeps this one in Preferences ("Remove mixed temperature restriction")
            PageRow("@mixtemps", show = { slots > 1 }, custom = { v ->
                AppSwitchRow("Mix hot and cool filaments",
                    "Lets filaments print together when one's nozzle temperature is outside another's range, like PLA with PETG. Orca refuses that otherwise: the cooler one can scorch or clog.",
                    v.s.mixTemps) { v.s.allowMixedTemps(it) }
            }),
        )),
        PageGroup("Prime tower", listOf(
            PageRow("enable_prime_tower"),
            PageRow("@tower", show = { primeTower }, custom = { v -> TowerStatus(v.s) }),
            PageRow("prime_tower_width", show = { primeTower && !ribTower }),
            PageRow("prime_volume", show = { primeTower && tower2 && (!sharedNozzle || printer("purge_in_prime_tower") != "1") }),
            PageRow("prime_tower_brim_width", show = { primeTower }),
            PageRow("prime_tower_infill_gap", show = { primeTower }),
            PageRow("wipe_tower_wall_type", show = { primeTower }),
            PageRow("wipe_tower_cone_angle", show = { primeTower && tower2 && this["wipe_tower_wall_type"] == "cone" }),
            PageRow("wipe_tower_extra_rib_length", show = { ribTower }),
            PageRow("wipe_tower_rib_width", show = { ribTower }),
            PageRow("wipe_tower_fillet_wall", show = { ribTower }),
            PageRow("wipe_tower_rotation_angle", show = { primeTower && tower2 }),
            PageRow("wipe_tower_bridging", show = { primeTower && tower2 }),
            PageRow("wipe_tower_extra_spacing", show = { primeTower && tower2 }),
            PageRow("wipe_tower_extra_flow", show = { primeTower && tower2 }),
            PageRow("wipe_tower_max_purge_speed", show = { primeTower && tower2 }),
            PageRow("wipe_tower_no_sparse_layers", show = { primeTower }),
            PageRow("wipe_tower_sparse_layers_combination", show = { primeTower && !on("wipe_tower_no_sparse_layers") }),
            PageRow("prime_tower_skip_points", show = { primeTower }),
            PageRow("prime_tower_enable_framework", show = { primeTower }),
            PageRow("enable_tower_interface_features", show = { primeTower }),
            PageRow("enable_tower_interface_cooldown_during_tower", show = { primeTower && on("enable_tower_interface_features") }),
            PageRow("single_extruder_multi_material_priming", show = { primeTower && tower2 && !sharedNozzle }),
        )),
        PageGroup("Filament for features", listOf(
            PageRow("outer_wall_filament_id"), PageRow("inner_wall_filament_id"), PageRow("sparse_infill_filament_id"),
            PageRow("internal_solid_filament_id"), PageRow("top_surface_filament_id"), PageRow("bottom_surface_filament_id"),
            PageRow("wipe_tower_filament", label = "Prime tower", show = { primeTower }),
            PageRow("@defaultnote", custom = { Hint2("Default leaves a part to the filament its model prints with.") }),
        ), show = { slots > 1 }),
        PageGroup("Purging", listOf(
            PageRow("@flushtable", custom = { v -> FlushTable(v.s) }),
            PageRow("@flushmultiplier", custom = { v ->
                ProjectNumberRow(v.s, "flush_multiplier", "Multiplier", "1", "Every volume in the table is multiplied by this. Raise it if colours bleed into each other, lower it to waste less.")
            }),
            PageRow("flush_into_infill", show = { primeTower }),
            PageRow("flush_into_support", show = { primeTower }),
        ), show = { slots > 1 && sharedNozzle }),
        PageGroup("Ooze prevention", listOf(
            PageRow("ooze_prevention"),
            PageRow("standby_temperature_delta", show = { on("ooze_prevention") }),
            PageRow("preheat_time", show = { on("ooze_prevention") }),
            PageRow("preheat_steps", show = { on("ooze_prevention") && int("preheat_steps") > 0 }),
        ), show = { !sharedNozzle }),
        PageGroup("Order of changes", listOf(
            PageRow("toolchange_ordering"),
            PageRow("toolchange_cyclic_order", show = { this["toolchange_ordering"] == "cyclic" }),
            PageRow("toolchange_cyclic_first_layer", show = { this["toolchange_ordering"] == "cyclic" }),
        ), show = { slots > 1 }),
        PageGroup("Printer", listOf(
            PageRow("single_extruder_multi_material", "printer", label = "Filaments share one nozzle"),
            PageRow("manual_filament_change", "printer", label = "Filaments are changed by hand", note = {
                // nothing in the printer's own change G-code makes it wait for the swap
                // (a pause named only in a comment doesn't count)
                if (printer("manual_filament_change") == "1" && printerText("change_filament_gcode").lineSequence().none { pauseCommand.containsMatchIn(it.substringBefore(';')) })
                    "The change G-code below has no pause in it (M600 or PAUSE), so this printer would print on without waiting for the new filament. Add the pause your printer understands."
                else null
            }),
            PageRow("change_filament_gcode", "printer"),
            PageRow("purge_in_prime_tower", "printer", show = { sharedNozzle }),
            PageRow("enable_filament_ramming", "printer", show = { sharedNozzle }),
            PageRow("wipe_tower_type", "printer", show = { !s.isBbl }),
            PageRow("machine_load_filament_time", "printer"), PageRow("machine_unload_filament_time", "printer"), PageRow("machine_tool_change_time", "printer"),
        )),
    ),
)

val featurePages = listOf(supportsPage, fuzzyPage, multiPage).associateBy { it.id }

/** What the preset says, loaded once per page. */
private class PageData(val print: JSONObject, val printer: JSONObject, val opts: Map<String, Opt>)

@Composable
fun FeaturePageView(s: AppState, page: FeaturePage, onBack: () -> Unit) {
    val rows = remember(page) { page.groups.flatMap { it.rows }.filter { it.custom == null } }
    var data by remember(page, s.processPreset, s.printerPreset) { mutableStateOf<PageData?>(null) }
    LaunchedEffect(page, s.processPreset, s.printerPreset, s.presetRev) {
        val print = s.presetOptions("print"); val printer = s.presetOptions("printer")
        val defs = s.optionDefs(rows.map { it.key })
        data = PageData(print, printer,
            (parseOpts(print, defs, rows.filter { it.type == "print" }.map { it.key }) + parseOpts(printer, defs, rows.filter { it.type == "printer" }.map { it.key })).associateBy { it.key })
    }
    Column(Modifier.fillMaxSize()) {
        SheetTitle(page.title, s.processPreset, onBack = onBack)
        val d = data
        if (d == null) { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
        val v = Vals(s, d.print, d.printer)
        page.fix?.let { fix -> SideEffect { v.fix() } }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
            Text(page.intro, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (g in page.groups) {
                if (g.show?.invoke(v) == false) continue
                val shown = g.rows.filter { r -> (r.custom != null || d.opts.containsKey(r.key)) && r.show?.invoke(v) != false }
                if (shown.isEmpty()) continue
                Text(g.title, Modifier.padding(start = 8.dp, top = 16.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                for (r in shown) {
                    val custom = r.custom
                    if (custom != null) custom(v)
                    else {
                        val o = d.opts[r.key]!!
                        val prefix = page.dropPrefix
                        val label = r.label ?: if (prefix != null && o.label.startsWith(prefix, ignoreCase = true)) o.label.drop(prefix.length).replaceFirstChar { it.uppercase() } else null
                        OptionRow(s, r.type, if (label != null) o.copy(label = label) else o, hide = r.hide?.invoke(v) ?: emptySet(), relabel = r.relabel)
                        r.note?.invoke(v)?.let { Text(it, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
                    }
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

/**
 * The way into the pages from the process sheet, each row saying where that feature stands. Supports are switched on
 * and off right here: it is the setting people change most from one print to the next.
 */
@Composable
fun ProcessFeatures(s: AppState) {
    var preset by remember(s.processPreset) { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(s.processPreset, s.presetRev) { preset = s.presetOptions("print") }
    val p = preset ?: return
    val edits = s.overrides["print"]!!
    fun value(key: String) = edits[key] ?: p.optString(key)
    Text("Features", Modifier.padding(start = 16.dp, top = 14.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    val supports = value("enable_support") == "1"
    val raft = (value("raft_layers").toIntOrNull() ?: 0) > 0
    FeatureRow(supportsPage, when {
        supports -> (if (value("support_type").startsWith("tree")) "Tree" else "Normal") + (if (value("support_type").endsWith("(manual)")) ", painted areas only" else "") +
            (if (value("support_on_build_plate_only") == "1") ", from the plate only" else "") + (if (raft) ", with a raft" else "")
        raft -> "Raft only"
        else -> "Off"
    }, onOpen = { s.processPage = supportsPage.id }) {
        Switch(supports, { s.setOverride("print", "enable_support", if (it) "1" else "0") }, Modifier.semantics { contentDescription = "Supports" })
    }
    FeatureRow(fuzzyPage, when (value("fuzzy_skin")) {
        "disabled_fuzzy", "" -> "Off"; "none" -> "Painted areas only"; "external" -> "On the outside"; "hole" -> "In holes"; "all" -> "Outside and holes"; "allwalls" -> "On every wall"
        else -> value("fuzzy_skin")
    }, onOpen = { s.processPage = fuzzyPage.id })
    FeatureRow(multiPage, when {
        s.slots.size < 2 -> "One filament"
        s.tower != null -> "${s.slots.size} filaments, with a prime tower"
        else -> "${s.slots.size} filaments"
    }, onOpen = { s.processPage = multiPage.id })
}

@Composable
private fun FeatureRow(page: FeaturePage, status: String, onOpen: () -> Unit, trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(onClickLabel = "Open ${page.title}", onClick = onOpen).padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(page.icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(page.title, style = MaterialTheme.typography.bodyLarge)
                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (trailing != null) {
            VerticalDivider(Modifier.height(32.dp).padding(horizontal = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            Box(Modifier.padding(end = 16.dp)) { trailing() }
        } else Spacer(Modifier.width(16.dp))
    }
}

/** The loaded filaments at a glance, with the way to the sheet that manages them. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SlotsSummary(s: AppState) {
    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
        s.slots.forEachIndexed { i, f ->
            Row(Modifier.heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
                SlotDot(i, f.color, 24.dp)
                Spacer(Modifier.width(12.dp))
                Text(slotName(s, i), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val users = s.slotUsers(i)
                // no model prints with it, yet a setting may send supports, the tower or a kind of line to it
                Text(when { users == 0 && i in s.settingSlots -> "supports or features"; users == 0 -> "not used"; users == 1 -> "1 model"; else -> "$users models" },
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (s.slots.size == 1) Hint("With one filament there is nothing to change during a print. Add another to print in several colours or materials, then give each model its filament from the plate.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (s.slots.size < AppState.MAX_SLOTS) FilledTonalButton(onClick = { s.addSlot(); s.sheet = Sheet.Filament }, contentPadding = PaddingValues(horizontal = 14.dp)) {
                Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add filament")
            }
            TextButton(onClick = { s.sheet = Sheet.Filament }) { Text("Colours and materials") }
        }
    }
}

@Composable
private fun MoreFilamentsHint(s: AppState, text: String) {
    Column(Modifier.padding(horizontal = 8.dp)) {
        Hint(text)
        TextButton(onClick = { s.sheet = Sheet.Filament }) { Text("Filaments") }
    }
}

/** Where the prime tower stands for the plate as it is. */
@Composable
private fun TowerStatus(s: AppState) {
    val t = s.tower
    Hint2(when {
        s.slots.size < 2 -> "It is only printed when a plate uses more than one filament."
        t != null -> "On this plate it is about %.0f × %.0f mm. Long-press it on the plate and drag to move it.".format(t.w, t.d)
        s.objects.isEmpty() -> "It appears on the plate once there are models that use two filaments."
        else -> "This plate doesn't print one as it is: it takes two filaments in use."
    })
}

@Composable
internal fun Hint2(text: String) {
    Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
        Icon(Icons.Outlined.Info, null, Modifier.size(16.dp).padding(top = 2.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A switch of the app's own, for what the desktop keeps outside the presets. */
@Composable
internal fun AppSwitchRow(label: String, help: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).heightIn(min = 56.dp).padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(help, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked, null)
    }
}

/** A number that belongs to the project rather than to a preset (Orca keeps the flush multiplier there). */
@Composable
fun ProjectNumberRow(s: AppState, key: String, label: String, default: String, help: String) {
    val edits = s.overrides["project"]!!
    val shown = edits[key] ?: default
    var text by remember(shown) { mutableStateOf(shown) }
    var showHelp by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    fun commit() {
        if (text == shown) return
        val v = text.trim().replace(',', '.').toFloatOrNull()
        if (v == null || v < 0f || v > 10f) { text = shown; return }
        val clean = if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()
        s.setOverride("project", key, if (clean == default) null else clean)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f).clickable { showHelp = !showHelp }, style = MaterialTheme.typography.bodyMedium,
                color = if (edits.containsKey(key)) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            OutlinedTextField(text, { text = it }, Modifier.width(132.dp).onFocusChanged { if (!it.isFocused) commit() }, singleLine = true,
                prefix = { Text("×", style = MaterialTheme.typography.labelSmall) }, textStyle = MaterialTheme.typography.bodyMedium, shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }))
        }
        if (showHelp) Text(help, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
    }
}
