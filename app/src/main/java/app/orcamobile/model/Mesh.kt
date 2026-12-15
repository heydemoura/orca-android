package app.orcamobile.model

import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Triangle soup: 9 floats per triangle (x,y,z for 3 vertices), Z up, millimetres. */
class Mesh(val triangles: FloatArray) {
    val triangleCount get() = triangles.size / 9

    fun bounds(): FloatArray {
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var z0 = Float.MAX_VALUE
        var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
        var i = 0
        while (i < triangles.size) {
            val x = triangles[i]; val y = triangles[i + 1]; val z = triangles[i + 2]
            x0 = min(x0, x); y0 = min(y0, y); z0 = min(z0, z)
            x1 = max(x1, x); y1 = max(y1, y); z1 = max(z1, z)
            i += 3
        }
        return floatArrayOf(x0, y0, z0, x1, y1, z1)
    }

    /** Interleaved position+normal (6 floats/vertex) with flat normals, for the viewer. */
    fun toVertexData(): FloatArray {
        val out = FloatArray(triangleCount * 18)
        var t = 0
        while (t < triangleCount) {
            val b = t * 9
            val ax = triangles[b + 3] - triangles[b]; val ay = triangles[b + 4] - triangles[b + 1]; val az = triangles[b + 5] - triangles[b + 2]
            val bx = triangles[b + 6] - triangles[b]; val by = triangles[b + 7] - triangles[b + 1]; val bz = triangles[b + 8] - triangles[b + 2]
            var nx = ay * bz - az * by; var ny = az * bx - ax * bz; var nz = ax * by - ay * bx
            val l = sqrt(nx * nx + ny * ny + nz * nz).let { if (it == 0f) 1f else it }
            nx /= l; ny /= l; nz /= l
            for (v in 0 until 3) {
                val o = t * 18 + v * 6
                out[o] = triangles[b + v * 3]; out[o + 1] = triangles[b + v * 3 + 1]; out[o + 2] = triangles[b + v * 3 + 2]
                out[o + 3] = nx; out[o + 4] = ny; out[o + 5] = nz
            }
            t++
        }
        return out
    }

    companion object {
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

/** An object placed on the plate. Transform is applied as scale → rotateZ → translate (bed coords). */
data class PlacedObject(
    val id: Long,
    val name: String,
    val sourcePath: String,
    val mesh: Mesh,
    val x: Float = 0f,
    val y: Float = 0f,
    val rotZ: Float = 0f,
    val scale: Float = 1f,
) {
    /** Size in mm after scaling (x,y,z), using mesh bounds. */
    fun size(): FloatArray {
        val b = mesh.bounds()
        return floatArrayOf((b[3] - b[0]) * scale, (b[4] - b[1]) * scale, (b[5] - b[2]) * scale)
    }
}
