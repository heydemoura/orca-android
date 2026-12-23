package app.orcamobile.ui

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.orcamobile.AppState
import app.orcamobile.ArtUse
import app.orcamobile.Sheet

// Text, and drawings out of SVG files, as something to print: on a model (raised, or cut into it) or by themselves. What
// they are is set here; where they go on a model is a tap on it afterwards, and their size and place can be changed
// then in the sheet of the model's other shapes (ShapeSheet.kt).

/** A font to show text in; the phone's own when the file can't be used. */
@Composable
internal fun fontFamily(path: String): FontFamily = remember(path) {
    runCatching { FontFamily(android.graphics.Typeface.createFromFile(path)) }.getOrDefault(FontFamily.Default)
}

@Composable
fun ArtSheet(s: AppState) {
    val d = s.artDraft ?: run { s.sheet = Sheet.None; return }
    var fonts by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    BackHandler(fonts) { fonts = false }
    if (fonts) { FontList(s, d.font, onBack = { fonts = false }) { s.artDraft = d.copy(font = it); fonts = false }; return }
    val on = s.objects.firstOrNull { it.id == d.on }
    Column(Modifier.fillMaxWidth().imePadding()) {
        SheetTitle(if (d.svg != null) d.name else if (d.edit >= 0) "Change the text" else "Text", if (on != null) "On ${on.name}" else "A model of its own")
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            if (d.svg == null) {
                OutlinedTextField(d.text, { s.artDraft = d.copy(text = it.take(300)) }, Modifier.fillMaxWidth(), label = { Text("What it says") }, minLines = 1, maxLines = 4, shape = RoundedCornerShape(12.dp))
                val family = fontFamily(d.font)
                Text(d.text.ifBlank { "Abc 123" }, Modifier.fillMaxWidth().padding(vertical = 12.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(16.dp),
                    fontFamily = family, fontSize = 30.sp, lineHeight = 36.sp, letterSpacing = (30 * d.gap / 100).sp, fontWeight = if (d.bold) FontWeight.Bold else FontWeight.Normal,
                    textAlign = when (d.align) { 0 -> TextAlign.Start; 2 -> TextAlign.End; else -> TextAlign.Center }, maxLines = 4, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (d.text.isBlank()) 0.4f else 1f))
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { focus.clearFocus(); fonts = true }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Font", Modifier.width(64.dp), style = MaterialTheme.typography.labelLarge)
                    Text(s.allFonts.firstOrNull { it.path == d.font }?.name ?: "Choose one", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(d.bold, { s.artDraft = d.copy(bold = !d.bold) }, { Text("Thicker") })
                    if ('\n' in d.text.trim()) listOf("Left", "Middle", "Right").forEachIndexed { i, label -> FilterChip(d.align == i, { s.artDraft = d.copy(align = i) }, { Text(label) }) }
                }
                LabeledSlider("Spacing", d.gap, -10f..60f, "%", step = 1f, format = { "%.0f".format(it) }) { s.artDraft = d.copy(gap = it.coerceIn(-30f, 200f)) }
            }
            if (d.edit < 0) {
                if (on != null) {
                    SectionLabel("How it goes on the model")
                    val uses = if (d.svg == null) ArtUse.entries.toList() else ArtUse.entries - ArtUse.Alone
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        uses.forEachIndexed { i, u ->
                            SegmentedButton(d.use == u, { s.artDraft = d.copy(use = u) }, SegmentedButtonDefaults.itemShape(i, uses.size), icon = {}) { Text(u.label, maxLines = 1, softWrap = false) }
                        }
                    }
                } else SectionLabel("Its size")
                val coloured = d.coloured && d.use == ArtUse.Raised
                if (d.inks.size > 1) {
                    InkChoice(d.inks, d.leave) { s.artDraft = d.copy(leave = it) }
                    if (d.use == ArtUse.Raised) AppSwitchRow("In its colours", "Each colour gets a filament of its own. Otherwise it is all one piece.", d.coloured) { s.artDraft = d.copy(coloured = it) }
                }
                if (d.use != ArtUse.Alone && !coloured) AppSwitchRow("Follow the surface", "It bends round the model instead of lying flat: for a cup, a vase or a corner.", d.wrap) { s.artDraft = d.copy(wrap = it) }
                LabeledSlider("Height", d.height, 2f..60f, "mm", step = 0.5f, format = ::mm) { s.artDraft = d.copy(height = it.coerceIn(1f, 500f)) }
                LabeledSlider(if (d.use == ArtUse.Alone) "Thick" else if (d.use == ArtUse.Raised) "Raised" else "Deep", d.depth, 0.2f..10f, "mm", step = 0.1f, format = ::mm) { s.artDraft = d.copy(depth = it.coerceIn(0.1f, 100f)) }
                if (d.svg != null && coloured) Hint("In its colours it lies flat: it can't follow a round surface.")
                else if (d.svg != null) Hint("Everything filled or outlined in the drawing becomes one shape.")
            }
        }
        // always in sight, however long the sheet is on a small phone
        Button(onClick = { focus.clearFocus(); s.artDraft?.let { s.makeArt(it) } }, enabled = if (d.svg != null) d.inks.size < 2 || d.leave.size < d.inks.size else d.text.isNotBlank(), modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 16.dp), contentPadding = PaddingValues(vertical = 14.dp)) {
            Text(if (d.edit >= 0) "Change it" else if (d.use == ArtUse.Alone) "Put it on the plate" else "Next: tap where it goes", fontWeight = FontWeight.SemiBold)
        }
    }
}

/** The colours of a drawing, each to be tapped off and on: a background nobody wants, for one. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InkChoice(inks: List<Int>, leave: Set<Int>, onLeave: (Set<Int>) -> Unit) {
    SectionLabel("Its colours")
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        inks.forEachIndexed { i, c ->
            val on = c !in leave
            FilterChip(on, { onLeave(if (on) leave + c else leave - c) }, { InkDot(c) }, Modifier.semantics { contentDescription = "Colour ${i + 1}, ${"#%06X".format(c and 0xFFFFFF)}" },
                leadingIcon = if (on) ({ Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) }) else null)
        }
    }
    Hint(if (leave.isEmpty()) "Tap a colour to leave it out, a background for one." else if (leave.size == inks.size) "At least one colour has to stay." else "What is left out isn't printed. What lay over it stays.")
}

@Composable
internal fun InkDot(color: Int) = Box(Modifier.size(22.dp).clip(CircleShape).background(Color(color)).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))

@Composable
private fun FontList(s: AppState, chosen: String, onBack: () -> Unit, onPick: (String) -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) { s.bringFont(uri); onBack() } }
    Column(Modifier.fillMaxHeight(0.9f)) {
        SheetTitle("Font", null, onBack)
        LazyColumn(Modifier.weight(1f)) {
            item {
                ListItem(headlineContent = { Text("Bring in a font") }, supportingContent = { Text("A TTF or OTF file") }, leadingContent = { Icon(Icons.Outlined.FileOpen, null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent), modifier = Modifier.clickable { picker.launch(arrayOf("*/*")) })
            }
            items(s.allFonts, key = { it.path }) { f ->
                ListItem(headlineContent = { Text(f.name, fontFamily = fontFamily(f.path), fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { if (f.path == chosen) Icon(Icons.Filled.Check, "In use") },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent), modifier = Modifier.clickable { onPick(f.path) })
            }
        }
    }
}
