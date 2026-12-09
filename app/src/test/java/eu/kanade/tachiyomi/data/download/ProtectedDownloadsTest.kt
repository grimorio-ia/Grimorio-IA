package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.network.HttpException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.time.Instant

class ProtectedDownloadsTest {
    private val now = Instant.parse("2026-12-09T12:00:00Z").toEpochMilli()

    @Test
    fun `takes the full Retry-After interval or date`() {
        assertEquals(now + 900_000, protectedRetryAt("900", 1, now))
        assertEquals(now + 600_000, protectedRetryAt("Wed, 09 Dec 2026 12:10:00 GMT", 1, now))
        assertEquals(now + 1_000, protectedRetryAt("0", 1, now))
    }

    @Test
    fun `backs off if the source gives no usable time`() {
        assertEquals(now + 60_000, protectedRetryAt(null, 1, now))
        assertEquals(now + 120_000, protectedRetryAt("invalid", 2, now))
        assertEquals(now + 240_000, protectedRetryAt(null, 3, now))
        assertEquals(now + 480_000, protectedRetryAt(null, 4, now))
    }

    @Test
    fun `only an opted-in request translates the source rate limit`() = runBlocking {
        val error = HttpException(429)
        val disabled: ProtectedChapter? = null
        val unprotectedFailure = runCatching { disabled.sourceRequest { throw error } }.exceptionOrNull()
        assertSame(error, unprotectedFailure)

        val pause = DownloadSourceLimited(now + 1_000, manualResume = false)
        val enabled = ProtectedChapter(elapsedRealtime = { 0 }) {
            assertSame(error, it)
            pause
        }
        val protectedFailure = runCatching { enabled.sourceRequest { throw error } }.exceptionOrNull()
        assertSame(pause, protectedFailure)
    }
}
