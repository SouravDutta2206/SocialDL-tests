package com.socialdl.src.core.download

import com.socialdl.src.core.ffmpeg.FFmpegBinaryProvider
import com.socialdl.src.core.ffmpeg.FFmpegEvent
import com.socialdl.src.core.ffmpeg.FFmpegProcessExecutor
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CoverArtTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `returns null without invoking ffmpeg for null, remote, missing, or empty thumbnails`() = runTest {
        val ffmpeg = FakeFFmpegExecutor()
        val coverArt = CoverArt(ffmpeg)
        val scratch = temp.newFolder("scratch")
        val emptyFile = temp.newFile("empty.jpg")

        assertNull(coverArt.prepare(null, scratch))
        assertNull(coverArt.prepare("   ", scratch))
        assertNull(coverArt.prepare("https://cdn.example/thumb.jpg", scratch))
        assertNull(coverArt.prepare(File(temp.root, "missing.jpg").toURI().toString(), scratch))
        assertNull(coverArt.prepare(emptyFile.toURI().toString(), scratch))
        assertTrue(ffmpeg.invocations.isEmpty())
    }

    @Test
    fun `returns null when ffmpeg is unavailable or fails or writes empty output`() = runTest {
        val thumb = temp.newFile("thumb.webp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val scratch = temp.newFolder("scratch")

        val unavailable = FakeFFmpegExecutor(available = false)
        assertNull(CoverArt(unavailable).prepare(thumb.toURI().toString(), scratch))
        assertTrue(unavailable.invocations.isEmpty())

        val failed = FakeFFmpegExecutor(available = true, result = FFmpegEvent.Failed(1, "error"))
        assertNull(CoverArt(failed).prepare(thumb.toURI().toString(), scratch))

        val emptyOutput = FakeFFmpegExecutor(available = true, result = FFmpegEvent.Completed, writeBytes = ByteArray(0))
        assertNull(CoverArt(emptyOutput).prepare(thumb.toURI().toString(), scratch))
    }

    @Test
    fun `normalizes local file thumbnail into cover jpg using mjpeg`() = runTest {
        val thumb = temp.newFile("thumb.webp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val scratch = temp.newFolder("scratch")
        val ffmpeg = FakeFFmpegExecutor(
            available = true,
            result = FFmpegEvent.Completed,
            writeBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()),
        )

        val result = CoverArt(ffmpeg).prepare(thumb.toURI().toString(), scratch)

        assertEquals(File(scratch, "cover.jpg"), result)
        assertTrue(result!!.length() > 0L)
        val args = ffmpeg.invocations.single()
        assertTrue(args.contains(thumb.absolutePath))
        assertTrue(args.contains("mjpeg"))
        assertEquals(result.absolutePath, args.last())
    }

    private class FakeFFmpegExecutor(
        private val available: Boolean = true,
        private val result: FFmpegEvent = FFmpegEvent.Completed,
        private val writeBytes: ByteArray? = null,
    ) : FFmpegProcessExecutor(FFmpegBinaryProvider(null)) {
        val invocations = mutableListOf<List<String>>()

        override fun isAvailable(): Boolean = available

        override suspend fun run(
            args: List<String>,
            timeoutMs: Long,
            quiet: Boolean,
            maxErrorTailChars: Int,
        ): FFmpegEvent {
            invocations += args
            if (result is FFmpegEvent.Completed && writeBytes != null) {
                File(args.last()).writeBytes(writeBytes)
            }
            return result
        }
    }
}
