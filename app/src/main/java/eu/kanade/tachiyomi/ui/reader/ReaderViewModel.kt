package eu.kanade.tachiyomi.ui.reader

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.IntRange
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.readerOrientation
import eu.kanade.domain.manga.model.readingMode
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.ChapterLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.upscale.ReaderPageUpscaler
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.util.chapter.filterDownloaded
import eu.kanade.tachiyomi.util.chapter.removeDuplicates
import eu.kanade.tachiyomi.util.editCover
import eu.kanade.tachiyomi.util.lang.byteSize
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import eu.kanade.tachiyomi.util.system.activeNetworkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.preference.toggle
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.isLocal
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Presenter used by the activity to perform background operations.
 */
@AssistedInject
class ReaderViewModel(
    @Assisted private val savedState: SavedStateHandle,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val context: Context,
    private val sourceManager: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val imageSaver: ImageSaver,
    val readerPreferences: ReaderPreferences,
    private val basePreferences: BasePreferences,
    private val downloadPreferences: DownloadPreferences,
    private val trackPreferences: TrackPreferences,
    private val trackChapter: TrackChapter,
    private val getManga: GetManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val getNextChapters: GetNextChapters,
    private val upsertHistory: UpsertHistory,
    private val updateChapter: UpdateChapter,
    private val setMangaViewerFlags: SetMangaViewerFlags,
    private val getIncognitoState: GetIncognitoState,
    private val libraryPreferences: LibraryPreferences,
    private val coverManager: LocalCoverManager,
    private val updateManga: UpdateManga,
    private val coverCache: CoverCache,
    private val chapterCache: ChapterCache,
    private val downloadCache: DownloadCache,
    private val readerPageUpscaler: ReaderPageUpscaler,
) : ViewModel() {

    @AssistedFactory
    @ViewModelAssistedFactoryKey(ReaderViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): ReaderViewModel {
            return create(extras.createSavedStateHandle())
        }

        fun create(@Assisted savedState: SavedStateHandle): ReaderViewModel
    }
    private val loadedLegacyUpscaleObserverJobs = mutableMapOf<String, Job>()

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    /**
     * Ids of the manga and chapter the reader was launched with, taken from the activity intent.
     */
    val mangaId = savedState.get<Long>("manga") ?: -1L
    private val initialChapterId = savedState.get<Long>("chapter") ?: -1L

    val hasValidArgs = mangaId != -1L && initialChapterId != -1L

    private val eventChannel = Channel<Event>()
    val eventFlow = eventChannel.receiveAsFlow()

    /**
     * The manga loaded in the reader. It can be null when instantiated for a short time.
     */
    val manga: Manga?
        get() = state.value.manga

    /**
     * The source of the manga loaded in the reader. Null until it has been resolved.
     */
    val source: Source?
        get() = state.value.source

    /**
     * The chapter id of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterId = savedState.get<Long>("chapter_id") ?: -1L
        set(value) {
            savedState["chapter_id"] = value
            field = value
        }

    /**
     * The visible page index of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterPageIndex = savedState.get<Int>("page_index") ?: -1
        set(value) {
            savedState["page_index"] = value
            field = value
        }

    private val progressTracker = ReaderProgressTracker(restoredFromState = chapterPageIndex >= 0)

    /**
     * The chapter loader for the loaded manga. It'll be null until [manga] is set.
     */
    private var loader: ChapterLoader? = null

    /**
     * The time the chapter was started reading
     */
    private var chapterReadStartTime: Instant? = null

    // Serializes the progress writes, which outlive the reader, so they are applied in order
    private val progressWrites = Mutex()

    // Set on Main, flushed from the chapter load too
    @Volatile
    private var pendingProgressChapter: ReaderChapter? = null
    private var pendingProgressSave: Job? = null

    private var chapterToDownload: Download? = null

    private var unfilteredChapterList: List<Chapter>? = null

    private suspend fun getUnfilteredChapterList(): List<Chapter> {
        return unfilteredChapterList
            ?: getChaptersByMangaId.await(manga!!.id, applyScanlatorFilter = false)
                .also { unfilteredChapterList = it }
    }

    /**
     * Chapter list for the active manga. Loaded by [init].
     */
    private lateinit var chapterList: List<ReaderChapter>

    private suspend fun loadChapterList(): List<ReaderChapter> {
        val manga = manga!!
        val chapters = getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true)
            .let { filtered ->
                if (filtered.any { it.id == chapterId }) {
                    filtered
                } else {
                    filtered + getUnfilteredChapterList().filter { it.id == chapterId }
                }
            }

        val selectedChapter = chapters.find { it.id == chapterId }
            ?: error("Requested chapter of id $chapterId not found in chapter list")

        val chaptersForReader = when {
            (readerPreferences.skipRead.get() || readerPreferences.skipFiltered.get()) -> {
                val filteredChapters = chapters.filterNot {
                    when {
                        readerPreferences.skipRead.get() && it.read -> true
                        readerPreferences.skipFiltered.get() -> {
                            (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_READ && !it.read) ||
                                (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_UNREAD && it.read) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_DOWNLOADED &&
                                        !downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_NOT_DOWNLOADED &&
                                        downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_BOOKMARKED && !it.bookmark) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_NOT_BOOKMARKED && it.bookmark)
                        }
                        else -> false
                    }
                }

                if (filteredChapters.any { it.id == chapterId }) {
                    filteredChapters
                } else {
                    filteredChapters + listOf(selectedChapter)
                }
            }
            else -> chapters
        }

        return chaptersForReader
            .sortedWith(getChapterSort(manga, sortDescending = false))
            .run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(selectedChapter)
                } else {
                    this
                }
            }
            .run {
                if (basePreferences.downloadedOnly.get()) {
                    filterDownloaded(manga, downloadCache)
                } else {
                    this
                }
            }
            .map(::ReaderChapter)
    }

    private var incognitoMode: Boolean = false
    private val downloadAheadAmount = downloadPreferences.autoDownloadWhileReading.get()

    init {
        // To save state
        state.map { it.viewerChapters?.currChapter }
            .distinctUntilChanged()
            .filterNotNull()
            .onEach { currentChapter ->
                if (chapterPageIndex >= 0) {
                    // Restore from SavedState
                    currentChapter.requestedPage = chapterPageIndex
                } else if (!currentChapter.chapter.read) {
                    currentChapter.requestedPage = currentChapter.chapter.lastPageRead
                }
                chapterId = currentChapter.chapter.id
            }
            .launchIn(viewModelScope)

        if (hasValidArgs) {
            viewModelScope.launch { init() }
        }
    }

    override fun onCleared() {
        loadedLegacyUpscaleObserverJobs.values.forEach(Job::cancel)
        loadedLegacyUpscaleObserverJobs.clear()
        readerPageUpscaler.cancelReaderWork()
        val currentChapters = state.value.viewerChapters
        if (currentChapters != null) {
            currentChapters.unref()
            chapterToDownload?.let {
                // viewModelScope is already cancelled here
                appScope.launch { downloadManager.addDownloadsToStartOfQueue(listOf(it)) }
            }
        }
        cleanupUpscaleCache(keepOnlyCurrent = true)
    }

    /**
     * Called when the user pressed the back button and is going to leave the reader. Used to
     * trigger deletion of the downloaded chapters.
     */
    fun onActivityFinish() {
        readerPageUpscaler.invalidateRemoteWorkScope()
        cleanupUpscaleCache(keepOnlyCurrent = true)
        deletePendingChapters()
    }

    /**
     * Initializes this presenter with the [mangaId] and [initialChapterId] the reader was launched
     * with. This method will fetch the manga from the database and initialize the initial chapter.
     * Failures are reported through [State.initError].
     */
    private suspend fun init() {
        withContext(Dispatchers.IO) {
            try {
                val manga = getManga.await(mangaId) ?: error("Requested manga of id $mangaId not found")
                val source = sourceManager.getOrStub(manga.source)
                incognitoMode = getIncognitoState.await(manga.source)
                mutableState.update { it.copy(manga = manga, source = source) }
                if (chapterId == -1L) chapterId = initialChapterId

                loader = ChapterLoader(
                    context,
                    downloadManager,
                    downloadProvider,
                    chapterCache,
                    appScope,
                    ::canLoadAhead,
                    manga,
                    source,
                    readerPreferences,
                )

                chapterList = loadChapterList()
                loadChapter(loader!!, chapterList.first { chapterId == it.chapter.id })
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                mutableState.update { it.copy(initError = e) }
            }
        }
    }

    /**
     * Loads the given [chapter] with this [loader] and updates the currently active chapters.
     * Callers must handle errors.
     */
    private suspend fun loadChapter(
        loader: ChapterLoader,
        chapter: ReaderChapter,
    ): ViewerChapters {
        val previousCurrentChapterId = state.value.viewerChapters?.currChapter?.chapter?.id
        loader.loadChapter(chapter)

        val chapterPos = chapterList.indexOf(chapter)
        val newChapters = ViewerChapters(
            chapter,
            chapterList.getOrNull(chapterPos - 1),
            chapterList.getOrNull(chapterPos + 1),
        )
        preloadNextChapterAfter(newChapters)

        withContext(Dispatchers.Main) {
            val toDownload = cancelQueuedDownloads(newChapters.currChapter)
            mutableState.update {
                // Add new references first to avoid unnecessary recycling
                newChapters.ref()
                it.viewerChapters?.unref()

                chapterToDownload = toDownload
                it.copy(
                    viewerChapters = newChapters,
                    bookmarked = newChapters.currChapter.chapter.bookmark,
                )
            }
        }
        if (previousCurrentChapterId != chapter.chapter.id) {
            readerPageUpscaler.invalidateRemoteWorkScope()
        }
        updateUpscaleRetention(previousCurrentChapterId, newChapters)
        scheduleUpscaleForChapter(newChapters.currChapter)
        syncLoadedLegacyUpscaleObservers(newChapters)
        return newChapters
    }

    /**
     * Called when the user changed to the given [chapter] when changing pages from the viewer.
     * It's used only to set this chapter as active.
     */
    private fun loadNewChapter(chapter: ReaderChapter) {
        val loader = loader ?: return

        viewModelScope.launch(Dispatchers.IO) {
            logcat { "Loading ${chapter.chapter.url}" }

            updateHistory()
            restartReadTimer()

            try {
                loadChapter(loader, chapter)
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    /**
     * Called when the user is going to load the prev/next chapter through the toolbar buttons.
     */
    private suspend fun loadAdjacent(chapter: ReaderChapter) {
        val loader = loader ?: return

        logcat { "Loading adjacent ${chapter.chapter.url}" }

        mutableState.update { it.copy(isLoadingAdjacentChapter = true) }
        try {
            withContext(Dispatchers.IO) {
                loadChapter(loader, chapter)
            }
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            logcat(LogPriority.ERROR, e)
        } finally {
            mutableState.update { it.copy(isLoadingAdjacentChapter = false) }
        }
    }

    private var nextChapterPreloadJob: Job? = null
    private var localAiReaderVisible = false
    private var localAiPrefetchJob: Job? = null
    private var localAiPrefetchBlock: LocalAiPrefetchBlock? = null

    /**
     * Preloads the next chapter of [chapters] once the current one has loaded, so it doesn't take bandwidth from the
     * pages being read. Skipped when loading ahead isn't allowed on this network.
     */
    private fun preloadNextChapterAfter(chapters: ViewerChapters) {
        val nextChapter = chapters.nextChapter ?: return
        nextChapterPreloadJob?.cancel()
        nextChapterPreloadJob = viewModelScope.launch(Dispatchers.IO) {
            if (!canLoadAhead()) return@launch
            val current = chapters.currChapter
            // Only online pages load in the background; other loaders load a page once it's shown
            if (current.pageLoader is HttpPageLoader) {
                current.pages.orEmpty().forEach { page ->
                    page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                }
            }
            preload(nextChapter)
        }
    }

    /**
     * Whether online chapters may load past the pages near the one being read.
     */
    private fun canLoadAhead(): Boolean =
        !readerPreferences.loadAheadOnlyOverWifi.get() || context.activeNetworkState().isWifi

    /**
     * Called when the viewers decide it's a good time to preload a [chapter] and improve the UX so
     * that the user doesn't have to wait too long to continue reading.
     */
    suspend fun preload(chapter: ReaderChapter) {
        if (chapter.state is ReaderChapter.State.Loaded || chapter.state == ReaderChapter.State.Loading) {
            return
        }

        if (chapter.pageLoader?.isLocal == false) {
            val manga = manga ?: return
            val dbChapter = chapter.chapter
            val source = state.value.source ?: return
            val isDownloaded = downloadManager.isChapterDownloadedOnDisk(
                dbChapter.name,
                dbChapter.scanlator,
                dbChapter.url,
                manga.title,
                source,
            )
            if (isDownloaded) {
                chapter.state = ReaderChapter.State.Wait
            }
        }

        if (chapter.state != ReaderChapter.State.Wait && chapter.state !is ReaderChapter.State.Error) {
            return
        }

        val loader = loader ?: return
        try {
            logcat { "Preloading ${chapter.chapter.url}" }
            loader.loadChapter(chapter)
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            return
        }
        scheduleUpscaleForLoadedCompanionChapter(chapter)
        syncLoadedLegacyUpscaleObservers(state.value.viewerChapters)
        eventChannel.trySend(Event.ReloadViewerChapters)
    }

    fun onViewerLoaded(viewer: Viewer?) {
        mutableState.update {
            it.copy(viewer = viewer)
        }
    }

    /**
     * Called every time a page changes on the reader. Used to mark the flag of chapters being
     * read, update tracking services, enqueue downloaded chapter deletion, and updating the active chapter if this
     * [page]'s chapter is different from the currently active.
     */
    fun onPageSelected(page: ReaderPage) {
        // InsertPage doesn't change page progress
        if (page is InsertPage) {
            return
        }

        val selectedChapter = page.chapter
        val pages = selectedChapter.pages ?: return

        // Save last page read and mark as read if needed
        updateChapterProgress(selectedChapter, page)

        if (selectedChapter != getCurrentChapter()) {
            logcat { "Setting ${selectedChapter.chapter.url} as active" }
            loadNewChapter(selectedChapter)
        }

        val inDownloadRange = page.number.toDouble() / pages.size > 0.25
        if (inDownloadRange) {
            downloadNextChapters()
        }

        scheduleUpscaleAroundPage(page)

        eventChannel.trySend(Event.PageChanged)
    }

    fun onWebtoonScrollStateChanged(isScrolling: Boolean) {
        if (isScrolling || !readerPreferences.upscalePagesX2.get()) {
            return
        }

        val currentChapter = state.value.viewerChapters?.currChapter ?: return
        val pages = currentChapter.pages ?: return
        if (pages.isEmpty()) {
            return
        }

        if (shouldQueueWholeChapterForRemote(currentChapter.chapter.id)) {
            currentChapter.pageLoader?.queuePages(pages)
            scheduleUpscaleForChapterFromStart(pages)
            return
        }

        val currentPageIndex = (state.value.currentPage - 1)
            .takeIf { it in pages.indices }
            ?: currentChapter.requestedPage.coerceIn(0, pages.lastIndex)
        // Keep background prefetch running during flings and only re-prioritize around the
        // current page once scrolling settles, so fast scrolls don't fully starve the AI cache.
        scheduleUpscaleForWholeChapter(pages, currentPageIndex)
    }

    fun onWebtoonVisiblePagesChanged(visiblePages: List<ReaderPage>) {
        if (!readerPreferences.upscalePagesX2.get() || visiblePages.isEmpty()) {
            return
        }

        val currentChapter = state.value.viewerChapters?.currChapter
        if (currentChapter != null && shouldQueueWholeChapterForRemote(currentChapter.chapter.id)) {
            val pages = currentChapter.pages ?: return
            if (pages.isEmpty()) {
                return
            }

            currentChapter.pageLoader?.queuePages(pages)
            scheduleUpscaleForChapterFromStart(pages)
            return
        }

        scheduleUpscaleForVisiblePages(visiblePages)
    }

    private fun downloadNextChapters() {
        if (downloadAheadAmount == 0) return
        val manga = manga ?: return

        // Only download ahead if current + next chapter is already downloaded too to avoid jank
        if (getCurrentChapter()?.pageLoader !is DownloadPageLoader) return
        val nextChapter = state.value.viewerChapters?.nextChapter?.chapter ?: return

        viewModelScope.launch(Dispatchers.IO) {
            val isNextChapterDownloaded = downloadManager.isChapterDownloaded(
                nextChapter.name,
                nextChapter.scanlator,
                nextChapter.url,
                manga.title,
                manga.source,
            )
            if (!isNextChapterDownloaded) return@launch

            val chaptersToDownload = getNextChapters.await(manga.id, nextChapter.id).run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(nextChapter)
                } else {
                    this
                }
            }.take(downloadAheadAmount)

            downloadManager.downloadChapters(
                manga,
                chaptersToDownload,
            )
        }
    }

    /**
     * Removes [currentChapter] from download queue
     * if setting is enabled and [currentChapter] is queued for download
     */
    private suspend fun cancelQueuedDownloads(currentChapter: ReaderChapter): Download? {
        return downloadManager.getQueuedDownloadOrNull(currentChapter.chapter.id)?.also {
            downloadManager.cancelQueuedDownloads(listOf(it))
        }
    }

    /**
     * Determines if deleting option is enabled and nth to last chapter actually exists.
     * If both conditions are satisfied enqueues chapter for delete
     * @param currentChapter current chapter, which is going to be marked as read.
     */
    private suspend fun deleteChapterIfNeeded(currentChapter: ReaderChapter) {
        val removeAfterReadSlots = downloadPreferences.removeAfterReadSlots.get()
        if (removeAfterReadSlots == -1) return

        // Determine which chapter should be deleted and enqueue
        val currentChapterPosition = chapterList.indexOf(currentChapter)
        val chapterToDelete = chapterList.getOrNull(currentChapterPosition - removeAfterReadSlots)

        // If chapter is completely read, no need to download it
        chapterToDownload = null

        if (chapterToDelete == null || !chapterToDelete.chapter.read) return

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        val duplicateChapters = if (markDuplicateAsRead) {
            getUnfilteredChapterList()
                .filter {
                    it.id != chapterToDelete.chapter.id &&
                        it.isRecognizedNumber &&
                        it.chapterNumber == chapterToDelete.chapter.chapterNumber
                }
                // The list is loaded once, before these were marked read along with chapterToDelete
                .map { it.copy(read = true) }
        } else {
            emptyList()
        }
        enqueueDeleteChapters(listOf(chapterToDelete.chapter) + duplicateChapters)
    }

    /**
     * Saves the chapter progress (last read page and whether it's read)
     * if incognito mode isn't on.
     *
     * Completing a chapter is saved right away. Other page changes are saved once the reader settles on a page, or
     * when [saveChapterProgress] is called, so flipping through pages doesn't write to the database on every page.
     */
    private fun updateChapterProgress(readerChapter: ReaderChapter, page: Page) {
        val pageIndex = page.index

        mutableState.update {
            it.copy(currentPage = pageIndex + 1)
        }
        readerChapter.requestedPage = pageIndex
        chapterPageIndex = pageIndex

        if (incognitoMode || page.status is Page.State.Error) return

        val read = readerChapter.chapter.read || readerChapter.pages?.lastIndex == pageIndex
        // A page change in another chapter would replace that chapter's pending save
        if (pendingProgressChapter != readerChapter) saveChapterProgress()
        readerChapter.update { it.copy(lastPageRead = pageIndex, read = read) }
        pendingProgressSave?.cancel()

        if (readerChapter.pages?.lastIndex == pageIndex) {
            pendingProgressChapter = null
            writeChapterProgress(readerChapter, onComplete = true)
        } else {
            pendingProgressChapter = readerChapter
            pendingProgressSave = viewModelScope.launch {
                delay(PROGRESS_SAVE_DELAY)
                saveChapterProgress()
            }
        }
    }

    /**
     * Writes the progress of the chapter whose page change hasn't been saved yet.
     */
    private fun saveChapterProgress() {
        val readerChapter = pendingProgressChapter ?: return
        pendingProgressChapter = null
        writeChapterProgress(readerChapter, onComplete = false)
    }

    /**
     * Writes the progress of [readerChapter] on the app scope, so it's saved even when the reader is closing.
     */
    private fun writeChapterProgress(readerChapter: ReaderChapter, onComplete: Boolean) {
        // Immediate and through the mutex, which is fair, so the writes land in the order they were made
        appScope.launch(Dispatchers.Main.immediate) {
            progressWrites.withLock {
                if (onComplete) updateChapterProgressOnComplete(readerChapter)

                val chapter = readerChapter.chapter
                updateChapter.await(
                    ChapterUpdate(chapter.id) {
                        // The open reader may have an older completion flag than the synchronized database.
                        read = true.takeIf { onComplete }
                        lastPageRead = chapter.lastPageRead
                        syncProgressPage = chapter.lastPageRead.toLong() + 1
                        syncTotalPages = readerChapter.pages?.size?.toLong()
                    },
                )
            }
        }
    }

    private suspend fun updateChapterProgressOnComplete(readerChapter: ReaderChapter) {
        updateTrackChapterRead(readerChapter)
        deleteChapterIfNeeded(readerChapter)

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        if (!markDuplicateAsRead) return

        val duplicateUnreadChapters = getUnfilteredChapterList()
            .mapNotNull { chapter ->
                if (
                    !chapter.read &&
                    chapter.isRecognizedNumber &&
                    chapter.chapterNumber == readerChapter.chapter.chapterNumber
                ) {
                    ChapterUpdate(chapter.id) { read = true }
                } else {
                    null
                }
            }
        updateChapter.awaitAll(duplicateUnreadChapters)
    }

    fun restartReadTimer() {
        chapterReadStartTime = Clock.System.now()
    }

    /**
     * Saves the chapter last read history on the app scope, so it's written even when the reader is closing.
     */
    fun saveHistory() {
        // Immediate so the read time is taken when the reader pauses
        appScope.launch(Dispatchers.Main.immediate) { updateHistory() }
    }

    /**
     * Saves the chapter last read history if incognito mode isn't on.
     */
    private suspend fun updateHistory() {
        saveChapterProgress()
        getCurrentChapter()?.let { readerChapter ->
            if (incognitoMode) return@let

            val chapterId = readerChapter.chapter.id
            val endTime = Clock.System.now()
            val sessionReadDuration = chapterReadStartTime?.let { (endTime - it).inWholeMilliseconds } ?: 0
            chapterReadStartTime = null

            upsertHistory.await(HistoryUpdate(chapterId, endTime, sessionReadDuration))
        }
    }

    /**
     * Called from the activity to load and set the next chapter as active.
     */
    suspend fun loadNextChapter() {
        val nextChapter = state.value.viewerChapters?.nextChapter ?: return
        loadAdjacent(nextChapter)
    }

    /**
     * Called from the activity to load and set the previous chapter as active.
     */
    suspend fun loadPreviousChapter() {
        val prevChapter = state.value.viewerChapters?.prevChapter ?: return
        loadAdjacent(prevChapter)
    }

    /**
     * Returns the currently active chapter.
     */
    private fun getCurrentChapter(): ReaderChapter? {
        return state.value.currentChapter
    }

    fun getSource() = state.value.source as? HttpSource

    fun getChapterUrl(): String? {
        val sChapter = getCurrentChapter()?.chapter?.toSChapter() ?: return null
        val source = getSource() ?: return null

        return try {
            source.getChapterUrl(sChapter)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            null
        }
    }

    /**
     * Bookmarks the currently active chapter.
     */
    fun toggleChapterBookmark() {
        val readerChapter = getCurrentChapter() ?: return
        val bookmarked = !readerChapter.chapter.bookmark
        readerChapter.update { it.copy(bookmark = bookmarked) }

        // On Main so quick toggles are saved in order
        viewModelScope.launch {
            updateChapter.await(
                ChapterUpdate(readerChapter.chapter.id) {
                    bookmark = bookmarked
                },
            )
        }

        mutableState.update {
            it.copy(
                bookmarked = bookmarked,
            )
        }
    }

    /**
     * Returns the viewer position used by this manga or the default one.
     */
    fun getMangaReadingMode(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultReadingMode.get()
        val readingMode = ReadingMode.fromPreference(manga?.readingMode?.toInt())
        return when {
            resolveDefault && readingMode == ReadingMode.DEFAULT -> default
            else -> manga?.readingMode?.toInt() ?: default
        }
    }

    private var readingModeJob: Job? = null

    /**
     * Updates the viewer position for the open manga.
     */
    fun setMangaReadingMode(readingMode: ReadingMode) {
        val manga = manga ?: return
        // Only the latest pick matters, and letting an older one finish last would restore its choice
        readingModeJob?.cancel()
        readingModeJob = viewModelScope.launch(Dispatchers.IO) {
            setMangaViewerFlags.awaitSetReadingMode(manga.id, readingMode.flagValue.toLong())
            val updatedManga = getManga.await(manga.id)
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.lastPageRead

                mutableState.update { it.copy(manga = updatedManga) }
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    /**
     * Returns the orientation type used by this manga or the default one.
     */
    fun getMangaOrientation(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultOrientationType.get()
        val orientation = ReaderOrientation.fromPreference(manga?.readerOrientation?.toInt())
        return when {
            resolveDefault && orientation == ReaderOrientation.DEFAULT -> default
            else -> manga?.readerOrientation?.toInt() ?: default
        }
    }

    private var orientationJob: Job? = null

    /**
     * Updates the orientation type for the open manga.
     */
    fun setMangaOrientationType(orientation: ReaderOrientation) {
        val manga = manga ?: return
        // Only the latest pick matters, and letting an older one finish last would restore its choice
        orientationJob?.cancel()
        orientationJob = viewModelScope.launch(Dispatchers.IO) {
            setMangaViewerFlags.awaitSetOrientation(manga.id, orientation.flagValue.toLong())
            val updatedManga = getManga.await(manga.id)
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.lastPageRead

                mutableState.update { it.copy(manga = updatedManga) }
                eventChannel.send(Event.SetOrientation(getMangaOrientation()))
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    fun toggleCropBorders(): Boolean {
        val isPagerType = ReadingMode.isPagerType(getMangaReadingMode())
        return if (isPagerType) {
            readerPreferences.cropBorders.toggle()
        } else {
            readerPreferences.cropBordersWebtoon.toggle()
        }
    }

    fun onUpscaleStateChanged(enabled: Boolean) {
        resetLocalAiPrefetch()
        readerPageUpscaler.cancelReaderWork()
        if (!enabled) {
            loadedLegacyUpscaleObserverJobs.values.forEach(Job::cancel)
            loadedLegacyUpscaleObserverJobs.clear()
            cleanupUpscaleCache(keepOnlyCurrent = true)
            return
        }

        state.value.viewerChapters?.let {
            updateUpscaleRetention(previousCurrentChapterId = null, viewerChapters = it)
            scheduleUpscaleForChapter(it.currChapter)
            syncLoadedLegacyUpscaleObservers(it)
        }
    }

    fun prepareCurrentPageForUpscaleReload() {
        val currentChapter = state.value.viewerChapters?.currChapter ?: return
        val pages = currentChapter.pages ?: return
        if (pages.isEmpty()) {
            return
        }

        val currentPageIndex = (state.value.currentPage - 1)
            .takeIf { it in pages.indices }
            ?: currentChapter.requestedPage.coerceIn(0, pages.lastIndex)

        readerPageUpscaler.requestBlockingReload(pages[currentPageIndex])
    }

    fun prepareCurrentChapterForUpscalePrefetch() {
        val currentChapter = state.value.viewerChapters?.currChapter ?: return
        scheduleUpscaleForChapter(currentChapter)
    }

    fun setLocalAiReaderVisible(visible: Boolean) {
        localAiReaderVisible = visible
        if (!visible) {
            resetLocalAiPrefetch()
        } else if (usesLocalAiPrefetch()) {
            scheduleLocalAiFromCurrentPosition()
        }
    }

    fun setLocalAiPrefetchMode(mode: ReaderPreferences.LocalAiPrefetchMode) {
        if (readerPreferences.localAiPrefetchMode.get() == mode) return
        readerPreferences.localAiPrefetchMode.set(mode)
        resetLocalAiPrefetch()
        scheduleLocalAiFromCurrentPosition()
    }

    private fun scheduleLocalAiFromCurrentPosition() {
        val reader = state.value
        reader.currentChapter?.let { chapter ->
            val index = (reader.currentPage - 1).takeIf { it >= 0 } ?: chapter.requestedPage
            scheduleLocalAiPrefetch(chapter, index)
        }
    }

    private fun resetLocalAiPrefetch() {
        localAiPrefetchJob?.cancel()
        localAiPrefetchJob = null
        localAiPrefetchBlock = null
    }

    private fun usesLocalAiPrefetch(): Boolean =
        readerPreferences.selectedAiBackendMode() == ReaderPreferences.AiBackendMode.GPU

    private fun scheduleLocalAiPrefetch(chapter: ReaderChapter, currentIndex: Int) {
        viewModelScope.launch {
            if (!localAiReaderVisible || chapter !== state.value.currentChapter || !usesLocalAiPrefetch() ||
                !readerPreferences.upscalePagesX2.get()
            ) {
                return@launch
            }
            val pages = chapter.pages.orEmpty()
            if (pages.isEmpty()) return@launch
            val chapterId = chapter.chapter.id ?: return@launch
            val mode = readerPreferences.localAiPrefetchMode.get()
            if (chapter.isAiEnhanced && mode != ReaderPreferences.LocalAiPrefetchMode.CONTINUOUS) {
                resetLocalAiPrefetch()
                return@launch
            }
            val position = currentIndex.coerceIn(pages.indices)
            val previous = localAiPrefetchBlock
            if (previous != null && previous.chapterId == chapterId && previous.mode == mode) {
                if (mode.blockSize == null || position in previous.anchor until previous.end ||
                    (position == previous.end && previous.end == pages.lastIndex)
                ) {
                    return@launch
                }
            }

            val end = mode.blockSize?.let { (position + it).coerceAtMost(pages.lastIndex) } ?: pages.lastIndex
            localAiPrefetchBlock = LocalAiPrefetchBlock(chapterId, mode, position, end)
            val previousJob = localAiPrefetchJob
            previousJob?.cancel()
            localAiPrefetchJob = viewModelScope.launch(Dispatchers.IO) {
                previousJob?.join()
                val first = if (mode.blockSize == null) position else position + 1
                for (index in first..end) {
                    readerPageUpscaler.prefetchLocalPage(pages[index])
                }
                if (mode == ReaderPreferences.LocalAiPrefetchMode.CONTINUOUS) {
                    prefetchFollowingChapters(chapter)
                }
            }
        }
    }

    private suspend fun prefetchFollowingChapters(current: ReaderChapter) {
        val pageLoader = loader ?: return
        val currentPosition = chapterList.indexOf(current)
        if (currentPosition < 0) return
        for (entry in chapterList.drop(currentPosition + 1)) {
            if (!canLoadAhead() || !usesLocalAiPrefetch() || !readerPreferences.upscalePagesX2.get()) break
            val chapter = ReaderChapter(entry.chapter)
            try {
                pageLoader.loadChapter(chapter)
                for (page in chapter.pages.orEmpty()) {
                    readerPageUpscaler.prefetchLocalPage(page)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Failed to prepare a chapter on the local GPU" }
            } finally {
                chapter.pageLoader?.recycle()
            }
        }
    }

    private data class LocalAiPrefetchBlock(
        val chapterId: Long,
        val mode: ReaderPreferences.LocalAiPrefetchMode,
        val anchor: Int,
        val end: Int,
    )

    private fun updateUpscaleRetention(
        previousCurrentChapterId: Long?,
        viewerChapters: ViewerChapters,
    ) {
        val mangaId = manga?.id ?: return
        val keepChapterIds = buildSet {
            viewerChapters.currChapter.chapter.id?.let(::add)
            previousCurrentChapterId?.let(::add)
            viewerChapters.nextChapter?.chapter?.id?.let(::add)
            if (usesLocalAiPrefetch() && readerPreferences.upscalePagesX2.get() &&
                readerPreferences.localAiPrefetchMode.get() == ReaderPreferences.LocalAiPrefetchMode.CONTINUOUS
            ) {
                val current = chapterList.indexOf(viewerChapters.currChapter)
                chapterList.drop(current + 1).mapNotNullTo(this) { it.chapter.id }
            }
        }
        readerPageUpscaler.retainChapters(mangaId, keepChapterIds)
    }

    private fun cleanupUpscaleCache(keepOnlyCurrent: Boolean) {
        val mangaId = manga?.id ?: return
        val currentChapterId = if (keepOnlyCurrent) {
            state.value.viewerChapters?.currChapter?.chapter?.id
        } else {
            null
        }
        readerPageUpscaler.clearTransientChapters(mangaId, currentChapterId)
    }

    private fun scheduleUpscaleForChapter(chapter: ReaderChapter) {
        val pages = chapter.pages ?: return
        if (pages.isEmpty() || !readerPreferences.upscalePagesX2.get()) {
            return
        }

        readerPageUpscaler.rememberChapterMetadata(
            pages = pages,
            mangaTitle = manga?.title,
        )

        if (shouldQueueWholeChapterForRemote(chapter)) {
            if (!readerPreferences.remoteAiDirectDownload.get()) {
                chapter.pageLoader?.queuePages(pages)
            }
            scheduleUpscaleForChapterFromStart(pages)
            return
        }

        val currentPageIndex = chapter.requestedPage.coerceIn(0, pages.lastIndex)
        scheduleUpscaleForWholeChapter(pages, currentPageIndex)
    }

    private fun scheduleUpscaleForChapterFromStart(pages: List<ReaderPage>) {
        if (pages.isEmpty() || !readerPreferences.upscalePagesX2.get()) {
            return
        }

        readerPageUpscaler.retainScheduledPrefetches(retainedLoadedLegacyUpscalePages(extraPages = pages))
        readerPageUpscaler.scheduleWholeChapterRemotePrefetch(
            pages = pages,
            mangaTitle = manga?.title,
        )
    }

    private fun shouldQueueWholeChapterForRemote(
        chapter: ReaderChapter,
        requireCurrentChapter: Boolean = false,
    ): Boolean {
        return shouldQueueWholeChapterForRemote(
            chapterId = chapter.chapter.id,
            requireCurrentChapter = requireCurrentChapter,
        )
    }

    private fun shouldQueueWholeChapterForRemote(
        chapterId: Long?,
        requireCurrentChapter: Boolean = false,
    ): Boolean {
        if (!readerPreferences.upscalePagesX2.get()) {
            return false
        }
        if (readerPreferences.selectedAiBackendMode() != ReaderPreferences.AiBackendMode.REMOTE) {
            return false
        }
        if (!readerPreferences.remoteAiBatchMode.get().shouldQueueWholeChapter) {
            return false
        }
        if (chapterId == null) {
            return false
        }
        return !requireCurrentChapter || chapterId == state.value.viewerChapters?.currChapter?.chapter?.id
    }

    private fun scheduleUpscaleForLoadedCompanionChapter(chapter: ReaderChapter) {
        val pages = chapter.pages ?: return
        if (pages.isEmpty() || !readerPreferences.upscalePagesX2.get()) {
            return
        }

        readerPageUpscaler.rememberChapterMetadata(
            pages = pages,
            mangaTitle = manga?.title,
        )

        if (shouldQueueWholeChapterForRemote(chapter, requireCurrentChapter = true)) {
            chapter.pageLoader?.queuePages(pages)
            scheduleUpscaleForChapterFromStart(pages)
            return
        }

        val currentPageIndex = chapter.requestedPage.coerceIn(0, pages.lastIndex)
        scheduleUpscaleForWholeChapter(pages, currentPageIndex)
    }

    private fun scheduleUpscaleAroundPage(page: ReaderPage) {
        if (!readerPreferences.upscalePagesX2.get()) {
            return
        }

        val pages = page.chapter.pages ?: return
        readerPageUpscaler.rememberChapterMetadata(
            pages = pages,
            mangaTitle = manga?.title,
        )
        if (shouldQueueWholeChapterForRemote(page.chapter.chapter.id)) {
            page.chapter.pageLoader?.queuePages(pages)
            scheduleUpscaleForChapterFromStart(pages)
            return
        }

        val currentIndex = page.index.coerceIn(0, pages.lastIndex)
        scheduleUpscaleForWholeChapter(pages, currentIndex)
    }

    private fun scheduleUpscaleForWholeChapter(
        pages: List<ReaderPage>,
        currentIndex: Int,
    ) {
        if (usesLocalAiPrefetch()) {
            pages.firstOrNull()?.chapter?.let { scheduleLocalAiPrefetch(it, currentIndex) }
            return
        }
        val prefetchPlan = buildWholeChapterUpscalePlan(pages, currentIndex)
        val retainedPages = retainedLoadedLegacyUpscalePages(
            extraPages = prefetchPlan.map(PrefetchRequest::page),
            anchorChapterId = prefetchPlan.firstOrNull()?.page?.chapter?.chapter?.id,
        )
        readerPageUpscaler.retainScheduledPrefetches(retainedPages)
        (
            prefetchPlan + loadedLegacyUpscalePages(
                anchorChapterId = prefetchPlan.firstOrNull()?.page?.chapter?.chapter?.id,
            ).map { page ->
                PrefetchRequest(page = page, lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE)
            }
            ).distinctBy(PrefetchRequest::page).forEachIndexed { priority, request ->
            readerPageUpscaler.schedulePrefetch(request.page, priority, request.lane)
        }
    }

    private fun scheduleUpscaleForVisiblePages(visiblePages: List<ReaderPage>) {
        if (usesLocalAiPrefetch()) {
            val chapter = state.value.currentChapter ?: return
            visiblePages.firstOrNull { it.chapter === chapter }?.let { page ->
                scheduleLocalAiPrefetch(chapter, page.index)
            }
            return
        }
        visiblePages
            .groupBy { it.chapter.chapter.id ?: Long.MIN_VALUE }
            .values
            .forEach { group ->
                val chapterPages = group.firstOrNull()?.chapter?.pages ?: group
                readerPageUpscaler.rememberChapterMetadata(
                    pages = chapterPages,
                    mangaTitle = manga?.title,
                )
            }
        val prefetchPlan = buildVisibleFirstUpscalePlan(visiblePages)
        if (prefetchPlan.isEmpty()) {
            return
        }

        val retainedPages = retainedLoadedLegacyUpscalePages(
            extraPages = prefetchPlan.map(PrefetchRequest::page),
            anchorChapterId = prefetchPlan.firstOrNull()?.page?.chapter?.chapter?.id,
        )
        readerPageUpscaler.retainScheduledPrefetches(retainedPages)
        (
            prefetchPlan + loadedLegacyUpscalePages(
                anchorChapterId = prefetchPlan.firstOrNull()?.page?.chapter?.chapter?.id,
            ).map { page ->
                PrefetchRequest(page = page, lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE)
            }
            ).distinctBy(PrefetchRequest::page).forEachIndexed { priority, request ->
            readerPageUpscaler.schedulePrefetch(request.page, priority, request.lane)
        }
    }

    private fun syncLoadedLegacyUpscaleObservers(viewerChapters: ViewerChapters?) {
        val activePages = loadedLegacyUpscalePages(anchorChapterId = null, viewerChapters = viewerChapters)
        val activeKeys = activePages.mapTo(mutableSetOf(), ::loadedLegacyObserverKey)

        loadedLegacyUpscaleObserverJobs.entries.removeIf { (key, job) ->
            if (key in activeKeys) {
                return@removeIf false
            }
            job.cancel()
            true
        }

        activePages.forEach { page ->
            val key = loadedLegacyObserverKey(page)
            if (loadedLegacyUpscaleObserverJobs.containsKey(key)) {
                return@forEach
            }

            if (page.status == Page.State.Ready) {
                onLoadedLegacyPageReady(page)
            }

            loadedLegacyUpscaleObserverJobs[key] = page.statusFlow
                .map { status -> status == Page.State.Ready }
                .distinctUntilChanged()
                .onEach { isReady ->
                    if (isReady) {
                        onLoadedLegacyPageReady(page)
                    }
                }
                .launchIn(viewModelScope)
        }
    }

    private fun onLoadedLegacyPageReady(page: ReaderPage) {
        if (usesLocalAiPrefetch() || !readerPreferences.upscalePagesX2.get()) {
            return
        }

        val pages = page.chapter.pages ?: return
        readerPageUpscaler.rememberChapterMetadata(
            pages = pages,
            mangaTitle = manga?.title,
        )

        if (shouldQueueWholeChapterForRemote(page.chapter.chapter.id, requireCurrentChapter = true)) {
            page.chapter.pageLoader?.queuePages(pages)
            scheduleUpscaleForChapterFromStart(pages)
            return
        }

        readerPageUpscaler.retainScheduledPrefetches(retainedLoadedLegacyUpscalePages(extraPages = listOf(page)))
        readerPageUpscaler.schedulePrefetch(
            page = page,
            priority = page.index,
            lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE,
        )
    }

    private fun retainedLoadedLegacyUpscalePages(
        extraPages: Collection<ReaderPage> = emptyList(),
        anchorChapterId: Long? = null,
    ): List<ReaderPage> {
        return (extraPages + loadedLegacyUpscalePages(anchorChapterId = anchorChapterId)).distinct()
    }

    private fun loadedLegacyUpscalePages(
        anchorChapterId: Long?,
        viewerChapters: ViewerChapters? = state.value.viewerChapters,
    ): List<ReaderPage> {
        val chapters = viewerChapters ?: return emptyList()
        return buildList {
            chapters.currChapter
                .takeIf { it.chapter.id != anchorChapterId }
                ?.pages
                ?.takeIf { it.isNotEmpty() }
                ?.let(::addAll)
            chapters.nextChapter
                ?.takeIf { it.chapter.id != anchorChapterId }
                ?.pages
                ?.takeIf { it.isNotEmpty() }
                ?.let(::addAll)
        }
    }

    private fun loadedLegacyObserverKey(page: ReaderPage): String {
        val chapterId = page.chapter.chapter.id ?: Long.MIN_VALUE
        return "$chapterId:${page.index}"
    }

    private fun buildVisibleFirstUpscalePlan(visiblePages: List<ReaderPage>): List<PrefetchRequest> {
        val visiblePagesByChapter = linkedMapOf<ReaderChapter, MutableList<ReaderPage>>()
        visiblePages.forEach { page ->
            visiblePagesByChapter.getOrPut(page.chapter) { mutableListOf() }.add(page)
        }

        return buildList {
            visiblePagesByChapter.values.forEach { chapterVisiblePages ->
                val chapterPages = chapterVisiblePages.firstOrNull()?.chapter?.pages ?: return@forEach
                val orderedVisiblePages = chapterVisiblePages.sortedBy { it.index }
                orderedVisiblePages.forEach { page ->
                    add(PrefetchRequest(page = page, lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE))
                }

                val firstVisibleIndex = orderedVisiblePages.first().index.coerceIn(0, chapterPages.lastIndex)
                val lastVisibleIndex = orderedVisiblePages.last().index.coerceIn(0, chapterPages.lastIndex)
                val hasUncachedBeforeVisible = (0 until firstVisibleIndex).any { index ->
                    !readerPageUpscaler.hasCachedPage(chapterPages[index])
                }
                val hasUncachedAfterVisible = ((lastVisibleIndex + 1)..chapterPages.lastIndex).any { index ->
                    !readerPageUpscaler.hasCachedPage(chapterPages[index])
                }
                val shouldUseBidirectionalBootstrap =
                    orderedVisiblePages.any { !readerPageUpscaler.hasCachedPage(it) } &&
                        chapterPages.none(readerPageUpscaler::hasCachedPage) &&
                        firstVisibleIndex > 0 &&
                        lastVisibleIndex < chapterPages.lastIndex &&
                        hasUncachedBeforeVisible &&
                        hasUncachedAfterVisible

                if (shouldUseBidirectionalBootstrap) {
                    var distance = 1
                    while (firstVisibleIndex - distance >= 0 || lastVisibleIndex + distance <= chapterPages.lastIndex) {
                        val nextIndex = lastVisibleIndex + distance
                        if (nextIndex <= chapterPages.lastIndex) {
                            add(
                                PrefetchRequest(
                                    page = chapterPages[nextIndex],
                                    lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE,
                                ),
                            )
                        }

                        val previousIndex = firstVisibleIndex - distance
                        if (previousIndex >= 0) {
                            add(
                                PrefetchRequest(
                                    page = chapterPages[previousIndex],
                                    lane = ReaderPageUpscaler.REMOTE_SECONDARY_LANE,
                                ),
                            )
                        }
                        distance++
                    }
                    return@forEach
                }

                for (nextIndex in (lastVisibleIndex + 1)..chapterPages.lastIndex) {
                    add(
                        PrefetchRequest(
                            page = chapterPages[nextIndex],
                            lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE,
                        ),
                    )
                }
                for (previousIndex in (firstVisibleIndex - 1) downTo 0) {
                    add(
                        PrefetchRequest(
                            page = chapterPages[previousIndex],
                            lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE,
                        ),
                    )
                }
            }
        }.distinctBy(PrefetchRequest::page)
    }

    private fun buildWholeChapterUpscalePlan(
        pages: List<ReaderPage>,
        currentIndex: Int,
    ): List<PrefetchRequest> {
        if (pages.isEmpty()) {
            return emptyList()
        }

        val anchorIndex = currentIndex.coerceIn(0, pages.lastIndex)
        val hasUncachedBeforeAnchor = (0 until anchorIndex).any { index ->
            !readerPageUpscaler.hasCachedPage(pages[index])
        }
        val hasUncachedAfterAnchor = ((anchorIndex + 1)..pages.lastIndex).any { index ->
            !readerPageUpscaler.hasCachedPage(pages[index])
        }
        val shouldUseBidirectionalBootstrap =
            pages.none(readerPageUpscaler::hasCachedPage) &&
                anchorIndex > 0 &&
                anchorIndex < pages.lastIndex &&
                hasUncachedBeforeAnchor &&
                hasUncachedAfterAnchor

        return buildList {
            add(PrefetchRequest(page = pages[anchorIndex], lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE))

            if (shouldUseBidirectionalBootstrap) {
                var distance = 1
                while (anchorIndex - distance >= 0 || anchorIndex + distance <= pages.lastIndex) {
                    val previousIndex = anchorIndex - distance
                    if (previousIndex >= 0 && !readerPageUpscaler.hasCachedPage(pages[previousIndex])) {
                        add(
                            PrefetchRequest(
                                page = pages[previousIndex],
                                lane = ReaderPageUpscaler.REMOTE_SECONDARY_LANE,
                            ),
                        )
                    }

                    val nextIndex = anchorIndex + distance
                    if (nextIndex <= pages.lastIndex && !readerPageUpscaler.hasCachedPage(pages[nextIndex])) {
                        add(
                            PrefetchRequest(
                                page = pages[nextIndex],
                                lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE,
                            ),
                        )
                    }

                    distance++
                }
                return@buildList
            }

            for (nextIndex in (anchorIndex + 1)..pages.lastIndex) {
                if (!readerPageUpscaler.hasCachedPage(pages[nextIndex])) {
                    add(
                        PrefetchRequest(
                            page = pages[nextIndex],
                            lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE,
                        ),
                    )
                }
            }
            for (previousIndex in (anchorIndex - 1) downTo 0) {
                if (!readerPageUpscaler.hasCachedPage(pages[previousIndex])) {
                    add(
                        PrefetchRequest(
                            page = pages[previousIndex],
                            lane = ReaderPageUpscaler.REMOTE_PRIMARY_LANE,
                        ),
                    )
                }
            }
        }.distinctBy(PrefetchRequest::page)
    }

    private data class PrefetchRequest(
        val page: ReaderPage,
        val lane: Int,
    )

    /**
     * Generate a filename for the given [manga] and [page]
     */
    private fun generateFilename(
        manga: Manga,
        page: ReaderPage,
    ): String {
        val chapter = page.chapter.chapter
        val filenameSuffix = " - ${page.number}"
        return DiskUtil.buildValidFilename(
            "${manga.title} - ${chapter.name}",
            DiskUtil.MAX_FILE_NAME_BYTES - filenameSuffix.byteSize(),
        ) + filenameSuffix
    }

    fun showMenus(visible: Boolean) {
        mutableState.update { it.copy(menuVisible = visible) }
    }

    fun showLoadingDialog() {
        mutableState.update { it.copy(dialog = Dialog.Loading) }
    }

    fun openReadingModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.ReadingModeSelect) }
    }

    fun openOrientationModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.OrientationModeSelect) }
    }

    fun openPageDialog(page: ReaderPage) {
        mutableState.update { it.copy(dialog = Dialog.PageActions(page)) }
    }

    fun openSettingsDialog() {
        mutableState.update { it.copy(dialog = Dialog.Settings) }
    }

    fun closeDialog() {
        mutableState.update { it.copy(dialog = null) }
    }

    fun setBrightnessOverlayValue(value: Int) {
        mutableState.update { it.copy(brightnessOverlayValue = value) }
    }

    /**
     * Saves the image of the selected page on the pictures directory and notifies the UI of the result.
     * There's also a notification to allow sharing the image somewhere else or deleting it.
     */
    fun saveImage() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.Ready) return
        val manga = manga ?: return

        val notifier = SaveImageNotifier(context)
        notifier.onClear()

        val filename = generateFilename(manga, page)

        // Pictures directory.
        val relativePath = if (readerPreferences.folderPerManga.get()) {
            DiskUtil.buildValidFilename(
                manga.title,
            )
        } else {
            ""
        }

        // The save and its notification outlive the reader, the result event doesn't
        viewModelScope.launch {
            val result = appScope.async {
                try {
                    page.prepareStream?.invoke()
                    val uri = imageSaver.save(
                        image = Image.Page(
                            inputStream = page.stream!!,
                            name = filename,
                            location = Location.Pictures.create(relativePath),
                        ),
                    )
                    withContext(Dispatchers.Main) { notifier.onComplete(uri) }
                    SaveImageResult.Success(uri)
                } catch (e: Throwable) {
                    notifier.onError(e.message)
                    SaveImageResult.Error(e)
                }
            }.await()
            eventChannel.send(Event.SavedImage(result))
        }
    }

    /**
     * Shares the image of the selected page and notifies the UI with the path of the file to share.
     * The image must be first copied to the internal partition because there are many possible
     * formats it can come from, like a zipped chapter, in which case it's not possible to directly
     * get a path to the file and it has to be decompressed somewhere first. Only the last shared
     * image will be kept so it won't be taking lots of internal disk space.
     */
    fun shareImage(copyToClipboard: Boolean) {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.Ready) return
        val manga = manga ?: return

        val destDir = context.cacheImageDir

        val filename = generateFilename(manga, page)

        viewModelScope.launch(Dispatchers.IO) {
            try {
                destDir.deleteRecursively()
                page.prepareStream?.invoke()
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = page.stream!!,
                        name = filename,
                        location = Location.Cache,
                    ),
                )
                eventChannel.send(if (copyToClipboard) Event.CopyImage(uri) else Event.ShareImage(uri, page))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    /**
     * Sets the image of the selected page as cover and notifies the UI of the result.
     */
    fun setAsCover() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.Ready) return
        val manga = manga ?: return
        viewModelScope.launch {
            val result = appScope.async {
                try {
                    manga.editCover(coverManager, page.openStream(), updateManga, coverCache)
                    if (manga.isLocal() || manga.favorite) {
                        SetAsCoverResult.Success
                    } else {
                        SetAsCoverResult.AddToLibraryFirst
                    }
                } catch (e: Exception) {
                    SetAsCoverResult.Error
                }
            }.await()
            eventChannel.send(Event.SetCoverResult(result))
        }
    }

    enum class SetAsCoverResult {
        Success,
        AddToLibraryFirst,
        Error,
    }

    sealed interface SaveImageResult {
        class Success(val uri: Uri) : SaveImageResult
        class Error(val error: Throwable) : SaveImageResult
    }

    /**
     * Starts the service that updates the last chapter read in sync services. This operation
     * will run in a background thread and errors are ignored.
     */
    private fun updateTrackChapterRead(readerChapter: ReaderChapter) {
        if (incognitoMode) return
        if (!trackPreferences.autoUpdateTrack.get()) return

        val manga = manga ?: return

        // Reading the last page and leaving right away is common, so it outlives the reader
        appScope.launch {
            trackChapter.await(context, manga.id, readerChapter.chapter.chapterNumber)
        }
    }

    /**
     * Enqueues these [chapters] to be deleted when [deletePendingChapters] is called. The download
     * manager handles persisting them across process deaths.
     */
    private suspend fun enqueueDeleteChapters(chapters: List<Chapter>) {
        val manga = manga ?: return
        downloadManager.enqueueChaptersToDelete(chapters, manga)
    }

    /**
     * Deletes all the pending chapters. This operation will run in a background thread and errors
     * are ignored.
     */
    private fun deletePendingChapters() {
        appScope.launch {
            // Progress writes started before leaving may still enqueue the chapter just finished
            progressWrites.withLock {}
            downloadManager.deletePendingChapters()
        }
    }

    @Immutable
    data class State(
        val manga: Manga? = null,
        val source: Source? = null,
        val initError: Throwable? = null,
        val viewerChapters: ViewerChapters? = null,
        val bookmarked: Boolean = false,
        val isLoadingAdjacentChapter: Boolean = false,
        val currentPage: Int = -1,

        /**
         * Viewer used to display the pages (pager, webtoon, ...).
         */
        val viewer: Viewer? = null,
        val dialog: Dialog? = null,
        val menuVisible: Boolean = false,
        @IntRange(from = -100, to = 100) val brightnessOverlayValue: Int = 0,
    ) {
        val currentChapter: ReaderChapter?
            get() = viewerChapters?.currChapter

        val totalPages: Int
            get() = currentChapter?.pages?.size ?: -1
    }

    sealed interface Dialog {
        data object Loading : Dialog
        data object Settings : Dialog
        data object ReadingModeSelect : Dialog
        data object OrientationModeSelect : Dialog
        data class PageActions(val page: ReaderPage) : Dialog
    }

    sealed interface Event {
        data object ReloadViewerChapters : Event
        data object PageChanged : Event
        data class SetOrientation(val orientation: Int) : Event
        data class SetCoverResult(val result: SetAsCoverResult) : Event

        data class SavedImage(val result: SaveImageResult) : Event
        data class ShareImage(val uri: Uri, val page: ReaderPage) : Event
        data class CopyImage(val uri: Uri) : Event
    }

    private companion object {
    }
}

private val PROGRESS_SAVE_DELAY = 2.seconds
