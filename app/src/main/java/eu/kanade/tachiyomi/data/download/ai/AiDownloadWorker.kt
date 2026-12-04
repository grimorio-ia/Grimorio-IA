package eu.kanade.tachiyomi.data.download.ai

import android.app.Application
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.util.concurrent.TimeUnit

class AiDownloadWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val graph = context.appGraph
    private val queue = graph.aiDownloadQueue

    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        Notifications.ID_AI_DOWNLOAD_PROGRESS,
        notification(queue.progress.value),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
    )

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val downloader = AiChapterDownloader(
            app = applicationContext as Application,
            queue = queue,
            getManga = graph.getManga,
            getChapter = graph.getChapter,
            provider = graph.downloadProvider,
            cache = graph.downloadCache,
            downloadManager = graph.downloadManager,
            sourceManager = graph.sourceManager,
            readerPreferences = graph.readerPreferences,
            readerUpscaler = graph.readerPageUpscaler,
            network = graph.networkHelper,
            chapterCache = graph.chapterCache,
        )
        if (queue.tasks.value.none { it.isRunnable }) {
            clean(downloader)
            return@withContext Result.success()
        }
        setForegroundSafely()
        coroutineScope {
            val notifications = launch {
                queue.progress.collect { progress ->
                    try {
                        NotificationManagerCompat.from(applicationContext)
                            .notify(Notifications.ID_AI_DOWNLOAD_PROGRESS, notification(progress))
                    } catch (_: SecurityException) {
                        // The queue screen still reports progress when notifications are disabled.
                    }
                }
            }
            try {
                val attempted = HashSet<String>()
                while (true) {
                    val task = queue.tasks.value.firstOrNull { it.isRunnable && it.id !in attempted } ?: break
                    attempted += task.id
                    execute(task, downloader)
                    clean(downloader)
                }
                if (queue.tasks.value.any { it.isRunnable }) Result.retry() else Result.success()
            } finally {
                notifications.cancelAndJoin()
                queue.progress.value = null
            }
        }
    }

    private suspend fun execute(task: AiDownloadTask, downloader: AiChapterDownloader) = coroutineScope {
        val work = async {
            try {
                val originalAvailable = downloader.download(task)
                queue.finish(task, AiTaskState.COMPLETE, originalAvailable = originalAvailable)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiConnectionLost) {
                queue.finish(task, AiTaskState.WAITING, e.message)
            } catch (e: Exception) {
                queue.finish(task, AiTaskState.FAILED, e.localizedMessage)
            }
        }
        val observer = launch {
            queue.tasks.first { tasks -> tasks.none { it == task } }
            work.cancel()
        }
        try {
            work.join()
        } finally {
            observer.cancelAndJoin()
            queue.progress.value = null
        }
    }

    private fun clean(downloader: AiChapterDownloader) {
        val retain = queue.tasks.value.filter { it.state != AiTaskState.COMPLETE }.map { it.id }.toSet()
        downloader.cleanWorkspace(retain)
    }

    private fun notification(progress: AiProgress?) = applicationContext.notificationBuilder(
        Notifications.CHANNEL_DOWNLOADER_PROGRESS,
    ) {
        setContentTitle(applicationContext.stringResource(MR.strings.ai_download_queue))
        setSmallIcon(android.R.drawable.stat_sys_download)
        setOnlyAlertOnce(true)
        val task = queue.tasks.value.firstOrNull { it.id == progress?.id }
        task?.let { setContentText(it.chapter) }
        if (progress != null) setProgress(progress.total, progress.done, progress.total == 0)
    }.build()

    private val AiDownloadTask.isRunnable: Boolean
        get() = state == AiTaskState.QUEUED || state == AiTaskState.WAITING

    companion object {
        private const val WORK_NAME = "AiChapterDownloader"

        internal fun schedule(context: Context) {
            val work = OneTimeWorkRequestBuilder<AiDownloadWorker>()
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15L, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, work)
        }
    }
}
