package app.orcamobile

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import app.orcamobile.net.Bambu
import app.orcamobile.net.BambuKeys
import app.orcamobile.net.HostConfig
import app.orcamobile.net.HostType
import app.orcamobile.net.Printer
import app.orcamobile.net.PrinterStatus
import app.orcamobile.net.JobFile
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Says when a print ends, with the app closed. While it runs [PrintLive] shows how far it is; but a print takes hours,
 * and nothing keeps the phone awake for them. Android does let an app look in now and then. So the printer is asked when the print should be over by its own count,
 * and every few minutes until then, for a print that stops early.
 *
 * Android may put a look off by some minutes while the phone sleeps: the notification can come that much late.
 */
object PrintWatch {
    private const val FIRST = 60_000L
    /** The longest the printer is left alone: how late a print that failed or waits for filament is told, at most (Android adds its own). */
    private const val LONGEST = 10 * 60_000L
    /** How long the printer may stay silent before it gives up: it is off, or the phone out of the house. */
    private const val SILENCE = 60 * 60_000L
    /** How long a print that was just sent may take to show up. Until then the printer still tells of the one before. */
    private const val GRACE = 90_000L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("print_watch", Context.MODE_PRIVATE)

    /** Prints are followed in the notifications: unless it was switched off, wherever the app may show any. */
    fun wanted(ctx: Context) = prefs(ctx).getBoolean("wanted", true) && ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    fun want(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("wanted", on).apply()
        if (!on) stop(ctx) else synchronized(this) { current(ctx)?.let { j -> j.remove("hidden"); write(ctx, j) } }
    }

    /** A print is watched, and its progress is to be shown. */
    fun shows(ctx: Context) = wanted(ctx) && current(ctx)?.let { !it.optBoolean("hidden") } == true

    /** The progress is not to be shown for this print; how it ends is still told. */
    fun hide(ctx: Context) {
        synchronized(this) { current(ctx)?.let { write(ctx, it.put("hidden", true)) } }
        PrintLive.end(ctx)
    }

    /** The printer the watched print runs on, or null. */
    fun host(ctx: Context): HostConfig? = current(ctx)?.let { HostConfig.fromJson(it.optJSONObject("host")) }

    fun watchedName(ctx: Context): String? = current(ctx)?.let { bare(it.optString("file")) }
    private fun bare(file: String) = file.substringAfterLast('/').removeSuffix(".3mf").removeSuffix(".gcode")

    /** Watches the print [file] on [host], if prints are to be watched. The one watched before, if any, gives way. [fresh]: it has just been started
     * from here, so it isn't the one watched already, whatever its name; without, it was only seen on the printer. */
    fun begin(ctx: Context, host: HostConfig, file: String, fresh: Boolean = false) {
        if (!wanted(ctx) || file.isEmpty()) return
        val now = current(ctx)
        if (!fresh && now != null && now.optString("file") == file && now.optJSONObject("host")?.toString() == host.toJson().toString()) { PrintLive.start(ctx); return }
        synchronized(this) { write(ctx, JSONObject().put("host", host.toJson()).put("file", file).put("began", System.currentTimeMillis())) }
        schedule(ctx, FIRST)
        WorkService.untellPrint(ctx)   // of the print before
        PrintLive.start(ctx)
    }

    /** The print was ended by hand from this phone: there is nothing left to tell. */
    fun forget(ctx: Context) = stop(ctx)

    /** An update of the app or a restart of the phone takes the next look off Android's list: it is put back. */
    fun resume(ctx: Context) { if (current(ctx) != null) { schedule(ctx, FIRST); PrintLive.start(ctx) } }

    private fun current(ctx: Context): JSONObject? = prefs(ctx).getString("job", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun write(ctx: Context, job: JSONObject) = prefs(ctx).edit().putString("job", job.toString()).apply()

    private fun stop(ctx: Context) {
        synchronized(this) { prefs(ctx).edit().remove("job").apply() }
        PrintLive.end(ctx)
        ctx.getSystemService(AlarmManager::class.java).cancel(intent(ctx))
    }

    private fun intent(ctx: Context) = PendingIntent.getBroadcast(ctx, 7, Intent(ctx, PrintWatchReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun schedule(ctx: Context, inMs: Long) =
        ctx.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + inMs, intent(ctx))

    private val looking = Any()
    /** The file the printer was last asked about: its picture and the slicer's estimate don't change. */
    private var known: JobFile? = null

    /** One look at the printer. Blocking. Both the alarm and [PrintLive] come here; one at a time, so nothing is told twice. */
    internal fun look(ctx: Context) = synchronized(looking) { lookNow(ctx) }

    private fun lookNow(ctx: Context) {
        val job = current(ctx) ?: return
        val file = job.optString("file"); val name = bare(file)
        val host = HostConfig.fromJson(job.optJSONObject("host"))
        BambuKeys.init(ctx)
        val moon = Printer.of(host)
        val st = runCatching { moon.status() }.getOrNull()
        // PrusaLink names the file on the printer without its folder
        fun same(a: String) = a == file || (host.type == HostType.PrusaLink && a == file.substringAfterLast('/')) || (host.type == HostType.Bambu && a == Bambu.title(file))
        // it was switched off, or another print took its place, while the printer was being asked
        fun which(j: JSONObject?) = j?.let { it.optString("file") to it.optLong("began") }
        if (which(current(ctx)) != which(job)) return
        // written on what is there by now: it may have been hidden meanwhile
        fun keep(change: JSONObject.() -> Unit) { synchronized(this) { current(ctx)?.takeIf { which(it) == which(job) }?.let { write(ctx, it.apply(change)) } } }
        val now = System.currentTimeMillis()
        fun over(title: String, text: String) { stop(ctx); WorkService.tellPrint(ctx, title, text) }
        when {
            st == null -> {
                val since = job.optLong("silent").takeIf { it > 0 } ?: now
                if (now - since >= SILENCE) over("The printer doesn't answer", "How $name ended isn't known: ${moon.address} hasn't answered for a while.")
                else {
                    keep { put("silent", since) }; schedule(ctx, 5 * 60_000L)
                    // one answer that got lost is no news
                    if (job.has("silent")) PrintLive.lost(ctx, name)
                }
            }
            // just sent: the printer may still tell of the print before, even of this same file
            !st.active && !job.optBoolean("seen") && st.ready && now - job.optLong("began") in 0 until GRACE -> schedule(ctx, FIRST)
            // a printer stops by itself when something is wrong with the machine; while it starts there is no telling yet
            st.health == "startup" -> schedule(ctx, FIRST)
            !st.ready -> over("The printer has stopped", (st.stopped?.title?.let { "$it. " } ?: "") + "It happened while $name was printing.")
            // these forget a print as soon as it is over, or someone took it off the printer's screen: that it ended is known, how isn't
            (st.job == "ended" && same(st.file)) || (host.type != HostType.Moonraker && job.optBoolean("seen") && (st.job == "ended" || (st.job == "standby" && (same(st.file) || st.file.isEmpty())))) ->
                over("$name has ended", "The printer doesn't say whether it was finished or stopped.")
            !same(st.file) || st.job == "standby" -> stop(ctx)   // it does something else by now: nothing to say about this one
            st.job == "complete" -> over("$name is printed", (st.totalSeconds.takeIf { it > 0 } ?: st.printSeconds).let { if (it > 0) "It took ${span(it)}." else "It can be taken off the bed." })
            st.job == "cancelled" -> over("$name was cancelled", if (st.printSeconds >= 60) "It stopped after ${span(st.printSeconds)}." else if (host.type == HostType.Bambu) "The print is over." else "It stopped right after it began.")
            st.job == "error" -> over("$name was stopped by an error", st.jobMessage.ifEmpty { "Have a look at the printer." })
            st.paused -> {
                // a pause waits for someone (a filament that ran out, a change by hand): said once each time
                if (!job.optBoolean("paused")) WorkService.tellPrint(ctx, "$name is paused", st.jobMessage.ifEmpty { "The printer is waiting. It may need filament." })
                keep { put("paused", true); put("seen", true); remove("silent") }
                PrintLive.show(ctx, name, st, null, about(moon, file)?.picture)
                schedule(ctx, LONGEST)
            }
            else -> {
                if (job.optBoolean("paused")) WorkService.untellPrint(ctx)   // somebody saw to it
                val about = about(moon, st.file.ifEmpty { file })
                keep { put("paused", false); put("seen", true); remove("silent") }
                schedule(ctx, next(st, about?.estimate))
                PrintLive.show(ctx, name, st, remaining(st, about?.estimate), about?.picture)
            }
        }
    }

    private var askedAgain = 0
    /** A file that has just arrived is read by the printer a moment later, so one without a picture is asked for a few times. */
    private fun about(moon: Printer, file: String): JobFile? {
        val key = moon.address + " " + file
        if (knownAs != key) { knownAs = key; known = null; askedAgain = 0 }
        if (known?.picture == null && askedAgain < 6) { askedAgain++; runCatching { moon.file(file) }.getOrNull()?.let { known = it } }
        return known
    }
    private var knownAs = ""

    /** When to look again: when the print should be done, or in [LONGEST]. */
    private fun next(st: PrinterStatus, estimate: Double?): Long {
        val left = remaining(st, estimate) ?: return LONGEST
        return ((left + 20) * 1000).toLong().coerceIn(FIRST, LONGEST)
    }

    /**
     * Seconds still to go. The printer knows how much of the file it has read, the file how long the slicer thought it
     * would take: each is off in its own way (a file's first layers are slow; a slicer doesn't know the machine), so
     * where both are known their middle is taken, as the printer's own web pages do.
     */
    fun remaining(st: PrinterStatus, estimate: Double?): Double? {
        if (st.left != null) return st.left.takeIf { it >= 0 }
        val spent = st.printSeconds
        val byFile = st.progress?.takeIf { it > 0.02f && it < 1f && spent > 60 }?.let { spent / it - spent }
        val bySlicer = estimate?.let { it - spent }?.takeIf { it > 0 }
        return if (byFile != null && bySlicer != null) (byFile + bySlicer) / 2 else bySlicer ?: byFile
    }

    /** "3 h 17 min", "12 min", "under a minute". */
    fun span(seconds: Double): String {
        val minutes = Math.round(seconds / 60).toInt()
        return when {
            minutes < 1 -> "under a minute"
            minutes < 60 -> "$minutes min"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
    }
}

/** Android's wake-up call for a look at the printer; also called after the phone or the app was restarted. */
class PrintWatchReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED || intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) { PrintWatch.resume(ctx); return }
        if (PrintLive.isHide(intent)) { PrintWatch.hide(ctx); return }
        val done = goAsync()
        thread(name = "print-watch") { try { PrintWatch.look(ctx.applicationContext) } catch (e: Exception) { PrintWatch.resume(ctx.applicationContext) } finally { done.finish() } }
    }
}
