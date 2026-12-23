package app.orcamobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.text.format.DateFormat
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.orcamobile.net.PrinterStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Date

/**
 * The print under way, in the notifications: how far it is, how long it still takes, and the printer's page behind a
 * tap. On Android 16 it asks to be a Live Update: kept at the top, on the lock screen and as a chip in the status bar.
 *
 * What is watched and how it ends is [PrintWatch]'s; this service only has it look more often. It keeps no wake lock:
 * the phone may sleep, and the printer is asked again the moment the screen comes on. While Android won't let the
 * service start (it doesn't, for an app out of sight) the same notification is there, as old as [PrintWatch]'s last look.
 */
class PrintLive : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var following = false
    private var lastStart = 0
    private val awake = object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { again.trySend(Unit) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(this, awake, IntentFilter(Intent.ACTION_SCREEN_ON), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val first = build(this, shown ?: Shown(PrintWatch.watchedName(this) ?: "", "Following the print", "Asking the printer", null))
        val up = runCatching {
            if (Build.VERSION.SDK_INT >= 29) startForeground(LIVE, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(LIVE, first)
        }.isSuccess
        if (!up) { if (!following) stopSelf(startId); return START_NOT_STICKY }
        if (following) again.trySend(Unit) else { following = true; scope.launch { follow() } }
        return START_STICKY
    }

    private suspend fun follow() {
        val power = getSystemService(PowerManager::class.java)
        while (true) {
            if (PrintWatch.shows(this)) withContext(Dispatchers.IO) { runCatching { PrintWatch.look(applicationContext) } }
            // a file on its way to the printer: its print is watched once it has begun
            val coming = Work.now.value != null && shown?.coming == true
            if (!PrintWatch.shows(this) && !coming) break
            withTimeoutOrNull(if (coming) 1000L else if (power.isInteractive) 10_000L else 60_000L) { again.receive() }
        }
        following = false
        shown = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        // not a plain stopSelf(): the next print may have asked for the service already (see WorkService)
        stopSelf(lastStart)
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { unregisterReceiver(awake) }
        super.onDestroy()
    }

    /** What the notification says: how far the print is comes first, as a long file name would push it out. [chip] is what fits in the status bar. */
    private class Shown(val name: String, val title: String, val text: String, val progress: Float?, val chip: String = "", val paused: Boolean = false, val picture: Bitmap? = null, val coming: Boolean = false)

    companion object {
        private const val CHANNEL = "print_live"
        private const val LIVE = 4
        private const val HIDE = "app.orcamobile.HIDE_PRINT"
        private val again = Channel<Unit>(Channel.CONFLATED)
        @Volatile private var shown: Shown? = null

        /** Follows the print [PrintWatch] watches. */
        fun start(ctx: Context) {
            if (!PrintWatch.shows(ctx)) return
            if (shown?.coming == true) shown = null
            run(ctx)
        }

        /**
         * A file goes to the printer to be printed there. The service begins now, while the app is on screen: Android
         * wouldn't let it once the phone is back in the pocket.
         */
        fun expect(ctx: Context, name: String) {
            if (!PrintWatch.wanted(ctx) || PrintWatch.shows(ctx)) return
            shown = Shown(name, "On its way to the printer", "The print starts when the file is there", null, coming = true)
            run(ctx)
        }

        private fun run(ctx: Context) { runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, PrintLive::class.java)) } }

        /** There is nothing to follow any more. The service sees that for itself and goes; without it the notification is taken down here. */
        fun end(ctx: Context) {
            shown = null
            runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(LIVE) }
            again.trySend(Unit)
        }

        /** What the printer has just said of the print. [left] in seconds. */
        fun show(ctx: Context, name: String, st: PrinterStatus, left: Double?, picture: ByteArray?) {
            val percent = st.progress?.let { (it * 100).toInt().coerceIn(0, 100) }
            val layer = if (st.layer != null && st.layers != null) "layer ${st.layer} of ${st.layers}" else null
            val begun = (st.progress ?: 0f) > 0f || st.printSeconds > 0
            val title = when {
                st.paused -> listOfNotNull("Paused", percent?.let { "$it %" }).joinToString(" · ")
                !begun -> "Getting ready"
                else -> listOfNotNull(percent?.let { "$it %" }, left?.let { "${PrintWatch.span(it)} left" }).joinToString(" · ").ifEmpty { "Printing" }
            }
            val text = when {
                st.paused -> listOfNotNull(st.jobMessage.ifEmpty { "The printer is waiting" }, layer).joinToString(" · ")
                !begun -> st.nozzle?.takeIf { it.heating }?.let { "Nozzle at ${it.now.toInt()} of ${it.target!!.toInt()} °C" } ?: "The print is about to begin"
                left != null -> listOfNotNull("Done around ${clock(ctx, left)}", layer).joinToString(" · ")
                else -> layer?.replaceFirstChar(Char::uppercase) ?: "Printing"
            }
            val chip = if (st.paused) "Paused" else if (begun && percent != null) "$percent%" else ""
            put(ctx, Shown(name, title, text, if (begun || st.paused) st.progress else null, chip, st.paused, picture?.let { small(it) } ?: shown?.picture))
        }

        /** The printer doesn't answer: what it said last stays, marked as old. */
        fun lost(ctx: Context, name: String) {
            val last = shown
            put(ctx, Shown(name, "No answer from the printer", "The app keeps asking", last?.progress, picture = last?.picture))
        }

        private fun put(ctx: Context, s: Shown) {
            // switched off or hidden while the printer was being asked
            if (!PrintWatch.shows(ctx)) return
            shown = s
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(LIVE, build(ctx, s)) }
        }

        private fun clock(ctx: Context, inSeconds: Double) = DateFormat.getTimeFormat(ctx).format(Date(System.currentTimeMillis() + (inSeconds * 1000).toLong()))

        private var pictureOf: Pair<ByteArray, Bitmap?>? = null
        private fun small(bytes: ByteArray): Bitmap? = pictureOf?.takeIf { it.first.contentEquals(bytes) }?.second
            ?: runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()?.let { b ->
                val most = maxOf(b.width, b.height)
                if (most <= 256) b else Bitmap.createScaledBitmap(b, maxOf(1, b.width * 256 / most), maxOf(1, b.height * 256 / most), true)
            }.also { pictureOf = bytes to it }

        private fun build(ctx: Context, s: Shown): Notification {
            ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Print under way", NotificationManager.IMPORTANCE_DEFAULT).apply {
                // of enough weight for the lock screen, but without a sound
                setSound(null, null); enableVibration(false)
                description = "How far the print on the printer is, while it runs"
                setShowBadge(false)
            })
            if (Build.VERSION.SDK_INT >= 36) runCatching { return live(ctx, s) }
            val b = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_work).setLargeIcon(s.picture)
                .setContentTitle(s.title).setContentText(s.text).setSubText(s.name)
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setColor(TEAL)
                .setContentIntent(WorkService.printerPage(ctx)).setDeleteIntent(hide(ctx))
                .addAction(0, "Hide", hide(ctx))
            val percent = s.progress?.let { (it * 100).toInt().coerceIn(0, 100) }
            if (percent != null) b.setProgress(100, percent, false) else b.setProgress(0, 0, true)
            return b.build()
        }

        /**
         * The same as a Live Update. Android decides whether it becomes one: it can be switched off for the app. The first
         * Android 16 takes only notifications with a coloured card for one, those after it only notifications without: the
         * phone itself is asked which it is.
         */
        @RequiresApi(36)
        private fun live(ctx: Context, s: Shown): Notification {
            val plain = live(ctx, s, false)
            return if (plain.hasPromotableCharacteristics()) plain else live(ctx, s, true).takeIf { it.hasPromotableCharacteristics() } ?: plain
        }

        @RequiresApi(36)
        private fun live(ctx: Context, s: Shown, coloured: Boolean): Notification {
            val percent = s.progress?.let { (it * 100).toInt().coerceIn(0, 100) }
            val bar = Notification.ProgressStyle()
            if (percent == null) bar.setProgressIndeterminate(true)
            else bar.setProgressSegments(listOf(Notification.ProgressStyle.Segment(100).setColor(if (s.paused) AMBER else TEAL))).setProgress(percent)
            return Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_work).setLargeIcon(s.picture)
                .setContentTitle(s.title).setContentText(s.text).setSubText(s.name)
                .setStyle(bar)
                .setShortCriticalText(s.chip.ifEmpty { null })
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .setColor(if (coloured) DARK_TEAL else TEAL).setColorized(coloured)
                .setContentIntent(WorkService.printerPage(ctx)).setDeleteIntent(hide(ctx))
                .addAction(Notification.Action.Builder(null as Icon?, "Hide", hide(ctx)).build())
                // Notification.EXTRA_REQUEST_PROMOTED_ONGOING, which the SDK this is built with doesn't name yet
                .addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
                .build()
        }

        private const val TEAL = 0xFF00A99D.toInt()
        private const val DARK_TEAL = 0xFF0F4A46.toInt()
        private const val AMBER = 0xFFE0A030.toInt()

        /** Wiped away or "Hide": it stays away for this print. How the print ends is told all the same. */
        private fun hide(ctx: Context) = PendingIntent.getBroadcast(ctx, 8, Intent(ctx, PrintWatchReceiver::class.java).setAction(HIDE), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun isHide(intent: Intent?) = intent?.action == HIDE
    }
}
