package com.socialdl.src.core.download

import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.settings.AppSettings
import com.socialdl.src.core.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DownloadConcurrencyGateTest {

    @Test
    fun `never allows more concurrent downloads than the configured limit`() = runBlocking {
        val repo = FakeMaxDownloadsSettings(maxDownloads = 2)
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
        val repo = FakeMaxDownloadsSettings(maxDownloads = 0)
        val gate = DownloadConcurrencyGate(repo)
        delay(50)

        val value = gate.withDownloadPermit { "ran" }
        assertEquals("ran", value)
    }

    private class FakeMaxDownloadsSettings(maxDownloads: Int) : SettingsRepository {
        override val appSettings: Flow<AppSettings> = MutableStateFlow(AppSettings(maxConcurrentDownloads = maxDownloads))
        override val maxConcurrentDownloads: Flow<Int> = MutableStateFlow(maxDownloads)
        override val wifiOnlyDownloads: Flow<Boolean> = MutableStateFlow(false)
        override val forceH264Transcode: Flow<Boolean> = MutableStateFlow(false)
        override val startupPermissionsRequested: Flow<Boolean> = MutableStateFlow(true)
        override suspend fun setMaxConcurrentDownloads(max: Int) = Unit
        override suspend fun setWifiOnlyDownloads(wifiOnly: Boolean) = Unit
        override suspend fun setForceH264Transcode(force: Boolean) = Unit
        override suspend fun setStartupPermissionsRequested(requested: Boolean) = Unit
        override suspend fun setAudioFolderUri(uri: String?) = Unit
        override suspend fun setVideoFolderUri(uri: String?) = Unit
        override suspend fun setImageFolderUri(uri: String?) = Unit
        override suspend fun setCheckAvailableStorage(enabled: Boolean) = Unit
        override suspend fun setTrimFilenames(enabled: Boolean) = Unit
        override suspend fun setMaxConcurrentFragments(max: Int) = Unit
        override suspend fun setUseCookies(enabled: Boolean) = Unit
        override suspend fun setPlatformCookieEnabled(platform: Platform, enabled: Boolean) = Unit
    }
}
