package com.socialdl.src.core.settings

import com.socialdl.src.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for the pure normalization and formatting helpers used by [SettingsRepositoryImpl]
 * and the Settings UI. They deliberately avoid DataStore: `:core:settings` has no Android
 * runtime, so only the Android-free helpers are exercised here.
 */
class SettingsRepositoryNormalizationTest {

    @Test
    fun `concurrent downloads clamps into the supported range`() {
        assertEquals(2, clampConcurrentDownloads(null))
        assertEquals(1, clampConcurrentDownloads(-5))
        assertEquals(1, clampConcurrentDownloads(0))
        assertEquals(1, clampConcurrentDownloads(1))
        assertEquals(10, clampConcurrentDownloads(10))
        assertEquals(10, clampConcurrentDownloads(99))
    }

    @Test
    fun `concurrent fragments clamps into the supported range`() {
        assertEquals(3, clampConcurrentFragments(null))
        assertEquals(1, clampConcurrentFragments(-2))
        assertEquals(1, clampConcurrentFragments(0))
        assertEquals(1, clampConcurrentFragments(1))
        assertEquals(10, clampConcurrentFragments(10))
        assertEquals(10, clampConcurrentFragments(42))
    }

    @Test
    fun `parseDisabledCookiePlatforms ignores invalid and unknown entries`() {
        assertEquals(emptySet<Platform>(), parseDisabledCookiePlatforms(null))
        assertEquals(emptySet<Platform>(), parseDisabledCookiePlatforms(emptySet()))
        assertEquals(
            setOf(Platform.YOUTUBE, Platform.THREADS),
            parseDisabledCookiePlatforms(setOf("YOUTUBE", "UNKNOWN", "NO_SUCH_PLATFORM", "THREADS"))
        )
    }

    @Test
    fun `formatFolderDisplayPath resolves default relative paths and SAF tree uris`() {
        assertEquals(
            "/storage/emulated/0/Download/SocialDL/audios",
            formatFolderDisplayPath(null, DEFAULT_AUDIO_FOLDER_RELATIVE)
        )
        assertEquals(
            "/storage/emulated/0/Download/SocialDL/videos",
            formatFolderDisplayPath("  ", DEFAULT_VIDEO_FOLDER_RELATIVE, "/storage/emulated/0/")
        )
        assertEquals(
            "/storage/emulated/0/Download/SocialDL/images",
            formatFolderDisplayPath(null, DEFAULT_IMAGE_FOLDER_RELATIVE)
        )
        assertEquals(
            "/storage/emulated/0/Music/CustomFolder",
            formatFolderDisplayPath(
                "content://com.android.externalstorage.documents/tree/primary%3AMusic%2FCustomFolder",
                DEFAULT_AUDIO_FOLDER_RELATIVE
            )
        )
        assertEquals(
            "/storage/emulated/0",
            formatFolderDisplayPath(
                "content://com.android.externalstorage.documents/tree/primary%3A",
                DEFAULT_VIDEO_FOLDER_RELATIVE
            )
        )
        assertEquals(
            "/sdcard/CustomVideos",
            formatFolderDisplayPath(" /sdcard/CustomVideos ", DEFAULT_VIDEO_FOLDER_RELATIVE)
        )
    }
}
