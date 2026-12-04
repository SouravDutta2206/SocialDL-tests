package com.socialdl.src.core.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.model.LibraryChannel
import com.socialdl.src.core.model.LibrarySourceConfig
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.model.PythonLibraryId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsRepositoryImplTest {

    private lateinit var repository: SettingsRepositoryImpl

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        repository = SettingsRepositoryImpl(context)
    }

    @Test
    fun `emits expected default settings before any writes`() = runTest {
        val defaults = repository.appSettings.first()

        assertNull(defaults.audioFolderUri)
        assertNull(defaults.videoFolderUri)
        assertNull(defaults.imageFolderUri)
        assertTrue(defaults.checkAvailableStorage)
        assertFalse(defaults.trimFilenames)
        assertFalse(defaults.wifiOnlyDownloads)
        assertEquals(DEFAULT_MAX_CONCURRENT_FRAGMENTS, defaults.maxConcurrentFragments)
        assertEquals(DEFAULT_MAX_CONCURRENT_DOWNLOADS, defaults.maxConcurrentDownloads)
        assertFalse(defaults.forceH264Transcode)
        assertFalse(defaults.saveQuickSharedMedia)
        assertTrue(defaults.useCookies)
        assertTrue(defaults.disabledCookiePlatforms.isEmpty())
        assertFalse(repository.startupPermissionsRequested.first())
    }

    @Test
    fun `persists toggles, clamped limits, optional folder uris, and per-platform cookie gates`() = runTest {
        repository.setCheckAvailableStorage(false)
        repository.setTrimFilenames(true)
        repository.setWifiOnlyDownloads(true)
        repository.setForceH264Transcode(true)
        repository.setSaveQuickSharedMedia(true)
        repository.setStartupPermissionsRequested(true)
        repository.setMaxConcurrentDownloads(99)
        repository.setMaxConcurrentFragments(0)
        repository.setAudioFolderUri("  content://audio/tree  ")
        repository.setVideoFolderUri("content://video/tree")
        repository.setImageFolderUri("content://image/tree")
        repository.setUseCookies(false)
        repository.setPlatformCookieEnabled(Platform.INSTAGRAM, false)
        repository.setPlatformCookieEnabled(Platform.UNKNOWN, false)

        val updated = repository.appSettings.first()
        assertFalse(updated.checkAvailableStorage)
        assertTrue(updated.trimFilenames)
        assertTrue(updated.wifiOnlyDownloads)
        assertTrue(updated.forceH264Transcode)
        assertTrue(updated.saveQuickSharedMedia)
        assertTrue(repository.startupPermissionsRequested.first())
        assertEquals(MAX_CONCURRENT_DOWNLOADS, updated.maxConcurrentDownloads)
        assertEquals(MIN_CONCURRENT_FRAGMENTS, updated.maxConcurrentFragments)
        assertEquals("content://audio/tree", updated.audioFolderUri)
        assertEquals("content://video/tree", updated.videoFolderUri)
        assertEquals("content://image/tree", updated.imageFolderUri)
        assertFalse(updated.useCookies)
        assertEquals(setOf(Platform.INSTAGRAM), updated.disabledCookiePlatforms)

        // Blank folder URI clears the preference; re-enabling platform removes it from disabled set.
        repository.setAudioFolderUri("   ")
        repository.setVideoFolderUri(null)
        repository.setPlatformCookieEnabled(Platform.INSTAGRAM, true)

        val cleared = repository.appSettings.first()
        assertNull(cleared.audioFolderUri)
        assertNull(cleared.videoFolderUri)
        assertTrue(cleared.disabledCookiePlatforms.isEmpty())
    }

    @Test
    fun `persists app update and per-library source settings with sanitization`() = runTest {
        val defaults = repository.appSettings.first()
        assertTrue(defaults.checkAppUpdatesOnLaunch)
        assertEquals(LibraryChannel.NIGHTLY, defaults.sourceConfigFor(PythonLibraryId.YT_DLP).channel)
        assertEquals(LibraryChannel.STABLE, defaults.sourceConfigFor(PythonLibraryId.GALLERY_DL).channel)
        assertTrue(defaults.anyLibraryAutoUpdateEnabled)

        repository.setCheckAppUpdatesOnLaunch(false)
        repository.setLastAppUpdateCheckAt(123_456L)
        repository.setLastLibraryAutoUpdateCheckAt(654_321L)
        repository.updateLibrarySource(PythonLibraryId.GALLERY_DL) {
            LibrarySourceConfig(
                channel = LibraryChannel.CUSTOM,
                customRepoUrl = "  https://codeberg.org/alice/gallery-dl  ",
                customRef = "  dev  ",
                autoUpdateEnabled = false,
            )
        }
        repository.updateLibrarySource(PythonLibraryId.YT_DLP) { it.copy(lastCheckedAt = 999_000L) }

        val updated = repository.appSettings.first()
        assertFalse(updated.checkAppUpdatesOnLaunch)
        assertEquals(123_456L, updated.lastAppUpdateCheckAt)
        assertEquals(654_321L, updated.lastLibraryAutoUpdateCheckAt)

        val gdl = updated.sourceConfigFor(PythonLibraryId.GALLERY_DL)
        assertEquals(LibraryChannel.CUSTOM, gdl.channel)
        assertEquals("https://codeberg.org/alice/gallery-dl", gdl.customRepoUrl)
        assertEquals("dev", gdl.customRef)
        assertFalse(gdl.autoUpdateEnabled)
        assertEquals(999_000L, updated.sourceConfigFor(PythonLibraryId.YT_DLP).lastCheckedAt)
    }
}
