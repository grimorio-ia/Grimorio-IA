package eu.kanade.tachiyomi.data.historysync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.source.service.SourceManager
import kotlin.time.Instant

class HistorySyncLocalStoreTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    private val database = DatabaseBindings.providesDatabase(driver)
    private val sourceReady = MutableStateFlow(true)
    private val sourceManager = mockk<SourceManager>().also { manager ->
        coEvery { manager.get(any<Long>()) } returns null
        coEvery { manager.getAll() } coAnswers {
            sourceReady.first { it }
            emptyList()
        }
    }
    private val store = HistorySyncLocalStore(database, sourceManager)
    private val remoteDevice = "ffffffff-ffff-4fff-8fff-ffffffffffff"

    private suspend fun prepare(read: Boolean = false, page: Long = 0, date: Long = 0) {
        Database.Schema.create(driver).await()
        driver.execute(
            null,
            """
            INSERT INTO manga(id,source_id,remote_url,remote_title,remote_status,remote_update_strategy,remote_memo,
                user_favorite_at,user_notes,user_reader_flags,user_chapter_flags,state_initialized,state_chapter_fetch_interval)
            VALUES(1,123,'/manga/1','Example',0,0,'{}',0,'',0,0,1,0)
            """.trimIndent(),
            0,
        ).await()
        driver.execute(
            null,
            """
            INSERT INTO chapter(id,manga_id,remote_url,remote_name,user_read,user_bookmark,user_last_page_read,
                remote_chapter_number,remote_order,state_date_fetch,remote_date_upload,remote_memo)
            VALUES(1,1,'/chapter/1','Chapter 1',${if (read) 1 else 0},0,$page,1,0,0,0,'{}')
            """.trimIndent(),
            0,
        ).await()
        database.historyQueries.upsert(readAt = Instant.fromEpochMilliseconds(date), chapterId = 1, readDuration = 1234)
        store.initialize()
        store.selectAccount("fixture-account")
    }

    private fun remote(
        read: Boolean = true,
        page: Long = 8,
        history: Long? = 2000,
        time: Long = 2000,
        identity: HistorySyncIdentity = HistorySyncIdentity("local:android:123", "/manga/1", "/chapter/1"),
    ): HistorySyncDocument {
        val record = HistorySyncRecord(
            identity.recordId(),
            identity,
            progress = HistorySyncProgress(page, 10, time, remoteDevice),
            completion = HistorySyncCompletion(read, time, remoteDevice),
            history = HistorySyncHistory(history, time, remoteDevice),
        )
        return HistorySyncDocument(HistorySyncProtocol.FORMAT, 1, remoteDevice, listOf(record))
    }

    private suspend fun addAliasChapter(read: Boolean = false, page: Int = 0): HistorySyncIdentity {
        val host = "https://reader.example"
        val source = mockk<HttpSource>()
        every { source.baseUrl } returns host
        every { source.getMangaUrl(any()) } answers { host + firstArg<SManga>().url }
        every { source.getChapterUrl(any()) } answers { host + firstArg<SChapter>().url }
        coEvery { sourceManager.get(any<Long>()) } returns source

        driver.execute(
            null,
            """
            INSERT INTO manga(id,source_id,remote_url,remote_title,remote_status,remote_update_strategy,remote_memo,
                user_notes,user_reader_flags,user_chapter_flags,state_initialized,state_chapter_fetch_interval)
            VALUES(2,124,'/manga/1','Alias from a second extension',0,0,'{}','',0,0,1,0)
            """.trimIndent(),
            0,
        ).await()
        driver.execute(
            null,
            """
            INSERT INTO chapter(id,manga_id,remote_url,remote_name,user_read,user_bookmark,user_last_page_read,
                remote_chapter_number,remote_order,state_date_fetch,remote_date_upload,remote_memo)
            VALUES(2,2,'/chapter/1','Alias',${if (read) 1 else 0},0,$page,1,0,0,0,'{}')
            """.trimIndent(),
            0,
        ).await()
        return HistorySyncIdentity("reader.example", "/manga/1", "/chapter/1")
    }

    @AfterEach
    fun close() {
        driver.close()
    }

    @Test
    fun `native action and durable outbox commit or roll back together`() = runBlocking {
        prepare()
        val repository = ChapterRepositoryImpl(database)
        try {
            database.transaction {
                repository.update(
                    ChapterUpdate(1) {
                        read = true
                        lastPageRead = 3
                        syncProgressPage = 4
                        syncTotalPages = 10
                    },
                )
                error("rollback fixture")
            }
        } catch (_: IllegalStateException) {
        }
        assertFalse(database.chapterQueries.getChapterById(1).awaitAsOne().user_read)
        assertEquals(0L, database.historySyncQueries.getPendingCount().awaitAsOne())
        repository.update(
            ChapterUpdate(1) {
                read = true
                lastPageRead = 3
                syncProgressPage = 4
                syncTotalPages = 10
            },
        )
        val pending = database.historySyncQueries.getPending().awaitAsList().single()
        assertEquals(4L, pending.progress_page)
        assertEquals(true, pending.completion_read)
        assertTrue(pending.event_clock > 0)
    }

    @Test
    fun `remote apply preserves reading duration and emits no outbox echo`() = runBlocking {
        prepare()
        store.reconcile(listOf(remote()), apply = true)
        val chapter = database.chapterQueries.getChapterById(1).awaitAsOne()
        assertTrue(chapter.user_read)
        assertEquals(7, chapter.user_last_page_read)
        assertEquals(1234L, database.historyQueries.getReadDuration().awaitAsOne())
        assertEquals(0L, database.historySyncQueries.getPendingCount().awaitAsOne())
        assertEquals(
            2000L,
            database.historyQueries.getHistoryByMangaId(1).awaitAsList().single().read_at?.toEpochMilliseconds(),
        )
        // A stale reader's ordinary page write never carries cached false.
        ChapterRepositoryImpl(
            database,
        ).update(
            ChapterUpdate(1) {
                lastPageRead = 2
                syncProgressPage = 3
                syncTotalPages = 10
            },
        )
        assertEquals(null, database.historySyncQueries.getPending().awaitAsList().single().completion_read)
        val merged = store.reconcile().document.records.single()
        assertTrue(merged.completion.read)
        assertEquals(3L, merged.progress.page)
    }

    @Test
    fun `untouched first binding cannot override cloud read at seed one`() = runBlocking {
        prepare()
        val result = store.reconcile(listOf(remote(time = 1, history = null)), apply = true)
        assertTrue(database.chapterQueries.getChapterById(1).awaitAsOne().user_read)
        assertTrue(result.document.records.single().completion.read)
    }

    @Test
    fun `explicit unread survives restart and history deletion does not change read duration`() = runBlocking {
        prepare(read = true, page = 5, date = 1000)
        store.reconcile()
        ChapterRepositoryImpl(database).update(
            ChapterUpdate(1) {
                read = false
                lastPageRead = 0
                syncProgressPage = 0
            },
        )
        HistoryRepositoryImpl(database).resetHistoryByMangaId(1)
        val second = HistorySyncLocalStore(database, sourceManager)
        second.initialize()
        val result = second.reconcile(listOf(remote(time = 1500)), apply = true).document.records.single()
        assertFalse(result.completion.read)
        assertEquals(0L, result.progress.page)
        assertEquals(null, result.history.lastReadAt)
        assertEquals(1234L, database.historyQueries.getReadDuration().awaitAsOne())
        assertEquals(0L, database.historySyncQueries.getPendingCount().awaitAsOne())
        assertEquals(result, second.reconcile().document.records.single())
    }

    @Test
    fun `corrupt incoming batch preserves native values and unprocessed outbox`() = runBlocking {
        prepare()
        ChapterRepositoryImpl(database).update(
            ChapterUpdate(1) {
                lastPageRead = 1
                syncProgressPage = 2
            },
        )
        val broken = remote().copy(version = 2)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { store.reconcile(listOf(remote(), broken), apply = true) }
        }
        assertFalse(database.chapterQueries.getChapterById(1).awaitAsOne().user_read)
        assertEquals(1, database.chapterQueries.getChapterById(1).awaitAsOne().user_last_page_read)
        assertEquals(1L, database.historySyncQueries.getPendingCount().awaitAsOne())
    }

    @Test
    fun `ambiguous native matches are retained without applying to either chapter`() = runBlocking {
        prepare()
        val identity = addAliasChapter()
        val result = store.reconcile(listOf(remote(identity = identity)), apply = true)
        assertEquals(1, result.unmatched)
        assertEquals(0, result.applied)
        assertFalse(database.chapterQueries.getChapterById(1).awaitAsOne().user_read)
        assertFalse(database.chapterQueries.getChapterById(2).awaitAsOne().user_read)
        assertEquals(1, result.document.records.size)
    }

    @Test
    fun `history reading event observes remote clock without duplicating duration`() = runBlocking {
        prepare()
        val future = System.currentTimeMillis() + 100_000
        store.reconcile(listOf(remote(time = future)), apply = true)
        HistoryRepositoryImpl(database).upsertHistory(HistoryUpdate(1, Instant.fromEpochMilliseconds(3000), 22))
        val pending = database.historySyncQueries.getPending().awaitAsList().single()
        assertTrue(pending.event_clock > future)
        assertEquals(1256L, database.historyQueries.getReadDuration().awaitAsOne())
        val result = store.reconcile().document.records.single()
        assertEquals(3000L, result.history.lastReadAt)
        assertEquals(future, result.completion.modifiedAt)
    }

    @Test
    fun `live history refreshes preserve duration until native pause accounts the session once`() = runBlocking {
        prepare()
        val repository = HistoryRepositoryImpl(database)
        repeat(3) { index ->
            repository.upsertHistory(HistoryUpdate(1, Instant.fromEpochMilliseconds(2000L + index), 0))
        }
        assertEquals(1234L, database.historyQueries.getReadDuration().awaitAsOne())
        assertEquals(2002L, store.reconcile().document.records.single().history.lastReadAt)
        repository.upsertHistory(HistoryUpdate(1, Instant.fromEpochMilliseconds(3000), 22))
        assertEquals(1256L, database.historyQueries.getReadDuration().awaitAsOne())
        assertEquals(3000L, store.reconcile().document.records.single().history.lastReadAt)
    }

    @Test
    fun `duplicate native identities retain actions until a single chapter can own them`() = runBlocking {
        prepare(read = true, page = 4, date = 1000)
        addAliasChapter(read = true, page = 4)
        ChapterRepositoryImpl(database).update(
            ChapterUpdate(1) {
                read = false
                lastPageRead = 0
                syncProgressPage = 0
            },
        )
        val pending = database.historySyncQueries.getPending().awaitAsList().single()
        assertTrue(store.reconcile().document.records.isEmpty())
        assertEquals(listOf(pending), database.historySyncQueries.getPending().awaitAsList())
        driver.execute(null, "DELETE FROM chapter WHERE id = 2", 0).await()
        val restored = store.reconcile().document.records.single()
        assertFalse(restored.completion.read)
        assertEquals(0L, restored.progress.page)
        assertEquals(pending.event_clock, restored.completion.modifiedAt)
        assertEquals(0L, database.historySyncQueries.getPendingCount().awaitAsOne())
    }

    @Test
    fun `account switch retains old pending actions without exporting its unmatched cloud records`() = runBlocking {
        prepare()
        val foreignIdentity = HistorySyncIdentity("other-site", "/other-manga", "/other-chapter")
        val foreignRecord = remote().records.single().copy(id = foreignIdentity.recordId(), identity = foreignIdentity)
        val first = store.reconcile(listOf(remote().copy(records = listOf(foreignRecord)))).document
        ChapterRepositoryImpl(database).update(
            ChapterUpdate(1) {
                lastPageRead = 2
                syncProgressPage = 3
            },
        )
        assertEquals(1L, database.historySyncQueries.getPendingCount().awaitAsOne())
        store.selectAccount("second-account")
        assertEquals(0L, database.historySyncQueries.getPendingCount().awaitAsOne())
        val second = store.reconcile().document
        assertNotEquals(first.deviceId, second.deviceId)
        assertTrue(second.records.none { it.id == foreignRecord.id })
        store.selectAccount("fixture-account")
        assertEquals(1L, database.historySyncQueries.getPendingCount().awaitAsOne())
        val restored = store.reconcile().document
        assertEquals(first.deviceId, restored.deviceId)
        assertTrue(restored.records.any { it.id == foreignRecord.id })
    }

    @Test
    fun `never configured sync does not accumulate an outbox while local reading still seeds later`() = runBlocking {
        prepare()
        store.selectAccount("")
        val repository = ChapterRepositoryImpl(database)
        repeat(20) {
            repository.update(
                ChapterUpdate(1) {
                    lastPageRead = it
                    syncProgressPage = it + 1L
                },
            )
        }
        assertEquals(0L, database.historySyncQueries.getPendingCount().awaitAsOne())
        store.selectAccount("first-account")
        assertEquals(20L, store.reconcile().document.records.single().progress.page)
    }

    @Test
    fun `account aliases can merge different enrollments from the same installation`() = runBlocking {
        prepare(page = 1, date = 1000)
        val first = store.reconcile().document
        ChapterRepositoryImpl(database).update(
            ChapterUpdate(1) {
                lastPageRead = 4
                syncProgressPage = 5
            },
        )
        val pending = database.historySyncQueries.getPending().awaitAsList().single()
        store.selectAccount("same-folder-alias")
        val second = store.reconcile().document
        assertNotEquals(first.deviceId, second.deviceId)
        assertNotEquals(first.records.single().progress.deviceId, second.records.single().progress.deviceId)
        assertEquals(1000L, first.records.single().progress.modifiedAt)
        assertEquals(1000L, second.records.single().progress.modifiedAt)
        val combined = store.reconcile(listOf(first), apply = true).document
        assertEquals(HistorySyncProtocol.merge(second.deviceId, first, second), combined.copy(librarySnapshot = null))
        assertEquals(combined.deviceId, combined.librarySnapshot?.deviceId)
        assertEquals(second.librarySnapshot, combined.librarySnapshot)
        store.selectAccount("fixture-account")
        assertEquals(listOf(pending), database.historySyncQueries.getPending().awaitAsList())
    }

    @Test
    fun `GroupLe capture exports clean identities and metadata from native credential URLs`() = runBlocking {
        prepareGroupLe()
        val record = store.reconcile().document.records.single()
        assertEquals(HistorySyncIdentity("a.zazaza.me", "/title", "/title/vol1/2"), record.identity)
        assertEquals("https://a.zazaza.me/title/vol1/2", record.metadata.chapterUrl)
        assertFalse(
            HistorySyncProtocol.encode(store.reconcile().document).toString(Charsets.UTF_8).contains("fixture_token"),
        )
    }

    @Test
    fun `source metadata enriches existing exact identities without rereading or restamping`() = runBlocking {
        prepareGroupLe()
        val initial = store.reconcile().document.records.single()
        val missingLabels = initial.copy(metadata = HistorySyncMetadata())
        database.historySyncQueries.putRecord(initial.id, HistorySyncProtocol.json.encodeToString(missingLabels))
        val clock = database.historySyncQueries.getMeta().awaitAsOne().logical_clock
        val result = store.reconcile().document.records.single()
        assertEquals(initial, result)
        assertEquals("https://a.zazaza.me/title", result.metadata.mangaUrl)
        assertEquals("https://a.zazaza.me/title/vol1/2", result.metadata.chapterUrl)
        assertEquals(clock, database.historySyncQueries.getMeta().awaitAsOne().logical_clock)
        assertEquals(0L, database.historySyncQueries.getPendingCount().awaitAsOne())
        assertEquals(
            500L,
            database.historyQueries.getHistoryByMangaId(1).awaitAsList().single().read_at?.toEpochMilliseconds(),
        )
        assertEquals(1234L, database.historyQueries.getReadDuration().awaitAsOne())
    }

    @Test
    fun `journal migration removes old IDs atomically while pending reset and history deletion win`() = runBlocking {
        prepareGroupLe()
        val legacy = groupLeRemote()
        val old = legacy.records.single()
        database.historySyncQueries.putRecord(old.id, HistorySyncProtocol.json.encodeToString(old))
        database.historySyncQueries.observeClock(2000)
        store.selectAccount("other-account")
        database.historySyncQueries.putRecord(old.id, HistorySyncProtocol.json.encodeToString(old))
        store.selectAccount("fixture-account")
        ChapterRepositoryImpl(database).update(
            ChapterUpdate(1) {
                read = false
                lastPageRead = 0
                syncProgressPage = 0
            },
        )
        HistoryRepositoryImpl(database).resetHistoryByMangaId(1)
        val pending = database.historySyncQueries.getPending().awaitAsList()
        val result = store.reconcile(listOf(legacy), apply = true)
        val record = result.document.records.single()
        assertNotEquals(old.id, record.id)
        assertEquals(0L, record.progress.page)
        assertFalse(record.completion.read)
        assertEquals(null, record.history.lastReadAt)
        assertEquals(pending.maxOf { it.event_clock }, record.history.modifiedAt)
        assertEquals(1, result.applied)
        assertEquals(0, result.unmatched)
        assertEquals(listOf(record.id), database.historySyncQueries.getRecords().awaitAsList().map { it.id })
        assertEquals(0L, database.historySyncQueries.getPendingCount().awaitAsOne())
        assertEquals(1234L, database.historyQueries.getReadDuration().awaitAsOne())
        assertFalse(HistorySyncProtocol.encode(result.document).toString(Charsets.UTF_8).contains("fixture_token"))
        store.selectAccount("other-account")
        assertEquals(listOf(old.id), database.historySyncQueries.getRecords().awaitAsList().map { it.id })
    }

    @Test
    fun `invalid legacy credential migration preserves journal pending actions and native state`() = runBlocking {
        prepareGroupLe()
        val old = groupLeRemote("d=fixture_token&d=ambiguous").records.single()
        database.historySyncQueries.putRecord(old.id, HistorySyncProtocol.json.encodeToString(old))
        ChapterRepositoryImpl(database).update(
            ChapterUpdate(1) {
                read = false
                lastPageRead = 0
                syncProgressPage = 0
            },
        )
        val pending = database.historySyncQueries.getPending().awaitAsList()
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.reconcile(apply = true) } }
        assertEquals(listOf(old.id), database.historySyncQueries.getRecords().awaitAsList().map { it.id })
        assertEquals(pending, database.historySyncQueries.getPending().awaitAsList())
        assertFalse(database.chapterQueries.getChapterById(1).awaitAsOne().user_read)
        assertEquals(0, database.chapterQueries.getChapterById(1).awaitAsOne().user_last_page_read)
    }

    private suspend fun prepareGroupLe() {
        prepare(read = true, page = 6, date = 500)
        driver.execute(null, "UPDATE manga SET remote_url = '/title' WHERE id = 1", 0).await()
        driver.execute(
            null,
            "UPDATE chapter SET remote_url = '/title/vol1/2?d=fixture_token&mtr=true' WHERE id = 1",
            0,
        ).await()
        val source = mockk<HttpSource>()
        every { source.baseUrl } returns "https://a.zazaza.me"
        every { source.getMangaUrl(any()) } returns "https://a.zazaza.me/title"
        every { source.getChapterUrl(any()) } returns "https://a.zazaza.me/title/vol1/2?d=fixture_token&mtr=true"
        coEvery { sourceManager.get(123) } returns source
    }

    private fun groupLeRemote(query: String = "d=fixture_token&mtr=true"): HistorySyncDocument {
        val identity = HistorySyncIdentity("a.zazaza.me", "/title", "/title/vol1/2?$query")
        val record = HistorySyncRecord(
            identity.recordId(),
            identity,
            HistorySyncMetadata(
                "Example",
                "Chapter 1",
                "https://a.zazaza.me/title",
                "https://a.zazaza.me${identity.chapter}",
            ),
            HistorySyncProgress(8, 10, 2000, remoteDevice),
            HistorySyncCompletion(true, 2000, remoteDevice),
            HistorySyncHistory(2000, 2000, remoteDevice),
        )
        return HistorySyncDocument(HistorySyncProtocol.FORMAT, 1, remoteDevice, listOf(record))
    }

    @Test
    fun `exhausted remote clock retains the next local action instead of losing an LWW tie`() = runBlocking {
        prepare()
        store.reconcile(listOf(remote(time = HistorySyncProtocol.MAX_TIME)), apply = true)
        ChapterRepositoryImpl(database).update(
            ChapterUpdate(1) {
                lastPageRead = 1
                syncProgressPage = 2
                syncTotalPages = 10
            },
        )
        assertEquals(1, database.chapterQueries.getChapterById(1).awaitAsOne().user_last_page_read)
        val pending = database.historySyncQueries.getPending().awaitAsList().single()
        assertEquals(HistorySyncProtocol.MAX_TIME + 1, pending.event_clock)
        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { store.reconcile() }
        }
        assertTrue(error.message.orEmpty().contains("clock is exhausted"))
        assertEquals(listOf(pending), database.historySyncQueries.getPending().awaitAsList())
    }

    @Test
    fun `source startup preserves pending actions and allows native writes before identity resolution`() = runBlocking {
        prepare()
        sourceReady.value = false
        val repository = ChapterRepositoryImpl(database)
        repository.update(
            ChapterUpdate(1) {
                lastPageRead = 1
                syncProgressPage = 2
            },
        )
        val attempt = async(start = CoroutineStart.UNDISPATCHED) { store.reconcile() }
        assertFalse(attempt.isCompleted)
        assertEquals(1L, database.historySyncQueries.getPendingCount().awaitAsOne())
        assertTrue(database.historySyncQueries.getRecords().awaitAsList().isEmpty())
        // A native write can still commit while source initialization is pending.
        repository.update(
            ChapterUpdate(1) {
                lastPageRead = 2
                syncProgressPage = 3
            },
        )
        assertEquals(2L, database.historySyncQueries.getPendingCount().awaitAsOne())
        sourceReady.value = true
        assertEquals(3L, attempt.await().document.records.single().progress.page)
        assertEquals(0L, database.historySyncQueries.getPendingCount().awaitAsOne())
    }

    @Test
    fun `finishing an already read chapter beats an earlier unseen cloud unread intent`() = runBlocking {
        prepare(read = true, page = 3, date = 1000)
        store.reconcile()
        ChapterRepositoryImpl(database).update(
            ChapterUpdate(1) {
                read = true
                lastPageRead = 9
                syncProgressPage = 10
                syncTotalPages = 10
            },
        )
        val pending = database.historySyncQueries.getPending().awaitAsList().single()
        assertEquals(true, pending.completion_read)
        val result = store.reconcile(listOf(remote(read = false, page = 2, history = 1500, time = 1500)), apply = true)
        assertTrue(result.document.records.single().completion.read)
        assertEquals(pending.event_clock, result.document.records.single().completion.modifiedAt)
        assertEquals(10L, result.document.records.single().progress.page)
        assertTrue(database.chapterQueries.getChapterById(1).awaitAsOne().user_read)
    }
}
