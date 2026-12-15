package eu.kanade.tachiyomi.ui.export

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import kotlin.time.Duration.Companion.hours

class EreaderExportService : Service() {
    private val export get() = applicationContext.appGraph.backgroundEreaderExport
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var watcher: Job? = null
    private var session = 0
    private var latestStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val requested = intent?.getIntExtra(EXTRA_SESSION, 0) ?: 0
        if (intent?.action == ACTION_CANCEL) {
            if (session != 0 && session == requested) export.cancel(session)
            if (watcher?.isActive != true) stopSelf(startId)
            return START_NOT_STICKY
        }

        val state = export.state.value
        try {
            val notification = runningNotification(state, requested)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                // ServiceCompat masks service types that were added after Android 14.
                startForeground(
                    Notifications.ID_EREADER_EXPORT,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
                )
            } else {
                ServiceCompat.startForeground(
                    this,
                    Notifications.ID_EREADER_EXPORT,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            }
        } catch (error: RuntimeException) {
            Log.w("EreaderExportService", "Could not start the export foreground service", error)
            export.serviceUnavailable(requested)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        session = requested
        if (state.session == requested && state.progress != null && wakeLock?.isHeld != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, packageName + ":EreaderExport")
                ?.apply { acquire(6.hours.inWholeMilliseconds) }
        }
        NotificationManagerCompat.from(this).cancel(Notifications.ID_EREADER_EXPORT_RESULT)
        watcher?.cancel()
        watcher = scope.launch {
            var lastProgress: BackgroundExportProgress? = state.progress
            var wasStopping = state.stopping
            var lastFinished = state.finished.firstOrNull()?.entry?.session
            export.state.takeWhile { update ->
                val finished = update.finished.firstOrNull()
                if (finished != null && finished.entry.session != lastFinished) {
                    show(Notifications.ID_EREADER_EXPORT_RESULT, finishedNotification(finished, update))
                    lastFinished = finished.entry.session
                }
                if (update.progress == null) {
                    if (stopSelfResult(latestStartId)) {
                        ServiceCompat.stopForeground(this@EreaderExportService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    }
                    false
                } else {
                    if (update.session != session || update.progress != lastProgress ||
                        wasStopping != update.stopping
                    ) {
                        session = update.session
                        show(Notifications.ID_EREADER_EXPORT, runningNotification(update, session))
                        lastProgress = update.progress
                        wasStopping = update.stopping
                    }
                    true
                }
            }.collect {}
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        export.stopQueue()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (session != 0 && export.state.value.active?.session == session) export.stopQueue()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun runningNotification(state: BackgroundExportState, requested: Int): Notification {
        val progress = state.progress
        val label = when {
            state.stopping -> stringResource(MR.strings.reader_export_save_cancelling)
            progress?.phase == BackgroundExportPhase.UPLOADING ->
                stringResource(MR.strings.reader_export_companion_upload, progress.completed, progress.total)
            progress?.phase == BackgroundExportPhase.COPYING ->
                stringResource(MR.strings.reader_export_save_copying, progress.completed)
            progress?.phase == BackgroundExportPhase.VERIFYING ->
                stringResource(MR.strings.reader_export_save_verifying, progress.completed)
            progress?.phase == BackgroundExportPhase.EXPORTING_CHAPTERS ->
                stringResource(MR.strings.reader_export_chapters_verified, progress.completed, progress.total)
            progress != null -> stringResource(MR.strings.reader_export_progress, progress.completed, progress.total)
            else -> null
        }
        return notification(requested, ACTION_OPEN)
            .setContentTitle(stringResource(MR.strings.reader_export_background_title))
            .setContentText(state.filename)
            .setSubText(label)
            .setOngoing(true)
            .setProgress(progress?.total ?: 0, progress?.completed ?: 0, progress == null || progress.total == 0)
            .apply {
                if (!state.stopping) {
                    val stop = Intent(this@EreaderExportService, EreaderExportService::class.java)
                        .setAction(ACTION_CANCEL)
                        .putExtra(EXTRA_SESSION, requested)
                    addAction(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        stringResource(MR.strings.action_cancel),
                        PendingIntent.getService(
                            this@EreaderExportService,
                            requested,
                            stop,
                            PendingIntent.FLAG_IMMUTABLE,
                        ),
                    )
                }
            }.build()
    }

    private fun finishedNotification(finished: FinishedExport, state: BackgroundExportState): Notification {
        val session = finished.entry.session
        val pending = state.pending.firstOrNull { it.session == session }
        val ready = pending != null
        return notification(session, if (ready) ACTION_SAVE else ACTION_OPEN)
            .setContentTitle(stringResource(finished.outcome.message))
            .setContentText(pending?.filename ?: finished.entry.title)
            .setAutoCancel(true)
            .apply {
                if (ready) {
                    addAction(
                        android.R.drawable.ic_menu_save,
                        stringResource(MR.strings.reader_export_background_choose),
                        open(session, ACTION_SAVE),
                    )
                }
            }.build()
    }

    private fun notification(session: Int, action: String): NotificationCompat.Builder =
        NotificationCompat.Builder(this, Notifications.CHANNEL_EREADER_EXPORT)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(open(session, action))
            .setOnlyAlertOnce(true)

    private fun open(session: Int, action: String): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).setAction(action)
            .putExtra(EXTRA_SESSION, session)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(this, session, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    @SuppressLint("MissingPermission")
    private fun show(id: Int, notification: Notification) {
        val manager = NotificationManagerCompat.from(this)
        if (manager.areNotificationsEnabled()) runCatching { manager.notify(id, notification) }
    }

    companion object {
        internal const val ACTION_OPEN = "grimorio.export.OPEN"
        internal const val ACTION_SAVE = "grimorio.export.SAVE"
        internal const val EXTRA_SESSION = "grimorio.export.SESSION"
        private const val ACTION_CANCEL = "grimorio.export.CANCEL"

        internal fun start(context: Context, session: Int) {
            val intent = Intent(context, EreaderExportService::class.java).putExtra(EXTRA_SESSION, session)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
