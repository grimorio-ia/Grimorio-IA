package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.notificationBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

internal class DownloadSourceLimited(val retryAt: Long, val manualResume: Boolean) : Exception("HTTP 429")

@Inject
@SingleIn(AppScope::class)
class ProtectedDownloads(private val context: Context) {
    private val storage = context.getSharedPreferences("protected_download_sources", Context.MODE_PRIVATE)
    private val sources = ConcurrentHashMap<Long, Source>()
    private val mutableDeadlines = MutableStateFlow(
        storage.all.mapNotNull { (key, value) ->
            val id = key.toLongOrNull() ?: return@mapNotNull null
            val deadline = value as? Long ?: return@mapNotNull null
            if (deadline > System.currentTimeMillis()) id to deadline else null
        }.toMap(),
    )
    internal val deadlines = mutableDeadlines.asStateFlow()

    internal suspend fun <T> chapter(source: HttpSource, download: suspend (ProtectedChapter) -> T): T {
        val lane = sources.getOrPut(source.id, ::Source)
        return lane.lock.withLock {
            val now = System.currentTimeMillis()
            val deadline = storage.getLong(source.id.toString(), 0L)
            if (deadline > now) throw DownloadSourceLimited(deadline, manualResume = false)
            delay((lane.nextChapterAt - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            val chapter = ProtectedChapter { error -> limit(source, error) }
            try {
                val result = download(chapter)
                if (chapter.requested) {
                    storage.edit {
                        remove(source.id.toString())
                        remove("attempts:" + source.id)
                    }
                    mutableDeadlines.update { it - source.id }
                }
                result
            } finally {
                if (chapter.requested) lane.nextChapterAt = SystemClock.elapsedRealtime() + CHAPTER_GAP_MS
            }
        }
    }

    private fun limit(source: HttpSource, error: HttpException): DownloadSourceLimited {
        val now = System.currentTimeMillis()
        val attemptsKey = "attempts:" + source.id
        val attempt = storage.getInt(attemptsKey, 0) + 1
        val deadline = protectedRetryAt(error.retryAfter, attempt, now)
        val manualResume = attempt >= MAX_ATTEMPTS
        storage.edit {
            putLong(source.id.toString(), deadline)
            putInt(attemptsKey, if (manualResume) 0 else attempt)
        }
        mutableDeadlines.update { it + (source.id to deadline) }
        val notification = context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setSmallIcon(android.R.drawable.stat_sys_download)
            setContentTitle(context.stringResource(MR.strings.download_protection_limited, source.name))
            setContentText(
                context.stringResource(
                    if (manualResume) MR.strings.download_protection_manual else MR.strings.download_protection_waiting,
                ),
            )
            setOnlyAlertOnce(true)
            setAutoCancel(true)
            setContentIntent(NotificationHandler.openDownloadManagerPendingActivity(context))
            if (!manualResume) {
                setWhen(deadline)
                setUsesChronometer(true)
                setChronometerCountDown(true)
                setTimeoutAfter(deadline - now)
            }
        }.build()
        runCatching {
            NotificationManagerCompat.from(context).notify(
                "protected-" + source.id,
                Notifications.ID_DOWNLOAD_PROTECTION,
                notification,
            )
        }
        return DownloadSourceLimited(deadline, manualResume)
    }

    private class Source {
        val lock = Mutex()
        var nextChapterAt = 0L
    }

    private companion object {
        const val CHAPTER_GAP_MS = 2_000L
        const val MAX_ATTEMPTS = 4
    }
}

internal class ProtectedChapter(
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val onLimit: (HttpException) -> DownloadSourceLimited,
) {
    var requested = false
        private set
    private var nextRequestAt = 0L

    suspend fun <T> request(fetch: suspend () -> T): T {
        delay((nextRequestAt - elapsedRealtime()).coerceAtLeast(0))
        requested = true
        try {
            return fetch()
        } catch (e: Exception) {
            val limit = generateSequence<Throwable>(e) { it.cause }.take(8).filterIsInstance<HttpException>()
                .firstOrNull { it.code == 429 } ?: throw e
            throw onLimit(limit)
        } finally {
            nextRequestAt = elapsedRealtime() + 500
        }
    }
}

internal suspend fun <T> ProtectedChapter?.sourceRequest(fetch: suspend () -> T): T =
    if (this == null) fetch() else request(fetch)

internal fun protectedRetryAt(retryAfter: String?, attempt: Int, now: Long): Long {
    val value = retryAfter?.trim().orEmpty()
    val seconds = value.toLongOrNull()?.takeIf { it >= 0 }
    val minimum = now + 1_000
    if (seconds != null) {
        val delay = seconds.coerceAtMost((Long.MAX_VALUE - now) / 1_000) * 1_000
        return (now + delay).coerceAtLeast(minimum)
    }
    val date = runCatching {
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull()
    return date?.coerceAtLeast(minimum) ?: (now + (60_000L shl (attempt - 1).coerceIn(0, 3)))
}
