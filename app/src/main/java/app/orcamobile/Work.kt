package app.orcamobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * A slice or an upload takes minutes, and a phone doesn't wait for it: the screen goes dark, another app is
 * opened. Android stops what an app does out of sight unless the app shows that it is busy. `Work` is that sign.
 * The job itself stays where it was (AppState); this keeps the phone awake and the app alive around it, shows
 * how far the job is, and says how it ended when nobody was looking.
 */
object Work {
    class Now(val title: String, val detail: String, val progress: Float?, val stoppable: Boolean)

    /** The job under way, or null. A new object for every change. */
    val now = MutableStateFlow<Now?>(null)

    /** Whether the app is on screen: a job that ends then needs no notification. */
    @Volatile var onScreen = false

    /**
     * Jobs that must outlive the screen that started them: an upload goes on when the app is swiped away, or the
     * printer would be left with half a file.
     */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var onStop: (() -> Unit)? = null
    private var stopping = false

    fun begin(ctx: Context, title: String, detail: String, onStop: (() -> Unit)? = null) {
        synchronized(this) {
            this.onStop = onStop; stopping = false
            now.value = Now(title, detail, null, onStop != null)
        }
        // Android refuses this from an app that isn't on screen. A job is started with a button, so it is; and if
        // it ever isn't, the job goes on without the sign rather than not at all.
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, WorkService::class.java)) }
    }

    /** [stoppable] false from the point where stopping would change nothing any more. */
    fun update(detail: String, progress: Float?, stoppable: Boolean = true) = synchronized(this) {
        val w = now.value
        if (w != null && !stopping) {
            if (!stoppable) onStop = null
            now.value = Now(w.title, detail, progress, w.stoppable && stoppable)
        }
    }

    /** The job is over. [title] and [text] are told with a notification when the app is not on screen; none without a title. */
    fun end(ctx: Context, title: String? = null, text: String = "") {
        synchronized(this) { now.value = null; onStop = null; stopping = false }
        if (title != null && !onScreen) WorkService.tell(ctx, title, text)
    }

    /** Asks the job to stop, where it can be stopped. It says so at once: the engine takes a moment to let go. */
    fun stop() {
        val ask = synchronized(this) {
            val w = now.value
            val f = onStop
            if (w == null || f == null || stopping) return
            stopping = true
            now.value = Now(w.title, "Stopping", null, false)
            f
        }
        ask()
    }
}

class WorkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    private var lock: PowerManager.WakeLock? = null
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == STOP) { Work.stop(); if (watching?.isActive == true) return START_NOT_STICKY }
        channels(this)
        // Android wants the notification up within seconds of the start, whatever has become of the job meanwhile
        val first = build(Work.now.value ?: Work.Now("Orca Mobile", "", null, false))
        // It refuses one from an app that is out of sight and not yet at work (a Stop pressed on a notification
        // that outlived its job): there is nothing to show then.
        val shown = runCatching {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ONGOING, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ONGOING, first)
        }.isSuccess
        if (!shown) { if (watching?.isActive != true) stopSelf(startId); return START_NOT_STICKY }
        if (lock == null) lock = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orcamobile:work").apply {
            setReferenceCounted(false)
            acquire(3 * 60 * 60 * 1000L)   // let go by itself if the job never says it ended
        }
        if (watching?.isActive != true) watching = scope.launch {
            val manager = getSystemService(NotificationManager::class.java)
            while (true) {
                val w = Work.now.value ?: break
                manager.notify(ONGOING, build(w))
                delay(400)   // the system drops notifications that change more than a few times a second
                Work.now.first { it !== w }
            }
            finish()
        }
        return START_NOT_STICKY
    }

    /** Android ends a service of this kind after some hours of a day (Android 15 on): go quietly instead of being killed. */
    override fun onTimeout(startId: Int, fgsType: Int) { finish() }

    /** The app was swiped away. A slice has no screen left to show its result on; an upload is finished. */
    override fun onTaskRemoved(rootIntent: Intent?) { Work.stop() }

    private fun finish() {
        lock?.let { if (it.isHeld) it.release() }
        lock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Not a plain stopSelf(): a job that begins as this one ends has already asked for the service again, and
        // Android ends the app when a service asked for in the foreground is stopped before it got there.
        stopSelf(lastStart)
    }

    override fun onDestroy() {
        scope.cancel()
        lock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun build(w: Work.Now): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL_WORK)
            .setSmallIcon(R.drawable.ic_stat_work)
            .setContentTitle(w.title)
            .setContentText(w.detail)
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open(this))
        if (w.progress != null) {
            val percent = (w.progress * 100).toInt().coerceIn(0, 100)
            b.setProgress(100, percent, false).setSubText("$percent %")
        } else b.setProgress(0, 0, true)
        if (w.stoppable) b.addAction(0, "Stop", PendingIntent.getService(this, 1, Intent(this, WorkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE))
        return b.build()
    }

    companion object {
        private const val STOP = "app.orcamobile.STOP_WORK"
        private const val CHANNEL_WORK = "work"
        private const val CHANNEL_DONE = "done"
        private const val ONGOING = 1
        private const val DONE = 2
        private const val CHANNEL_PRINT = "print"
        private const val PRINT = 3
        /** On the intent of a print's notification: it opens the printer's page. */
        const val OPEN_PRINTER = "app.orcamobile.OPEN_PRINTER"

        private fun channels(ctx: Context) {
            val manager = ctx.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_WORK, "Slicing and sending", NotificationManager.IMPORTANCE_LOW).apply {
                description = "How far a slice or an upload is, while it runs"
                setShowBadge(false)
            })
            manager.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Finished jobs", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "A slice or an upload that ended while the app was not on screen"
            })
            manager.createNotificationChannel(NotificationChannel(CHANNEL_PRINT, "Prints", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "A print that ended, stopped or waits for you, when you asked to be told"
            })
        }

        private fun open(ctx: Context): PendingIntent =
            PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /** Opens the page of the printer. */
        fun printerPage(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, 2, Intent(ctx, MainActivity::class.java).setAction(OPEN_PRINTER)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /** How a job ended, for someone who was not looking. Shown only where notifications are allowed. */
        fun tell(ctx: Context, title: String, text: String) {
            channels(ctx)
            val n = NotificationCompat.Builder(ctx, CHANNEL_DONE)
                .setSmallIcon(R.drawable.ic_stat_work)
                .setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(open(ctx))
                .build()
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(DONE, n) }
        }

        /** What became of a print on the printer (see [PrintWatch]). It stays until it is tapped or wiped away. */
        fun tellPrint(ctx: Context, title: String, text: String) {
            channels(ctx)
            val page = printerPage(ctx)
            val n = NotificationCompat.Builder(ctx, CHANNEL_PRINT)
                .setSmallIcon(R.drawable.ic_stat_work)
                .setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(page)
                .build()
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(PRINT, n) }
        }

        /** What was told of a print is no longer so: it goes on after a pause. */
        fun untellPrint(ctx: Context) { runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(PRINT) } }

        /** The app is being looked at: what the last notification said is on the screen. */
        fun seen(ctx: Context) { runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(DONE) } }
    }
}
