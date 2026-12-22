package app.orcamobile.net

/** A heater or a sensor: what it reads, and what it is set to (null for a sensor, 0 for a heater that is off). */
data class Heat(val now: Float, val target: Float?) {
    val heating: Boolean get() = target != null && target > 0f
}

/** Why a printer that answers can't be used right now, and what the page offers to do about it ([fix], shown as [fixing] while it is done). */
data class Stopped(val title: String, val after: String, val fix: String? = null, val fixing: String = "")

/** What a printer says it is doing: as much as it takes to keep an eye on a print from a phone. */
data class PrinterStatus(
    val name: String,
    /** The printer's own control: "ready", "startup", or anything else when it has stopped (see [stopped]). */
    val health: String,
    val healthMessage: String,
    /** The job: "standby", "printing", "paused", "complete", "cancelled", "error", or "ended" when the printer doesn't say how. */
    val job: String,
    val jobMessage: String,
    val file: String,
    /** 0..1, when the printer has a job to count through. */
    val progress: Float?,
    /** Seconds spent printing, and since the job began (heating and pauses included). */
    val printSeconds: Double,
    val totalSeconds: Double,
    val layer: Int?,
    val layers: Int?,
    val nozzle: Heat?,
    val bed: Heat?,
    val chamber: Heat?,
    /** The part cooling fan, 0..1. */
    val fan: Float?,
    /** The speed the print runs at against what was sliced: 1 = as sliced. */
    val speed: Float?,
    /** The plastic pushed out against what was sliced: 1 = as sliced. */
    val flow: Float? = null,
    /** How far the nozzle was moved up or down from where the printer thinks the bed is, mm. */
    val zOffset: Float? = null,
    /** The axes the printer knows the place of ("xyz" once homed); null when it doesn't say. And where the head is. */
    val homed: String? = "",
    val position: List<Float>? = null,
    /** The printer's light, on or off; null when it has none the app knows. */
    val light: Boolean? = null,
    /** The chamber has a heater of its own, not only a sensor or a fan. */
    val chamberHeats: Boolean = false,
    /** Seconds to go by the printer's own reckoning, where it has one. */
    val left: Double? = null,
    val stopped: Stopped? = null,
) {
    val ready: Boolean get() = health == "ready"
    val printing: Boolean get() = ready && job == "printing"
    val paused: Boolean get() = ready && job == "paused"
    val active: Boolean get() = printing || paused
}

/** What the printer knows of a G-code file it holds: the slicer's own figures, and the picture inside the file. */
class JobFile(val name: String, val estimate: Double?, val layers: Int?, val picture: ByteArray?)

/** How hot the nozzle and the bed may be set. [told]: by the printer's own configuration, not the app's cautious guess. */
class HeatLimits(val nozzle: Int, val bed: Int, val chamber: Int?, val told: Boolean = true)

/**
 * A G-code file on the printer. [name] is what people call it, with its folder; [path] is what the printer calls it.
 * [modified] in seconds.
 */
data class RemoteFile(val name: String, val size: Long, val modified: Double, val path: String = name)

/** A macro of the printer's own configuration: its name, what its author says it does, what the printer calls it, and the values it takes. */
data class Macro(val name: String, val about: String, val path: String = name, val values: List<MacroValue> = emptyList())

/** A print the printer remembers. [began] in seconds since 1970. */
data class PastPrint(val name: String, val end: End, val began: Double, val seconds: Double, val filamentMm: Double?) {
    enum class End { Finished, Cancelled, Failed, Running }
}

/** What can be changed on a printer from its page. The systems differ in what they let others do. */
enum class Can { Heat, Fan, Speed, Flow, NozzleHeight, Move, Stop, Macros, History, Console }

/**
 * A printer on the network: what it is doing and what it can be told to do. One of these for each kind of [HostType].
 * What changes something on the printer is under "commands", and throws in words a person can act on when it is refused.
 * Blocking; call off the main thread.
 */
abstract class Printer(protected val cfg: HostConfig) {
    protected val http = PrintHost(cfg)
    val address: String = cfg.url.removePrefix("http://").removePrefix("https://").trimEnd('/')
    /** Where the printer's own web page is. */
    open val webPage: String? get() = http.base
    abstract val can: Set<Can>
    /** How far speed and flow can be turned, percent. */
    open val speeds: IntRange = 30..200
    open val flows: IntRange = 80..120
    /** The speeds a printer has that knows only some, by their names there; null when any percentage will do. */
    open val paces: List<Pair<String, Int>>? = null
    /** The printer takes fan, speed and flow but doesn't report them: they show as not known until they were set from here. */
    open val guesses: Boolean = false
    /** What it takes to go on after an emergency stop. */
    open val afterStop: String = "Klipper has to be restarted before the printer does anything again."

    /** Throws [PrintHostException] when the printer can't be reached at all. */
    abstract fun status(): PrinterStatus
    /** What the printer keeps about one of its G-code files ([RemoteFile.path] or a status's file), or null when it knows nothing of it. */
    abstract fun file(name: String): JobFile?
    open fun limits(): HeatLimits = CAUTIOUS
    /** The spools the printer holds; null when it doesn't say. */
    open fun filaments(): FilamentBox? = null

    /** The macros that can be run by hand; null for a printer without any such thing. */
    open fun macros(): List<Macro>? = null
    /** The prints it has made, the latest first; null when it keeps no list. */
    open fun history(): List<PastPrint>? = null

    /** What went to and fro on the printer's console lately, the latest last. */
    open fun console(): List<ConsoleLine> = emptyList()
    /** The commands the printer explains, with what it says of them. */
    open fun commands(): Map<String, String> = emptyMap()

    /** The spool manager the printer is tied to; null for a printer without one. */
    open fun shelf(): SpoolShelf? = null
    /** The spools it looks after, those put away left out. */
    open fun keptSpools(): List<KeptSpool> = emptyList()

    // ---------------- commands ----------------
    abstract fun pause()
    abstract fun resume()
    abstract fun cancel()
    abstract fun start(file: String)
    abstract fun delete(file: String)
    /** The G-code files on the printer, the newest first. */
    abstract fun files(): List<RemoteFile>
    open fun setNozzle(degrees: Int) = no()
    open fun setBed(degrees: Int) = no()
    open fun setChamber(degrees: Int) = no()
    open fun setFan(share: Float) = no()
    open fun setSpeed(percent: Int) = no()
    open fun setFlow(percent: Int) = no()
    open fun nudgeZ(mm: Float) = no()
    open fun setLight(on: Boolean) = no()
    open fun home() = no()
    open fun move(axis: Char, mm: Float) = no()
    open fun motorsOff() = no()
    open fun emergencyStop() = no()
    /** What [Stopped.fix] promises. */
    open fun recover() = no()
    /** Runs [macro] with what was given for its values, by name; the rest is the macro's own. */
    open fun run(macro: Macro, values: Map<String, String> = emptyMap()) = no()
    /** Sends a line typed by hand. What the printer says to it is for [console] to show. */
    open fun send(gcode: String) = no()
    /** Has the prints counted against the spool with this number, or against none. */
    open fun useSpool(id: Int?) = no()
    private fun no(): Unit = throw PrintHostException("This printer can't be told that from here")

    // ---------------- the camera ----------------
    private var camera: String? = null
    private var cameraSought = 0L
    /** The camera's address for single pictures as the printer gives it, or null when it has none. */
    protected open fun cameraSaid(): String? = null
    /** The camera's video where it isn't made of single pictures; null when [snapshot] and [stream] are all there is. */
    open fun film(): Film? = null
    /** How the camera's picture has to be turned. Known once [film] or [snapshot] has asked for the camera. */
    var turn = CameraTurn()
        protected set
    open fun hasCamera(): Boolean = runCatching { cameraSaid() != null }.getOrDefault(false)

    /**
     * A picture from the printer's camera, or null when it has none that answers. The printer knows the camera's
     * address as its own web page uses it, which is seldom a whole address: the usual places are tried once
     * and the one that answers is kept.
     */
    open fun snapshot(): ByteArray? {
        camera?.let { return http.bytes(it) }
        // looking for it asks several addresses that may each take their time not to answer: not at every picture
        val now = System.currentTimeMillis()
        if (cameraSought != 0L && now - cameraSought < 15_000) return null
        cameraSought = now
        val said = runCatching { cameraSaid() }.getOrNull() ?: return null
        val tries = if (said.startsWith("http://") || said.startsWith("https://")) {
            val own = own(said)
            listOf(if (own == null) said else http.hostAddress + (if (own.port > 0) ":${own.port}" else "") + own.file) +
                (if (own != null) listOf(http.hostAddress + "/webcam" + own.file) else emptyList())
        } else {
            val path = if (said.startsWith("/")) said else "/$said"
            // the web page's own port, those of Creality's K1 pages, and the camera server itself
            listOf(http.hostAddress + path, http.hostAddress + ":4408" + path, http.hostAddress + ":4409" + path, http.hostAddress + ":8080/?action=snapshot")
        }
        // a web page answering in the camera's place (a printer's own page does, for any address) is not a picture
        for (url in tries) http.bytes(url)?.takeIf { isPicture(it) }?.let { camera = url; return it }
        return null
    }

    /**
     * The camera as moving pictures: every frame goes to [onFrame] until it answers false. The camera servers of
     * such printers that give single pictures ("action=snapshot") give the same ones as an endless stream. Returns
     * false when this one doesn't, for the caller to go on with single pictures. Call [snapshot] first: it finds the camera.
     */
    open fun stream(onFrame: (ByteArray) -> Boolean): Boolean {
        val url = camera?.takeIf { it.contains("action=snapshot") }?.replace("action=snapshot", "action=stream") ?: return false
        return http.stream(url, onFrame)
    }

    /** An address written for the printer itself ("http://127.0.0.1:8080/…"), which means the printer, seen from here. */
    private fun own(address: String) = runCatching { java.net.URL(address) }.getOrNull()?.takeIf { it.host in setOf("localhost", "127.0.0.1", "0.0.0.0", "::1", "[::1]") }

    /** A whole address for a camera's as its settings have it; one without a host is on the printer's web page, wherever that is found to answer. */
    protected fun whole(said: String): String {
        if (said.startsWith("http://") || said.startsWith("https://"))
            return own(said)?.let { http.hostAddress + (if (it.port > 0) ":${it.port}" else "") + it.file } ?: said
        val path = if (said.startsWith("/")) said else "/$said"
        return listOf("", ":4408", ":4409").map { http.hostAddress + it + path }.let { all -> all.firstOrNull { http.exists(it) } ?: all[0] }
    }

    companion object {
        fun of(cfg: HostConfig): Printer = when (cfg.type) {
            HostType.Moonraker -> Moonraker(cfg)
            HostType.OctoPrint -> OctoPrint(cfg)
            HostType.PrusaLink -> PrusaLink(cfg)
            HostType.Duet -> Duet(cfg)
            HostType.Bambu -> Bambu(cfg)
        }

        /** For a printer that doesn't say how hot it may get. */
        internal val CAUTIOUS = HeatLimits(260, 100, null, told = false)

        /** A length for a command: never in the "1.0E-2" form a printer can't read. */
        internal fun plain(mm: Float) = String.format(java.util.Locale.US, "%.3f", mm)

        /** Each folder and the name on its own, so the slashes between them stay. */
        internal fun escaped(http: PrintHost, path: String) = path.split('/').joinToString("/") { http.enc(it) }

        internal fun isGcode(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("gcode", "g", "gco", "gc", "bgcode", "bgc", "nc")

        /** Whether these bytes start like a JPEG, PNG, GIF, WebP or BMP file. */
        internal fun isPicture(b: ByteArray): Boolean {
            if (b.size < 16) return false
            fun at(i: Int) = b[i].toInt() and 0xFF
            return (at(0) == 0xFF && at(1) == 0xD8) || (at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47) ||
                (at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46) || (at(0) == 0x42 && at(1) == 0x4D) ||
                (at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 && at(8) == 0x57 && at(9) == 0x45)
        }
    }
}

/** A number under [key], or null when it is missing, null or no number. */
internal fun org.json.JSONObject.num(key: String): Double? = if (isNull(key)) null else optDouble(key, Double.NaN).takeIf { !it.isNaN() }
/** A text under [key], "" when it is missing or null (org.json would say "null"). */
internal fun org.json.JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)
