package app.orcamobile.net

/** A heater or a sensor: what it reads, and what it is set to (null for a sensor, 0 for a heater that is off). */
data class Heat(val now: Float, val target: Float?) {
    val heating: Boolean get() = target != null && target > 0f
}

/** Why a printer that answers can't be used right now, and what the page offers to do about it ([fix], shown as [fixing] while it is done). */
data class Stopped(val title: String, val after: String, val fix: String? = null, val fixing: String = "")

/** Something a printer complained of while it was at a job, in its own words tidied up. [time] in seconds since 1970, by the printer's clock. */
data class Complaint(val text: String, val time: Double)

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
    /** What the printer complained of since the job began, the latest last: told while the job is held up, where the printer keeps such a record. */
    val complaints: List<Complaint> = emptyList(),
) {
    /**
     * Why the job is held up, as far as the printer says: its own note on the job, else what it complained of last,
     * when that was within the hour. Older than that it was more likely got over, and the job waits for something else;
     * a printer whose clock is off isn't quoted either.
     */
    val why: String get() = jobMessage.ifEmpty { complaints.lastOrNull()?.takeIf { kotlin.math.abs(System.currentTimeMillis() / 1000.0 - it.time) < 3600 }?.text.orEmpty() }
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
enum class Can {
    Heat, Fan, Speed, Flow, NozzleHeight, Move, Stop, Macros, History, Console,
    /** One axis homed at a time. */ HomeEach,
    /** The head sent to a place on the plate. */ GoTo,
    /** Filament pushed out or pulled back by the millimetre. */ Push,
    /** The height of the nozzle found with a sheet of paper. */ PaperTest,
    /** The bed measured and shown. */ Level,
}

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
    /** Whether [macros] leaves the values out, for [explained] to be asked about the one that is to be run. */
    open val explains: Boolean = false
    /** The same macro with the values it takes. */
    open fun explained(macro: Macro): Macro = macro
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

    /**
     * Why resuming now would go wrong, in words for whoever stands at the printer; null when nothing speaks against
     * it. Also null when the printer can't be asked: resuming is then left to the printer, as it always was.
     */
    open fun cantResume(): String? = null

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
    /** Homes only [axes], as in "xy". */
    open fun home(axes: String) = home()
    /** Sends the head to a place over the plate, lifted first when it is so low that it could scratch it. */
    open fun goTo(x: Float, y: Float) = no()
    /** Pushes [mm] of filament out of the nozzle, or pulls it back when that is negative. */
    open fun push(mm: Float) = no()
    /** Changes the height offset by [mm] while nothing prints: it counts from the next move on, and nothing moves now. */
    open fun shiftZ(mm: Float) = nudgeZ(mm)
    open fun clearZ() = no()
    /** Everything that heats, off. */
    open fun heatersOff() { setNozzle(0); setBed(0) }
    open fun setFan(fan: Fan, share: Float) = setFan(share)

    /** What can be done by hand on a printer that isn't printing, as it stands now; null where the app doesn't know more than [status] says. */
    open fun bench(): Bench? = null
    /** Homes, and brings the nozzle to [PAPER_START] mm over the middle of the plate. Takes a minute or two. */
    open fun paperStart() = no()
    /** The height the nozzle stands at now becomes the zero; it is lifted off the paper. Returns the offset that comes to. */
    open fun paperDone(): Float { no(); return 0f }
    /** Lifts the nozzle and leaves the offset as it was. */
    open fun paperStop() = no()
    /** Writes the height offset into the printer's configuration, which restarts Klipper. */
    open fun keepZ() = no()
    /** Measures the bed, at [bed] degrees unless that is 0. Takes minutes. */
    open fun measureBed(bed: Int) = no()
    /** Runs [Bench.straightens]. */
    open fun straighten() = no()
    open fun measureScrews() = no()
    open fun useMesh(name: String?) = no()
    /** Writes what Klipper has in its memory only into its configuration, which restarts it. */
    open fun keepConfig() = no()
    open fun move(axis: Char, mm: Float) = no()
    open fun motorsOff() = no()
    open fun emergencyStop() = no()
    /** What [Stopped.fix] promises. */
    open fun recover() = no()
    /** Runs [macro] with what was given for its values, by name; the rest is the macro's own. */
    open fun run(macro: Macro, values: Map<String, String> = emptyMap()) = no()
    /** Sends a line typed by hand. What the printer says to it is for [console] to show. */
    open fun send(gcode: String) = no()
    /** Feeds the filament at [place] of [filaments] into the nozzle; what is in it is pulled back first. With two nozzles, [side] says which. */
    open fun loadFilament(place: Int, side: Int? = null) = no()
    /** Pulls back what is in the nozzle: in the one on that [side], with two. */
    open fun unloadFilament(side: Int? = null) = no()
    /** Has the prints counted against the spool with this number, or against none. */
    open fun useSpool(id: Int?) = no()
    private fun no(): Unit = throw PrintHostException("This printer can't be told that from here")

    /** The cameras that look at it, the one to show first at the front. */
    open fun cameras(): List<Eye> = emptyList()

    companion object {
        fun of(cfg: HostConfig): Printer = when (cfg.type) {
            HostType.Moonraker -> Moonraker(cfg)
            HostType.OctoPrint -> OctoPrint(cfg)
            HostType.PrusaLink -> PrusaLink(cfg)
            HostType.Duet -> Duet(cfg)
            HostType.Bambu -> Bambu(cfg)
        }

        /** How high over the plate the paper test begins. */
        const val PAPER_START = 2f
        /** Below this no filament goes through a nozzle, where the printer doesn't say otherwise. */
        const val SOFT_FROM = 170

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
