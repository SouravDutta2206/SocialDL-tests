package com.socialdl.src.core.download

import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.MediaFormat
import com.socialdl.src.core.model.MediaItem
import com.socialdl.src.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Pre-download free-space estimate. The checker takes its available-bytes
 * provider as a constructor seam, so these are plain JVM tests with no Android
 * framework or Robolectric runtime.
 */
class StorageSpaceCheckerTest {

    @Test
    fun `a muxed video estimates its paired audio on top of the video size`() {
        val checker = StorageSpaceChecker { Long.MAX_VALUE }

        assertEquals(
            "video 1000 + its paired audio 500 (never the 400-byte fallback)",
            1500L,
            checker.estimatedDownloadBytes(item, muxedVideoFormat),
        )
    }

    @Test
    fun `a batch is summed and rejected as a whole`() {
        val checker = StorageSpaceChecker { 1500L }
        val items = listOf(
            item to muxedVideoFormat, // 1000 + 500 audio
            item to imageFormat, // 500
        )

        assertEquals(2000L, checker.totalEstimatedBytes(items))

        val failure = assertThrows(InsufficientStorageException::class.java) {
            checker.ensureAvailableSpace(items)
        }
        assertEquals(2000L, failure.requiredBytes)
        assertEquals(1500L, failure.availableBytes)
    }

    @Test
    fun `unknown sizes are treated as zero and never block`() {
        val checker = StorageSpaceChecker { 0L }
        val unknown = videoFormat.copy(approxSizeBytes = null)

        assertEquals(0L, checker.estimatedDownloadBytes(item, unknown))
        // Must not throw: there is no estimate to compare against free space.
        checker.ensureAvailableSpace(listOf(item to unknown))
    }

    @Test
    fun `the exact available boundary passes and one byte more throws`() {
        val items = listOf(item to muxedVideoFormat) // 1500 bytes

        StorageSpaceChecker { 1500L }.ensureAvailableSpace(items)

        val failure = assertThrows(InsufficientStorageException::class.java) {
            StorageSpaceChecker { 1499L }.ensureAvailableSpace(items)
        }
        assertEquals(1500L, failure.requiredBytes)
        assertEquals(1499L, failure.availableBytes)
    }

    @Test
    fun `total saturates instead of overflowing`() {
        val huge = videoFormat.copy(approxSizeBytes = Long.MAX_VALUE)
        val checker = StorageSpaceChecker { Long.MAX_VALUE }

        assertEquals(
            Long.MAX_VALUE,
            checker.totalEstimatedBytes(listOf(item to huge, item to huge)),
        )
    }

    private val item = MediaItem(
        platform = Platform.YOUTUBE,
        sourceUrl = "https://www.youtube.com/watch?v=storage",
        title = "Storage test item",
        audioFormats = listOf(
            fallbackAudioFormat,
            pairedAudioFormat,
        ),
    )

    private companion object {
        val muxedVideoFormat = MediaFormat(
            id = "format-video",
            kind = FormatKind.VIDEO,
            container = "MP4",
            label = "1080P",
            approxSizeBytes = 1000L,
            requiresMuxing = true,
            pairedAudioFormatId = "format-paired-audio",
        )

        val videoFormat = MediaFormat(
            id = "format-video-only",
            kind = FormatKind.VIDEO,
            container = "MP4",
            label = "720P",
            approxSizeBytes = 800L,
        )

        val imageFormat = MediaFormat(
            id = "format-image",
            kind = FormatKind.IMAGE,
            container = "JPG",
            label = "Photo",
            approxSizeBytes = 500L,
        )

        val pairedAudioFormat = MediaFormat(
            id = "format-paired-audio",
            kind = FormatKind.AUDIO,
            container = "M4A",
            label = "128kbps",
            approxSizeBytes = 500L,
        )

        val fallbackAudioFormat = MediaFormat(
            id = "format-fallback-audio",
            kind = FormatKind.AUDIO,
            container = "M4A",
            label = "96kbps",
            approxSizeBytes = 400L,
        )
    }
}
