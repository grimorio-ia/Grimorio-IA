package eu.kanade.tachiyomi.ui.reader.bubble

import android.app.Application
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.IOException

class BubblePreparationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        0x425A,
        applicationContext.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setContentTitle(applicationContext.stringResource(MR.strings.reader_bubble_prepare_offline))
            setSmallIcon(android.R.drawable.stat_sys_download)
            setProgress(0, 0, true)
            setOngoing(true)
        }.build(),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
    )

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val graph = applicationContext.appGraph
        val chapter = graph.getChapter.await(inputData.getLong(CHAPTER, -1)) ?: return@withContext Result.failure()
        val manga = graph.getManga.await(chapter.mangaId) ?: return@withContext Result.failure()
        val enhanced = inputData.getBoolean(ENHANCED, false)
        val includeContours = inputData.getBoolean(CONTOURS, false)
        val backend = BubbleBackend.entries.firstOrNull { it.name == inputData.getString(BACKEND) }
            ?: return@withContext Result.failure()
        val source = graph.sourceManager.getOrStub(manga.source)
        workerLock.withLock {
            val readerChapter = ReaderChapter(chapter)
            val loader = DownloadPageLoader(
                readerChapter,
                manga,
                source,
                graph.downloadManager,
                graph.downloadProvider,
                enhancedOnly = enhanced,
            )
            val analyzer =
                BubbleZoomAnalyzer(applicationContext as Application, graph.readerPreferences, graph.networkHelper)
            try {
                setForegroundSafely()
                val pages = loader.getPages()
                val revision = checkNotNull(readerChapter.bubbleDownloadRevision)
                val store = BubbleOfflineStore(applicationContext)
                val existing = store.read(chapter.id, enhanced, revision)?.pages?.takeIf { it.size == pages.size }
                val prepared = existing ?: pages.map { page ->
                    ensureActive()
                    page.chapter = readerChapter
                    val loaded = analyzer.loadPage(page, null)
                    try {
                        PreparedBubblePage(
                            loaded.fingerprint,
                            analyzer.analyze(page, loaded, backend, cacheResult = false),
                        )
                    } finally {
                        loaded.bitmap.recycle()
                    }
                }
                ensureActive()
                if (existing == null) {
                    store.write(chapter.id, enhanced, revision, prepared)
                }
                if (includeContours && prepared.any { it.contours == null }) {
                    val withContours = pages.zip(prepared).map { (page, saved) ->
                        if (saved.contours != null) return@map saved
                        ensureActive()
                        page.chapter = readerChapter
                        val loaded = analyzer.loadPage(page, null)
                        try {
                            check(loaded.fingerprint == saved.fingerprint) { "The chapter changed during preparation" }
                            val contours = BubbleLayout.readingOrder(saved.regions, rightToLeft = false)
                                .mapNotNull { analyzer.prepareContour(loaded.bitmap, it, backend) }
                            saved.copy(contours = contours)
                        } finally {
                            loaded.bitmap.recycle()
                        }
                    }
                    ensureActive()
                    store.write(chapter.id, enhanced, revision, withContours)
                }
                Result.success()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logcat(LogPriority.WARN, error) { "Unable to prepare Bubble Zoom for chapter ${chapter.id}" }
                if (backend == BubbleBackend.COMPANION && error is IOException && runAttemptCount < 3) {
                    Result.retry()
                } else {
                    Result.failure()
                }
            } catch (error: LinkageError) {
                logcat(LogPriority.WARN, error) { "Unable to initialize Bubble Zoom runtime" }
                Result.failure()
            } finally {
                loader.recycle()
                analyzer.close()
            }
        }
    }

    internal companion object {
        private const val CHAPTER = "chapter"
        private const val ENHANCED = "enhanced"
        private const val BACKEND = "backend"
        private const val CONTOURS = "contours"
        private val workerLock = Mutex()

        private fun workName(chapterId: Long, enhanced: Boolean) = "bubble-$chapterId-$enhanced"

        fun info(context: Context, chapterId: Long, enhanced: Boolean) =
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(workName(chapterId, enhanced))

        fun enqueue(
            context: Context,
            chapterId: Long,
            enhanced: Boolean,
            backend: BubbleBackend,
            includeContours: Boolean = false,
        ) {
            val input = workDataOf(
                CHAPTER to chapterId,
                ENHANCED to enhanced,
                BACKEND to backend.name,
                CONTOURS to includeContours,
            )
            val request = OneTimeWorkRequestBuilder<BubblePreparationWorker>().setInputData(input).build()
            WorkManager.getInstance(
                context,
            ).enqueueUniqueWork(
                workName(chapterId, enhanced),
                if (includeContours) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
                request,
            )
        }
    }
}
