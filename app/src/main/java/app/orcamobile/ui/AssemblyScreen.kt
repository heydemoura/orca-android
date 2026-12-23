package app.orcamobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.JoinInner
import androidx.compose.material.icons.outlined.OpenWith
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.orcamobile.AppState
import app.orcamobile.AssemblyItem
import app.orcamobile.AssemblyTab
import app.orcamobile.FaceSpot
import app.orcamobile.model.Mat3
import app.orcamobile.model.Mesh
import app.orcamobile.model.Stance
import app.orcamobile.viewer.SceneMark
import app.orcamobile.viewer.SceneObject
import app.orcamobile.viewer.SceneRenderer
import app.orcamobile.viewer.SceneView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** What is drawn of a model in one piece: its mesh, which part that is (-1: all of them), and how far it is drawn out of the assembly. */
private class Drawn(val item: AssemblyItem, val part: Int, val mesh: Mesh, val by: FloatArray)

private val STILL = floatArrayOf(0f, 0f, 0f)
/** A model with more triangles than this is spread as one: its parts drawn apart take as much memory again. */
private const val SPREAD_ROOM = 700_000

/** The models as they are drawn: each whole where it is, or its parts spread from the middle of everything. */
private fun drawn(items: List<AssemblyItem>, spread: Float): List<Drawn> {
    val b = AssemblyItem.boxOf(items)
    if (spread <= 1.001f || b == null) return items.map { Drawn(it, -1, it.o.mesh, STILL) }
    fun away(x: Float, y: Float, z: Float) = floatArrayOf((x - (b[0] + b[3]) / 2) * (spread - 1), (y - (b[1] + b[4]) / 2) * (spread - 1), (z - (b[2] + b[5]) / 2) * (spread - 1))
    return items.flatMap { a ->
        if (a.o.parts.size < 2 || a.o.mesh.triangleCount > SPREAD_ROOM) listOf(a.middle.let { Drawn(a, -1, a.o.mesh, away(it[0], it[1], it[2])) })
        else a.o.mesh.pieces.map { (part, m) ->
            val c = m.center(); val p = Mat3.apply(a.linear, c[0], c[1], c[2])
            Drawn(a, part, m, away(p[0] + a.stance.t[0], p[1] + a.stance.t[1], p[2] + a.stance.t[2]))
        }
    }
}

private class Touch(val item: AssemblyItem, val at: FloatArray, val normal: FloatArray, val triangle: Int, val mesh: Mesh)

/** The surface under a screen point, the nearest there is. */
private fun touch(s: AppState, renderer: SceneRenderer, x: Float, y: Float): Touch? {
    val (near, far) = renderer.ray(x, y) ?: return null
    var best: Touch? = null; var first = Float.MAX_VALUE
    for (d in drawn(s.assembly, s.assemblySpread)) {
        val inv = Mat3.inverse(d.item.linear) ?: continue
        val t = d.item.stance.t
        val a = Mat3.apply(inv, near[0] - t[0] - d.by[0], near[1] - t[1] - d.by[1], near[2] - t[2] - d.by[2])
        val b = Mat3.apply(inv, far[0] - t[0] - d.by[0], far[1] - t[1] - d.by[1], far[2] - t[2] - d.by[2])
        val hit = d.mesh.raycast(a[0], a[1], a[2], b[0] - a[0], b[1] - a[1], b[2] - a[2]) ?: continue
        if (hit[0] >= first) continue
        val n = faceNormal(inv, hit, near, far) ?: continue
        first = hit[0]
        best = Touch(d.item, FloatArray(3) { near[it] + (far[it] - near[it]) * hit[0] }, n, hit[4].toInt(), d.mesh)
    }
    return best
}

/** The colours of the three directions: those of the origin's marks on the plate, and blue for up. */
private val AXES = listOf(floatArrayOf(0.95f, 0.30f, 0.28f), floatArrayOf(0.35f, 0.80f, 0.35f), floatArrayOf(0.30f, 0.55f, 0.98f))
private fun axisColor(i: Int) = AXES[i].let { Color(it[0], it[1], it[2]) }

@Composable
private fun AssemblyView(s: AppState, modifier: Modifier) {
    val dark = isSystemInDarkTheme()
    val side = sideways()
    val renderer = remember { SceneRenderer(s.assemblyCamera) }
    val items = s.assembly; val spread = s.assemblySpread; val pick = s.assemblyPick; val tab = s.assemblyTab
    val face = s.assemblyFace; val joint = s.assemblyJoint
    val colors = s.slots.map { it.color }
    val shown = remember(items, spread) { drawn(items, spread) }
    AndroidView(modifier = modifier, factory = { ctx ->
        SceneView(ctx, renderer).apply {
            screenPan = true
            // a double tap on a model closes in on it, one beside them all steps back
            onResetView = { s.frameAssembly(s.assembly.firstOrNull { it.o.id == s.assemblyPick }) }
            onTap = { x, y ->
                val t = touch(s, renderer, x, y)
                val id = s.assemblyPick
                if (id == null || s.assemblyTab != AssemblyTab.Join || t == null) {
                    s.assemblyPick = t?.item?.o?.id
                    if (s.assemblyPick != id) { s.assemblyFace = null; s.assemblyJoint = null }
                } else if (s.assemblySpread > 1.001f) s.toast = "Bring Spread back to 0 to join models"
                else {
                    val c = t.mesh.faceMiddle(t.triangle); val p = Mat3.apply(t.item.linear, c[0], c[1], c[2]); val o = t.item.stance.t
                    val spot = FaceSpot(t.item.o.id, FloatArray(3) { p[it] + o[it] }, t.normal)
                    val mine = s.assemblyFace
                    if (spot.id == id) { s.assemblyFace = spot; s.assemblyJoint = null }
                    else if (mine != null) s.joinFaces(mine, spot)
                    else s.toast = "Tap a face of the picked model first"
                }
            }
            // what a finger holds: which model, where on it, how it was, and the plane it goes along
            var held: Touch? = null; var plane = STILL; var moved = false
            onLongPress = { x, y ->
                val t = touch(s, renderer, x, y)
                if (t != null && s.assemblySpread > 1.001f) { s.toast = "Bring Spread back to 0 to move models"; false }
                else {
                    held = t; moved = false
                    if (t != null) {
                        if (s.assemblyPick != t.item.o.id) { s.assemblyPick = t.item.o.id; s.assemblyFace = null }
                        // seen from above it stays at its height; from the side it goes across the screen and up and down
                        val az = Math.toRadians(renderer.azimuth.toDouble())
                        plane = if (abs(renderer.elevation) > 30f) floatArrayOf(0f, 0f, 1f) else floatArrayOf(-sin(az).toFloat(), cos(az).toFloat(), 0f)
                    }
                    t != null
                }
            }
            onDragAt = { x, y ->
                val h = held
                val ray = if (h == null || x.isNaN()) null else renderer.ray(x, y)
                if (h != null && ray != null) {
                    val (a, b) = ray
                    val across = (0..2).fold(0f) { v, k -> v + plane[k] * (b[k] - a[k]) }
                    val k = (0..2).fold(0f) { v, i -> v + plane[i] * (h.at[i] - a[i]) } / across
                    if (abs(across) > 1e-3f && k in 0f..1f) {
                        if (!moved) { s.assemblyStep(); moved = true; s.assemblyJoint = null; s.assemblyFace = null }
                        s.assemble(h.item.o.id) { h.item.moved(a[0] + (b[0] - a[0]) * k - h.at[0], a[1] + (b[1] - a[1]) * k - h.at[1], a[2] + (b[2] - a[2]) * k - h.at[2]) }
                    }
                }
            }
            onDragEnd = { if (moved) s.saveAssembly(); held = null; moved = false }
        }
    }, update = { v ->
        renderer.darkTheme = dark
        renderer.uncovered = side
        renderer.centerShift = if (side) 0f else if (pick == null) 0.24f else 0.42f
        val b = AssemblyItem.boxOf(items)
        renderer.alone = b?.let { FloatArray(6) { k -> val m = (b[k % 3] + b[k % 3 + 3]) / 2; m + (b[k] - m) * spread } } ?: floatArrayOf(0f, 0f, 0f, 1f, 1f, 1f)
        renderer.bedH = b?.let { (it[5] - it[2]) * spread } ?: 1f
        val scene = ArrayList<SceneObject>()
        for (d in shown) {
            val o = d.item.o; val t = d.item.stance.t; val m = d.item.linear
            scene += SceneObject(if (d.part < 0) o.id else -(o.id * 4096 + 2048 + d.part) - 1, vertexData(d.mesh), placeMatrix(m, FloatArray(3) { t[it] + d.by[it] }), o.id == pick,
                palette = palette(o, colors, dark, null, null, d.mesh), stride = d.mesh.stride, normal = Mat3.inverse(m)?.let { Mat3.transpose(it) } ?: Mat3.IDENTITY, mirrored = Mat3.det(m) < 0f, box = d.item.box.takeIf { d.by === STILL })
        }
        for (a in items) if (a.o.extras.isNotEmpty()) {
            // what is written on a model goes with the part of it that is nearest
            val mine = shown.filter { it.item === a }
            val m = a.linear
            for ((k, e) in a.o.extras.withIndex()) {
                if (!e.on || !e.shape.onFace) continue
                val p = e.shape.looks
                val by = if (mine.size == 1) mine[0].by else mine.minByOrNull { d -> val r = d.mesh.bounds(); val q = floatArrayOf(p.x, p.y, p.z); (0..2).sumOf { i -> max(0f, max(r[i] - q[i], q[i] - r[i + 3])).toDouble().let { it * it } } }?.by ?: STILL
                val id = extraId(a.o, k)
                artObjects(a.o, m, FloatArray(3) { a.stance.t[it] + by[it] }, colors, dark).firstOrNull { it.id == id }?.let { scene += it }
            }
        }
        renderer.objects = scene
        renderer.marks = marks(items.firstOrNull { it.o.id == pick }.takeIf { spread <= 1.001f }, tab, face, joint, renderer.distance, dark)
        v.requestRender()
    })
}

/** The directions a picked model is moved along or turned about, or the faces it is joined by. */
private fun marks(a: AssemblyItem?, tab: AssemblyTab, face: FaceSpot?, joint: FaceSpot?, distance: Float, dark: Boolean): List<SceneMark> {
    if (a == null) return emptyList()
    if (tab != AssemblyTab.Join) {
        val c = a.middle; val r = max(a.box[3] - a.box[0], max(a.box[4] - a.box[1], a.box[5] - a.box[2])) * 0.75f
        return (0..2).map { i -> SceneMark(c + FloatArray(3) { if (it == i) c[it] + r else c[it] }, AXES[i], false) }
    }
    val f = face ?: joint ?: return emptyList()
    // a disc on the face with a line that stands on it
    val n = f.normal; val r = minOf(distance * 0.022f, max(a.box[3] - a.box[0], max(a.box[4] - a.box[1], a.box[5] - a.box[2])) * 0.3f)
    val u = (if (abs(n[2]) < 0.9f) floatArrayOf(-n[1], n[0], 0f) else floatArrayOf(0f, -n[2], n[1])).let { u -> val l = sqrt(u[0] * u[0] + u[1] * u[1] + u[2] * u[2]); FloatArray(3) { u[it] / l } }
    val w = floatArrayOf(n[1] * u[2] - n[2] * u[1], n[2] * u[0] - n[0] * u[2], n[0] * u[1] - n[1] * u[0])
    val color = if (face != null) SceneRenderer.accentColor(dark) else AXES[2]
    val ring = FloatArray(32 * 3) { i -> val g = 2 * PI * (i / 3) / 32; val k = i % 3; f.at[k] + r * (cos(g).toFloat() * u[k] + sin(g).toFloat() * w[k]) }
    return listOf(SceneMark(ring, color, true), SceneMark(f.at + FloatArray(3) { f.at[it] + n[it] * r * 2.5f }, color, false))
}

/** The models of all plates put together: to see how they fit, and to put them so. Nothing about the print changes. */
@Composable
fun AssemblyScreen(s: AppState) {
    BackHandler { if (s.assemblyPick != null) { s.assemblyPick = null; s.assemblyFace = null; s.assemblyJoint = null } else s.closeAssembly() }
    val side = sideways()
    val picked = s.assembly.firstOrNull { it.o.id == s.assemblyPick }
    Box(Modifier.fillMaxSize()) {
        AssemblyView(s, Modifier.fillMaxSize().besidePanel())
        val head: @Composable (Modifier) -> Unit = { m -> Row(m.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { s.closeAssembly() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to plate") }
            Column(Modifier.weight(1f)) {
                Text("Assembly", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                val plates = s.assembly.distinctBy { it.plate }.size
                Text((if (s.assembly.size == 1) "1 model" else "${s.assembly.size} models") + if (plates > 1) " from $plates plates" else "",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { s.undoAssembly() }, enabled = s.assemblyUndoable) { Icon(Icons.AutoMirrored.Outlined.Undo, "Undo") }
            IconButton(onClick = { s.resetAssembly() }, enabled = s.assembly.any { it.own }) { Icon(Icons.Outlined.Restore, "Back to how they stand on the plates") }
        } }
        if (!side) { TopScrim(); head(Modifier.windowInsetsPadding(WindowInsets.statusBars)) }
        val panel: @Composable ColumnScope.() -> Unit = { if (picked == null) Together(s) else Picked(s, picked) }
        if (side) SidePanel {
            head(Modifier)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp), content = panel)
        } else Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 3.dp) {
            val cap = (LocalConfiguration.current.screenHeightDp * 0.5f).dp
            Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars).heightIn(max = cap).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(top = 14.dp, bottom = 16.dp), content = panel)
        }
    }
}

@Composable
private fun Together(s: AppState) {
    if (s.assembly.size > 1 || s.assembly.any { it.o.parts.size > 1 })
        LabeledSlider("Spread", (s.assemblySpread - 1) * 100f, 0f..200f, "%", format = { "%.0f".format(it) }) { v -> s.spreadAssembly(1 + v.coerceIn(0f, 1000f) / 100f) }
    Hint("Tap a model to move it, turn it or join it to another. Long-press and drag moves it by hand; a double tap closes in on it. This only shows how the models go together: the plates and the print stay as they are.")
}

@Composable
private fun Picked(s: AppState, a: AssemblyItem) {
    val id = a.o.id
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(a.o.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = { s.assemblyPick = null; s.assemblyFace = null; s.assemblyJoint = null }) { Icon(Icons.Filled.Close, "Done with this model") }
    }
    Row(Modifier.fillMaxWidth()) {
        for (t in AssemblyTab.entries) ToolCell(t.label, on = t == s.assemblyTab, tab = true, onClick = { s.assemblyTab = t; s.assemblyFace = null }) { tint ->
            Icon(when (t) { AssemblyTab.Move -> Icons.Outlined.OpenWith; AssemblyTab.Turn -> Icons.AutoMirrored.Outlined.RotateRight; AssemblyTab.Join -> Icons.Outlined.JoinInner }, null, Modifier.size(22.dp), tint = tint)
        }
    }
    // what is done by a button: one step to undo, with everything back in its place first
    fun change(keepJoint: Boolean = false, f: (AssemblyItem) -> Stance) {
        s.spreadAssembly(1f)
        s.assemblyStep(); s.assemble(id, f); s.saveAssembly()
        if (!keepJoint) s.assemblyJoint = null
    }
    when (s.assemblyTab) {
        AssemblyTab.Move -> {
            var step by remember { mutableFloatStateOf(1f) }
            Steps(step) { step = it }
            listOf("X", "Y", "Z").forEachIndexed { i, axis ->
                fun go(by: Float) = change { it.moved(if (i == 0) by else 0f, if (i == 1) by else 0f, if (i == 2) by else 0f) }
                Nudge(axis, listOf("left and right", "front and back", "up and down")[i], axisColor(i), { go(-step) }, { go(step) })
            }
        }
        AssemblyTab.Turn -> {
            var axis by remember { mutableStateOf('z') }
            TurnSteps(axis, { axis = it }, "Z spins it level") { deg -> change { it.turned(Mat3.axisAngle(if (axis == 'x') 1f else 0f, if (axis == 'y') 1f else 0f, if (axis == 'z') 1f else 0f, deg), it.middle) } }
        }
        AssemblyTab.Join -> {
            val joint = s.assemblyJoint?.takeIf { it.id == id }
            when {
                s.assembly.size < 2 -> Hint("There is no other model in this project to join it to.")
                s.assemblyFace != null -> Hint("Now tap the face of another model that goes against it.")
                joint == null -> Hint("Tap the face of this model that goes against another one.")
                else -> {
                    val n = joint.normal
                    var step by remember { mutableFloatStateOf(1f) }
                    SectionLabel("Turn it where it is joined")
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(-90f, -45f, -15f, 15f, 45f, 90f).forEach { d ->
                            val label = (if (d > 0) "+" else "−") + abs(d).toInt() + "°"
                            OutlinedButton(onClick = { change(true) { it.turned(Mat3.axisAngle(n[0], n[1], n[2], d), joint.at) } }, modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "Turn by $label" },
                                shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(0.dp)) { Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false) }
                        }
                    }
                    Steps(step) { step = it }
                    Nudge("Gap", "into and off the other", axisColor(2), { change(true) { it.moved(-n[0] * step, -n[1] * step, -n[2] * step) } }, { change(true) { it.moved(n[0] * step, n[1] * step, n[2] * step) } })
                    Hint("To join it by another face, tap that.")
                }
            }
        }
    }
}

@Composable
private fun Steps(step: Float, onStep: (Float) -> Unit) {
    val all = listOf(0.1f, 1f, 10f, 50f)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp)) {
        all.forEachIndexed { i, v ->
            SegmentedButton(selected = step == v, onClick = { onStep(v) }, shape = SegmentedButtonDefaults.itemShape(i, all.size), icon = {}) { Text((if (v < 1f) "0.1" else "${v.toInt()}") + " mm", maxLines = 1, softWrap = false) }
        }
    }
}

@Composable
private fun Nudge(name: String, what: String, color: Color, less: () -> Unit, more: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(10.dp))
        Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(8.dp))
        Text(what, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        FilledTonalIconButton(onClick = less, modifier = Modifier.size(48.dp)) { Icon(Icons.Outlined.Remove, "$name less") }
        Spacer(Modifier.width(8.dp))
        FilledTonalIconButton(onClick = more, modifier = Modifier.size(48.dp)) { Icon(Icons.Filled.Add, "$name more") }
    }
}
