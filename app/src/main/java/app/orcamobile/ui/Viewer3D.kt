package app.orcamobile.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.orcamobile.AppState
import app.orcamobile.Sheet
import app.orcamobile.model.Mesh
import app.orcamobile.viewer.SceneObject
import app.orcamobile.viewer.SceneRenderer
import app.orcamobile.viewer.SceneView
import java.util.WeakHashMap
import kotlin.math.cos
import kotlin.math.sin

private val vertexCache = WeakHashMap<Mesh, FloatArray>()

private fun vertexData(m: Mesh): FloatArray = synchronized(vertexCache) { vertexCache.getOrPut(m) { m.toVertexData() } }

@Composable
fun Viewer3D(s: AppState, preview: Boolean, maxLayer: Int = Int.MAX_VALUE, modifier: Modifier = Modifier) {
    val dark = isSystemInDarkTheme()
    val renderer = remember { SceneRenderer().also { it.bedW = s.bed.w; it.bedD = s.bed.d; it.fitBed() } }
    val bed = s.bed
    val objs = s.objects.toList()
    val sel = s.selectedId
    val tp = s.toolpaths
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SceneView(ctx, renderer).apply {
                onTap = { x, y ->
                    if (!renderer.showToolpaths) {
                        val hit = renderer.pick(x, y, worldBoxes(s))
                        s.selectedId = hit
                        if (hit == null) s.sheet = Sheet.None
                    }
                }
                onLongPress = { x, y ->
                    if (renderer.showToolpaths) false else {
                        val hit = renderer.pick(x, y, worldBoxes(s))
                        if (hit != null) s.selectedId = hit
                        hit != null
                    }
                }
                onDragObject = { dx, dy -> s.selectedId?.let { id -> s.update(id) { it.copy(x = it.x + dx, y = it.y + dy) } } }
            }
        },
        update = { v ->
            if (renderer.bedW != bed.w || renderer.bedD != bed.d) { renderer.bedW = bed.w; renderer.bedD = bed.d; renderer.fitBed() }
            renderer.darkTheme = dark
            renderer.originX = bed.originX; renderer.originY = bed.originY
            renderer.showToolpaths = preview
            renderer.toolpaths = tp
            renderer.maxLayer = maxLayer
            renderer.objects = objs.map { SceneObject(it.id, vertexData(it.mesh), it.x - bed.originX, it.y - bed.originY, it.rotZ, it.scale, it.id == sel) }
            v.requestRender()
        }
    )
}

/** Axis-aligned world bounds per object (rotation-aware on XY), in renderer coords. */
private fun worldBoxes(s: AppState): List<Pair<Long, FloatArray>> = s.objects.map { o ->
    val b = o.mesh.bounds()
    val r = Math.toRadians(o.rotZ.toDouble()); val c = cos(r).toFloat(); val sn = sin(r).toFloat()
    var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
    for (px in floatArrayOf(b[0], b[3])) for (py in floatArrayOf(b[1], b[4])) {
        val wx = (px * c - py * sn) * o.scale; val wy = (px * sn + py * c) * o.scale
        x0 = minOf(x0, wx); x1 = maxOf(x1, wx); y0 = minOf(y0, wy); y1 = maxOf(y1, wy)
    }
    val ox = o.x - s.bed.originX; val oy = o.y - s.bed.originY
    o.id to floatArrayOf(ox + x0, oy + y0, 0f, ox + x1, oy + y1, b[5] * o.scale)
}
