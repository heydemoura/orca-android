package app.orcamobile.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import app.orcamobile.net.Bench
import app.orcamobile.net.Mesh
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

// The bed: measured, brought level, and shown the way the printer found it, from above with its numbers or as a landscape.

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BedTab(h: Hand) {
    val b = h.bench
    if (b == null) {
        Card { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp); Spacer(Modifier.width(14.dp)); Text("Asking the printer about its bed", style = MaterialTheme.typography.bodyMedium) } }
        return
    }
    val mesh = b.mesh
    if (b.measures) {
        if (mesh != null) MeshCard(mesh)
        else Card {
            Text("Bed mesh", style = MaterialTheme.typography.titleSmall)
            Text("The bed hasn't been measured yet. Once it is, its shape shows here, and the printer makes up for it while it prints.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
        }
        MeasureCard(h, b)
        if (b.meshes.isNotEmpty()) Card {
            Text("Kept in the printer", style = MaterialTheme.typography.titleSmall)
            FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (n in b.meshes) FilterChip(mesh?.inUse == true && mesh.name == n, { h.run("mesh") { h.moon.useMesh(n) } }, enabled = h.free, label = { Text(n) })
                FilterChip(mesh?.inUse != true, { h.run("mesh") { h.moon.useMesh(null) } }, enabled = h.free, label = { Text("Use none") })
            }
            Hint("What is chosen here counts until the printer homes or a print chooses for itself.", Modifier.padding(top = 4.dp))
        }
    } else Card {
        Text("Bed mesh", style = MaterialTheme.typography.titleSmall)
        Text("This printer isn't set up to measure its bed: Klipper's configuration has no bed_mesh section.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
    }
    if (b.straightens != null) Card {
        val gantry = b.straightens == "QUAD_GANTRY_LEVEL"
        Text(if (gantry) "Level the gantry" else "Level the bed's motors", style = MaterialTheme.typography.titleSmall)
        Text("The printer measures several points and turns each motor by itself until ${if (gantry) "the gantry" else "the bed"} is straight. Do this before the bed is measured.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
        Hint(if (b.straight) "Done since the motors were last let go." else "Not done since the motors were last let go.", Modifier.padding(top = 4.dp))
        FilledTonalButton(onClick = { h.run("straighten") { h.moon.straighten() } }, enabled = h.free, modifier = Modifier.padding(top = 10.dp).fillMaxWidth().heightIn(min = 48.dp)) { Text("Level now") }
    }
    if (b.hasScrews) Card {
        Text("Bed screws", style = MaterialTheme.typography.titleSmall)
        Text("The printer measures the bed above each screw and says how far to turn it.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
        for (s in b.screws) Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (s.still) Icons.Outlined.Check else if (s.clockwise) Icons.Outlined.RotateRight else Icons.Outlined.RotateLeft, null, Modifier.size(22.dp), tint = if (s.still) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column { Text(s.name.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium); Hint(s.words) }
        }
        if (b.screws.any { !it.still }) Hint("60 minutes are a full turn, as on a clock. Measure again after turning.", Modifier.padding(top = 8.dp))
        FilledTonalButton(onClick = { h.run("screws") { h.moon.measureScrews() } }, enabled = h.free, modifier = Modifier.padding(top = 10.dp).fillMaxWidth().heightIn(min = 48.dp)) { Text(if (b.screws.isEmpty()) "Measure at the screws" else "Measure again") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MeasureCard(h: Hand, b: Bench) {
    var bed by rememberSaveable { mutableIntStateOf(60) }
    var ask by remember { mutableStateOf(false) }
    val own = b.own
    val heats = h.st.bed != null && (own == null || own.takesBed)
    val wipes = own?.wipesAt
    Card {
        Text(if (b.mesh == null) "Measure the bed" else "Measure it again", style = MaterialTheme.typography.titleSmall)
        if (heats) {
            Hint("A warm bed bends: measure it as warm as you print.", Modifier.padding(top = 2.dp))
            FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((name, t) in listOfNotNull(("Cold" to 0).takeIf { own == null }, "PLA" to 60, "PETG" to 75, "ABS" to 100)) FilterChip(bed == t, { bed = t }, label = { Text(if (t == 0) name else "$name $t°") })
            }
        }
        Button(onClick = { ask = true }, enabled = h.free, modifier = Modifier.padding(top = 10.dp).fillMaxWidth(), contentPadding = PaddingValues(vertical = 14.dp)) { Text("Measure the bed") }
        if (b.unsaved) {
            HorizontalDivider(Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)
            Text("There are changes the printer hasn't saved: they are lost when it restarts.", style = MaterialTheme.typography.bodyMedium)
            FilledTonalButton(onClick = { h.run("keep") { h.moon.keepConfig() } }, enabled = h.free, modifier = Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(min = 48.dp)) { Text("Save and restart Klipper") }
        }
    }
    if (ask) AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text("Is the plate clear?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("The printer homes and touches the bed all over: nothing may lie on it, and the build plate has to be in place.")
                if (heats && bed > 0) Text("The bed heats to $bed °C first" + (if (wipes != null) ", and the nozzle${if (wipes > 0) " to $wipes °C" else ""} to be wiped clean." else "."))
                else if (wipes != null) Text("The nozzle heats up first to be wiped clean.")
                Text("It takes some minutes, and only Stop ends it early." + (if (own?.saves == true) " The printer saves the result." else " The result has to be saved afterwards to outlast a restart.") + if (own?.coolsAfter == true || own == null && bed > 0) " The heat goes off at the end." else "")
            }
        },
        confirmButton = { Button(onClick = { ask = false; val t = if (heats) bed else 0; h.run("measure") { h.moon.measureBed(t) } }) { Text("Measure") } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("Cancel") } },
    )
}

private fun level(z: Float, digits: Int = 2) = "%+.${digits}f".format(z).replace('-', '−')

/** Blue below zero, red above it, grey at it. */
private class Heights(val low: Color, val zero: Color, val high: Color, val most: Float) {
    fun at(z: Float): Color { val f = (z / most).coerceIn(-1f, 1f); return if (f < 0) lerp(zero, low, -f) else lerp(zero, high, f) }
}

@Composable
private fun MeshCard(mesh: Mesh) {
    var above by rememberSaveable { mutableStateOf(false) }
    val dark = isSystemInDarkTheme()
    // a bed that is flat to a tenth isn't painted as if it had mountains
    val most = max(0.1f, max(abs(mesh.highest.z), abs(mesh.lowest.z)))
    val tones = if (dark) Heights(Color(0xFF338CED), Color(0xFF383838), Color(0xFFEB6263), most) else Heights(Color(0xFF257DE0), Color(0xFFEFEFEF), Color(0xFFEC4647), most)
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Bed mesh", style = MaterialTheme.typography.titleSmall)
                Hint((if (mesh.name.isEmpty()) "Not named" else mesh.name) + (if (mesh.inUse) " · in use" else " · kept, not in use") + " · ${mesh.cols} × ${mesh.rows} points")
            }
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            listOf("3D" to false, "From above" to true).forEachIndexed { i, (name, v) ->
                SegmentedButton(selected = above == v, onClick = { above = v }, shape = SegmentedButtonDefaults.itemShape(i, 2), icon = {}) { Text(name, maxLines = 1) }
            }
        }
        if (above) MeshMap(mesh, tones) else MeshView(mesh, tones)
        Scale(tones)
        Text("%.2f mm between the lowest and the highest point".format(mesh.range), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
        Text("Highest: ${mesh.where(mesh.highest)}, ${level(mesh.highest.z)} mm. Lowest: ${mesh.where(mesh.lowest)}, ${level(mesh.lowest.z)} mm.", Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodyMedium)
        if (mesh.range > 1f) Hint("That is a lot. Look for something under the build plate or a plate that isn't seated, then measure again.", Modifier.padding(top = 6.dp), warn = true)
    }
}

@Composable
private fun Scale(t: Heights) {
    Column(Modifier.padding(top = 10.dp).fillMaxWidth()) {
        Canvas(Modifier.fillMaxWidth().height(10.dp)) { drawRoundRect(Brush.horizontalGradient((0..8).map { t.at((it - 4) / 4f * t.most) }), cornerRadius = CornerRadius(5.dp.toPx())) }
        Row(Modifier.padding(top = 4.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Hint("${level(-t.most)} lower"); Hint("0"); Hint("higher ${level(t.most)} mm") }
    }
}

/** Every measured point as a field with its number, the front of the bed at the bottom. */
@Composable
private fun MeshMap(mesh: Mesh, tones: Heights) {
    var at by remember(mesh.cols, mesh.rows) { mutableStateOf<Pair<Int, Int>?>(null) }
    val write = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelSmall
    val line = MaterialTheme.colorScheme.onSurface
    val shown by rememberUpdatedState(mesh)
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        val side = minOf(maxWidth, if (sideways()) 260.dp else 420.dp)
        Canvas(Modifier.width(side).height(side * ((mesh.maxY - mesh.minY) / (mesh.maxX - mesh.minX).coerceAtLeast(1f)).coerceIn(0.5f, 1.5f))
            .semantics { contentDescription = "The bed from above, ${mesh.cols} by ${mesh.rows} points. Highest ${mesh.where(mesh.highest)}, lowest ${mesh.where(mesh.lowest)}" }
            .pointerInput(Unit) { detectTapGestures { p ->
                val c = (p.x / size.width * shown.cols).toInt().coerceIn(0, shown.cols - 1); val r = shown.rows - 1 - (p.y / size.height * shown.rows).toInt().coerceIn(0, shown.rows - 1)
                at = (c to r).takeIf { it != at }
            } }) {
            val w = size.width / mesh.cols; val d = size.height / mesh.rows; val gap = if (mesh.cols > 12) 0.5.dp.toPx() else 1.dp.toPx()
            for (r in 0 until mesh.rows) for (c in 0 until mesh.cols) {
                val z = mesh.probed[r][c]; val fill = tones.at(z)
                val x = c * w; val y = (mesh.rows - 1 - r) * d
                drawRoundRect(fill, Offset(x + gap, y + gap), Size(w - 2 * gap, d - 2 * gap), CornerRadius(4.dp.toPx()))
                if (at == c to r) drawRoundRect(line, Offset(x + gap, y + gap), Size(w - 2 * gap, d - 2 * gap), CornerRadius(4.dp.toPx()), style = Stroke(2.dp.toPx()))
                val text = write.measure(level(z), style, softWrap = false)
                // left out where it doesn't fit: a tap tells the number then
                if (text.size.width <= w - 4 * gap && text.size.height <= d - 2 * gap) drawText(text, inkOn(fill), Offset(x + (w - text.size.width) / 2, y + (d - text.size.height) / 2))
            }
        }
    }
    val p = at?.let { (c, r) -> if (c < mesh.cols && r < mesh.rows) mesh.spot(c, r) else null }
    Hint(if (p == null) "The front is at the bottom. Tap a point for its place." else "X %.0f, Y %.0f: %s mm".format(p.x, p.y, level(p.z, 3)), Modifier.padding(top = 6.dp))
}

/** Whichever of black and white reads better on it. */
private fun inkOn(c: Color): Color { fun f(v: Float) = if (v <= 0.04045f) v / 12.92f else Math.pow((v + 0.055) / 1.055, 2.4).toFloat()
    return if (0.2126f * f(c.red) + 0.7152f * f(c.green) + 0.0722f * f(c.blue) > 0.179f) Color(0xFF111111) else Color.White }

/** The bed as a landscape, turned with a finger. Heights are drawn many times larger than they are, or there would be nothing to see. */
@Composable
private fun ColumnScope.MeshView(mesh: Mesh, tones: Heights) {
    var turn by rememberSaveable { mutableFloatStateOf(-0.5f) }
    val grid = remember(mesh.smooth) { thinned(mesh.smooth) }
    val write = rememberTextMeasurer(); val style = MaterialTheme.typography.labelMedium
    val soft = MaterialTheme.colorScheme.onSurfaceVariant; val edge = MaterialTheme.colorScheme.outline
    val wide = (mesh.maxX - mesh.minX).coerceAtLeast(1f); val deep = (mesh.maxY - mesh.minY).coerceAtLeast(1f)
    val span = max(wide, deep)
    // the whole range takes a third of the bed's width, but a flat bed stays flat
    val tall = 0.33f / max(mesh.range, 0.3f)
    Canvas(Modifier.align(Alignment.CenterHorizontally).widthIn(max = if (sideways()) 300.dp else 460.dp).fillMaxWidth().aspectRatio(1.25f).semantics { contentDescription = "The bed in 3D, seen from the front. Highest ${mesh.where(mesh.highest)}, lowest ${mesh.where(mesh.lowest)}" }
        .pointerInput(Unit) { detectHorizontalDragGestures { change, dx -> change.consume(); turn = (turn - dx / size.width * PI.toFloat()).let { if (it > PI) it - 2 * PI.toFloat() else if (it < -PI) it + 2 * PI.toFloat() else it } } }) {
        val tilt = 0.6f; val cs = cos(turn); val sn = sin(turn); val scale = minOf(size.width * 0.68f, size.height * 0.95f)
        val mid = (mesh.highest.z + mesh.lowest.z) / 2
        // x to the right, y to the back, z up; returns where it lands on the screen, and how far back it is
        fun land(x: Float, y: Float, z: Float): Triple<Float, Float, Float> {
            val a = x * cs - y * sn; val b = x * sn + y * cs
            return Triple(size.width / 2 + a * scale, size.height * 0.5f - (b * sin(tilt) + (z - mid) * tall * cos(tilt)) * scale, b)
        }
        val rows = grid.size; val cols = grid[0].size
        fun px(c: Int) = (if (cols < 2) 0f else c / (cols - 1f) - 0.5f) * wide / span
        fun py(r: Int) = (if (rows < 2) 0f else r / (rows - 1f) - 0.5f) * deep / span
        // where the printer's zero lies, under or through the bed
        val zero = Path().apply { listOf(-0.5f to -0.5f, 0.5f to -0.5f, 0.5f to 0.5f, -0.5f to 0.5f).forEachIndexed { i, (x, y) -> val p = land(x * wide / span, y * deep / span, 0f); if (i == 0) moveTo(p.first, p.second) else lineTo(p.first, p.second) }; close() }
        drawPath(zero, edge.copy(alpha = 0.12f)); drawPath(zero, edge, style = Stroke(1.dp.toPx()))
        val tiles = ArrayList<Pair<Float, () -> Unit>>((rows - 1) * (cols - 1))
        for (r in 0 until rows - 1) for (c in 0 until cols - 1) {
            val a = land(px(c), py(r), grid[r][c]); val b = land(px(c + 1), py(r), grid[r][c + 1])
            val d = land(px(c + 1), py(r + 1), grid[r + 1][c + 1]); val e = land(px(c), py(r + 1), grid[r + 1][c])
            val tone = tones.at((grid[r][c] + grid[r][c + 1] + grid[r + 1][c + 1] + grid[r + 1][c]) / 4)
            tiles.add((a.third + b.third + d.third + e.third) to {
                val p = Path().apply { moveTo(a.first, a.second); lineTo(b.first, b.second); lineTo(d.first, d.second); lineTo(e.first, e.second); close() }
                drawPath(p, tone); drawPath(p, soft.copy(alpha = 0.45f), style = Stroke(0.75.dp.toPx()))
            })
        }
        // what is farther back first
        tiles.sortByDescending { it.first }
        for (t in tiles) t.second()
        for ((name, x, y) in listOf(Triple("Front", 0f, -0.62f), Triple("Back", 0f, 0.62f), Triple("Left", -0.62f, 0f), Triple("Right", 0.62f, 0f))) {
            val p = land(x * wide / span, y * deep / span, mesh.lowest.z); val t = write.measure(name, style)
            drawText(t, soft, Offset((p.first - t.size.width / 2).coerceIn(0f, size.width - t.size.width), (p.second - t.size.height / 2).coerceIn(0f, size.height - t.size.height)))
        }
    }
    Hint("Drag sideways to turn it. Heights are drawn about ${(tall * span).roundToInt().let { if (it >= 20) it / 10 * 10 else it }} times larger; the outline is the printer's zero.")
}

/** At most 40 points a side: finer than that isn't seen on a phone, only paid for. */
private fun thinned(g: List<List<Float>>): List<List<Float>> {
    fun pick(n: Int) = if (n <= 40) (0 until n).toList() else (0 until 40).map { (it * (n - 1) / 39f).roundToInt() }
    val cs = pick(g[0].size)
    return pick(g.size).map { r -> cs.map { c -> g[r][c] } }
}
