package app.orcamobile.model

import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Triangle soup: 9 floats per triangle (x,y,z for 3 vertices), Z up, millimetres. [runs] says which part of the
 * model each stretch of triangles belongs to and what its file painted it with: triples of part index, painted
 * colour (0 = not painted, k = painted with the file's filament k) and triangle count.
 */
class Mesh(val triangles: FloatArray, val runs: IntArray = intArrayOf(0, 0, triangles.size / 9)) {
    val triangleCount get() = triangles.size / 9

    /**
     * The different part + painted colour pairs in the mesh, each as [part, paint], in the order they first come
     * up. A triangle's group is its index in this list: the 3D view gives every group its own colour.
     */
    val groups: List<IntArray> by lazy {
        val seen = LinkedHashMap<Long, IntArray>()
        var i = 0
        while (i + 2 < runs.size) {
            if (seen.size < MAX_GROUPS) seen.getOrPut(runs[i].toLong() shl 32 or runs[i + 1].toLong()) { intArrayOf(runs[i], runs[i + 1]) }
            i += 3
        }
        if (seen.isEmpty()) listOf(intArrayOf(0, 0)) else seen.values.toList()
    }

    /** Floats per vertex of [toVertexData]: position and normal, plus the group where there is more than one. */
    val stride: Int get() = if (groups.size > 1) 7 else 6

    /** Each part of the model by its number as a mesh of its own, everything staying where it is; just the whole when there is one part. */
    val pieces: List<Pair<Int, Mesh>> by lazy {
        val parts = (0 until runs.size / 3).map { runs[it * 3] }.distinct()
        if (parts.size < 2) listOf((parts.firstOrNull() ?: 0) to this)
        else parts.map { part ->
            var count = 0
            for (i in 0 until runs.size / 3) if (runs[i * 3] == part) count += runs[i * 3 + 2]
            val out = FloatArray(count * 9); val own = ArrayList<Int>()
            var from = 0; var to = 0
            for (i in 0 until runs.size / 3) {
                val n = min(runs[i * 3 + 2] * 9, triangles.size - from)
                if (runs[i * 3] == part) { triangles.copyInto(out, to, from, from + n); to += n; own += listOf(part, runs[i * 3 + 1], runs[i * 3 + 2]) }
                from += n
            }
            part to Mesh(out, own.toIntArray())
        }
    }

    /**
     * The middle of the flat face triangle [t] is part of: all that joins up with it on the same plane, by its area. A
     * ring has its middle in its hole.
     */
    fun faceMiddle(t: Int): FloatArray {
        val v = triangles
        fun normal(i: Int): FloatArray {
            val b = i * 9
            val ax = v[b + 3] - v[b]; val ay = v[b + 4] - v[b + 1]; val az = v[b + 5] - v[b + 2]
            val cx = v[b + 6] - v[b]; val cy = v[b + 7] - v[b + 1]; val cz = v[b + 8] - v[b + 2]
            return floatArrayOf(ay * cz - az * cy, az * cx - ax * cz, ax * cy - ay * cx)
        }
        val n = normal(t).let { n -> val l = sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]).coerceAtLeast(1e-12f); FloatArray(3) { n[it] / l } }
        val d = n[0] * v[t * 9] + n[1] * v[t * 9 + 1] + n[2] * v[t * 9 + 2]
        // every corner of a triangle that lies on the plane, and those that share one with a triangle already taken
        fun key(x: Float, by: Long) = Math.round(x * 1000.0) * by
        fun corner(i: Int, c: Int): Long {
            val b = i * 9 + c * 3
            return key(v[b], 73856093L) xor key(v[b + 1], 19349663L).rotateLeft(7) xor key(v[b + 2], 83492791L).rotateLeft(14)
        }
        val at = HashMap<Long, ArrayList<Int>>()
        for (i in 0 until triangleCount) {
            var on = true
            for (c in 0..2) { val b = i * 9 + c * 3; if (abs(n[0] * v[b] + n[1] * v[b + 1] + n[2] * v[b + 2] - d) > 0.01f) { on = false; break } }
            if (on) for (c in 0..2) at.getOrPut(corner(i, c)) { ArrayList() }.add(i)
        }
        val seen = hashSetOf(t); val next = ArrayDeque(listOf(t))
        val sum = DoubleArray(3); var area = 0.0
        while (next.isNotEmpty()) {
            val i = next.removeFirst(); val m = normal(i)
            val a = sqrt(m[0] * m[0] + m[1] * m[1] + m[2] * m[2]).toDouble()
            area += a
            for (k in 0..2) sum[k] += a * (v[i * 9 + k] + v[i * 9 + 3 + k] + v[i * 9 + 6 + k]) / 3
            for (c in 0..2) at[corner(i, c)]?.forEach { if (seen.add(it)) next.add(it) }
        }
        return if (area < 1e-12) floatArrayOf(v[t * 9], v[t * 9 + 1], v[t * 9 + 2]) else FloatArray(3) { (sum[it] / area).toFloat() }
    }

    /** How far the point is from the surface, squared. */
    fun distance2(x: Float, y: Float, z: Float): Float {
        val v = triangles; var best = Float.MAX_VALUE
        val p = floatArrayOf(x, y, z); val a = FloatArray(3); val b = FloatArray(3); val w = FloatArray(3)
        fun dot(p: FloatArray, q: FloatArray) = p[0] * q[0] + p[1] * q[1] + p[2] * q[2]
        for (t in 0 until triangleCount) {
            val o = t * 9
            for (k in 0..2) { a[k] = v[o + 3 + k] - v[o + k]; b[k] = v[o + 6 + k] - v[o + k]; w[k] = p[k] - v[o + k] }
            val aa = dot(a, a); val ab = dot(a, b); val bb = dot(b, b); val aw = dot(a, w); val bw = dot(b, w); val ww = dot(w, w)
            fun at(s: Float, u: Float) = s * s * aa + 2 * s * u * ab + u * u * bb - 2 * s * aw - 2 * u * bw + ww
            val k = aa * bb - ab * ab
            val s = if (k > 1e-12f) (bb * aw - ab * bw) / k else -1f; val u = if (k > 1e-12f) (aa * bw - ab * aw) / k else -1f
            val d = if (s >= 0f && u >= 0f && s + u <= 1f) at(s, u) else {
                // beside it: the nearest of its three sides counts
                val s1 = if (aa > 0f) (aw / aa).coerceIn(0f, 1f) else 0f; val u1 = if (bb > 0f) (bw / bb).coerceIn(0f, 1f) else 0f
                val cc = aa - 2 * ab + bb; val r = if (cc > 0f) ((aa - ab - aw + bw) / cc).coerceIn(0f, 1f) else 0f
                minOf(at(s1, 0f), at(0f, u1), at(1f - r, r))
            }
            if (d < best) best = d
        }
        return best
    }

    /** The part of the model triangle [t] belongs to. */
    fun partOf(t: Int): Int {
        var i = 0; var end = 0
        while (i + 2 < runs.size) { end += runs[i + 2]; if (t < end) return runs[i]; i += 3 }
        return 0
    }

    private var cachedBounds: FloatArray? = null

    /** minX, minY, minZ, maxX, maxY, maxZ. */
    fun bounds(): FloatArray = cachedBounds ?: rotatedBounds(Mat3.IDENTITY).also { cachedBounds = it }

    /** Bounds of the mesh after applying the 3×3 transform [r] (row-major) to every vertex. */
    fun rotatedBounds(r: FloatArray): FloatArray {
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var z0 = Float.MAX_VALUE
        var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
        val t = triangles
        var i = 0
        while (i < t.size) {
            val px = t[i]; val py = t[i + 1]; val pz = t[i + 2]
            val x = r[0] * px + r[1] * py + r[2] * pz
            val y = r[3] * px + r[4] * py + r[5] * pz
            val z = r[6] * px + r[7] * py + r[8] * pz
            if (x < x0) x0 = x; if (y < y0) y0 = y; if (z < z0) z0 = z
            if (x > x1) x1 = x; if (y > y1) y1 = y; if (z > z1) z1 = z
            i += 3
        }
        if (t.isEmpty()) return FloatArray(6)
        return floatArrayOf(x0, y0, z0, x1, y1, z1)
    }

    /** The centre of the bounding box. */
    fun center(): FloatArray { val b = bounds(); return floatArrayOf((b[0] + b[3]) / 2, (b[1] + b[4]) / 2, (b[2] + b[5]) / 2) }

    /** A copy translated so the bounding-box centre sits on the origin (what libslic3r's center_around_origin does). */
    fun centered(): Mesh = center().let { c -> if (abs(c[0]) < 1e-6f && abs(c[1]) < 1e-6f && abs(c[2]) < 1e-6f) this else Mesh(moved(triangles, c), runs) }

    /**
     * Interleaved position + flat normal for the viewer, [stride] floats per vertex: a mesh with several groups
     * also carries each vertex's group number, which the renderer turns into that group's colour.
     */
    fun toVertexData(): FloatArray {
        val st = stride
        val out = FloatArray(triangleCount * 3 * st)
        // the group of every run, in the order of the triangles
        val index = HashMap<Long, Int>()
        groups.forEachIndexed { i, g -> index[g[0].toLong() shl 32 or g[1].toLong()] = i }
        var run = 0; var left = if (runs.size >= 3) runs[2] else Int.MAX_VALUE
        var group = if (runs.size >= 3) index[runs[0].toLong() shl 32 or runs[1].toLong()] ?: 0 else 0
        var t = 0
        while (t < triangleCount) {
            while (left <= 0 && run + 5 < runs.size) {
                run += 3; left = runs[run + 2]
                group = index[runs[run].toLong() shl 32 or runs[run + 1].toLong()] ?: groups.size - 1
            }
            left--
            val b = t * 9
            val ax = triangles[b + 3] - triangles[b]; val ay = triangles[b + 4] - triangles[b + 1]; val az = triangles[b + 5] - triangles[b + 2]
            val bx = triangles[b + 6] - triangles[b]; val by = triangles[b + 7] - triangles[b + 1]; val bz = triangles[b + 8] - triangles[b + 2]
            var nx = ay * bz - az * by; var ny = az * bx - ax * bz; var nz = ax * by - ay * bx
            val l = sqrt(nx * nx + ny * ny + nz * nz).let { if (it == 0f) 1f else it }
            nx /= l; ny /= l; nz /= l
            for (v in 0 until 3) {
                val o = (t * 3 + v) * st
                out[o] = triangles[b + v * 3]; out[o + 1] = triangles[b + v * 3 + 1]; out[o + 2] = triangles[b + v * 3 + 2]
                out[o + 3] = nx; out[o + 4] = ny; out[o + 5] = nz
                if (st == 7) out[o + 6] = group.toFloat()
            }
            t++
        }
        return out
    }

    /**
     * Nearest intersection of the ray origin→origin+dir (mesh-local coordinates) with the mesh.
     * Returns [t, nx, ny, nz, triangle] (unit face normal, number of the triangle hit) or null.
     * Möller–Trumbore over every triangle. With [clip] (nx, ny, nz, d) the mesh is cut open: points with n·p > d are
     * away, and a ray that meets a face from behind has landed on the solid cut, which is no hit.
     */
    fun raycast(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float, clip: FloatArray? = null): FloatArray? {
        val t = triangles
        var best = Float.MAX_VALUE
        var bi = -1
        var i = 0
        while (i < t.size) {
            val ax = t[i]; val ay = t[i + 1]; val az = t[i + 2]
            val e1x = t[i + 3] - ax; val e1y = t[i + 4] - ay; val e1z = t[i + 5] - az
            val e2x = t[i + 6] - ax; val e2y = t[i + 7] - ay; val e2z = t[i + 8] - az
            val px = dy * e2z - dz * e2y; val py = dz * e2x - dx * e2z; val pz = dx * e2y - dy * e2x
            val det = e1x * px + e1y * py + e1z * pz
            if (det > 1e-9f || det < -1e-9f) {
                val inv = 1f / det
                val tx = ox - ax; val ty = oy - ay; val tz = oz - az
                val u = (tx * px + ty * py + tz * pz) * inv
                if (u >= 0f && u <= 1f) {
                    val qx = ty * e1z - tz * e1y; val qy = tz * e1x - tx * e1z; val qz = tx * e1y - ty * e1x
                    val v = (dx * qx + dy * qy + dz * qz) * inv
                    if (v >= 0f && u + v <= 1f) {
                        val d = (e2x * qx + e2y * qy + e2z * qz) * inv
                        if (d > 1e-5f && d < best && (clip == null || clip[0] * (ox + d * dx) + clip[1] * (oy + d * dy) + clip[2] * (oz + d * dz) <= clip[3])) { best = d; bi = i }
                    }
                }
            }
            i += 9
        }
        if (bi < 0) return null
        val e1x = t[bi + 3] - t[bi]; val e1y = t[bi + 4] - t[bi + 1]; val e1z = t[bi + 5] - t[bi + 2]
        val e2x = t[bi + 6] - t[bi]; val e2y = t[bi + 7] - t[bi + 1]; val e2z = t[bi + 8] - t[bi + 2]
        var nx = e1y * e2z - e1z * e2y; var ny = e1z * e2x - e1x * e2z; var nz = e1x * e2y - e1y * e2x
        val l = sqrt(nx * nx + ny * ny + nz * nz).let { if (it == 0f) 1f else it }
        nx /= l; ny /= l; nz /= l
        if (clip != null && nx * dx + ny * dy + nz * dz > 0f) return null
        return floatArrayOf(best, nx, ny, nz, (bi / 9).toFloat())
    }

    companion object {
        /** More groups than this share the last one's colour in the 3D view; no real model comes near. */
        const val MAX_GROUPS = 1024

        /** A triangle soup with [by] (x, y, z) taken off every point. */
        fun moved(triangles: FloatArray, by: FloatArray): FloatArray {
            val t = triangles.copyOf()
            var i = 0
            while (i + 2 < t.size) { t[i] -= by[0]; t[i + 1] -= by[1]; t[i + 2] -= by[2]; i += 3 }
            return t
        }

        fun loadStl(file: File): Mesh = file.inputStream().buffered().use { parseStl(it.readBytes()) }
        fun loadStl(input: InputStream): Mesh = parseStl(input.readBytes())

        fun parseStl(bytes: ByteArray): Mesh {
            if (bytes.size >= 84) {
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val n = bb.getInt(80).toLong() and 0xffffffffL
                if (84 + n * 50 == bytes.size.toLong()) return parseBinary(bb, n.toInt())
            }
            val head = String(bytes, 0, min(bytes.size, 512)).trimStart()
            if (head.startsWith("solid")) return parseAscii(String(bytes))
            throw IllegalArgumentException("Not a valid STL file")
        }

        private fun parseBinary(bb: ByteBuffer, n: Int): Mesh {
            val tri = FloatArray(n * 9)
            var p = 84
            for (t in 0 until n) {
                p += 12 // normal
                for (k in 0 until 9) { tri[t * 9 + k] = bb.getFloat(p); p += 4 }
                p += 2
            }
            return Mesh(tri)
        }

        private fun parseAscii(s: String): Mesh {
            val list = ArrayList<Float>()
            for (line in s.lineSequence()) {
                val l = line.trim()
                if (l.startsWith("vertex")) {
                    val parts = l.split(Regex("\\s+"))
                    list.add(parts[1].toFloat()); list.add(parts[2].toFloat()); list.add(parts[3].toFloat())
                }
            }
            return Mesh(list.toFloatArray())
        }
    }
}

val NO_TRIANGLES = FloatArray(0)

/** Row-major 3×3 matrix helpers. */
object Mat3 {
    val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    /** Product of two rotations, cleaned up so repeated turns don't drift away from a pure rotation. */
    fun mul(a: FloatArray, b: FloatArray): FloatArray = orthonormalize(mulRaw(a, b))

    /** Plain product a·b: the operands may scale, mirror or shear. */
    fun mulRaw(a: FloatArray, b: FloatArray): FloatArray {
        val o = FloatArray(9)
        for (r in 0..2) for (c in 0..2) o[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
        return o
    }

    fun scale(x: Float, y: Float, z: Float) = floatArrayOf(x, 0f, 0f, 0f, y, 0f, 0f, 0f, z)

    fun transpose(m: FloatArray) = floatArrayOf(m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8])

    fun det(m: FloatArray) = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

    /** Inverse, or null for a matrix that flattens the model. */
    fun inverse(m: FloatArray): FloatArray? {
        val d = det(m)
        if (abs(d) < 1e-12f) return null
        val i = 1f / d
        return floatArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * i, (m[2] * m[7] - m[1] * m[8]) * i, (m[1] * m[5] - m[2] * m[4]) * i,
            (m[5] * m[6] - m[3] * m[8]) * i, (m[0] * m[8] - m[2] * m[6]) * i, (m[2] * m[3] - m[0] * m[5]) * i,
            (m[3] * m[7] - m[4] * m[6]) * i, (m[1] * m[6] - m[0] * m[7]) * i, (m[0] * m[4] - m[1] * m[3]) * i,
        )
    }

    /**
     * The turn inside a transform: the rotation closest to [m] (polar decomposition, Newton's iteration).
     * A mirrored transform gives the rotation of its un-mirrored twin, so the result is always a proper rotation.
     */
    fun rotationOf(m: FloatArray): FloatArray {
        var q = if (det(m) < 0f) mulRaw(m, scale(-1f, 1f, 1f)) else m.copyOf()
        repeat(24) {
            val inv = inverse(q) ?: return IDENTITY.copyOf()
            val t = transpose(inv)
            var change = 0f
            val n = FloatArray(9) { i -> ((q[i] + t[i]) / 2f).also { v -> change += abs(v - q[i]) } }
            q = n
            if (change < 1e-6f) return orthonormalize(q)
        }
        return orthonormalize(q)
    }

    /** Rotation of [deg] degrees about the (unit) axis, right-handed. */
    fun axisAngle(x: Float, y: Float, z: Float, deg: Float): FloatArray {
        val a = Math.toRadians(deg.toDouble()); val c = cos(a).toFloat(); val s = sin(a).toFloat(); val t = 1f - c
        return floatArrayOf(
            t * x * x + c, t * x * y - s * z, t * x * z + s * y,
            t * x * y + s * z, t * y * y + c, t * y * z - s * x,
            t * x * z - s * y, t * y * z + s * x, t * z * z + c,
        )
    }

    /** Shortest rotation taking unit vector a onto unit vector b. */
    fun fromTo(ax: Float, ay: Float, az: Float, bx: Float, by: Float, bz: Float): FloatArray {
        val d = (ax * bx + ay * by + az * bz).coerceIn(-1f, 1f)
        if (d > 0.99999f) return IDENTITY.copyOf()
        if (d < -0.99999f) {
            // opposite: rotate 180° about any axis perpendicular to a
            var px = 1f; var py = 0f; var pz = 0f
            if (abs(ax) > 0.9f) { px = 0f; py = 1f }
            var cx = ay * pz - az * py; var cy = az * px - ax * pz; var cz = ax * py - ay * px
            val l = sqrt(cx * cx + cy * cy + cz * cz); cx /= l; cy /= l; cz /= l
            return axisAngle(cx, cy, cz, 180f)
        }
        var cx = ay * bz - az * by; var cy = az * bx - ax * bz; var cz = ax * by - ay * bx
        val l = sqrt(cx * cx + cy * cy + cz * cz); cx /= l; cy /= l; cz /= l
        return axisAngle(cx, cy, cz, Math.toDegrees(kotlin.math.acos(d.toDouble())).toFloat())
    }

    fun apply(m: FloatArray, x: Float, y: Float, z: Float) = floatArrayOf(
        m[0] * x + m[1] * y + m[2] * z, m[3] * x + m[4] * y + m[5] * z, m[6] * x + m[7] * y + m[8] * z)

    /** Multiply by the transpose (the inverse, for a rotation). */
    fun applyT(m: FloatArray, x: Float, y: Float, z: Float) = floatArrayOf(
        m[0] * x + m[3] * y + m[6] * z, m[1] * x + m[4] * y + m[7] * z, m[2] * x + m[5] * y + m[8] * z)

    /** Gram–Schmidt on the rows. */
    private fun orthonormalize(m: FloatArray): FloatArray {
        var l = sqrt(m[0] * m[0] + m[1] * m[1] + m[2] * m[2]); m[0] /= l; m[1] /= l; m[2] /= l
        val d = m[3] * m[0] + m[4] * m[1] + m[5] * m[2]
        m[3] -= d * m[0]; m[4] -= d * m[1]; m[5] -= d * m[2]
        l = sqrt(m[3] * m[3] + m[4] * m[4] + m[5] * m[5]); m[3] /= l; m[4] /= l; m[5] /= l
        m[6] = m[1] * m[5] - m[2] * m[4]; m[7] = m[2] * m[3] - m[0] * m[5]; m[8] = m[0] * m[4] - m[1] * m[3]
        return m
    }

    fun isIdentity(m: FloatArray): Boolean { for (i in 0..8) if (abs(m[i] - IDENTITY[i]) > 1e-5f) return false; return true }
}

/**
 * Variable layer height for one object, as the recipe that makes it: Orca's adaptive layers at [quality]
 * (0 = finest, 1 = fastest), then smoothed over [radius] steps when [smooth] is on. With [byHand] it is what was drawn
 * instead: [hand] as [z, layer height…] (see [LayerCurve]), stretched along when the model changes its height. The drawing
 * is kept when the recipe is used again.
 */
data class LayerRecipe(val quality: Float = 0.5f, val smooth: Boolean = true, val radius: Int = 5, val keepMin: Boolean = false, val byHand: Boolean = false, val hand: FloatArray? = null) {
    /** For the pieces of a model, which a drawing from its foot to its top doesn't fit. */
    val ofPieces: LayerRecipe? get() = if (byHand) null else copy(hand = null)

    /** For a piece that stood in the model as [span] says; null: turned another way, so that no height of the drawing means anything on it. */
    fun of(span: Span?): LayerRecipe? {
        val h = hand ?: return ofPieces
        if (span == null || h.size < 4) return ofPieces
        val z = FloatArray(h.size / 2) { h[it * 2] }; val v = FloatArray(h.size / 2) { h[it * 2 + 1] }
        // a drawing is stretched when the model changes its height; it goes by the model's as it is now
        val stretch = span.whole / z.last(); if (!stretch.isFinite() || stretch <= 0f) return ofPieces
        for (i in z.indices) z[i] *= stretch
        fun at(q: Float): Float {
            val i = z.indexOfFirst { it >= q }
            return if (i <= 0) v[if (i < 0) v.size - 1 else 0] else if (z[i] - z[i - 1] < 1e-4f) v[i] else v[i - 1] + (v[i] - v[i - 1]) * (q - z[i - 1]) / (z[i] - z[i - 1])
        }
        val part = ArrayList<Pair<Float, Float>>()
        part.add(span.from to at(span.from + 1e-3f)); for (i in z.indices) if (z[i] > span.from + 1e-3f && z[i] < span.to - 1e-3f) part.add(z[i] to v[i]); part.add(span.to to at(span.to - 1e-3f))
        val own = if (span.over) part.reversed().map { span.to - it.first to it.second } else part.map { it.first - span.from to it.second }
        return copy(hand = FloatArray(own.size * 2) { if (it % 2 == 0) own[it / 2].first else own[it / 2].second })
    }
}

/** Where a piece was in the height of its model, [whole] mm tall: between [from] and [to], and [over]: it is turned upside down now. */
data class Span(val from: Float, val to: Float, val whole: Float, val over: Boolean = false)

/** A printable part of a model: what its file calls it, and the filament number the file gives it (0 = none). */
data class ModelPart(val name: String, val triangles: Int, val fileSlot: Int = 0)

/**
 * A part of a model in hand, to be moved: what it was like and what it is like [now], both as the form of a shape (see
 * [MadeShape]), in the frame of the model's mesh. [mesh] is the part as the model has it.
 */
class HeldPart(val mesh: Mesh, val was: MadeShape, val now: MadeShape) {
    val moved: Boolean get() = now !== was
    /** What it was turned and sized by, about its middle. */
    val by: FloatArray get() = Mat3.inverse(was.m)?.let { Mat3.mulRaw(now.m, it) } ?: Mat3.IDENTITY
    /** Where that leaves the origin of the mesh. */
    val at: FloatArray get() = Mat3.apply(by, was.x, was.y, was.z).let { floatArrayOf(now.x - it[0], now.y - it[1], now.z - it[2]) }
}

/**
 * The parts of model [id] while one of them, [part], is in hand. Nothing about the model changes until they are let go.
 * [on]: which part each text or drawing on the model lies on, by its place among the extras.
 */
class PartHold(val id: Long, val part: Int, val parts: Map<Int, HeldPart>, val on: Map<Int, Int> = emptyMap()) {
    val moved: Boolean get() = parts.values.any { it.moved }

    /** What the model has besides its parts, the text and drawings where their part has taken them. */
    fun carried(extras: List<ModelExtra>): List<ModelExtra> = extras.mapIndexed { i, e ->
        val p = on[i]?.let { parts[it] }?.takeIf { it.moved } ?: return@mapIndexed e
        val s = e.shape; val by = p.by; val at = p.at; val q = Mat3.apply(by, s.x, s.y, s.z)
        // what is bent round the part lies flat until the part is let go, and is bent afresh then
        e.copy(shape = MadeShape(s.form, Mat3.mulRaw(by, s.m), q[0] + at[0], q[1] + at[1], q[2] + at[2], s.art))
    }
}

/**
 * A volume of a model that isn't printed itself. [kind] says what it is to the model: a "modifier" (where it overlaps
 * the model, its own [settings] apply), a "negative" part (cut out of the model), a support "blocker" or "enforcer",
 * a shape that says where the seam goes ("seam": to its middle on the wall, "seam_left" and "seam_right": to that end of
 * it, "seam_in": somewhere in it, "seam_out": not in it), or a "part": text or a drawing raised on the model, which is
 * printed. [shape] is its form and place, whether it was made in the app or came with the model's file (see
 * [MadeShape.found]); [on] says whether this one is used.
 */
data class ModelExtra(
    val name: String, val kind: String, val shape: MadeShape, val on: Boolean = true, val settings: Map<String, String> = emptyMap(),
) {
    val isModifier: Boolean get() = kind == "modifier"
    /** Whether it can have settings of its own: a modifier, or text and drawings that are printed. */
    val hasSettings: Boolean get() = isModifier || kind == "part"
    val isSeam: Boolean get() = kind.startsWith("seam")
}

/** How much deeper than it shows text goes into a model, or stands out of the cut it makes (mm): nothing is left between the two. */
const val ART_SINK = 0.4f

/**
 * Text or a drawing, as the form of a [MadeShape] ("art"): its mesh in [file], one unit across each way, and what it was
 * made from, to change it later. A form brought in from a file ("mesh") is kept the same way. [text] is null for either; [ratio] is its width over its height, [gap] the room
 * between letters (% of their height), [align] 0 left, 1 middle, 2 right. With [wrap] it bends along the surface of its
 * model (see [Skin]), and [lift] is how much further out of that it was moved than it goes by itself (mm).
 */
data class Art(val file: String, val name: String, val ratio: Float, val text: String? = null, val font: String = "", val gap: Float = 0f, val align: Int = 1, val bold: Boolean = false,
               val wrap: Boolean = false, val lift: Float = 0f, val inks: List<Ink> = emptyList())

/** One colour ([color], ARGB) of a drawing that prints in its colours: its mesh in [file], in the same frame as that of the whole drawing, and the filament [slot] it prints with (-1: the drawing's). */
data class Ink(val file: String, val color: Int, val slot: Int = -1)

/**
 * The mesh of text that follows the surface of its model, as the engine bent it: in [file], one unit across each way, put in the
 * frame of the model's mesh by [m] and [x], [y], [z]. [show] is the same ending just above the surface, to draw what is cut in.
 * [inks] are the colours of a drawing in its colours, bent the same way: one for each of [Art.inks], in the frame of [file].
 */
class Skin(val file: String, val show: String?, val m: FloatArray, val x: Float, val y: Float, val z: Float, val inks: List<String> = emptyList()) {
    val files: List<String> get() = listOfNotNull(file, show) + inks
    private val each: List<Skin> by lazy { inks.map { Skin(it, null, m, x, y, z) } }
    /** Its colour [n] by itself. */
    fun ink(n: Int): Skin? = each.getOrNull(n)
    private fun shape(f: String) = MadeShape("mesh", m, x, y, z, Art(f, "", 1f))
    val solid: MadeShape by lazy { shape(file) }
    val level: MadeShape by lazy { shape(show ?: file) }
}

/**
 * A shape that is a modifier, a cut-out or a support shape of a model: a "box", a "cylinder" standing
 * on its own Z, a "sphere", a "cone", a "hexagon" (one unit across its flats), a "wedge" (full height on its left, none on
 * its right), or the "mesh" of a file. The engine makes the same forms (made_form in orcacore.cpp). [m] (row-major 3×3) takes the shape at one unit across, centred on its middle, into
 * the frame of the model's mesh, and [x], [y], [z] is where its middle is there. So it turns and resizes with its
 * model like a volume of the model's file; when it is made it is set square to the plate, as the desktop does.
 * Everything here that takes the model's transform [xf] speaks in millimetres as printed.
 * Text that follows the surface is lying flat here, which is what it is sized and moved by, and [skin] is what it looks like
 * and prints as; every change leaves that behind, until the engine has bent it again.
 */
class MadeShape(val form: String, val m: FloatArray, val x: Float = 0f, val y: Float = 0f, val z: Float = 0f, val art: Art? = null, val skin: Skin? = null) {
    /** The shape as it prints. */
    val looks: MadeShape get() = skin?.solid ?: this
    val files: List<String> get() = listOfNotNull(art?.file) + art?.inks.orEmpty().map { it.file } + skin?.files.orEmpty()
    fun with(art: Art?, skin: Skin?) = MadeShape(form, m, x, y, z, art, skin)

    /** Text or a drawing: it lies on a face of the model, and is set along and out of that. */
    val onFace: Boolean get() = form == "art"
    /** Round about its own Z, or of the same width all round: two of its sides are one. */
    private val even: Boolean get() = form == "cylinder" || form == "cone" || form == "hexagon"

    /** Its length along each of its own axes: a box's three sides; a cylinder's diameter, twice, and height; a sphere's diameter, three times. */
    fun size(xf: FloatArray): FloatArray {
        val w = Mat3.mulRaw(xf, m)
        return FloatArray(3) { c -> sqrt(w[c] * w[c] + w[3 + c] * w[3 + c] + w[6 + c] * w[6 + c]) }
    }

    /** The shape with [mm] along its axis [axis] (see [size]). A cylinder stays round and a sphere a sphere. */
    fun sized(xf: FloatArray, axis: Int, mm: Float): MadeShape {
        val now = size(xf)
        val axes = when { form == "sphere" -> intArrayOf(0, 1, 2); even && axis < 2 -> intArrayOf(0, 1); else -> intArrayOf(axis) }
        val n = m.copyOf()
        for (c in axes) { val f = if (now[c] > 1e-6f) mm / now[c] else 1f; for (r in 0..2) n[r * 3 + c] *= f }
        return MadeShape(form, n, x, y, z, art)
    }

    /** [sized], its underside staying at the height it has: it grows upwards, and sideways from its middle. */
    fun resized(xf: FloatArray, axis: Int, mm: Float): MadeShape {
        val low = place(xf)[2] + ends(xf)[0]
        val n = sized(xf, axis, mm)
        return n.placed(xf, 2, low - n.ends(xf)[0])
    }

    /** All of it [by] times as big, its underside staying at the height it has. */
    fun scaled(xf: FloatArray, by: Float): MadeShape {
        val low = place(xf)[2] + ends(xf)[0]
        val n = MadeShape(form, FloatArray(9) { m[it] * by }, x, y, z, art)
        return n.placed(xf, 2, low - n.ends(xf)[0])
    }

    /**
     * Text or a drawing ([art]) with [mm] along its axis [axis]. Its width and height keep their proportion and its middle
     * its place on the face; along its depth it keeps the side that is in the model ([kind] "part") or outside it.
     */
    fun artSized(xf: FloatArray, axis: Int, mm: Float, kind: String): MadeShape {
        val now = size(xf)
        if (now[axis] < 1e-6f) return this
        val f = mm / now[axis]
        val n = m.copyOf()
        for (c in if (axis < 2) intArrayOf(0, 1) else intArrayOf(2)) for (r in 0..2) n[r * 3 + c] *= f
        val s = MadeShape(form, n, x, y, z, art)
        return if (axis < 2) s else s.artShifted(xf, 2, (mm - now[2]) / 2 * if (kind == "part") 1f else -1f)
    }

    /** Moved [mm] along its own axis [axis]: to its right, up, or out of the face it is on. */
    fun artMoved(xf: FloatArray, axis: Int, mm: Float): MadeShape = artShifted(xf, axis, mm).let {
        if (axis == 2 && art?.wrap == true) it.with(art.copy(lift = art.lift + mm), null) else it
    }

    private fun artShifted(xf: FloatArray, axis: Int, mm: Float): MadeShape {
        val inv = Mat3.inverse(xf) ?: return this
        val w = Mat3.mulRaw(xf, m); val l = size(xf)[axis].coerceAtLeast(1e-9f)
        val p = place(xf)
        val a = Mat3.apply(inv, p[0] + w[axis] / l * mm, p[1] + w[3 + axis] / l * mm, p[2] + w[6 + axis] / l * mm)
        return MadeShape(form, m, a[0], a[1], a[2], art)
    }

    /** Turned on the face it is on, about its own middle. */
    fun artSpun(xf: FloatArray, deg: Float): MadeShape {
        val w = Mat3.mulRaw(xf, m); val l = size(xf)[2].coerceAtLeast(1e-9f)
        return turned(xf, Mat3.axisAngle(w[2] / l, w[5] / l, w[8] / l, deg))
    }

    /** The same place, height, depth and turn with another [art]: as wide as that one is for its height. */
    fun artChanged(art: Art): MadeShape {
        val f = art.ratio / (this.art?.ratio ?: art.ratio)
        val n = m.copyOf(); for (r in 0..2) n[r * 3] *= f
        return MadeShape(form, n, x, y, z, art)
    }

    /** Where its middle is, measured from the middle of the model's mesh along the axes of the plate. */
    fun place(xf: FloatArray): FloatArray = Mat3.apply(xf, x, y, z)

    /** The shape with its middle [mm] from the middle of the model along the plate's axis [axis]. */
    fun placed(xf: FloatArray, axis: Int, mm: Float): MadeShape {
        val inv = Mat3.inverse(xf) ?: return this
        val p = place(xf); p[axis] = mm
        val a = Mat3.apply(inv, p[0], p[1], p[2])
        return MadeShape(form, m, a[0], a[1], a[2], art)
    }

    /** The same shape moved by a distance in the frame of the model's mesh. */
    fun shifted(dx: Float, dy: Float, dz: Float) = MadeShape(form, m, x + dx, y + dy, z + dz, art)

    /** Another form in its place. A cylinder, a cone or a hexagon is as wide as the narrower of the two sides it makes one, a sphere as the shortest of the three. */
    fun formed(xf: FloatArray, to: String): MadeShape {
        if (to == form || to == "mesh" && art == null) return this
        val now = size(xf)
        val next = when (to) {
            "sphere" -> minOf(now[0], now[1], now[2]).let { floatArrayOf(it, it, it) }
            "cylinder", "cone", "hexagon" -> minOf(now[0], now[1]).let { floatArrayOf(it, it, now[2]) }
            else -> now
        }
        val n = m.copyOf()
        for (c in 0..2) { val f = if (now[c] > 1e-6f) next[c] / now[c] else 1f; for (r in 0..2) n[r * 3 + c] *= f }
        return MadeShape(to, n, x, y, z, art)
    }

    /** Turned about its own middle by [world], a rotation in the plate's axes. */
    fun turned(xf: FloatArray, world: FloatArray): MadeShape {
        val inv = Mat3.inverse(xf) ?: return this
        return MadeShape(form, Mat3.mulRaw(inv, Mat3.mulRaw(world, Mat3.mulRaw(xf, m))), x, y, z, art)
    }

    /**
     * Which of its own axes runs most nearly along each axis of the plate: [0] is the one along X, [1] along Y, [2]
     * along Z. With this its sides can be called by the plate's axes, however the model or the shape was turned.
     */
    fun along(xf: FloatArray): IntArray {
        val w = Mat3.mulRaw(xf, m); val s = size(xf)
        val own = IntArray(3) { -1 }; val taken = BooleanArray(3)
        repeat(3) {
            var best = -1f; var br = 0; var bc = 0
            for (r in 0..2) if (own[r] < 0) for (c in 0..2) if (!taken[c]) {
                val v = abs(w[r * 3 + c]) / s[c].coerceAtLeast(1e-9f)
                if (v > best) { best = v; br = r; bc = c }
            }
            own[br] = bc; taken[bc] = true
        }
        return own
    }

    /** Whether each of its axes that shows runs along one of the plate's, as when it was made: all three of a box, the one a cylinder or a cone is round about. */
    fun isSquare(xf: FloatArray): Boolean {
        if (form == "sphere") return true
        val w = Mat3.mulRaw(xf, m); val s = size(xf); val own = along(xf)
        for (r in 0..2) if ((form != "cylinder" && form != "cone" || own[r] == 2) && abs(w[r * 3 + own[r]]) < 0.9999f * s[own[r]]) return false
        return true
    }

    /** Square to the plate again: each of its axes along the axis of the plate it is nearest to, with the size and the middle it has. */
    fun squared(xf: FloatArray): MadeShape {
        val inv = Mat3.inverse(xf) ?: return this
        val s = size(xf); val own = along(xf)
        val p = FloatArray(9)
        for (r in 0..2) p[r * 3 + own[r]] = s[own[r]]
        return MadeShape(form, Mat3.mulRaw(inv, p), x, y, z, art)
    }

    /** How far it reaches from its middle along the plate's axes: half the box around it, whichever way it is turned. */
    fun reach(xf: FloatArray): FloatArray {
        val w = Mat3.mulRaw(xf, m)
        // a box reaches to its corners; a round shape only as far as its radius, a cylinder's round side included
        return FloatArray(3) { r ->
            val a = w[r * 3]; val b = w[r * 3 + 1]; val c = w[r * 3 + 2]
            when (form) {
                "sphere" -> sqrt(a * a + b * b + c * c) / 2
                "cylinder" -> (sqrt(a * a + b * b) + abs(c)) / 2
                "box", "art" -> (abs(a) + abs(b) + abs(c)) / 2
                else -> along(a, b, c).let { maxOf(-it[0], it[1]) }
            }
        }
    }

    /** Its lowest and its highest point, measured from the height of its middle. */
    fun ends(xf: FloatArray): FloatArray = when (form) {
        "sphere", "cylinder", "box", "art" -> reach(xf)[2].let { floatArrayOf(-it, it) }
        else -> { val w = Mat3.mulRaw(xf, m); along(w[6], w[7], w[8]) }
    }

    /** The least and the most of [a]·x + [b]·y + [c]·z over the corners of its form. */
    private fun along(a: Float, b: Float, c: Float): FloatArray {
        val p = corners(this); var lo = 0f; var hi = 0f
        var i = 0
        while (i < p.size) { val v = a * p[i] + b * p[i + 1] + c * p[i + 2]; if (v < lo) lo = v; if (v > hi) hi = v; i += 3 }
        return floatArrayOf(lo, hi)
    }

    /**
     * Where the ray from [o] along [d] (in the axes of the plate, from the middle of the model) first meets the shape, as a
     * fraction of [d]; null when it goes past.
     */
    fun hit(xf: FloatArray, o: FloatArray, d: FloatArray): Float? {
        val inv = Mat3.inverse(Mat3.mulRaw(xf, m)) ?: return null
        val p = place(xf)
        val a = Mat3.apply(inv, o[0] - p[0], o[1] - p[1], o[2] - p[2]); val v = Mat3.apply(inv, d[0], d[1], d[2])
        return solid(this).raycast(a[0], a[1], a[2], v[0], v[1], v[2])?.get(0)
    }

    companion object {
        /** A shape of [size] (x, y, z in mm as printed) set square to the plate, its middle [at] from the middle of the model in the plate's axes. */
        fun squareToPlate(form: String, xf: FloatArray, size: FloatArray, at: FloatArray): MadeShape {
            val inv = Mat3.inverse(xf) ?: Mat3.IDENTITY
            val a = Mat3.apply(inv, at[0], at[1], at[2])
            return MadeShape(form, Mat3.mulRaw(inv, Mat3.scale(size[0], size[1], size[2])), a[0], a[1], a[2])
        }

        /** What a new shape starts with beside a model of [model] mm (x, y, z as printed): see [app.orcamobile.AppState.addShape]. */
        fun startSize(form: String, model: FloatArray): FloatArray {
            fun mm(v: Float) = (Math.round(v * 10f) / 10f).coerceAtLeast(1f)
            return when (form) {
                "sphere" -> mm(minOf(model[0], model[1], model[2]) / 2).let { floatArrayOf(it, it, it) }
                "cylinder", "cone", "hexagon" -> mm(minOf(model[0], model[1]) / 2).let { floatArrayOf(it, it, mm(model[2])) }
                else -> floatArrayOf(mm(model[0] / 2), mm(model[1] / 2), mm(model[2]))
            }
        }

        /**
         * Text or a drawing of [size] (width, height, depth in mm) on the face at [at] that looks along [n] (both in the
         * plate's axes, from the middle of the model), upright as seen from in front of it: up is up, or the back of the
         * plate on a level face. Its middle is [out] mm out of the face.
         */
        fun onFace(xf: FloatArray, size: FloatArray, at: FloatArray, n: FloatArray, out: Float, art: Art): MadeShape {
            val inv = Mat3.inverse(xf) ?: Mat3.IDENTITY
            val up = if (abs(n[2]) > 0.9f) floatArrayOf(0f, 1f, 0f) else floatArrayOf(0f, 0f, 1f)
            val d = up[0] * n[0] + up[1] * n[1] + up[2] * n[2]
            val y = FloatArray(3) { up[it] - d * n[it] }
            val l = sqrt(y[0] * y[0] + y[1] * y[1] + y[2] * y[2])
            for (i in 0..2) y[i] /= l
            val x = floatArrayOf(y[1] * n[2] - y[2] * n[1], y[2] * n[0] - y[0] * n[2], y[0] * n[1] - y[1] * n[0])
            val p = FloatArray(9)
            for (r in 0..2) { p[r * 3] = x[r] * size[0]; p[r * 3 + 1] = y[r] * size[1]; p[r * 3 + 2] = n[r] * size[2] }
            val a = Mat3.apply(inv, at[0] + n[0] * out, at[1] + n[1] * out, at[2] + n[2] * out)
            return MadeShape("art", Mat3.mulRaw(inv, p), a[0], a[1], a[2], art)
        }

        /** A form one unit across, and what is worked out from it once. */
        private class Drawn(val solid: Mesh) {
            /** Position + normal for every corner of every triangle. */
            val vertices: FloatArray by lazy { solid.toVertexData() }
            /** Every corner once. */
            val corners: FloatArray by lazy {
                // a table of places in [out], by the bits of the three numbers: a big model has a million of them
                val t = solid.triangles; val out = FloatArray(t.size); var n = 0
                var size = 64; while (size < t.size / 3 * 2) size *= 2
                val table = IntArray(size) { -1 }
                for (i in t.indices step 3) {
                    val x = t[i] + 0f; val y = t[i + 1] + 0f; val z = t[i + 2] + 0f
                    var h = (x.toRawBits() * 73856093) xor (y.toRawBits() * 19349663) xor (z.toRawBits() * 83492791)
                    h = (h xor (h ushr 15)) and (size - 1)
                    while (true) {
                        val k = table[h]
                        if (k < 0) { table[h] = n; out[n] = x; out[n + 1] = y; out[n + 2] = z; n += 3; break }
                        if (out[k] == x && out[k + 1] == y && out[k + 2] == z) break
                        h = (h + 1) and (size - 1)
                    }
                }
                out.copyOf(n)
            }
        }
        private val drawn = HashMap<String, Drawn>()

        private fun drawn(s: MadeShape): Drawn = synchronized(drawn) {
            val file = s.art?.file?.takeIf { s.form == "art" || s.form == "mesh" }
            if (drawn.size > 40) drawn.clear()
            drawn.getOrPut(file ?: s.form) {
                Drawn(Mesh(if (file != null) runCatching { readStl(java.io.File(file)) }.getOrDefault(FloatArray(0)) else when (s.form) {
                    "cylinder" -> upright(48, 0.5f, 0.5f); "cone" -> upright(48, 0.5f, 0f); "hexagon" -> upright(6, 0.5f / cos(Math.PI / 6).toFloat(), null, Math.PI / 6)
                    "sphere" -> sphere(32, 16); "wedge" -> wedge(); else -> box()
                }))
            }
        }

        /** What the viewer draws a shape from: its form one unit across; nothing when its file is gone. */
        fun vertexData(shape: MadeShape): FloatArray = drawn(shape).vertices
        private fun corners(shape: MadeShape) = drawn(shape).corners
        private fun solid(shape: MadeShape) = drawn(shape).solid

        private fun readStl(f: java.io.File): FloatArray {
            val b = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val t = FloatArray(b.getInt(80) * 9)
            for (i in t.indices) t[i] = b.getFloat(84 + i / 9 * 50 + 12 + i % 9 * 4)
            return t
        }

        /** Writes a mesh as the form of a shape: every side one unit long, its middle at the origin. Its size is for the shape to have. */
        fun writeUnit(mesh: Mesh, to: java.io.File) {
            val b = mesh.bounds(); val c = mesh.center(); val t = mesh.triangles
            val k = FloatArray(3) { (b[it + 3] - b[it]).let { l -> if (l > 1e-6f) 1 / l else 0f } }
            val out = java.nio.ByteBuffer.allocate(84 + mesh.triangleCount * 50).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            out.position(80); out.putInt(mesh.triangleCount)
            for (i in 0 until mesh.triangleCount) {
                repeat(3) { out.putFloat(0f) }
                for (j in 0..8) out.putFloat((t[i * 9 + j] - c[j % 3]) * k[j % 3])
                out.putShort(0)
            }
            to.writeBytes(out.array())
        }

        /** What [found] makes of a volume: its [form], how it lies in the model ([m], [at], as in a MadeShape) and, when it is none of the app's own forms, its mesh one unit across. */
        class Found(val form: String, val m: FloatArray, val at: FloatArray, val unit: Mesh?)

        /**
         * A volume of a model's file as a shape. [t]: its triangles in the frame of the model's mesh; [turn]: how the file
         * turned and sized it (row-major 3×3), so that it keeps axes of its own. A box, a cylinder, a sphere, a cone, a
         * hexagon or a wedge is taken for what it is. Null for one without an inside.
         */
        fun found(t: FloatArray, turn: FloatArray?): Found? {
            if (t.size < 36) return null
            // its axes one unit long each, and right-handed: the triangles look outwards as they are
            val l = turn?.takeIf { it.size == 9 }?.copyOf() ?: Mat3.IDENTITY.copyOf()
            for (c in 0..2) { val n = sqrt(l[c] * l[c] + l[3 + c] * l[3 + c] + l[6 + c] * l[6 + c]); if (n < 1e-9f) return found(t, null); for (r in 0..2) l[r * 3 + c] /= n }
            if (Mat3.det(l) < 0) for (r in 0..2) l[r * 3] = -l[r * 3]
            val inv = (if (abs(Mat3.det(l)) < 1e-4f) null else Mat3.inverse(l)) ?: return found(t, null)
            val own = FloatArray(t.size)
            for (i in t.indices step 3) { val p = Mat3.apply(inv, t[i], t[i + 1], t[i + 2]); own[i] = p[0]; own[i + 1] = p[1]; own[i + 2] = p[2] }
            val solid = Mesh(own); val b = solid.bounds(); val mid = solid.center()
            val size = FloatArray(3) { b[it + 3] - b[it] }
            if (size.min() < 1e-3f) return null
            for (i in own.indices) own[i] = (own[i] - mid[i % 3]) / size[i % 3]
            val form = formOf(own, size)
            if (form == "hexagon") size[1] = size[0]   // it is one unit across its flats, and more across its corners
            return Found(form ?: "mesh", Mat3.mulRaw(l, Mat3.scale(size[0], size[1], size[2])), Mat3.apply(l, mid[0], mid[1], mid[2]), if (form == null) Mesh(own) else null)
        }

        /** Which of the app's forms the triangles [u] are, brought to one unit each way from [size] mm; null for none. */
        private fun formOf(u: FloatArray, size: FloatArray): String? {
            fun near(a: Float, b: Float) = abs(a - b) < 2e-3f
            fun all(test: (Float, Float, Float) -> Boolean): Boolean { for (i in u.indices step 3) if (!test(u[i], u[i + 1], u[i + 2])) return false; return true }
            val round = abs(size[0] - size[1]) < 2e-3f * size[0]; val count = u.size / 9
            fun ends(z: Float) = near(abs(z), 0.5f)
            fun r(x: Float, y: Float) = sqrt(x * x + y * y)
            /** The triangles close round a volume of this much of the box around them. */
            fun fills(part: Float): Boolean {
                var v = 0.0
                for (i in u.indices step 9) v += u[i] * (u[i + 4] * u[i + 8].toDouble() - u[i + 5] * u[i + 7].toDouble()) - u[i + 1] * (u[i + 3] * u[i + 8].toDouble() - u[i + 5] * u[i + 6].toDouble()) +
                    u[i + 2] * (u[i + 3] * u[i + 7].toDouble() - u[i + 4] * u[i + 6].toDouble())
                return abs(v / 6 - part) < 0.01
            }
            return when {
                count == 12 && all { x, y, z -> ends(x) && ends(y) && ends(z) } && fills(1f) -> "box"
                count == 8 && all { x, y, z -> ends(x) && ends(y) && (near(z, -0.5f) || near(z, 0.5f) && near(x, -0.5f)) } && fills(0.5f) -> "wedge"
                count == 20 && abs(size[1] - size[0] / cos(Math.PI / 6).toFloat()) < 2e-3f * size[0] &&
                    all { x, y, z -> ends(z) && (near(x, 0f) && near(abs(y), 0.5f) || near(abs(x), 0.5f) && near(abs(y), 0.25f)) } && fills(0.75f) -> "hexagon"
                count < 90 || !round -> null
                all { x, y, z -> ends(z) && (near(r(x, y), 0.5f) || r(x, y) < 2e-3f) } && fills(Math.PI.toFloat() / 4) -> "cylinder"
                all { x, y, z -> near(z, -0.5f) && near(r(x, y), 0.5f) || r(x, y) < 2e-3f && ends(z) } && fills(Math.PI.toFloat() / 12) -> "cone"
                abs(size[2] - size[0]) < 2e-3f * size[0] && all { x, y, z -> near(sqrt(x * x + y * y + z * z), 0.5f) } && fills(Math.PI.toFloat() / 6) -> "sphere"
                else -> null
            }
        }

        /** Two rings of [n] corners, [low] and [high] from the axis and one unit apart (no [high]: the same as the low one), with a floor and a ceiling. */
        private fun upright(n: Int, low: Float, high: Float?, from: Double = 0.0): FloatArray {
            val top = high ?: low; val out = ArrayList<Float>(n * 36)
            fun put(r: Float, i: Int, z: Float) { val a = from + 2 * Math.PI * i / n; out.add((cos(a) * r).toFloat()); out.add((sin(a) * r).toFloat()); out.add(z) }
            for (i in 0 until n) {
                put(low, i, -0.5f); put(low, i + 1, -0.5f); put(top, i + 1, 0.5f)
                put(0f, 0, -0.5f); put(low, i + 1, -0.5f); put(low, i, -0.5f)
                if (top == 0f) continue
                put(low, i, -0.5f); put(top, i + 1, 0.5f); put(top, i, 0.5f)
                put(0f, 0, 0.5f); put(top, i, 0.5f); put(top, i + 1, 0.5f)
            }
            return out.toFloatArray()
        }

        private fun wedge(): FloatArray {
            val h = 0.5f; val out = ArrayList<Float>(72)
            val a = floatArrayOf(-h, -h, -h); val b = floatArrayOf(h, -h, -h); val c = floatArrayOf(h, h, -h); val d = floatArrayOf(-h, h, -h)
            val e = floatArrayOf(-h, -h, h); val f = floatArrayOf(-h, h, h)
            for (q in listOf(a, c, b, a, d, c, a, b, e, d, f, c, a, e, f, a, f, d, b, c, f, b, f, e)) for (v in q) out.add(v)
            return out.toFloatArray()
        }

        private fun box(): FloatArray {
            val out = ArrayList<Float>(108)
            fun corner(a: Int, sa: Float, b: Int, sb: Float, c: Int, sc: Float) { val p = FloatArray(3); p[a] = sa; p[b] = sb; p[c] = sc; out.add(p[0]); out.add(p[1]); out.add(p[2]) }
            for (a in 0..2) for (side in intArrayOf(1, -1)) {
                val b = (a + 1) % 3; val c = (a + 2) % 3; val h = 0.5f * side
                // the four corners of this face, counter-clockwise seen from outside
                val q = if (side > 0) arrayOf(-0.5f to -0.5f, 0.5f to -0.5f, 0.5f to 0.5f, -0.5f to 0.5f) else arrayOf(-0.5f to -0.5f, -0.5f to 0.5f, 0.5f to 0.5f, 0.5f to -0.5f)
                for (k in intArrayOf(0, 1, 2, 0, 2, 3)) corner(a, h, b, q[k].first, c, q[k].second)
            }
            return out.toFloatArray()
        }

        private fun sphere(around: Int, up: Int): FloatArray {
            val out = ArrayList<Float>(around * up * 18)
            fun put(i: Int, j: Int) {
                val t = 2 * Math.PI * i / around; val p = Math.PI * j / up - Math.PI / 2
                out.add((cos(p) * cos(t) / 2).toFloat()); out.add((cos(p) * sin(t) / 2).toFloat()); out.add((sin(p) / 2).toFloat())
            }
            for (j in 0 until up) for (i in 0 until around) {
                put(i, j); put(i + 1, j); put(i + 1, j + 1)
                put(i, j); put(i + 1, j + 1); put(i, j + 1)
            }
            return out.toFloatArray()
        }
    }
}

/** A stretch of a model's height, in mm up from the plate, that prints with [settings] of its own. */
data class HeightRange(val from: Float, val to: Float, val settings: Map<String, String> = emptyMap()) {
    /** What of it falls on a piece that was at [span] of the model, in heights of the piece. */
    fun of(span: Span): HeightRange? {
        val a = maxOf(from, span.from); val b = minOf(to, span.to)
        // less than a layer is nothing to have settings for
        return if (b - a < 0.05f) null else if (span.over) copy(from = span.to - b, to = span.to - a) else copy(from = a - span.from, to = b - span.from)
    }
}

/**
 * Where a model is in the assembly view, where all of a project's models can be put together: [r] is how it is turned there
 * (a row-major rotation) and [t] where the middle of its mesh is, in mm. Its size is the one it has on its plate
 * (see [PlacedObject.stretch]); how it is turned there makes no difference.
 */
class Stance(val r: FloatArray, val t: FloatArray)

/**
 * An object placed on the plate. The mesh is centred on its bounding-box centre; the plate transform is
 * translate(x, y, drop-to-bed) · xf, exactly what the slicer applies (see orcacore.cpp).
 */
data class PlacedObject(
    val id: Long,
    val name: String,
    /**
     * The files the model is made of: one, or several that fit together as its parts. What was painted on it in the
     * app is one more file among them (*.orcapaint), which the engine reads along with the shapes.
     */
    val sources: List<String>,
    /** Which object of its (first) file this is, for a file that holds several models; -1 = everything in the files. */
    val pick: Int = -1,
    val mesh: Mesh,
    /** Position of the mesh centre in bed (G-code) coordinates, mm. */
    val x: Float = 0f,
    val y: Float = 0f,
    /** Row-major 3×3: every turn, resize and mirror applied to the mesh so far. */
    val xf: FloatArray = Mat3.IDENTITY,
    /** Index of the filament slot this object prints with. */
    val filament: Int = 0,
    /** Variable layer height, or null for the plain layer height of the process. */
    val layers: LayerRecipe? = null,
    /** The printable parts of the model, in the order of its files. */
    val parts: List<ModelPart> = listOf(ModelPart(name, mesh.triangleCount)),
    /** The filament slot of each part, or -1 for a part that prints with the model's own. Missing entries are -1. */
    val partSlots: List<Int> = emptyList(),
    /** The colours painted on the model, as the numbers its files give them (1-based), ascending. */
    val paints: List<Int> = emptyList(),
    /** The slot each painted colour prints with, in the order of [paints]; -1 = those areas print like the rest of their part. */
    val paintSlots: List<Int> = emptyList(),
    /** Bounds of xf·mesh; recomputed only when the transform changes. */
    val rb: FloatArray = mesh.rotatedBounds(xf),
    /** What is painted on it besides colours, which the plate doesn't show: bit 1 supports, 2 seam, 4 fuzzy skin. */
    val marks: Int = 0,
    /** Settings this model prints with in place of the process's: Orca's key and the value as Orca writes it. */
    val settings: Map<String, String> = emptyMap(),
    /** The same for single parts, in the order of [parts]; a missing entry is a part without any. */
    val partSettings: List<Map<String, String>> = emptyList(),
    /** The shapes on it: modifiers, cut-outs, support blockers, text… Those its file came with are first. */
    val extras: List<ModelExtra> = emptyList(),
    /** Stretches of its height with settings of their own, bottom up. */
    val ranges: List<HeightRange> = emptyList(),
    /** Where it is in the assembly view; null: as it stands on its plate. */
    val stance: Stance? = null,
) {
    /** What was done to its mesh before it was turned: its size, and mirroring. */
    val stretch: FloatArray get() = Mat3.mulRaw(Mat3.transpose(Mat3.rotationOf(xf)), xf)

    fun settingsOf(part: Int): Map<String, String> = partSettings.getOrElse(part) { emptyMap() }

    /** Something about how it prints is its own: settings, a modifier or another unprinted volume in use, a height range. */
    val hasOwn: Boolean get() = settings.isNotEmpty() || partSettings.any { it.isNotEmpty() } || extras.any { it.on } || ranges.isNotEmpty()

    /** Every set of settings of its own that is in effect: the model's first, then its parts', modifiers' and ranges'. */
    fun ownScopes(): List<Map<String, String>> = listOf(settings) + partSettings + extras.filter { it.on && it.hasSettings }.map { it.settings } + ranges.map { it.settings }

    /** Something is painted on it: colours, or where supports, the seam or fuzzy skin go. */
    val painted: Boolean get() = paints.isNotEmpty() || marks != 0

    /** More than one filament can go into this model: it has several parts, or colours painted on it. */
    val multi: Boolean get() = parts.size > 1 || paints.isNotEmpty()

    fun partSlot(part: Int) = partSlots.getOrElse(part) { -1 }
    fun paintSlot(index: Int) = paintSlots.getOrElse(index) { -1 }

    /** The slot a triangle of [part] painted with the file's colour [paint] (0 = unpainted) prints with. */
    fun slotOf(part: Int, paint: Int): Int {
        if (paint > 0) { val s = paintSlot(paints.indexOf(paint)); if (s >= 0) return s }
        val s = partSlot(part)
        return if (s >= 0) s else filament
    }

    /** Every slot something of this model prints with. */
    fun usedSlots(): Set<Int> = mesh.groups.mapTo(HashSet()) { slotOf(it[0], it[1]) }.also { all ->
        for (e in extras) if (e.on && e.kind == "part") { e.settings["extruder"]?.toIntOrNull()?.let { all.add(it - 1) }; e.shape.art?.inks?.forEach { if (it.slot >= 0) all.add(it.slot) } }
    }

    /** Size in mm on the plate (x, y, z). */
    fun size() = floatArrayOf(rb[3] - rb[0], rb[4] - rb[1], rb[5] - rb[2])

    /** Height of the mesh centre above the bed so the lowest point touches it. */
    val lift get() = -rb[2]

    /** Footprint on the bed: minX, minY, maxX, maxY in bed coordinates. */
    fun footprint() = floatArrayOf(x + rb[0], y + rb[1], x + rb[3], y + rb[4])

    /** How much bigger than the file the object is overall (1 = as designed); the exact factor when scaled evenly. */
    val scale: Float get() = Math.cbrt(abs(Mat3.det(xf)).toDouble()).toFloat()

    val mirrored: Boolean get() = Mat3.det(xf) < 0f

    fun withXf(m: FloatArray) = copy(xf = m, rb = mesh.rotatedBounds(m))

    /** Apply a transform in plate axes (a turn, a stretch along X…) on top of the current one. */
    fun transformed(world: FloatArray) = withXf(Mat3.mulRaw(world, xf))

    /** Keeps size and mirroring, drops every turn. */
    fun withoutRotation() = withXf(Mat3.mulRaw(Mat3.transpose(Mat3.rotationOf(xf)), xf))

    /** Keeps the orientation, back to the size of the file. */
    fun withoutScale() = withXf(Mat3.rotationOf(xf))
}
