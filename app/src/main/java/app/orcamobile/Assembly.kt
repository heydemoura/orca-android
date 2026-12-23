package app.orcamobile

import app.orcamobile.model.Mat3
import app.orcamobile.model.PlacedObject
import app.orcamobile.model.Stance

/** What can be done to a model in the assembly view. */
enum class AssemblyTab(val label: String) { Move("Move"), Turn("Turn"), Join("Join") }

/** A spot on model [id] in the assembly view: the middle of a face of it, and which way that looks. */
class FaceSpot(val id: Long, val at: FloatArray, val normal: FloatArray)

/** A spot that was tapped to be measured: on model [id], [at] in the frame of its mesh, and how much a finger covers there in mm. */
class MeasurePick(val id: Long, val at: FloatArray, val near: Float)

/** What was measured: "point", "edge", "circle" or "plane", its place in the view and its size. */
class Measured(val type: String, val a: FloatArray, val b: FloatArray, val length: Float, val radius: Float, val area: Float, val triangles: FloatArray)

/** How far two things are from each other, and where. */
class MeasuredWay(val d: Float, val from: FloatArray, val to: FloatArray)

/** One or two things measured. [distance] is the shortest way, [middles] the one from the middle of what is round. [across]: the angle is that of two edges that pass each other. */
class Measurement(val things: List<Measured>, val distance: MeasuredWay?, val middles: MeasuredWay?, val angle: Float?, val across: Boolean)

/**
 * One model in the assembly view: the [index]-th of plate [plate] (its id). [placed] is where it is there as long as nobody
 * has moved anything, [own] whether it has a place of its own by now.
 */
class AssemblyItem private constructor(val plate: Long, val index: Int, val o: PlacedObject, private val placed: Stance, val stance: Stance, val own: Boolean, known: Pair<FloatArray, FloatArray>?) {
    constructor(plate: Long, index: Int, o: PlacedObject, placed: Stance) : this(plate, index, o, placed, o.stance ?: placed, o.stance != null, null)

    /** Its turn and size in one: what takes the mesh into the view, before [Stance.t]. And the bounds it has then. */
    private val shape: Pair<FloatArray, FloatArray> = known ?: Mat3.mulRaw(stance.r, o.stretch).let { it to o.mesh.rotatedBounds(it) }
    val linear: FloatArray get() = shape.first

    /** minx, miny, minz, maxx, maxy, maxz in the view. */
    val box: FloatArray = FloatArray(6) { shape.second[it] + stance.t[it % 3] }
    val middle: FloatArray get() = FloatArray(3) { (box[it] + box[it + 3]) / 2 }

    fun at(s: Stance) = AssemblyItem(plate, index, o, placed, s, true, shape.takeIf { s.r.contentEquals(stance.r) })
    fun asPlaced() = AssemblyItem(plate, index, o, placed, placed, false, shape.takeIf { placed.r.contentEquals(stance.r) })

    /** Turned by [q] about the point [about]. */
    fun turned(q: FloatArray, about: FloatArray): Stance {
        val d = Mat3.apply(q, stance.t[0] - about[0], stance.t[1] - about[1], stance.t[2] - about[2])
        return Stance(Mat3.mul(q, stance.r), FloatArray(3) { about[it] + d[it] })
    }
    fun moved(x: Float, y: Float, z: Float) = Stance(stance.r, floatArrayOf(stance.t[0] + x, stance.t[1] + y, stance.t[2] + z))

    companion object {
        /** The box round all of [items]; null when there are none. */
        fun boxOf(items: List<AssemblyItem>): FloatArray? =
            if (items.isEmpty()) null else FloatArray(6) { k -> if (k < 3) items.minOf { it.box[k] } else items.maxOf { it.box[k] } }
    }
}
