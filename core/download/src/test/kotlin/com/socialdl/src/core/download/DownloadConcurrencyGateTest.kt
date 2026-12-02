package com.socialdl.src.core.download

import com.socialdl.src.core.settings.AppSettings
import com.socialdl.src.core.settings.InMemorySettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DownloadConcurrencyGateTest {

    @Test
    fun `never allows more concurrent downloads than the configured limit`() = runBlocking {
        val repo = InMemorySettingsRepository(AppSettings(maxConcurrentDownloads = 2))
        val gate = DownloadConcurrencyGate(repo)
        // Let the eager stateIn collector observe the configured limit.
        delay(50)

        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)

        val results = (1..6).map { index ->
            async(Dispatchers.Default) {
                gate.withDownloadPermit {
                    val now = active.incrementAndGet()
                    peak.accumulateAndGet(now, ::maxOf)
                    delay(40)
                    active.decrementAndGet()
                    index
                }
            }
        }.awaitAll()

        assertEquals(listOf(1, 2, 3, 4, 5, 6), results)
        assertTrue("peak concurrency (${peak.get()}) must not exceed 2", peak.get() in 1..2)
    }

    @Test
    fun `clamps zero or negative settings to at least one permit`() = runBlocking {
        val repo = InMemorySettingsRepository(AppSettings(maxConcurrentDownloads = 0))
        val gate = DownloadConcurrencyGate(repo)
        delay(50)

        val value = gate.withDownloadPermit { "ran" }
        assertEquals("ran", value)
    }
}
