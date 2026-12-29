package app.orcamobile

import android.content.Context
import java.io.File
import java.util.zip.ZipInputStream

object Assets {
    /** Unpacks assets/resources.zip (Orca's profiles and data files) into filesDir/resources when the bundle changes. */
    fun ensureProfiles(ctx: Context, status: (String) -> Unit): File {
        val dir = File(ctx.filesDir, "resources")
        val stamp = File(dir, ".stamp")
        // version + size of the bundle: reinstalling the same build doesn't unpack 15,000 files again
        val size = ctx.assets.open("resources.zip").use { it.available() }
        val version = "${ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode}-$size"
        if (stamp.exists() && stamp.readText() == version) return dir
        status("Unpacking printer profiles…")
        dir.deleteRecursively(); dir.mkdirs()
        ctx.assets.open("resources.zip").use { raw ->
            ZipInputStream(raw.buffered()).use { zin ->
                var n = 0
                while (true) {
                    val e = zin.nextEntry ?: break
                    val f = File(dir, e.name)
                    if (!f.canonicalPath.startsWith(dir.canonicalPath + File.separator)) continue
                    if (e.isDirectory) f.mkdirs() else {
                        f.parentFile?.mkdirs(); f.outputStream().use { zin.copyTo(it) }
                        if (++n % 500 == 0) status("Unpacking printer profiles… $n files")
                    }
                }
            }
        }
        stamp.writeText(version)
        return dir
    }
}
