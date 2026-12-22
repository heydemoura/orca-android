package app.orcamobile.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orcamobile.AppState
import kotlinx.coroutines.delay

// Several plates: a project can hold more than one plate, each sliced and printed on its own. One is on screen at a
// time; this strip, there once a project has two, goes from one to another (see "several plates" in AppState).

/** How many models a plate holds, as the strip and the dialogs say it. */
private fun modelsOn(n: Int) = when (n) { 0 -> "Empty"; 1 -> "1 model"; else -> "$n models" }

/**
 * The plates of the project side by side, the one in view marked. A tap on another shows it; a tap on the one in
 * view opens what can be done with it. The last pill adds a plate.
 */
@Composable
fun PlateStrip(s: AppState) {
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    // The plate in view stays in sight: a new one is added at the far end of the row. The row only moves when it has to.
    LaunchedEffect(s.plateAt, s.plates.size) {
        withFrameNanos { }
        val info = list.layoutInfo
        val pill = info.visibleItemsInfo.firstOrNull { it.index == s.plateAt }
        if (pill == null || pill.offset < info.viewportStartOffset || pill.offset + pill.size > info.viewportEndOffset - info.afterContentPadding)
            runCatching { list.animateScrollToItem(s.plateAt) }
    }
    val quiet = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
    LazyRow(
        Modifier.fillMaxWidth(), state = list, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(s.plates, key = { _, p -> p.id }) { i, _ ->
            val on = i == s.plateAt
            val n = s.plateModels(i)
            Box {
                Surface(
                    onClick = { if (on) menu = true else s.showPlate(i) }, shape = RoundedCornerShape(14.dp), tonalElevation = 2.dp,
                    color = if (on) MaterialTheme.colorScheme.secondaryContainer else quiet,
                    contentColor = if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                    // marked the way the filament in view is in its row
                    border = if (on) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                    modifier = Modifier.semantics { selected = on; role = Role.Tab },
                ) {
                    Row(Modifier.heightIn(min = 48.dp).padding(start = 14.dp, end = if (on) 4.dp else 14.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.widthIn(max = 150.dp)) {
                            Text(s.plateName(i), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            // the plate in view has its models read at start-up: until then it isn't known to be empty
                            Text(if (on && !s.plateReady) "Opening" else modelsOn(n) + if (s.plates[i].id in s.results) " · sliced" else "", style = MaterialTheme.typography.labelSmall, maxLines = 1,
                                color = if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (on) Icon(Icons.Filled.ArrowDropDown, "Rename, copy or remove this plate")
                    }
                }
                if (on) DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = { menu = false; renaming = true })
                    DropdownMenuItem(text = { Text("Duplicate") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, onClick = { menu = false; s.duplicatePlate() })
                    // an empty plate is quick to add again; one with models is asked about first, as nothing brings it back
                    DropdownMenuItem(text = { Text("Remove plate") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                        onClick = { menu = false; if (n > 0) removing = true else s.removePlate() })
                }
            }
        }
        item(key = "add") {
            Surface(onClick = { s.addPlate() }, shape = RoundedCornerShape(14.dp), color = quiet, tonalElevation = 2.dp) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Icon(Icons.Filled.Add, "Add a plate") }
            }
        }
    }

    val at = s.plateAt
    if (renaming) PlateNameDialog(s) { renaming = false }
    if (removing) {
        val n = s.plateModels(at)
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("Remove ${s.plateName(at)}?") },
            text = {
                Text((if (n == 1) "Its model comes" else "Its $n models come") + " off the project, with the changes made to " + (if (n == 1) "it" else "them") +
                    " here. The other plates stay as they are.")
            },
            confirmButton = { TextButton(onClick = { removing = false; s.removePlate() }) { Text("Remove plate") } },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("Cancel") } },
        )
    }
}

/** A name for the plate in view. Left empty, the plate goes by its number again. */
@Composable
private fun PlateNameDialog(s: AppState, onDone: () -> Unit) {
    val i = s.plateAt
    val start = s.plateName(i)
    // the name comes selected, with the keyboard up: typing replaces it
    var field by remember { mutableStateOf(TextFieldValue(start, TextRange(0, start.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(120); runCatching { focus.requestFocus() } }
    fun confirm() { s.renamePlate(field.text); onDone() }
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
