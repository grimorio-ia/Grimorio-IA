package eu.kanade.tachiyomi.ui.transfer

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.transfer.TransferOffer
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

class WifiTransferService : Service() {
    private val controller get() = applicationContext.appGraph.wifiTransferController
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var watch: Job? = null
    private var session = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requested = intent?.getLongExtra(EXTRA_SESSION, 0L) ?: 0L
        if (intent?.action == ACTION_CANCEL) {
            if (requested != 0L && requested == session) controller.stop(requested)
            if (!controller.state.value.phase.active) stopSelf(startId)
            return START_NOT_STICKY
        }
        session = requested
        val initial = controller.state.value
        val manager = NotificationManagerCompat.from(this)
        try {
            ServiceCompat.startForeground(
                this,
                Notifications.ID_WIFI_TRANSFER,
                notification(initial, ongoing = true),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (_: RuntimeException) {
            controller.stop(requested, TransferIssue.SERVICE_BLOCKED)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        manager.cancel(Notifications.ID_WIFI_TRANSFER_RESULT)
        watch?.cancel()
        watch = scope.launch {
            var last: Triple<TransferPhase, Int?, Double>? = null
            var lastUpdate = 0L
            controller.state.collect { state ->
                if (state.session != requested || !state.phase.active) {
                    if (stopSelfResult(startId)) {
                        ServiceCompat.stopForeground(this@WifiTransferService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        if (state.session == requested &&
                            state.phase in setOf(TransferPhase.COMPLETE, TransferPhase.ERROR)
                        ) {
                            show(manager, Notifications.ID_WIFI_TRANSFER_RESULT, notification(state, ongoing = false))
                        }
                    }
                    cancel()
                    return@collect
                }
                val key = Triple(state.phase, progress(state), state.bytesPerSecond)
                val now = android.os.SystemClock.elapsedRealtime()
                if (last?.first != state.phase || last?.third != state.bytesPerSecond ||
                    (key != last && now - lastUpdate >= 750)
                ) {
                    last = key
                    lastUpdate = now
                    show(manager, Notifications.ID_WIFI_TRANSFER, notification(state, ongoing = true))
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        val state = controller.state.value
        if (state.session == session && state.phase.active) controller.stop(session, TransferIssue.INTERRUPTED)
        super.onDestroy()
    }

    private fun progress(state: WifiTransferState): Int? {
        val offer = if (state.direction == TransferDirection.RECEIVE) state.incoming else state.outgoing?.offer
        return offer?.let { state.progressPercent(it) }
    }

    private fun notification(state: WifiTransferState, ongoing: Boolean): Notification {
        val receiving = state.direction == TransferDirection.RECEIVE
        val title = when (state.phase) {
            TransferPhase.LISTENING -> MR.strings.wifi_transfer_ready
            TransferPhase.PAUSED -> MR.strings.queued_work_paused
            TransferPhase.PAIRING -> MR.strings.wifi_transfer_check_devices
            TransferPhase.REVIEW -> MR.strings.wifi_transfer_review_incoming
            TransferPhase.WAITING_APPROVAL -> MR.strings.wifi_transfer_wait_approval
            TransferPhase.COMPLETE -> {
                if (receiving) MR.strings.wifi_transfer_received else MR.strings.wifi_transfer_sent
            }
            TransferPhase.ERROR -> MR.strings.wifi_transfer_notification_failed
            else -> if (receiving) MR.strings.wifi_transfer_receiving else MR.strings.wifi_transfer_sending
        }
        val message = when (state.phase) {
            TransferPhase.PAIRING, TransferPhase.REVIEW -> stringResource(MR.strings.wifi_transfer_notification_open)
            TransferPhase.TRANSFERRING -> {
                val outgoing = state.outgoing?.offer
                if (!receiving && outgoing != null) {
                    state.sendingMetrics(this, outgoing)
                } else {
                    Formatter.formatFileSize(this, state.bytes)
                }
            }
            TransferPhase.COMPLETE -> if (receiving) state.peerName else state.averageSpeed(this) ?: state.peerName
            else -> state.peerName
        }
        val open = Intent(this, MainActivity::class.java).setAction(ACTION_OPEN)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val builder = NotificationCompat.Builder(this, Notifications.CHANNEL_WIFI_TRANSFER)
            .setSmallIcon(if (receiving) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_upload)
            .setContentTitle(stringResource(title))
            .setContentText(message)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
        if (ongoing && state.phase == TransferPhase.TRANSFERRING) {
            val progress = progress(state)
            builder.setProgress(100, progress ?: 0, progress == null)
        }
        if (ongoing) {
            val stop = Intent(this, WifiTransferService::class.java).setAction(ACTION_CANCEL)
                .putExtra(EXTRA_SESSION, session)
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                stringResource(MR.strings.action_cancel),
                PendingIntent.getService(this, session.toInt(), stop, PendingIntent.FLAG_IMMUTABLE),
            )
        }
        return builder.build()
    }

    private fun show(manager: NotificationManagerCompat, id: Int, notification: Notification) {
        if (manager.areNotificationsEnabled()) runCatching { manager.notify(id, notification) }
    }

    companion object {
        internal const val ACTION_OPEN = "grimorio.transfer.OPEN"
        private const val ACTION_CANCEL = "grimorio.transfer.CANCEL"
        private const val EXTRA_SESSION = "grimorio.transfer.SESSION"

        internal fun start(context: Context, session: Long) {
            val intent = Intent(context, WifiTransferService::class.java).putExtra(EXTRA_SESSION, session)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}

internal fun WifiTransferState.progressPercent(offer: TransferOffer): Int? {
    if (offer.hasUnknownSize) return null
    val total = offer.knownBytes.takeIf { it > 0 } ?: return null
    return (100 * bytes.toDouble() / total).toInt().coerceIn(0, 100)
}

internal fun WifiTransferState.averageSpeed(context: Context): String? =
    bytesPerSecond.takeIf { it > 0 }?.let {
        context.stringResource(MR.strings.wifi_transfer_average_speed, it / 1_000_000)
    }

internal fun WifiTransferState.sendingMetrics(context: Context, offer: TransferOffer): String {
    val percent = progressPercent(offer)
    val megabytesPerSecond = bytesPerSecond / 1_000_000
    return if (percent != null) {
        context.stringResource(MR.strings.wifi_transfer_sending_percent_speed, percent, megabytesPerSecond)
    } else {
        context.stringResource(
            MR.strings.wifi_transfer_sending_bytes_speed,
            Formatter.formatFileSize(context, bytes),
            megabytesPerSecond,
        )
    }
}
