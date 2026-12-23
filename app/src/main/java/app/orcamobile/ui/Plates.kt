package app.orcamobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.orcamobile.AppState
import app.orcamobile.LayerOrder
import app.orcamobile.PlateTab
import app.orcamobile.Sheet
import kotlinx.coroutines.delay
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed

// Several plates: a project can hold more than one plate, each sliced and printed on its own. One is on screen at a
// time; the strip, there once a project has two, goes from one to another, and a sheet shows them all with their
// pictures (see "several plates" in AppState).

/** How many models a plate holds, as the strip and the dialogs say it. */
private fun modelsOn(n: Int) = when (n) { 0 -> "Empty"; 1 -> "1 model"; else -> "$n models" }

/** What a plate has of its own, in a few words; null for nothing. */
@Composable
private fun ownOf(s: AppState, p: PlateTab, beds: List<Pair<String, String>>): String? = listOfNotNull(
    p.settings[PlateTab.BED]?.let { v -> beds.firstOrNull { it.first == v }?.second ?: v },
    when (p.settings[PlateTab.ORDER]) { "by object" -> "One by one"; "by layer" -> "Layer by layer"; else -> null },
    when (p.settings[PlateTab.SPIRAL]) { "1" -> "Spiral vase"; "0" -> "No spiral vase"; else -> null },
    if (p.firstOrder != null || p.otherOrders.isNotEmpty()) "Filament order" else null,
    if (s.twoNozzles && p.nozzles != null) "Own nozzles" else null,
).joinToString(" · ").ifEmpty { null }

/** Where the tabs of the plates are in the window, for a model that is dragged onto one: the last is the one that adds a plate. */
object PlateTabs {
    private val spots = HashMap<Long, Pair<Int, Rect>>()
    fun put(id: Long, index: Int, r: Rect) { spots[id] = index to r }
    fun drop(id: Long) { spots.remove(id) }
    /** The place among the plates of the tab at a point of the window, or -1. A little above it counts too: the finger hides it otherwise. */
    fun at(x: Float, y: Float): Int = spots.values.firstOrNull { (_, r) -> x >= r.left - r.height * 0.1f && x <= r.right + r.height * 0.1f && y >= r.top - r.height * 0.4f && y <= r.bottom + r.height * 0.4f }?.first ?: -1
}

@Composable
private fun Modifier.dropSpot(id: Long, index: Int): Modifier {
    DisposableEffect(id) { onDispose { PlateTabs.drop(id) } }
    return onGloballyPositioned { PlateTabs.put(id, index, it.boundsInWindow()) }
}

/** The dialogs that a plate's menu leads to: what to do with which plate. */
private enum class PlateTask { Rename, Remove }

/** What can be done with plate [i], as the lines of a menu. */
@Composable
private fun PlateMenuItems(s: AppState, i: Int, close: () -> Unit, onSettings: () -> Unit, onTask: (PlateTask) -> Unit) {
    val p = s.plates.getOrNull(i) ?: return
    DropdownMenuItem(text = { Text("Plate settings") }, leadingIcon = { Icon(Icons.Outlined.Tune, null) }, onClick = { close(); onSettings() })
    DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = { close(); onTask(PlateTask.Rename) })
    DropdownMenuItem(text = { Text("Duplicate") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, onClick = { close(); s.duplicatePlate(i) })
    DropdownMenuItem(text = { Text(if (p.locked) "Unlock" else "Lock") }, leadingIcon = { Icon(if (p.locked) Icons.Outlined.LockOpen else Icons.Outlined.Lock, null) }, onClick = { close(); s.lockPlate(i, !p.locked) })
    if (i > 0) DropdownMenuItem(text = { Text("Move before ${s.plateName(i - 1)}", maxLines = 1, overflow = TextOverflow.Ellipsis) }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.ArrowBack, null) }, onClick = { close(); s.movePlate(i, i - 1) })
    if (i < s.plates.size - 1) DropdownMenuItem(text = { Text("Move after ${s.plateName(i + 1)}", maxLines = 1, overflow = TextOverflow.Ellipsis) }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.ArrowForward, null) }, onClick = { close(); s.movePlate(i, i + 1) })
    // an empty plate is quick to add again; one with models is asked about first, as nothing brings it back
    if (s.plates.size > 1) DropdownMenuItem(text = { Text("Remove plate") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) }, onClick = { close(); if (s.plateModels(i) > 0) onTask(PlateTask.Remove) else s.removePlate(i) })
}

/** The dialog for [task] on the plate with [id]. */
@Composable
private fun PlateDialog(s: AppState, id: Long, task: PlateTask, onDone: () -> Unit) {
    val i = s.plates.indexOfFirst { it.id == id }
    if (i < 0) { onDone(); return }
    if (task == PlateTask.Rename) { PlateNameDialog(s, i, onDone); return }
    val n = s.plateModels(i)
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Remove ${s.plateName(i)}?") },
        text = {
            Text((if (n == 1) "Its model comes" else "Its $n models come") + " off the project, with the changes made to " + (if (n == 1) "it" else "them") +
                " here. The other plates stay as they are.")
        },
        confirmButton = { TextButton(onClick = { onDone(); s.removePlate(i) }) { Text("Remove plate") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/**
 * The plates of the project side by side, the one in view marked. A tap on another shows it; a tap on the one in
 * view opens what can be done with it. The last pill adds a plate. While a model is dragged, it can be let go over
 * another plate's pill to go there, or over the last one to go to a new plate.
 */
@Composable
fun PlateStrip(s: AppState) {
    var menu by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Pair<Long, PlateTask>?>(null) }
    val list = rememberLazyListState()
    // The plate in view stays in sight: a new one is added at the far end of the row. The row only moves when it has to.
    LaunchedEffect(s.plateAt, s.plates.size) {
        withFrameNanos { }
        val info = list.layoutInfo
        val pill = info.visibleItemsInfo.firstOrNull { it.index == s.plateAt }
        if (pill == null || pill.offset < info.viewportStartOffset || pill.offset + pill.size > info.viewportEndOffset - info.afterContentPadding)
            runCatching { list.animateScrollToItem(s.plateAt) }
    }
    // a model held over the row near one of its ends: it runs on that way, to the plates out of sight
    val run = if (s.dropAt < 0) 0 else if (s.dragX in 0f..0.14f) -1 else if (s.dragX > 0.86f) 1 else 0
    val step = with(LocalDensity.current) { 5.dp.toPx() }
    LaunchedEffect(run) { if (run != 0) while (true) { withFrameNanos { }; list.scrollBy(run * step) } }
    val quiet = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
    if (s.carrying) Surface(shape = RoundedCornerShape(12.dp), color = quiet, modifier = Modifier.padding(horizontal = 16.dp)) {
        Text(when {
            s.dropAt < 0 && s.dropOver >= 0 -> "Let go to move it to ${s.plateName(s.dropOver)}"
            s.dropAt < 0 || s.dropAt == s.plateAt -> if (s.platesAround) "Let go on another plate to move it there" else "Let go over a plate's tab to move it there"
            s.dropAt >= s.plates.size -> "Let go to put it on a new plate"
            else -> "Let go to move it to ${s.plateName(s.dropAt)}"
        }, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
    if (s.plates.size > 1) Surface(
        checked = s.allPlates, onCheckedChange = { s.showAllPlates(it) }, shape = RoundedCornerShape(14.dp), tonalElevation = 2.dp,
        color = if (s.allPlates) MaterialTheme.colorScheme.secondaryContainer else quiet, contentColor = if (s.allPlates) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
        border = if (s.allPlates) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null, modifier = Modifier.padding(start = 12.dp),
    ) { Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Icon(Icons.Outlined.GridView, "Every plate in the view") } }
    LazyRow(
        Modifier.weight(1f), state = list, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(s.plates, key = { _, p -> p.id }) { i, p ->
            val on = i == s.plateAt
            val n = s.plateModels(i)
            val under = s.carrying && s.dropAt == i && !on
            Box {
                Surface(
                    onClick = { if (on) menu = true else s.showPlate(i) }, shape = RoundedCornerShape(14.dp), tonalElevation = 2.dp,
                    color = if (under) MaterialTheme.colorScheme.primary else if (on) MaterialTheme.colorScheme.secondaryContainer else quiet,
                    contentColor = if (under) MaterialTheme.colorScheme.onPrimary else if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                    // marked the way the filament in view is in its row
                    border = if (on) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                    modifier = Modifier.dropSpot(p.id, i).semantics { selected = on; role = Role.Tab },
                ) {
                    Row(Modifier.heightIn(min = 48.dp).padding(start = 14.dp, end = if (on) 4.dp else 14.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.widthIn(max = 150.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(s.plateName(i), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (p.settings.isNotEmpty()) Icon(Icons.Outlined.Tune, "Has settings of its own", Modifier.padding(start = 4.dp).size(14.dp))
                                if (p.locked) Icon(Icons.Outlined.Lock, "Locked", Modifier.padding(start = 4.dp).size(14.dp))
                            }
                            // the plate in view has its models read at start-up: until then it isn't known to be empty
                            Text(if (on && !s.plateReady) "Opening" else modelsOn(n) + if (p.id in s.results) " · sliced" else "", style = MaterialTheme.typography.labelSmall, maxLines = 1,
                                color = if (on || under) LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (on) Icon(Icons.Filled.ArrowDropDown, "What to do with this plate")
                    }
                }
                if (on) DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    PlateMenuItems(s, i, { menu = false }, onSettings = { s.plateSettingsOf = p.id; s.sheet = Sheet.Plates }) { task = p.id to it }
                    DropdownMenuItem(text = { Text("All plates") }, leadingIcon = { Icon(Icons.Outlined.Dashboard, null) }, onClick = { menu = false; s.sheet = Sheet.Plates })
                }
            }
        }
        item(key = "add") {
            val under = s.carrying && s.dropAt >= s.plates.size
            Surface(onClick = { s.addPlate() }, shape = RoundedCornerShape(14.dp), color = if (under) MaterialTheme.colorScheme.primary else quiet,
                contentColor = if (under) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface, tonalElevation = 2.dp, modifier = Modifier.dropSpot(-1L, s.plates.size)) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Icon(Icons.Filled.Add, "Add a plate") }
            }
        }
    }
    }
    task?.let { (id, t) -> PlateDialog(s, id, t) { task = null } }
}

/** All plates of the project with their pictures: to go to one, put them in another order, and give one settings of its own. */
@Composable
fun PlatesSheet(s: AppState) {
    var beds by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    LaunchedEffect(Unit) { beds = bedChoices(s) }
    DisposableEffect(Unit) { onDispose { s.plateSettingsOf = null } }
    val at = s.plates.indexOfFirst { it.id == s.plateSettingsOf }
    BackHandler(at >= 0) { s.plateSettingsOf = null }
    Column { if (at >= 0) PlateSettings(s, at, beds) { s.plateSettingsOf = null } else PlateGrid(s, beds) }
}

@Composable
private fun PlateGrid(s: AppState, beds: List<Pair<String, String>>) {
    var task by remember { mutableStateOf<Pair<Long, PlateTask>?>(null) }
    val grid = rememberLazyGridState(initialFirstVisibleItemIndex = s.plateAt)
    // drawn again when one is added or copied; what hasn't changed isn't
    LaunchedEffect(s.plates.map { it.id }, s.plateReady) { s.drawPlates() }
    var held by remember { mutableStateOf<Long?>(null) }
    // where the finger is in the list, and how far into the held plate it took hold of it
    var finger by remember { mutableStateOf(Offset.Zero) }
    var grip by remember { mutableStateOf(Offset.Zero) }
    val haptic = LocalHapticFeedback.current
    fun origin() = Offset(0f, grid.layoutInfo.beforeContentPadding.toFloat())
    // the held plate takes the place of the one it lies over
    fun settle() {
        val id = held ?: return
        val cells = grid.layoutInfo.visibleItemsInfo
        val from = s.plates.indexOfFirst { it.id == id }
        val mine = cells.firstOrNull { it.key == id }
        // not laid out yet since it last changed places: what is known of the places is out of date
        if (from < 0 || mine != null && mine.index != from) return
        val at = finger - grip - origin()
        val size = mine?.size ?: cells.firstOrNull()?.size ?: return
        val x = at.x + size.width / 2; val y = at.y + size.height / 2
        val over = cells.firstOrNull { it.key is Long && it.key != id && x >= it.offset.x && x < it.offset.x + it.size.width && y >= it.offset.y && y < it.offset.y + it.size.height } ?: return
        if (s.plates.getOrNull(over.index)?.id != over.key) return
        // the list would follow its first plate when that one moves
        val top = grid.firstVisibleItemIndex; val into = grid.firstVisibleItemScrollOffset
        s.movePlate(from, over.index, done = false)
        if (from <= top || over.index <= top) grid.requestScrollToItem(top, into)
    }
    // held near the upper or lower end, the plates out of sight come in
    val tall = grid.layoutInfo.viewportSize.height
    val run = if (held == null || tall == 0) 0 else if (finger.y < tall * 0.1f) -1 else if (finger.y > tall * 0.9f) 1 else 0
    val step = with(LocalDensity.current) { 6.dp.toPx() }
    LaunchedEffect(run) { if (run != 0) while (true) { withFrameNanos { }; grid.scrollBy(run * step); settle() } }
    SheetTitle("Plates", if (s.plates.size > 1) "Hold a plate and drag it to change the order" else "Each plate is sliced and printed on its own")
    LazyVerticalGrid(
        // while a plate is held the finger moves it, not the list or the sheet
        GridCells.Adaptive(150.dp), state = grid, userScrollEnabled = held == null, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth().pointerInput(Unit) {
            detectDragGesturesAfterLongPress(
                onDragStart = { p ->
                    val it = grid.layoutInfo.visibleItemsInfo.firstOrNull { c -> p.x >= c.offset.x && p.x < c.offset.x + c.size.width && p.y - grid.layoutInfo.beforeContentPadding >= c.offset.y && p.y - grid.layoutInfo.beforeContentPadding < c.offset.y + c.size.height }
                    held = it?.key as? Long; finger = p
                    if (it != null) grip = p - origin() - Offset(it.offset.x.toFloat(), it.offset.y.toFloat())
                    if (held != null) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                },
                onDrag = { change, _ ->
                    if (held == null) return@detectDragGesturesAfterLongPress
                    change.consume(); finger = change.position; settle()
                },
                onDragEnd = { held = null; s.movePlate(-1, -1) },
                onDragCancel = { held = null; s.movePlate(-1, -1) },
            )
        },
    ) {
        gridItemsIndexed(s.plates, key = { _, p -> p.id }) { i, p ->
            val mine = held == p.id
            PlateCard(s, i, p, beds, if (mine) Modifier.zIndex(1f).graphicsLayer {
                val cell = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == p.id }
                if (cell != null) { val at = finger - grip - origin(); translationX = at.x - cell.offset.x; translationY = at.y - cell.offset.y }
                 scaleX = 1.03f; scaleY = 1.03f; shadowElevation = 12.dp.toPx(); shape = RoundedCornerShape(16.dp) } else Modifier.animateItem()) { task = p.id to it }
        }
        item(key = "add") {
            Surface(onClick = { s.addPlate() }, shape = RoundedCornerShape(16.dp), color = Color.Transparent, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.heightIn(min = 96.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(Icons.Filled.Add, null, tint = MaterialTheme.colorScheme.primary); Text("Add a plate", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
    task?.let { (id, t) -> PlateDialog(s, id, t) { task = null } }
}

@Composable
private fun PlateCard(s: AppState, i: Int, p: PlateTab, beds: List<Pair<String, String>>, modifier: Modifier, onTask: (PlateTask) -> Unit) {
    val on = i == s.plateAt
    var menu by remember { mutableStateOf(false) }
    Surface(
        onClick = { s.openPlate(i, preview = false) }, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = if (on) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null, modifier = modifier.semantics { selected = on },
    ) {
        Column {
            // a backdrop that neither a white nor a black filament disappears on
            Box(Modifier.fillMaxWidth().aspectRatio(1.35f).background(if (isSystemInDarkTheme()) MaterialTheme.colorScheme.surfaceBright else MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
                val picture = s.platePictures[p.id]
                if (picture != null && s.plateModels(i) > 0) Image(picture, null, Modifier.fillMaxSize().padding(6.dp))
                else if (s.plateModels(i) == 0) Text("Empty", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (p.locked) Icon(Icons.Outlined.Lock, "Locked", Modifier.align(Alignment.TopStart).padding(8.dp).size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text(s.plateName(i), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(modelsOn(s.plateModels(i)) + if (p.id in s.results) " · sliced" else "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    ownOf(s, p, beds)?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "What to do with ${s.plateName(i)}") }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) { PlateMenuItems(s, i, { menu = false }, onSettings = { s.plateSettingsOf = p.id }, onTask) }
                }
            }
        }
    }
}

/** What plate [i] prints with in place of the project's settings, as the desktop's plate settings. */
@Composable
private fun PlateSettings(s: AppState, i: Int, beds: List<Pair<String, String>>, onBack: () -> Unit) {
    val p = s.plates[i]
    SheetTitle(s.plateName(i), "What this plate prints with in place of the project's settings", onBack)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        if (s.multiBed || PlateTab.BED in p.settings) {
            val now = beds.firstOrNull { it.first == s.bedType }?.second ?: s.bedType
            SettingRow("Build plate", (if (PlateTab.BED in p.settings) "Decides" else "The project uses the $now. It decides") + " which bed temperature is used") {
                ChoicePicker(listOf("" to "Like the project") + beds, p.settings[PlateTab.BED].orEmpty()) { s.setPlateSetting(i, PlateTab.BED, it.ifEmpty { null }) }
            }
        }
        SettingRow("Print order", if (p.settings[PlateTab.ORDER] == "by object") "Each model is finished before the next begins. The print head needs ${kotlin.math.ceil(s.gapOn(i)).toInt()} mm between them; Arrange plate makes that room." else "One by one finishes each model before the next begins") {
            ChoicePicker(listOf("" to "Like the process", "by layer" to "Layer by layer", "by object" to "One by one"), p.settings[PlateTab.ORDER].orEmpty()) { s.setPlateSetting(i, PlateTab.ORDER, it.ifEmpty { null }) }
        }
        // Orca's own rule; it refuses to slice otherwise
        val alone = p.settings[PlateTab.SPIRAL] == "1" && s.plateModels(i) > 1 && p.settings[PlateTab.ORDER] != "by object"
        SettingRow("Spiral vase", "One wall that climbs without a seam, no top and no infill" + if (alone) ". With several models the print order has to be one by one." else "") {
            ChoicePicker(listOf("" to "Like the process", "1" to "On", "0" to "Off"), p.settings[PlateTab.SPIRAL].orEmpty()) { s.setPlateSetting(i, PlateTab.SPIRAL, it.ifEmpty { null }) }
        }
        if (s.slots.size > 1 || p.firstOrder != null || p.otherOrders.isNotEmpty()) FilamentOrder(s, i, p)
        if (s.twoNozzles) FilamentNozzles(s, i, p)
        Row(Modifier.fillMaxWidth().toggleable(p.locked, role = Role.Switch) { s.lockPlate(i, it) }.padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Locked", style = MaterialTheme.typography.bodyLarge)
                Text("Its models can't be dragged, and nothing arranges them", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(p.locked, null)
        }
    }
}

/** Which of a printer's two nozzles prints each filament on plate [i]. */
@Composable
private fun FilamentNozzles(s: AppState, i: Int, p: PlateTab) {
    val now = p.nozzles?.let { of -> List(s.slots.size) { of.getOrElse(it) { 1 } } }
    // what Orca chose the last time is where one's own choice starts
    val found = s.results[p.id]?.usage.orEmpty()
    SettingRow("Nozzles", if (now == null) "Automatic shares the filaments out so that the least is purged" else "Your own choice can purge more than the automatic one") {
        ChoicePicker(listOf("" to "Automatic", "own" to "My own"), if (now == null) "" else "own") { v ->
            s.setFilamentNozzles(i, if (v.isEmpty()) null else now ?: List(s.slots.size) { k -> found.firstOrNull { it.slot == k }?.nozzle?.takeIf { it in 1..2 } ?: 1 })
        }
    }
    now?.forEachIndexed { k, nozzle ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            SlotDot(k, s.slots[k].color, 28.dp)
            Text(slotName(s, k), Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            SingleChoiceSegmentedButtonRow {
                listOf("Left", "Right").forEachIndexed { side, name ->
                    SegmentedButton(nozzle == side + 1, { s.setFilamentNozzles(i, now.mapIndexed { x, it -> if (x == k) side + 1 else it }) }, SegmentedButtonDefaults.itemShape(side, 2)) { Text(name) }
                }
            }
        }
    }
}

/** In which order plate [i] uses the filaments: on its first layer, and on ranges of the layers after it. */
@Composable
private fun FilamentOrder(s: AppState, i: Int, p: PlateTab) {
    val n = s.slots.size
    val first = p.firstOrder?.let { PlateTab.complete(it, n) }
    val others = p.otherOrders.map { it.copy(order = PlateTab.complete(it.order, n)) }
    val choices = listOf("" to "Automatic", "own" to "My own")
    SettingRow("First layer filament order", if (first == null) "Automatic starts with the filament that covers the largest areas" else "Hold a filament and drag it. The leftmost prints first") {
        ChoicePicker(choices, if (first == null) "" else "own") { s.setFilamentOrder(i, if (it.isEmpty()) null else first ?: (1..n).toList(), others) }
    }
    if (first != null) OrderRow(s, first) { s.setFilamentOrder(i, it, others) }
    SettingRow("Other layers filament order", if (others.isEmpty()) "Automatic changes filament with the least purging" else "Your own order can purge more than the automatic one") {
        ChoicePicker(choices, if (others.isEmpty()) "" else "own") { s.setFilamentOrder(i, first, if (it.isEmpty()) emptyList() else others.ifEmpty { listOf(LayerOrder(2, LayerOrder.LAST, first ?: (1..n).toList())) }) }
    }
    fun change(k: Int, o: LayerOrder?) = s.setFilamentOrder(i, first, others.mapIndexedNotNull { x, it -> if (x == k) o else it })
    others.forEachIndexed { k, o ->
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            LayerBox("From layer", o.from, null, Modifier.weight(1f)) { v -> val from = (v ?: 2).coerceAtLeast(2); change(k, o.copy(from = from, to = maxOf(from, o.to))) }
            Spacer(Modifier.width(12.dp))
            LayerBox("To layer", o.to.takeIf { it < LayerOrder.LAST }, "Last", Modifier.weight(1f)) { v -> change(k, o.copy(to = v?.coerceAtLeast(o.from) ?: LayerOrder.LAST)) }
            IconButton(onClick = { change(k, null) }) { Icon(Icons.Outlined.Delete, "Remove these layers") }
        }
        OrderRow(s, o.order) { change(k, o.copy(order = it)) }
    }
    if (others.isNotEmpty()) {
        if (others.size > 1) Text("Where two ranges overlap, the lower one in this list counts. Layers in none are automatic.", Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (others.size < 8) TextButton(onClick = { s.setFilamentOrder(i, first, others + LayerOrder(2, LayerOrder.LAST, others.last().order)) }, Modifier.padding(horizontal = 8.dp)) {
            Icon(Icons.Filled.Add, null); Spacer(Modifier.width(8.dp)); Text("Add another range")
        }
    }
}

/** The number of a layer; [none] stands in the box while it has no number and nobody types there. It counts once typed: with the keyboard's Done, or when the box is left. */
@Composable
private fun LayerBox(label: String, value: Int?, none: String?, modifier: Modifier, onSet: (Int?) -> Unit) {
    var text by remember(value) { mutableStateOf(value?.toString() ?: "") }
    var had by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    fun set() { val v = text.toIntOrNull(); if (v != value && (v != null || none != null)) onSet(v); if (v == null && none == null) text = value?.toString() ?: "" }
    OutlinedTextField(if (text.isEmpty() && !had && none != null) none else text, { t -> text = t.filter { it.isDigit() }.take(6) }, modifier.onFocusChanged { if (had && !it.isFocused) set(); had = it.isFocused }, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }))
}

/** The filaments (from 1) in a row that a finger puts in another order: hold one and drag it to its place. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OrderRow(s: AppState, order: List<Int>, onOrder: (List<Int>) -> Unit) {
    var now by remember(order) { mutableStateOf(order) }
    val save by rememberUpdatedState(onOrder)
    var held by remember { mutableStateOf<Int?>(null) }
    var finger by remember { mutableStateOf(Offset.Zero) }
    val spots = remember { HashMap<Int, Rect>() }
    val haptic = LocalHapticFeedback.current
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).pointerInput(Unit) {
            detectDragGesturesAfterLongPress(
                onDragStart = { at -> held = spots.entries.firstOrNull { it.value.contains(at) }?.key; finger = at; if (held != null) haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                onDrag = { change, _ ->
                    val h = held ?: return@detectDragGesturesAfterLongPress
                    change.consume(); finger = change.position
                    val over = spots.entries.firstOrNull { it.key != h && it.key in now && it.value.contains(finger) }?.key
                    if (over != null) { val to = now.indexOf(over); now = (now - h).toMutableList().apply { add(to, h) }; haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
                },
                onDragEnd = { if (held != null) save(now); held = null },
                onDragCancel = { if (held != null) save(now); held = null },
            )
        },
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        now.forEachIndexed { at, f -> key(f) {
            val color = s.slots.getOrNull(f - 1)?.color ?: 0
            fun moved(by: Int): Boolean { val o = (now - f).toMutableList().apply { add(at + by, f) }; now = o; onOrder(o); return true }
            Surface(
                shape = RoundedCornerShape(12.dp), color = if (held == f) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                border = if (held == f) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                modifier = Modifier.onGloballyPositioned { c -> spots[f] = c.boundsInParent() }.semantics(mergeDescendants = true) {
                    stateDescription = "${at + 1} of ${now.size}"
                    customActions = listOfNotNull(if (at > 0) CustomAccessibilityAction("Use it earlier") { moved(-1) } else null, if (at < now.size - 1) CustomAccessibilityAction("Use it later") { moved(1) } else null)
                },
            ) { Box(Modifier.size(width = 56.dp, height = 48.dp), contentAlignment = Alignment.Center) { SlotDot(f - 1, color, 30.dp) } }
        } }
    }
}

@Composable
private fun SettingRow(title: String, about: String, control: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.widthIn(max = 190.dp)) { control() }
    }
}

/** A name for plate [i]. Left empty, the plate goes by its number again. */
@Composable
private fun PlateNameDialog(s: AppState, i: Int, onDone: () -> Unit) {
    val start = s.plateName(i)
    // the name comes selected, with the keyboard up: typing replaces it
    var field by remember { mutableStateOf(TextFieldValue(start, TextRange(0, start.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(120); runCatching { focus.requestFocus() } }
    fun confirm() { s.renamePlate(i, field.text); onDone() }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Rename the plate") },
        text = {
            OutlinedTextField(field, { if (it.text.length <= 40) field = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Name") }, singleLine = true,
                supportingText = { Text("Left empty, it is Plate ${i + 1} again.") },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { confirm() }))
        },
        confirmButton = { TextButton(onClick = { confirm() }) { Text("Rename") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}
