package com.socialdl.src.core.ffmpeg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

/**
 * The ffmpeg `-i` banner is the only way to know what the CDN actually served, so the
 * parser is pinned against real captures from the device.
 */
class FFmpegProcessExecutorTest {

    @Test
    fun `webm opus banner reports the audio codec and container bitrate`() {
        val probe = parseProbeBanner(OPUS_BANNER)

        assertEquals("opus", probe?.audioCodec)
        assertNull("an audio-only file has no video stream", probe?.videoCodec)
        assertEquals(94, probe?.bitrateKbps)
    }

    @Test
    fun `m4a banner prefers the stream bitrate over the container bitrate`() {
        val probe = parseProbeBanner(AAC_BANNER)

        assertEquals("aac", probe?.audioCodec)
        // Container says 129, the audio stream itself says 128.
        assertEquals(128, probe?.bitrateKbps)
    }

    @Test
    fun `video banner reports the video codec and no audio`() {
        val probe = parseProbeBanner(VIDEO_ONLY_BANNER)

        assertEquals("h264", probe?.videoCodec)
        assertNull("a video-only temp has no audio stream", probe?.audioCodec)
    }

    @Test
    fun `progressive banner reports both streams`() {
        val probe = parseProbeBanner(PROGRESSIVE_BANNER)

        assertEquals("vp9", probe?.videoCodec)
        assertEquals("opus", probe?.audioCodec)
    }

    @Test
    fun `banner with neither stream is not a probe`() {
        assertNull(parseProbeBanner(""))
        assertNull(parseProbeBanner("Input #0, mp4, from 'nothing.mp4':"))
    }

    @Test
    fun `metadata lines cannot hijack codec parsing`() {
        // A title/tag crafted like a stream line used to win the unanchored
        // Audio:/Video: regex while the real streams were reported correctly.
        val banner = """
Input #0, matroska,webm, from 'media.tmp':
  Metadata:
    title           : Video: fake
    comment         : Audio: bogus
  Duration: 00:00:12.00, start: 0.000000, bitrate: 450 kb/s
  Stream #0:0: Video: vp9, yuv420p, 1280x720, 400 kb/s
  Stream #0:1: Audio: opus, 48000 Hz, stereo, fltp, 96 kb/s
        """.trimIndent()

        val probe = parseProbeBanner(banner)

        assertEquals("vp9", probe?.videoCodec)
        assertEquals("opus", probe?.audioCodec)
        assertEquals(96, probe?.bitrateKbps)
    }

    @Test
    fun `metadata audio line cannot create a fake audio stream`() {
        val banner = """
Input #0, mp4, from 'video.tmp':
  Metadata:
    title           : Audio: fake
  Duration: 00:00:10.00, start: 0.000000, bitrate: 500 kb/s
  Stream #0:0: Video: h264 (High), yuv420p, 640x360, 500 kb/s
        """.trimIndent()

        val probe = parseProbeBanner(banner)

        assertEquals("h264", probe?.videoCodec)
        assertNull("metadata must not fabricate an audio stream", probe?.audioCodec)
    }

    /**
     * stdout/stderr are drained on separate threads. The bounded append must be
     * atomic: a concurrent append previously raced the StringBuilder and could
     * corrupt or drop the ffmpeg failure tail.
     */
    @Test
    fun `bounded line buffer stays intact when appended concurrently`() {
        val buffer = StringBuilder()
        val maxChars = 512
        val workers = (0 until 8).map { worker ->
            thread {
                repeat(500) { index ->
                    appendBoundedLine(buffer, "worker$worker-$index", maxChars)
                }
            }
        }
        workers.forEach { it.join() }

        val snapshot = synchronized(buffer) { buffer.toString() }
        assertTrue("the buffer must stay bounded, was ${snapshot.length}", snapshot.length <= maxChars)
        val lines = snapshot.lines().filter { it.isNotEmpty() }
        // Only the oldest retained line may have been cut by the front trim.
        assertTrue(
            "every complete retained line must be intact (no interleaved writes): $lines",
            lines.drop(1).all { it.matches(Regex("worker\\d+-\\d+")) },
        )
    }

    @Test
    fun `bounded tail returns only the newest characters`() {
        val buffer = StringBuilder()
        repeat(10) { index -> appendBoundedLine(buffer, "line-$index", maxChars = 1_024) }

        assertEquals("line-9\n", boundedTail(buffer, maxChars = 7))
    }

    private companion object {
        /** Captured on the Pixel 7a from a 20 s Opus-in-WebM download. */
        const val OPUS_BANNER = """
Input #0, matroska,webm, from 'cache/p_src.webm':
  Metadata:
    ENCODER         : Lavf61.7.100
  Duration: 00:00:20.01, start: -0.007000, bitrate: 94 kb/s
  Stream #0:0: Audio: opus, 48000 Hz, stereo, fltp
      Metadata:
        ENCODER         : Lavc61.19.101 libopus
        DURATION        : 00:00:20.008000000
At least one output file must be specified
"""

        /** Captured from a 20 s AAC-in-M4A download. */
        const val AAC_BANNER = """
Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'cache/p_src.m4a':
  Metadata:
    major_brand     : M4A 
    minor_version   : 512
    compatible_brands: M4A isomiso2
    encoder         : Lavf61.7.100
  Duration: 00:00:20.00, start: 0.000000, bitrate: 129 kb/s
  Stream #0:0[0x1](und): Audio: aac (LC) (mp4a / 0x6134706D), 44100 Hz, stereo, fltp, 128 kb/s (default)
      Metadata:
        handler_name    : SoundHandler
        vendor_id       : [0][0][0][0]
At least one output file must be specified
"""

        /** A video-only temp from the dual-stream (mux) download path. */
        const val VIDEO_ONLY_BANNER = """
Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'video.tmp':
  Duration: 00:00:10.00, start: 0.000000, bitrate: 500 kb/s
  Stream #0:0[0x1](und): Video: h264 (High), yuv420p, 640x360, 500 kb/s
"""

        /** A progressive download that already carries both streams. */
        const val PROGRESSIVE_BANNER = """
Input #0, matroska,webm, from 'media.tmp':
  Duration: 00:01:01.00, start: 0.000000, bitrate: 700 kb/s
  Stream #0:0: Video: vp9 (Profile 0), yuv420p(tv), 1920x1080, 600 kb/s
  Stream #0:1: Audio: opus, 48000 Hz, stereo, fltp
"""
    }
}
