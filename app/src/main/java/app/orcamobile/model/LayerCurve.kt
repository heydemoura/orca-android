package app.orcamobile.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Layer heights along the height of a model, as they are drawn by hand. They are kept the way Orca keeps them: [z, layer
 * height, z, layer height…] in mm, going up, straight lines in between. To change them they are spread out on a grid of
 * even steps (one layer height every [step] mm, from the foot of the model to its top) and packed again afterwards.
 */
object LayerCurve {
    /** The steps of the grid: a tenth of a millimetre, as on the desktop, and coarser on a tall model. */
    fun step(top: Float) = top / cells(top)
    private fun cells(top: Float) = ceil(top / 0.1f).toInt().coerceIn(20, 1500)

    /** The layer height of [p] at [z]; where it jumps, the one above the jump. */
    fun at(p: FloatArray, z: Float): Float {
        if (p.size < 2) return 0f
        var i = 0
        while (i + 3 < p.size && p[i + 2] <= z) i += 2
        if (i + 3 >= p.size || z <= p[i]) return p[i + 1]
        return p[i + 1] + (p[i + 3] - p[i + 1]) * (z - p[i]) / (p[i + 2] - p[i])
    }

    /** [p] on the grid of a model [top] mm tall. Drawn on a model of another height, it is stretched to this one. */
    fun grid(p: FloatArray, top: Float): FloatArray {
        val n = cells(top); val drawn = p.getOrElse(p.size - 2) { top }.takeIf { it > 0f } ?: top
        return FloatArray(n + 1) { at(p, drawn * it / n) }
    }

    /** The height of a grid at [z]. */
    fun on(g: FloatArray, z: Float, top: Float): Float {
        val f = (z / top * (g.size - 1)).coerceIn(0f, (g.size - 1).toFloat()); val i = min(f.toInt(), g.size - 2)
        return g[i] + (g[i + 1] - g[i]) * (f - i)
    }

    /** The grid as [z, layer height…], point by point. */
    fun pairs(g: FloatArray, top: Float) = FloatArray(g.size * 2) { if (it % 2 == 0) top * (it / 2) / (g.size - 1) else g[it / 2] }

    /** The same, without the points that a straight line runs through anyway (to 0.0005 mm). */
    fun packed(g: FloatArray, top: Float): FloatArray {
        val out = ArrayList<Float>()
        fun put(i: Int) { out.add(if (i == g.size - 1) top else top * i / (g.size - 1)); out.add((g[i] * 10000f).roundToInt() / 10000f) }
        put(0)
        var from = 0; var last = 1; var low = -Float.MAX_VALUE; var high = Float.MAX_VALUE
        var i = 1
        while (i < g.size) {
            val slope = (g[i] - g[from]) / (i - from)
            if (slope < low || slope > high) { put(last); from = last; low = -Float.MAX_VALUE; high = Float.MAX_VALUE; i = from + 1; last = i; continue }
            low = max(low, (g[i] - 0.0005f - g[from]) / (i - from)); high = min(high, (g[i] + 0.0005f - g[from]) / (i - from))
            last = i++
        }
        put(g.size - 1)
        return out.toFloatArray()
    }

    /** Steps and corners rounded off, over about [reach] mm. */
    fun smooth(g: FloatArray, top: Float, reach: Float): FloatArray {
        val r = (reach / 3 / step(top)).roundToInt().coerceIn(1, g.size / 4)
        var a = g
        repeat(3) {
            val b = FloatArray(a.size)
            var sum = 0.0
            fun v(i: Int) = a[i.coerceIn(0, a.size - 1)].toDouble()
            for (i in -r..r) sum += v(i)
            for (i in a.indices) { b[i] = (sum / (2 * r + 1)).toFloat(); sum += v(i + r + 1) - v(i - r) }
            a = b
        }
        return a
    }
}

/**
 * One stroke of a finger over the layer heights in [base]. Where the finger has been, the layers are as high as it said;
 * beside that they run back to what they were over [reach] mm, so that no two layers next to each other differ much.
 */
class LayerStroke(private val base: FloatArray, private val top: Float, private val reach: Float, private val low: Float, private val high: Float) {
    private val drawn = base.copyOf()
    private var first = -1; private var last = -1   // the stretch the finger has covered
    private var at = -1; private var h = 0f

    /** The finger is at [z] now and wants layers of [height] there. Returns the layer heights that makes. */
    fun to(z: Float, height: Float): FloatArray {
        val i = (z / top * (base.size - 1)).roundToInt().coerceIn(0, base.size - 1)
        val v = height.coerceIn(low, max(low, high))
        val was = at
        if (was < 0 || was == i) drawn[i] = v
        else for (k in min(was, i)..max(was, i)) drawn[k] = h + (v - h) * abs(k - was) / abs(i - was)
        first = if (first < 0) i else min(first, i); last = max(last, i)
        at = i; h = v
        val cell = LayerCurve.step(top)
        return FloatArray(base.size) { k ->
            val edge = if (k < first) first else if (k > last) last else return@FloatArray drawn[k]
            val away = abs(k - edge) * cell
            if (away >= reach) base[k] else base[k] + (drawn[edge] - base[edge]) * (0.5f + 0.5f * cos(PI.toFloat() * away / reach))
        }.also { a -> for (k in a.indices) a[k] = a[k].coerceIn(low, max(low, high)) }
    }
}
