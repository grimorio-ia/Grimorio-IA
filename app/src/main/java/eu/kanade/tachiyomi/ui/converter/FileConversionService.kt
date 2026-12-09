package eu.kanade.tachiyomi.ui.converter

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
import android.os.SystemClock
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

class FileConversionService : Service() {
    private val converter get() = applicationContext.appGraph.fileConverter
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var watch: Job? = null
    private var session = 0
    private var latestStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val requested = intent?.getIntExtra(EXTRA_SESSION, 0) ?: 0
        if (intent?.action == ACTION_CANCEL) {
            if (requested == session && session != 0) converter.cancel(session)
            // A cancellation delivered to a newly created service has no active conversion to watch.
            if (watch?.isActive != true) stopSelf(startId)
            return START_NOT_STICKY
        }

        val initial = converter.state.value
        try {
            ServiceCompat.startForeground(
                this,
                Notifications.ID_FILE_CONVERSION,
                progressNotification(initial, requested),
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM ->
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    else -> 0
                },
            )
        } catch (error: RuntimeException) {
            converter.backgroundFailed(requested, error)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        session = requested
        val manager = NotificationManagerCompat.from(this)
        manager.cancel(Notifications.ID_FILE_CONVERSION_RESULT)
        if (initial.session == requested && initial.progress != null) holdWakeLock()
        watch?.cancel()
        watch = scope.launch {
            var lastProgress = initial.progress
            var lastCancelling = initial.cancelling
            var lastUpdate = SystemClock.elapsedRealtime()
            converter.state.takeWhile { state ->
                val progress = state.progress
                if (state.session != requested || progress == null) {
                    if (stopSelfResult(latestStartId)) {
                        ServiceCompat.stopForeground(this@FileConversionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        if (state.session == requested) {
                            show(Notifications.ID_FILE_CONVERSION_RESULT, resultNotification(state))
                        }
                    }
                    false
                } else {
                    val now = SystemClock.elapsedRealtime()
                    if (state.cancelling != lastCancelling || (progress != lastProgress && now - lastUpdate >= 500)) {
                        show(Notifications.ID_FILE_CONVERSION, progressNotification(state, requested))
                        lastProgress = progress
                        lastCancelling = state.cancelling
                        lastUpdate = now
                    }
                    true
                }
            }.collect {}
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        converter.cancel(session)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (session != 0) converter.cancel(session)
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun holdWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:FileConversion",
        ).apply { acquire(6.hours.inWholeMilliseconds) }
    }

    private fun progressNotification(state: ConverterState, requested: Int): Notification {
        val progress = state.progress
        val builder = notification()
            .setContentTitle(stringResource(MR.strings.file_converter_background_active))
            .setContentText(progress?.file)
            .setSubText(progress?.let { stringResource(MR.strings.file_converter_file_progress, it.index, it.files) })
            .setOngoing(true)
        when {
            state.cancelling -> builder.setContentText(stringResource(MR.strings.file_converter_cancelling))
            progress?.saving == true -> builder.setProgress(0, 0, true)
            progress != null && progress.pages > 0 ->
                builder.setProgress(progress.pages, (progress.page - 1).coerceAtLeast(0), false)
            else -> builder.setProgress(0, 0, true)
        }
        if (!state.cancelling) {
            val stop = Intent(this, FileConversionService::class.java).setAction(ACTION_CANCEL)
                .putExtra(EXTRA_SESSION, requested)
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                stringResource(MR.strings.action_cancel),
                PendingIntent.getService(this, requested, stop, PendingIntent.FLAG_IMMUTABLE),
            )
        }
        return builder.build()
    }

    private fun resultNotification(state: ConverterState): Notification = notification()
        .setContentTitle(
            stringResource(
                if (state.cancelled) MR.strings.file_converter_cancelled else MR.strings.file_converter_background_done,
            ),
        )
        .apply {
            if (state.results.isNotEmpty()) {
                setContentText(
                    stringResource(
                        MR.strings.file_converter_background_result,
                        state.results.count { it.output != null },
                        state.results.size,
                    ),
                )
            }
        }
        .setAutoCancel(true)
        .build()

    private fun notification(): NotificationCompat.Builder {
        val open = Intent(this, MainActivity::class.java).setAction(ACTION_OPEN)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return NotificationCompat.Builder(this, Notifications.CHANNEL_FILE_CONVERSION)
            .setSmallIcon(android.R.drawable.ic_menu_rotate)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setOnlyAlertOnce(true)
    }

    @SuppressLint("MissingPermission")
    private fun show(id: Int, notification: Notification) {
        val manager = NotificationManagerCompat.from(this)
        if (manager.areNotificationsEnabled()) runCatching { manager.notify(id, notification) }
    }

    companion object {
        internal const val ACTION_OPEN = "grimorio.conversion.OPEN"
        private const val ACTION_CANCEL = "grimorio.conversion.CANCEL"
        private const val EXTRA_SESSION = "grimorio.conversion.SESSION"

        internal fun start(context: Context, session: Int) {
            val intent = Intent(context, FileConversionService::class.java).putExtra(EXTRA_SESSION, session)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
