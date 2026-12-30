package me.d3sox.nevumi

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.navidrome.ServerRefreshStage
import me.d3sox.nevumi.playback.WaveformPreparation

/** Work that is still running, as its notification describes it; [stoppable] work gets a button to stop it. */
data class BackgroundWork(val title: String, val done: Int = 0, val total: Int = 0, val stoppable: Boolean = false)

/** The first of the running tasks, those that need the network before those that only need this device. */
private fun currentWork(state: AppState, waveforms: WaveformPreparation, syncing: Boolean): BackgroundWork? {
    val refresh = state.serverRefresh?.takeIf { it.running }
    val history = state.scrobbling.serviceHistory.firstOrNull { it.importing && it.reading }
    val scan = state.localScan
    val uploads = state.uploads.filter { it.failure == null }
    return when {
        refresh != null -> BackgroundWork(if (refresh.stage == ServerRefreshStage.ARTWORK) "Updating artwork" else "Refreshing library",
            refresh.processed, refresh.total ?: 0, stoppable = true)
        uploads.isNotEmpty() -> BackgroundWork("Uploading to your server", state.finishedUploads,
            (state.finishedUploads + uploads.size).takeIf { it > 1 } ?: 0, stoppable = uploads.any { it.waiting })
        syncing -> BackgroundWork("Syncing with a paired device")
        history != null -> BackgroundWork("Importing listening history", history.plays, history.expected)
        state.readingSpotify -> BackgroundWork("Importing listening history")
        scan != null -> BackgroundWork("Scanning music", scan.processed, scan.total)
        waveforms.analyzing -> BackgroundWork("Analyzing songs", waveforms.analyzed, waveforms.analyzable, stoppable = true)
        waveforms.running -> BackgroundWork("Preparing waveforms", waveforms.prepared, waveforms.total, stoppable = true)
        else -> null
    }
}

/** What the app is busy with, or null; downloads are left out, since their own jobs keep them running. */
@OptIn(ExperimentalCoroutinesApi::class)
fun MusicController.backgroundWork(): Flow<BackgroundWork?> = combine(
    state.distinctUntilChanged { a, b -> a.serverRefresh == b.serverRefresh && a.localScan == b.localScan &&
        a.uploads == b.uploads && a.finishedUploads == b.finishedUploads && a.scrobbling === b.scrobbling && a.readingSpotify == b.readingSpotify },
    waveformPreparation.flatMapLatest { it?.preparation ?: flowOf(WaveformPreparation()) },
    pairedDevices?.state?.map { it.busy || it.answering > 0 }?.distinctUntilChanged() ?: flowOf(false), ::currentWork).distinctUntilChanged()

/**
 * Keeps work going after the user leaves the app. Android cuts a background app off from the network within seconds and then
 * freezes it, unless a foreground service runs. This one starts when the last window closes while something is running, and stops
 * once that is done or the app is back on screen. Android shows its notification only if it runs for more than a few seconds.
 */
class BackgroundWorkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = application as MusicApplication
    private var follower: Job? = null
    // A foreground service keeps the process alive, but not the processor awake once the screen is off.
    private val awake by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nevumi:background-work").apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            app.controller.cancelServerRefresh()
            app.controller.waveformPreparation.value?.pause()
            app.controller.uploadController.cancel(app.controller.state.value.uploads)
            // Other work, such as the song being uploaded, goes on, so a running service ends by itself once nothing is left.
            if (follower == null) stopSelf()
            return START_NOT_STICKY
        }
        // Android requires this for every start, even when the work ended or the user came back meanwhile.
        startForeground(NOTIFICATION, notification(BackgroundWork("Finishing up")), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (follower == null) {
            awake.acquire(MAXIMUM_MS)
            follower = scope.launch { follow() }
        }
        return START_NOT_STICKY
    }

    private suspend fun follow() {
        val notifications = getSystemService(NotificationManager::class.java)
        app.controller.backgroundWork().combine(app.windowVisible) { work, visible -> work.takeUnless { visible } }
            .conflate().transformLatest { work ->
                // One task may follow another after a moment, such as the next waveform or the matching after a scan.
                if (work == null) delay(IDLE_MS)
                emit(work)
            }.takeWhile { it != null }.filterNotNull().conflate().collect { work ->
                notifications.notify(NOTIFICATION, notification(work))
                delay(UPDATE_MS)
            }
        stopSelf()
    }

    // Android allows this type of service six hours a day while the app is away; the rest continues when the app is opened.
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() {
        scope.cancel()
        if (awake.isHeld) awake.release()
        super.onDestroy()
    }

    private fun notification(work: BackgroundWork): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Background tasks", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(work.title)
            .setContentText(if (work.total > 0) "${work.done} of ${work.total}" else null)
            .setProgress(work.total, work.done.coerceAtMost(work.total), work.total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply { if (work.stoppable) addAction(Notification.Action.Builder(null, "Stop", PendingIntent.getService(this@BackgroundWorkService, 0,
                Intent(this@BackgroundWorkService, BackgroundWorkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)).build()) }
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    companion object {
        private const val NOTIFICATION = 2004
        private const val CHANNEL = "background-tasks"
        private const val STOP = "me.d3sox.nevumi.STOP_BACKGROUND_WORK"
        private const val IDLE_MS = 3_000L
        private const val UPDATE_MS = 1_000L
        private const val MAXIMUM_MS = 6 * 60 * 60_000L

        /** Starts the service as the last window closes, while Android still allows it. */
        fun start(context: Context) {
            try { context.startForegroundService(Intent(context, BackgroundWorkService::class.java)) }
            // The work then stops with the app, as it would without the service.
            catch (_: ForegroundServiceStartNotAllowedException) { }
        }
    }
}
