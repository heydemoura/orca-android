package app.orcamobile.ui

import app.orcamobile.model.ModelExtra
import app.orcamobile.model.Art
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.orcamobile.AppState
import app.orcamobile.Bed
import app.orcamobile.CutPlan
import app.orcamobile.JointSpots
import app.orcamobile.PaintKind
import app.orcamobile.PaintTool
import app.orcamobile.Sheet
import app.orcamobile.Tower
import app.orcamobile.model.ART_SINK
import app.orcamobile.model.Mat3
import app.orcamobile.model.MadeShape
import app.orcamobile.model.Mesh
import app.orcamobile.model.PlacedObject
import app.orcamobile.viewer.SceneGhost
import app.orcamobile.viewer.SceneMark
import app.orcamobile.viewer.SceneObject
import app.orcamobile.viewer.ScenePlate
import app.orcamobile.viewer.SceneRenderer
import app.orcamobile.viewer.SceneTower
import app.orcamobile.viewer.SceneView
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private val vertexCache = WeakHashMap<Mesh, FloatArray>()

internal fun vertexData(m: Mesh): FloatArray = synchronized(vertexCache) { vertexCache.getOrPut(m) { m.toVertexData() } }

/** What the see-through shapes of a model are drawn in (ARGB), by what they are to it. */
private fun ghostColor(kind: String, dark: Boolean): Int = when (kind) {
    "modifier" -> 0xFFF2C94C.toInt()
    "blocker" -> PaintColors.OFF
    "enforcer" -> PaintColors.ON
    "negative" -> if (dark) 0xFFB8C0C8.toInt() else 0xFF4A5058.toInt()
    else -> PaintColors.FUZZY   // where the seam goes
}

@Composable
fun Viewer3D(s: AppState, preview: Boolean, maxLayer: Int = Int.MAX_VALUE, scrubbing: Boolean = false, modifier: Modifier = Modifier) {
    val dark = isSystemInDarkTheme()
    val side = sideways()
    val renderer = remember { SceneRenderer(s.camera).also { it.bedW = s.bed.w; it.bedD = s.bed.d } }
    val bed = s.bed
    val objs = s.objects.toList()
    val sel = s.selectedId
    val hold = s.partHold.takeIf { s.sheet == Sheet.Shape && !preview }
    val tp = s.toolpaths
    val colors = s.slots.map { it.color }
    val tower = s.tower
    val towerSelected = s.towerSelected && sel == null
    val cut = s.cutPlan
    val jointsOn = s.jointPlan != null
    val placing = s.artToPlace != null
    val joints = s.jointSpots.takeIf { s.jointPlan != null && cut != null && it?.of == s.selectedId && it?.cut?.faces(cut) == true }
    val focusPart = s.focusPart
    val focusPaint = s.focusPaint
    val byFilament = s.colorByFilament
    val multiUse = s.usage.count { it.used } > 1
    // the model being painted: read here so that every new picture of it, and every change of kind, redraws the view
    val paint = s.paint.takeIf { !preview }
    val paintMesh = paint?.mesh
    val paintKind = paint?.kind
    val paintFrame = paint?.frame
    val paintSection = paint?.section
    val paintCover = ((paint?.cover ?: 0f) - 0.12f).coerceIn(0f, 0.42f)
    val paintBand = paint?.takeIf { it.tool == PaintTool.Height }?.let { floatArrayOf(it.from, it.to, it.mark.toFloat()) }
    // every plate in the view, with what stands on the others
    val around = s.platesAround
    val beside = if (around) s.around.toMap() else emptyMap()
    val dropOver = s.dropOver
    val dropAt = if (s.carrying) s.dropAt else -1
    if (!preview) LaunchedEffect(around, s.plates.toList(), s.plateAt, s.plateReady, s.coreReady) { s.loadAround() }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SceneView(ctx, renderer).apply {
                // what the finger is moving since the last long-press: the prime tower, or the selected model
                var draggingTower = false
                // where the model being dragged stood, and whether the finger has been away from the tabs of the plates since
                var heldFrom: FloatArray? = null
                var tabsLeft = false
                // where the finger holds what it drags: the last spot on the screen and the one before, and how high above the plate
                var dragNow = floatArrayOf(0f, 0f); var dragLast = dragNow; var dragHeight = 0f
                fun choose(hit: Hit?) {
                    s.selectedId = (hit as? Hit.Model)?.id
                    s.towerSelected = hit == Hit.Tower
                }
                /** In the view of all plates, something on another plate was touched: that plate takes the screen. False when it can't. */
                fun goTo(hit: Hit?): Boolean {
                    val i = when (hit) { is Hit.Model -> hit.plate; is Hit.Plate -> hit.index; else -> -1 }
                    if (i < 0 || i == s.plateAt) return true
                    s.showPlate(i)
                    return s.plateAt == i && s.plateReady && (hit !is Hit.Model || s.objects.any { it.id == hit.id })
                }
                // painting: a stroke goes to the engine as the rays under the finger, with points added in between
                // so that a quick swipe is still one unbroken line
                var strokeX = 0f; var strokeY = 0f
                val strokeStep = 5f * resources.displayMetrics.density
                // a finger that lands on the shape being placed takes hold of it, as it would a stroke
                var grip: ShapeGrip? = null
                onPaintStart = { x, y ->
                    val p = s.paint; val o = paintObject(s)
                    grip = if (p == null && s.sheet == Sheet.Shape && !renderer.showToolpaths) gripShape(s, renderer, x, y) else null
                    if (grip != null) true
                    else if (p == null || o == null || p.moveView || renderer.showToolpaths) false
                    else localRay(s, renderer, o, x, y)?.let { r -> o.mesh.raycast(r[0], r[1], r[2], r[3], r[4], r[5], s.paintClip(o)) != null } ?: false
                }
                var bandHeight = 0f
                onPaintPoint = { x, y, first ->
                    grip?.let { g -> if (!first) dragShape(s, renderer, g, x, y) }
                    val p = s.paint; val o = paintObject(s)
                    if (p != null && o != null && p.tool == PaintTool.Height) {
                        // the band stands on the finger and goes with it, as high as it is
                        if (first) bandHeight = p.to - p.from
                        localRay(s, renderer, o, x, y)?.let { r ->
                            o.mesh.raycast(r[0], r[1], r[2], r[3], r[4], r[5], s.paintClip(o))?.let { hit ->
                                val m = o.xf; val top = o.size()[2]
                                val z = m[6] * (r[0] + hit[0] * r[3]) + m[7] * (r[1] + hit[0] * r[4]) + m[8] * (r[2] + hit[0] * r[5]) + o.lift
                                p.from = ((z * 10f).roundToInt() / 10f).coerceIn(0f, max(0f, top - 0.1f)); p.to = min(top, p.from + bandHeight)
                            }
                        }
                    }
                    if (p != null && o != null && p.tool == PaintTool.Brush) {
                        val rays = ArrayList<Float>()
                        val n = if (first) 1 else ceil(hypot(x - strokeX, y - strokeY) / strokeStep).toInt().coerceIn(1, 400)
                        for (i in 1..n) {
                            val t = i / n.toFloat()
                            val px = if (first) x else strokeX + (x - strokeX) * t; val py = if (first) y else strokeY + (y - strokeY) * t
                            localRay(s, renderer, o, px, py)?.let { r -> for (f in r) rays.add(f) }
                        }
                        if (rays.isNotEmpty()) s.paintStroke(rays.toFloatArray(), false)
                    }
                    strokeX = x; strokeY = y
                }
                onPaintEnd = { tap ->
                    if (grip != null) { grip = null; if (!tap) s.commitPlate() }
                    val p = s.paint; val o = paintObject(s)
                    if (p != null && o != null) {
                        if (p.tool == PaintTool.Brush) s.paintStroke(FloatArray(0), true)
                        // a fill is a tap on the area; a finger that slid away meant something else
                        else if (p.tool == PaintTool.Fill && tap) localRay(s, renderer, o, strokeX, strokeY)?.let { s.paintFill(it) }
                    }
                }
                onResetView = {
                    val o = paintObject(s)
                    renderer.azimuth = SceneRenderer.DEFAULT_AZIMUTH; renderer.elevation = SceneRenderer.DEFAULT_ELEVATION
                    if (o != null) s.camera.frame(worldBox(o, s.bed)) else renderer.fitBed()
                }
                onTap = { x, y ->
                    if (!renderer.showToolpaths && s.paint == null) {
                        if (s.artToPlace != null) placeArt(s, renderer, x, y)
                        else if (s.layFlatMode) layFlat(s, renderer, x, y)
                        // with a shape in hand, a tap on another one of the model takes that instead; any other changes nothing
                        else if (s.sheet == Sheet.Shape) otherShape(s, renderer, x, y)?.let { if (s.partHold != null) s.openPart(it) else { s.commitPlate(); s.openShape(it, s.shapeTab) } }
                        else {
                            val hit = pickScene(s, renderer, x, y)
                            if (s.sheet == Sheet.Object) s.commitPlate()
                            choose(if (goTo(hit)) hit else null)
                            if (hit == null || hit is Hit.Plate) s.sheet = Sheet.None
                        }
                    }
                }
                onLongPress = { x, y ->
                    if (renderer.showToolpaths || s.layFlatMode || s.artToPlace != null || s.paint != null || s.sheet == Sheet.Shape) false else {
                        // a model on another plate of the view: that plate takes the screen, and the finger has the model
                        val hit = pickScene(s, renderer, x, y).let { h -> if (h is Hit.Plate || h is Hit.Model && h.plate >= 0 && !goTo(h)) null else h }
                        if (hit != null) choose(hit)
                        dragNow = floatArrayOf(x, y); dragLast = dragNow; s.dropOver = -1
                        dragHeight = (hit as? Hit.Model)?.at?.get(2) ?: 0f
                        draggingTower = hit == Hit.Tower
                        if (hit != null && s.plateLocked) { s.toast = "${s.plateName(s.plateAt)} is locked: its models stay where they are"; false }
                        else {
                            // with several plates, the tabs of the others take the model when it is let go over one
                            val o = (hit as? Hit.Model)?.let { h -> s.objects.firstOrNull { it.id == h.id } }
                            if (o != null) { heldFrom = floatArrayOf(o.x, o.y); tabsLeft = false; s.dropAt = -1; s.carrying = s.platesShown }
                            hit != null
                        }
                    }
                }
                onDragObject = { ax, ay ->
                    // the spot that was taken hold of stays under the finger; seen from too low for that, it goes by how far the finger went
                    val from = renderer.groundAt(dragLast[0], dragLast[1], dragHeight); val to = renderer.groundAt(dragNow[0], dragNow[1], dragHeight)
                    val exact = from != null && to != null && renderer.elevation > 12f
                    val dx = if (exact) to!![0] - from!![0] else ax; val dy = if (exact) to!![1] - from!![1] else ay
                    if (draggingTower) s.moveTower(dx, dy)
                    else s.selectedId?.let { id ->
                        s.update(id) { it.copy(x = it.x + dx, y = it.y + dy) }
                        if (s.platesAround && s.carrying) s.objects.firstOrNull { it.id == id }?.let { o ->
                            val b = worldBox(o, s.bed)
                            val over = s.plateUnder((b[0] + b[3]) / 2, (b[1] + b[4]) / 2).takeIf { it != s.plateAt } ?: -1
                            if (over != s.dropOver) { s.dropOver = over; if (over >= 0) performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }
                        }
                    }
                }
                onDragAt = { x, y ->
                    dragLast = dragNow; if (!x.isNaN()) dragNow = floatArrayOf(x, y)
                    if (s.carrying) {
                        val at = if (x.isNaN()) -1 else { val w = IntArray(2); getLocationInWindow(w); PlateTabs.at(x + w[0], y + w[1]) }
                        // a model low on the screen starts out where the tabs come up: they count once the finger has been off them
                        if (at < 0) tabsLeft = true
                        val now = if (tabsLeft) at else -1
                        if (now != s.dropAt) { s.dropAt = now; if (now >= 0 && now != s.plateAt) performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }
                        s.dragX = if (x.isNaN()) -1f else x / width.coerceAtLeast(1)
                    }
                }
                onDragEnd = {
                    val at = s.dropAt; val id = s.selectedId; val from = heldFrom
                    val held = s.carrying; val over = s.dropOver
                    s.carrying = false; s.dropAt = -1; s.dragX = -1f; s.dropOver = -1
                    if (held && at >= 0 && id != null && from != null) {
                        // let go over a tab: it goes to that plate, and back to where it was when that is its own
                        s.update(id) { it.copy(x = from[0], y = from[1]) }
                        s.commitPlate()
                        if (at != s.plateAt) s.moveToPlate(id, if (at >= s.plates.size) -1 else at)
                    } else if (held && over in s.plates.indices && id != null) {
                        // let go on another plate of the view: it stays right there, all of it on the plate
                        s.objects.firstOrNull { it.id == id }?.let { o ->
                            val by = s.plateOffset(over); val b = worldBox(o, s.bed)
                            fun into(lo: Float, hi: Float, room: Float) = if (hi - lo > room) (room - hi - lo) / 2 else if (lo < 0f) -lo else if (hi > room) room - hi else 0f
                            s.moveToPlate(id, over, floatArrayOf(o.x - by[0] + into(b[0] - by[0], b[3] - by[0], s.bed.w), o.y - by[1] + into(b[1] - by[1], b[4] - by[1], s.bed.d)))
                            // it couldn't go after all: back to where it was
                            if (s.objects.any { it.id == id } && from != null) { s.update(id) { it.copy(x = from[0], y = from[1]) }; s.commitPlate() }
                        }
                    } else s.commitPlate()
                }
            }
        },
        update = { v ->
            val otherBed = renderer.bedW != bed.w || renderer.bedD != bed.d
            renderer.bedW = bed.w; renderer.bedD = bed.d
            renderer.bedH = bed.h
            renderer.darkTheme = dark
            renderer.originX = bed.originX; renderer.originY = bed.originY
            renderer.showToolpaths = preview
            // what covers the bottom of the view: the tool sheet on the plate, the result panel in the preview
            renderer.uncovered = side
            renderer.centerShift = if (side) (if (!preview && paint == null && s.platesShown) 0.1f else 0f) else if (preview) (if (multiUse) 0.26f else 0.14f) else if (paint != null) paintCover else if (s.sheet == Sheet.Object || s.sheet == Sheet.Shape) 0.41f else 0f
            v.screenPan = paint != null
            // while a shape of the selected model, or the connectors of a cut, are sized and placed the camera closes in on the model, and steps back after
            s.shapeCamera(objs.firstOrNull { it.id == sel }?.takeIf { (s.sheet == Sheet.Shape || placing || cut != null && (jointsOn || cut.near)) && !preview }?.let { worldBox(it, bed) })
            // every plate in the view: the others stand round the one on screen as the desktop lays them out
            val all = around && !preview && paint == null
            renderer.plates = if (all) s.plates.indices.map { i -> val at = s.plateOffset(i); ScenePlate(at[0], at[1], s.plateName(i), i == s.plateAt, i == dropOver || i == dropAt && i != s.plateAt) } else emptyList()
            if (otherBed) renderer.fitBed()
            s.camera.let { cam ->
                val here = s.plates.getOrNull(s.plateAt)?.id ?: -1L
                if (preview) {
                    // a print is looked at on its own plate; a test's preview has a view of its own
                    if (cam.plates > 1 && cam.overAll == null && !s.testFramed) { cam.overAll = cam.save(); renderer.fitBed() }
                } else if (paint == null) {
                    cam.overAll?.let { cam.restore(it); cam.overAll = null }
                    val count = if (all) s.plates.size else 1
                    if (cam.plates != count) { cam.plates = count; renderer.fitBed() }
                    // another plate took the screen, and with it the middle of the coordinates: the picture stays where it is
                    else if (all && cam.origin != here) s.plates.indexOfFirst { it.id == cam.origin }.takeIf { it >= 0 }?.let { i ->
                        val by = s.plateOffset(i); cam.targetX += by[0]; cam.targetY += by[1]
                    }
                    cam.origin = here
                }
            }
            renderer.toolpaths = tp
            renderer.colorByTool = byFilament
            renderer.maxLayer = maxLayer
            renderer.scrubbing = scrubbing
            // while a model is painted it is alone on the plate, in the colours of what is being painted
            val painted = if (paint != null) objs.firstOrNull { it.id == paint.objectId } else null
            renderer.section = if (paintSection != null && painted != null) s.paintSection(painted) else null
            renderer.band = if (paintBand != null && paintKind != null) {
                val pal = paintPalette(paintKind, colors, dark); val m = paintBand[2].toInt()
                // what gets rubbed out is striped in a grey of its own, bare plastic being no colour to show it in
                val c = if (m == 0) floatArrayOf(0.35f, 0.37f, 0.40f) else pal.copyOfRange(m * 3, m * 3 + 3)
                floatArrayOf(paintBand[0], paintBand[1], c[0], c[1], c[2])
            } else null
            if (paint != null) {
                renderer.objects = listOfNotNull(painted?.let { o ->
                    val inv = Mat3.inverse(o.xf)
                    val normal = inv?.let { Mat3.transpose(it) } ?: Mat3.IDENTITY
                    // until the engine has drawn it, the model as the plate has it
                    if (paintMesh == null || paintKind == null) SceneObject(o.id, vertexData(o.mesh), modelMatrix(o, bed.originX, bed.originY), false,
                        palette = palette(o, colors, dark, null, null), stride = o.mesh.stride, normal = normal, mirrored = o.mirrored)
                    else SceneObject(o.id, NO_VERTICES, modelMatrix(o, bed.originX, bed.originY), false,
                        palette = paintPalette(paintKind, colors, dark), stride = 7, normal = normal, mirrored = o.mirrored, live = paintMesh)
                })
                renderer.tower = null; renderer.otherTowers = emptyList(); renderer.footprints = emptyList(); renderer.cutPlane = null; renderer.marks = emptyList(); renderer.ghosts = emptyList()
                v.requestRender()
                return@AndroidView
            }
            // the models of a plate that stands [dx], [dy] from the one on screen
            fun scene(objs: List<PlacedObject>, dx: Float = 0f, dy: Float = 0f): List<SceneObject> = objs.flatMap { o ->
                val inv = Mat3.inverse(o.xf)
                // with a part in hand each is drawn by itself, where it has been moved to
                if (hold != null && o.id == hold.id) hold.parts.map { (i, p) ->
                    val w = Mat3.mulRaw(o.xf, p.by); val t = p.at.let { Mat3.apply(o.xf, it[0], it[1], it[2]) }
                    SceneObject(-(o.id * 4096 + 2048 + i) - 1, vertexData(p.mesh), placeMatrix(w, floatArrayOf(o.x - bed.originX + t[0], o.y - bed.originY + t[1], o.lift + t[2])), i == hold.part,
                        palette = palette(o, colors, dark, null, null, p.mesh), stride = p.mesh.stride, normal = Mat3.inverse(w)?.let { Mat3.transpose(it) } ?: Mat3.IDENTITY, mirrored = Mat3.det(w) < 0f,
                        box = if (i != hold.part) null else {
                            val c = p.now.place(o.xf); val r = p.now.reach(o.xf); val e = p.now.ends(o.xf); val x = o.x - bed.originX + c[0]; val y = o.y - bed.originY + c[1]; val z = o.lift + c[2]
                            floatArrayOf(x - r[0], y - r[1], z + e[0], x + r[0], y + r[1], z + e[1])
                        })
                } else listOf(SceneObject(
                    o.id, vertexData(o.mesh), modelMatrix(o, bed.originX, bed.originY).also { it[12] += dx; it[13] += dy }, o.id == sel, dx == 0f && dy == 0f && s.isOutside(o) && dropOver < 0,
                    palette = palette(o, colors, dark, focusPart.takeIf { o.id == sel }, focusPaint.takeIf { o.id == sel }),
                    stride = o.mesh.stride,
                    normal = inv?.let { Mat3.transpose(it) } ?: Mat3.IDENTITY,
                    mirrored = o.mirrored,
                    box = worldBox(o, bed),
                ))
            } + objs.flatMap { m ->
                val o = if (hold != null && m.id == hold.id) m.copy(extras = hold.carried(m.extras)) else m
                artObjects(o, o.xf, floatArrayOf(o.x - bed.originX + dx, o.y - bed.originY + dy, o.lift), colors, dark, if (o.id == sel && s.sheet == Sheet.Shape) s.shapeIndex else -1)
            }
            val others = if (!all) emptyList() else s.plates.indices.filter { it != s.plateAt }.mapNotNull { i -> beside[s.plates[i].id]?.let { s.plateOffset(i) to it } }
            renderer.objects = scene(objs) + others.flatMap { (at, p) -> scene(p.objects, at[0], at[1]) }
            renderer.otherTowers = others.mapNotNull { (at, p) -> p.tower?.let { t ->
                SceneTower(towerBox(t, bed, p.objects).also { b -> for (k in intArrayOf(0, 3)) { b[k] += at[0]; b[k + 1] += at[1] } }, t.brim, false)
            } }
            val grey = if (dark) floatArrayOf(0.62f, 0.68f, 0.74f) else floatArrayOf(0.36f, 0.41f, 0.46f)
            renderer.footprints = others.flatMap { (at, p) -> p.missing.map { f ->
                val x0 = f[0] - bed.originX + at[0]; val y0 = f[1] - bed.originY + at[1]; val x1 = f[2] - bed.originX + at[0]; val y1 = f[3] - bed.originY + at[1]
                SceneMark(floatArrayOf(x0, y0, 0.2f, x1, y0, 0.2f, x1, y1, 0.2f, x0, y1, 0.2f), grey, true)
            } }
            // the selected model shows what it has besides its printed parts: modifiers, cut-outs, support shapes
            // the shape that is being sized and placed stands out from the others, and shows even while it is switched off
            val edited = if (s.sheet == Sheet.Shape) s.shapeIndex else -1
            renderer.ghosts = objs.firstOrNull { it.id == sel && (edited >= 0 || it.extras.any { e -> e.on }) }?.let { o ->
                o.extras.mapIndexedNotNull { k, e ->
                    if (e.shape.onFace == true || !e.on && k != edited) return@mapIndexedNotNull null
                    val id = extraId(o, k)
                    val color = SceneRenderer.displayColor(ghostColor(e.kind, dark), dark)
                    val alpha = if (edited < 0) 0.36f else if (k == edited) 0.55f else 0.16f
                    val shape = e.shape
                    // one unit of its form, brought into the model's frame and from there onto the plate
                    val w = Mat3.mulRaw(o.xf, shape.m)
                    SceneGhost(id, MadeShape.vertexData(shape).takeIf { it.isNotEmpty() } ?: return@mapIndexedNotNull null, shapeMatrix(o, shape, bed),
                        Mat3.inverse(w)?.let { Mat3.transpose(it) } ?: Mat3.IDENTITY, Mat3.det(w) < 0f, color, alpha)
                }
            } ?: emptyList()
            renderer.tower = tower?.let { SceneTower(towerBox(it, bed, objs), it.brim, towerSelected) }
            val cutObject = if (cut != null) objs.firstOrNull { it.id == sel } else null
            renderer.cutPlane = if (cut != null && cutObject != null) cutQuad(cutObject, bed, cut) else null
            renderer.marks = if (joints != null && cut != null && cutObject != null) jointMarks(cutObject, bed, cut, joints, dark) else emptyList()
            v.requestRender()
        }
    )
}

private val NO_VERTICES = FloatArray(0)

/** The model the paint screen is open on, if any. */
private fun paintObject(s: AppState): PlacedObject? = s.paint?.let { p -> s.objects.firstOrNull { it.id == p.objectId } }

/** Colours of the marks that aren't filaments (ARGB): put it here, keep it away, fuzzy skin. */
object PaintColors {
    const val ON = 0xFF3D84F5.toInt()
    const val OFF = 0xFFE5484D.toInt()
    const val FUZZY = 0xFFA06CE0.toInt()
}

/**
 * The colours of a model while it is painted, by the colour number the engine gives every triangle. Colours: number
 * k is filament slot k. The other kinds: 0 is the bare model, in a grey that lets the marks stand out, then "here"
 * and "not here".
 */
private fun paintPalette(kind: PaintKind, colors: List<Int>, dark: Boolean): FloatArray {
    if (kind == PaintKind.Colour) {
        val out = FloatArray(33 * 3)
        for (i in 0..32) SceneRenderer.displayColor(colors.getOrElse(i - 1) { colors.first() }, dark).copyInto(out, i * 3)
        return out
    }
    val bare = if (dark) floatArrayOf(0.55f, 0.57f, 0.60f) else floatArrayOf(0.76f, 0.78f, 0.80f)
    val on = SceneRenderer.displayColor(if (kind == PaintKind.Fuzzy) PaintColors.FUZZY else PaintColors.ON, dark)
    return bare + on + SceneRenderer.displayColor(PaintColors.OFF, dark)
}

/** The ray under a screen point in the coordinates of an object's mesh: origin, then direction; null if it can't be had. */
private fun localRay(s: AppState, renderer: SceneRenderer, o: PlacedObject, sx: Float, sy: Float): FloatArray? {
    val (near, far) = renderer.ray(sx, sy) ?: return null
    val inv = Mat3.inverse(o.xf) ?: return null
    val a = toLocal(o, s.bed, inv, near); val b = toLocal(o, s.bed, inv, far)
    return floatArrayOf(a[0], a[1], a[2], b[0] - a[0], b[1] - a[1], b[2] - a[2])
}

/**
 * The colour of every group of an object's mesh: the filament that part, or that painted colour, prints with.
 * What the filament tool is pointing at ([part], or the painted colour [paint]) is washed with the accent, so it
 * can be told from the rest of the model; its filament colour is in the tool's own row meanwhile.
 */
internal fun palette(o: PlacedObject, colors: List<Int>, dark: Boolean, part: Int?, paint: Int?, mesh: Mesh = o.mesh): FloatArray {
    val groups = mesh.groups
    val out = FloatArray(groups.size * 3)
    val accent = SceneRenderer.accentColor(dark)
    for ((i, g) in groups.withIndex()) {
        val c = SceneRenderer.displayColor(colors.getOrElse(o.slotOf(g[0], g[1])) { colors.first() }, dark)
        val lit = if (paint != null) g[1] == paint else part != null && g[0] == part
        if (lit) for (k in 0..2) c[k] = c[k] * 0.25f + accent[k] * 0.75f
        c.copyInto(out, i * 3)
    }
    return out
}

/** Column-major 4×4: translate(x, y, lift) · xf, in renderer coordinates (bed corner at 0,0). */
private fun modelMatrix(o: PlacedObject, ox: Float, oy: Float): FloatArray {
    val m = o.xf
    return floatArrayOf(
        m[0], m[3], m[6], 0f,
        m[1], m[4], m[7], 0f,
        m[2], m[5], m[8], 0f,
        o.x - ox, o.y - oy, o.lift, 1f,
    )
}

/**
 * The text and drawings on a model whose mesh [xf] and then [at] take into the view. They look like what they will be: raised
 * ones solid in the colour of their filament, engraved ones dark and level with the face they are cut into. The one in
 * hand ([held]) shows even while it is switched off.
 */
internal fun artObjects(o: PlacedObject, xf: FloatArray, at: FloatArray, colors: List<Int>, dark: Boolean, held: Int = -1): List<SceneObject> = o.extras.flatMapIndexed { k, e ->
    if (!e.shape.onFace || !(e.on || k == held)) return@flatMapIndexed emptyList()
    val art = e.shape.art
    // a drawing in its colours: each is a piece of its own, in the same place
    if (e.kind == "part" && art != null && art.inks.isNotEmpty()) art.inks.mapIndexedNotNull { n, ink ->
        artObject(o, k + 256 * n, e.copy(shape = e.shape.with(Art(ink.file, art.name, art.ratio), e.shape.skin?.ink(n)), settings = if (ink.slot >= 0) mapOf("extruder" to "${ink.slot + 1}") else e.settings), xf, at, colors, dark)
    } else listOfNotNull(artObject(o, k, e, xf, at, colors, dark))
}

private fun artObject(o: PlacedObject, id: Int, e: ModelExtra, xf: FloatArray, at: FloatArray, colors: List<Int>, dark: Boolean): SceneObject? {
    val bent = e.shape.skin?.let { if (e.kind == "part") it.solid else it.level }
    val data = MadeShape.vertexData(bent ?: e.shape).takeIf { it.isNotEmpty() } ?: return null
    val slot = (e.settings["extruder"]?.toIntOrNull() ?: 0) - 1
    val color = SceneRenderer.displayColor(colors.getOrElse(if (slot >= 0) slot else o.filament) { colors.first() }, dark)
    var shape: MadeShape = bent ?: e.shape
    if (e.kind != "part") {
        if (bent == null) shape = shape.artSized(xf, 2, max(0.1f, shape.size(xf)[2] - ART_SINK + 0.05f), "part")
        val lift = color.average() < 0.3
        for (c in 0..2) color[c] = if (lift) color[c] + 0.3f else color[c] * 0.35f
    }
    val w = Mat3.mulRaw(xf, shape.m); val p = shape.place(xf)
    return SceneObject(extraId(o, id), data, placeMatrix(w, floatArrayOf(at[0] + p[0], at[1] + p[1], at[2] + p[2])), false, palette = color,
        normal = Mat3.inverse(w)?.let { Mat3.transpose(it) } ?: Mat3.IDENTITY, mirrored = Mat3.det(w) < 0f)
}

/** Column-major 4×4: [m], then moved by [t]. */
internal fun placeMatrix(m: FloatArray, t: FloatArray) = floatArrayOf(m[0], m[3], m[6], 0f, m[1], m[4], m[7], 0f, m[2], m[5], m[8], 0f, t[0], t[1], t[2], 1f)

/** What the renderer knows the [k]-th extra of a model by. */
internal fun extraId(o: PlacedObject, k: Int) = -(o.id * 4096 + k) - 1

/** Whether [id] is of [o]'s extra [k], or of one of its colours. */
internal fun isExtra(id: Long, o: PlacedObject, k: Int) = (-(id + 1) - o.id * 4096).let { it in 0L until 4096L && (it % 256).toInt() == k }

/** One unit of a made shape's form, brought into its model's frame and from there onto the plate (column-major 4×4). */
private fun shapeMatrix(o: PlacedObject, shape: MadeShape, bed: Bed): FloatArray {
    val w = Mat3.mulRaw(o.xf, shape.m); val p = shape.place(o.xf)
    return floatArrayOf(
        w[0], w[3], w[6], 0f, w[1], w[4], w[7], 0f, w[2], w[5], w[8], 0f,
        o.x - bed.originX + p[0], o.y - bed.originY + p[1], o.lift + p[2], 1f,
    )
}

/** Axis-aligned bounds of an object in renderer coordinates: minx, miny, minz, maxx, maxy, maxz. */
private fun worldBox(o: PlacedObject, bed: Bed): FloatArray {
    val f = o.footprint()
    return floatArrayOf(f[0] - bed.originX, f[1] - bed.originY, 0f, f[2] - bed.originX, f[3] - bed.originY, o.size()[2])
}

/**
 * The block drawn for the prime tower. It grows with the print, so it is as tall as the tallest model; Orca's own
 * figure is used when it has one.
 */
private fun towerBox(t: Tower, bed: Bed, objs: List<PlacedObject>): FloatArray {
    val h = if (t.h > 0.5f) t.h else max(objs.maxOfOrNull { it.size()[2] } ?: 0f, 5f)
    return floatArrayOf(t.x - bed.originX, t.y - bed.originY, 0f, t.x + t.w - bed.originX, t.y + t.d - bed.originY, h)
}

/** The outline of the cut plane across an object's box, a little wider than the object so it shows all round, and not under the plate. */
private fun cutQuad(o: PlacedObject, bed: Bed, cut: CutPlan): FloatArray {
    val b = worldBox(o, bed)
    val m = max(3f, 0.08f * max(b[3] - b[0], max(b[4] - b[1], b[5] - b[2])))
    val lo = floatArrayOf(b[0] - m, b[1] - m, 0f); val hi = floatArrayOf(b[3] + m, b[4] + m, b[5] + m)
    val p = cut.pivot(o); val f = cut.frame
    val c = doubleArrayOf(p[0] + o.x - bed.originX, p[1] + o.y - bed.originY, p[2] + o.lift)
    val far = 4.0 * (hi[0] - lo[0] + hi[1] - lo[1] + hi[2] - lo[2])
    // a square on the plane that is far too big, cut down to the box one side at a time
    var ring = listOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1).map { (u, v) -> DoubleArray(3) { c[it] + far * (u * f[it] + v * f[3 + it]) } }
    for (a in 0..2) for (side in 0..1) {
        // the plane may run along a side of the box: a hair of room keeps it
        fun inside(q: DoubleArray) = (if (side == 0) q[a] - lo[a] else hi[a] - q[a]) + 1e-3
        ring = ring.flatMapIndexed { i, q ->
            val r = ring[(i + 1) % ring.size]; val dq = inside(q); val dr = inside(r)
            listOfNotNull(q.takeIf { dq >= 0 }, if ((dq >= 0) != (dr >= 0)) DoubleArray(3) { q[it] + (r[it] - q[it]) * dq / (dq - dr) } else null)
        }
    }
    return FloatArray(ring.size * 3) { ring[it / 3][it % 3].toFloat() }
}

/** The outline of the cut face and the connectors on it; those that don't fit where they are in red. */
private fun jointMarks(o: PlacedObject, bed: Bed, cut: CutPlan, spots: JointSpots, dark: Boolean): List<SceneMark> {
    val level = cut.level(o); val f = cut.frame
    fun loop(uv: FloatArray): FloatArray {
        val out = FloatArray(uv.size / 2 * 3)
        for (i in 0 until uv.size / 2) {
            val p = FloatArray(3) { k -> (f[k] * uv[i * 2] + f[3 + k] * uv[i * 2 + 1] + f[6 + k] * level).toFloat() }
            out[i * 3] = p[0] + o.x - bed.originX; out[i * 3 + 1] = p[1] + o.y - bed.originY; out[i * 3 + 2] = p[2] + o.lift
        }
        return out
    }
    val good = SceneRenderer.accentColor(dark); val bad = SceneRenderer.displayColor(PaintColors.OFF, dark)
    return spots.face.map { SceneMark(loop(it), good, false) } +
        spots.at.indices.map { SceneMark(loop(spots.outline(it)), if (spots.fits.getOrElse(it) { true }) good else bad, true) }
}

private sealed interface Hit {
    /** A model, where on it (renderer coordinates, when that is known), and which plate it stands on when that isn't the one on screen. */
    data class Model(val id: Long, val at: FloatArray? = null, val plate: Int = -1) : Hit
    data object Tower : Hit
    /** Bare ground of another plate, in the view of all plates. */
    data class Plate(val index: Int) : Hit
}

/** A point on the plate (renderer coordinates) in the coordinates of an object's mesh, or null if its transform can't be undone. */
private fun toLocal(o: PlacedObject, bed: Bed, inv: FloatArray, p: FloatArray) =
    Mat3.apply(inv, p[0] - (o.x - bed.originX), p[1] - (o.y - bed.originY), p[2] - o.lift)

/**
 * What is under a screen point: the model whose surface the ray reaches first, or the prime tower if that comes
 * before it. Boxes alone get it wrong on a busy plate, where a tall part's box covers the small part beside it. A
 * tap that misses every surface still selects by box, so thin and tiny parts stay easy to hit.
 */
private fun pickScene(s: AppState, renderer: SceneRenderer, sx: Float, sy: Float): Hit? {
    val (near, far) = renderer.ray(sx, sy) ?: return null
    var best: Hit? = null; var bestT = Float.MAX_VALUE
    var boxed: Hit? = null; var boxT = Float.MAX_VALUE
    fun look(objects: List<PlacedObject>, near: FloatArray, far: FloatArray, plate: Int) { for (o in objects) {
        val tb = renderer.rayBox(near, far, worldBox(o, s.bed)) ?: continue
        if (tb < boxT) { boxT = tb; boxed = Hit.Model(o.id, null, plate) }
        // t stays the fraction of the way from near to far under the transform, so it compares across objects
        val inv = Mat3.inverse(o.xf) ?: continue
        val a = toLocal(o, s.bed, inv, near); val b = toLocal(o, s.bed, inv, far)
        val hit = o.mesh.raycast(a[0], a[1], a[2], b[0] - a[0], b[1] - a[1], b[2] - a[2]) ?: continue
        if (hit[0] < bestT) { bestT = hit[0]; best = Hit.Model(o.id, FloatArray(3) { near[it] + (far[it] - near[it]) * hit[0] }, plate) }
    } }
    look(s.objects, near, far, -1)
    if (s.platesAround) for (i in s.plates.indices) if (i != s.plateAt) s.around[s.plates[i].id]?.let { p ->
        val at = s.plateOffset(i)
        look(p.objects, floatArrayOf(near[0] - at[0], near[1] - at[1], near[2]), floatArrayOf(far[0] - at[0], far[1] - at[1], far[2]), i)
    }
    s.tower?.let { t ->
        val tt = renderer.rayBox(near, far, towerBox(t, s.bed, s.objects))
        if (tt != null && tt < bestT) { bestT = tt; best = Hit.Tower }
    }
    return best ?: boxed ?: if (!s.platesAround) null else renderer.groundAt(sx, sy, 0f)?.let { g -> s.plateUnder(g[0], g[1]).takeIf { it >= 0 && it != s.plateAt }?.let { Hit.Plate(it) } }
}

/** The ray under a screen point from the middle of an object, in millimetres along the plate's axes: origin, then direction. */
private fun plateRay(s: AppState, renderer: SceneRenderer, o: PlacedObject, sx: Float, sy: Float): Pair<FloatArray, FloatArray>? {
    val (near, far) = renderer.ray(sx, sy) ?: return null
    return floatArrayOf(near[0] - (o.x - s.bed.originX), near[1] - (o.y - s.bed.originY), near[2] - o.lift) to FloatArray(3) { far[it] - near[it] }
}

/** The made shape in hand while a finger moves it: how it was, where on it the finger landed, and for text, on which face of the model that is. */
private class ShapeGrip(val id: Long, val index: Int, val shape: MadeShape, val at: FloatArray, val face: Pair<FloatArray, FloatArray>?)

/** The shape in hand, which may be a part of the model. */
private fun heldShape(s: AppState, o: PlacedObject, index: Int): MadeShape? = s.partHold?.let { h -> h.parts[h.part]?.now } ?: o.extras.getOrNull(index)?.shape

private fun gripShape(s: AppState, renderer: SceneRenderer, x: Float, y: Float): ShapeGrip? {
    val o = s.objects.firstOrNull { it.id == s.selectedId } ?: return null
    val shape = heldShape(s, o, s.shapeIndex) ?: return null
    val (a, d) = plateRay(s, renderer, o, x, y) ?: return null
    val t = shape.looks.hit(o.xf, a, d) ?: return null
    return ShapeGrip(o.id, s.shapeIndex, shape, FloatArray(3) { a[it] + d[it] * t }, if (shape.onFace) faceUnder(s, renderer, o, x, y) else null)
}

/** The shape of the selected model under a screen point that isn't the one in hand: its place among the extras, the nearest first. */
private fun otherShape(s: AppState, renderer: SceneRenderer, x: Float, y: Float): Int? {
    val o = s.objects.firstOrNull { it.id == s.selectedId } ?: return null
    val (a, d) = plateRay(s, renderer, o, x, y) ?: return null
    s.partHold?.let { h -> return h.parts.mapNotNull { (i, p) -> p.now.hit(o.xf, a, d)?.let { i to it } }.minByOrNull { it.second }?.first?.takeIf { it != h.part } }
    return o.extras.indices.filter { it != s.shapeIndex && o.extras[it].on }.mapNotNull { k -> o.extras[k].shape.looks.hit(o.xf, a, d)?.let { k to it } }.minByOrNull { it.second }?.first
}

/** Where the model's own surface is under a screen point, from the middle of the model, and which way it looks there. */
private fun faceUnder(s: AppState, renderer: SceneRenderer, o: PlacedObject, x: Float, y: Float): Pair<FloatArray, FloatArray>? {
    val (near, far) = renderer.ray(x, y) ?: return null
    val inv = Mat3.inverse(o.xf) ?: return null
    val a = toLocal(o, s.bed, inv, near); val b = toLocal(o, s.bed, inv, far)
    val hit = o.mesh.raycast(a[0], a[1], a[2], b[0] - a[0], b[1] - a[1], b[2] - a[2]) ?: return null
    val n = faceNormal(inv, hit, near, far) ?: return null
    val t = hit[0]
    return Mat3.apply(o.xf, a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t) to n
}

/**
 * Moves the shape in hand to the finger. It keeps its height and slides over the plate, or keeps its place and goes up and
 * down; seen from the side, where the plate is a line, it slides along the screen. Text and drawings stay on the model
 * instead: they slide along the face they are on, and turn onto the next one with the finger.
 */
private fun dragShape(s: AppState, renderer: SceneRenderer, g: ShapeGrip, x: Float, y: Float) {
    val o = s.objects.firstOrNull { it.id == g.id } ?: return
    if (g.shape.onFace) {
        val e = o.extras.getOrNull(g.index) ?: return
        val (at, n) = faceUnder(s, renderer, o, x, y) ?: return
        val f = g.face
        s.setShape(o.id, g.index, if (f != null && f.second[0] * n[0] + f.second[1] * n[1] + f.second[2] * n[2] > 0.9999f) {
            val p = g.shape.place(o.xf)
            (0..2).fold(g.shape) { sh, i -> sh.placed(o.xf, i, p[i] + at[i] - f.first[i]) }
        } else {
            val size = g.shape.size(o.xf)
            MadeShape.onFace(o.xf, size, at, n, (size[2] / 2 - ART_SINK) * if (e.kind == "part") 1f else -1f, g.shape.art ?: return)
        })
        return
    }
    val (a, d) = plateRay(s, renderer, o, x, y) ?: return
    val az = Math.toRadians(renderer.azimuth.toDouble())
    val right = floatArrayOf(cos(az).toFloat(), sin(az).toFloat(), 0f)
    val length = sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
    val flat = !s.shapeLifts && abs(d[2]) > 0.2f * length
    // the plane the finger moves on goes through the spot it took hold of
    val n = if (flat) floatArrayOf(0f, 0f, 1f) else floatArrayOf(-right[1], right[0], 0f)
    val across = n[0] * d[0] + n[1] * d[1] + n[2] * d[2]
    if (abs(across) < 1e-3f * length) return
    val t = (0..2).fold(0f) { sum, i -> sum + n[i] * (g.at[i] - a[i]) } / across
    if (t < 0f || t > 1f) return
    val by = FloatArray(3) { a[it] + d[it] * t - g.at[it] }
    val p = g.shape.place(o.xf); val reach = g.shape.reach(o.xf); val ends = g.shape.ends(o.xf)
    fun tenth(v: Float) = (v * 10f).roundToInt() / 10f
    val to = if (s.shapeLifts) {
        // its underside goes by tenths of a millimetre above the plate, from well under it to the top of the model
        val low = tenth(p[2] + by[2] + ends[0] - o.rb[2]).coerceIn(-(ends[1] - ends[0]), max(0f, o.size()[2]))
        g.shape.placed(o.xf, 2, low + o.rb[2] - ends[0])
    } else (0..1).fold(g.shape) { sh, i ->
        val mid = (o.rb[i] + o.rb[i + 3]) / 2; val far = (o.rb[i + 3] - o.rb[i]) / 2 + reach[i]
        val v = if (flat) by[i] else right[i] * (by[0] * right[0] + by[1] * right[1])
        sh.placed(o.xf, i, mid + tenth(p[i] + v - mid).coerceIn(-far, far))
    }
    if (s.partHold != null) s.setPart(to) else s.setShape(o.id, g.index, to)
}

/** Puts the text or drawing that waits for it on the face of its model under a screen point. */
private fun placeArt(s: AppState, renderer: SceneRenderer, sx: Float, sy: Float) {
    val o = s.objects.firstOrNull { it.id == s.artToPlace?.on } ?: run { s.artToPlace = null; return }
    val (at, n) = faceUnder(s, renderer, o, sx, sy) ?: run { s.toast = "Tap the model itself"; return }
    s.placeArt(at, n)
}

/** Which way the face of a [hit] looks on the plate, as a unit vector towards the camera. */
internal fun faceNormal(inv: FloatArray, hit: FloatArray, near: FloatArray, far: FloatArray): FloatArray? {
    // Normals go through the inverse transpose, which keeps them square to a face that was stretched. Then towards
    // the camera, whichever way the mesh happens to be wound.
    var n = Mat3.applyT(inv, hit[1], hit[2], hit[3])
    val vx = far[0] - near[0]; val vy = far[1] - near[1]; val vz = far[2] - near[2]
    if (n[0] * vx + n[1] * vy + n[2] * vz > 0f) n = floatArrayOf(-n[0], -n[1], -n[2])
    val l = sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2])
    return if (l < 1e-9f) null else floatArrayOf(n[0] / l, n[1] / l, n[2] / l)
}

/** "Lay flat": turn the selected object so the tapped face points straight down onto the bed. */
private fun layFlat(s: AppState, renderer: SceneRenderer, sx: Float, sy: Float) {
    val o = s.objects.firstOrNull { it.id == s.selectedId } ?: run { s.layFlatMode = false; return }
    val (near, far) = renderer.ray(sx, sy) ?: return
    val inv = Mat3.inverse(o.xf) ?: run { s.layFlatMode = false; return }
    val a = toLocal(o, s.bed, inv, near); val b = toLocal(o, s.bed, inv, far)
    val hit = o.mesh.raycast(a[0], a[1], a[2], b[0] - a[0], b[1] - a[1], b[2] - a[2])
    if (hit == null) { s.toast = "Tap a face of the selected model"; return }
    val n = faceNormal(inv, hit, near, far) ?: return
    s.transformSelected(Mat3.fromTo(n[0], n[1], n[2], 0f, 0f, -1f))
    s.layFlatMode = false
}
