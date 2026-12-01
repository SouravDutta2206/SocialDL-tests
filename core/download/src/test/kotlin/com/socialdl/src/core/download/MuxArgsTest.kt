package com.socialdl.src.core.download

import com.socialdl.src.core.model.MuxStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The mux now delegates every per-stream decision to [ConvertArgs]: copy when the codec
 * fits the target container, silent re-encode when it does not.
 */
class MuxArgsTest {
    private val video = File("video.tmp")
    private val audio = File("audio.tmp")
    private val out = File("muxed.mp4")

    private fun inputs() = listOf(
        "-y", "-nostdin",
        "-i", video.absolutePath,
        "-i", audio.absolutePath,
        "-map", "0:v:0",
        "-map", "1:a:0",
        "-shortest",
    )

    private fun build(
        container: String,
        videoCodec: String? = "h264",
        audioCodec: String? = "aac",
        audioKbps: Int? = 128,
        strategy: MuxStrategy? = null,
        title: String? = "Clip",
        author: String? = null,
    ) = MuxArgs.build(
        videoFile = video,
        audioFile = audio,
        outputFile = out,
        container = container,
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        audioBitrateKbps = audioKbps,
        muxStrategy = strategy,
        title = title,
        author = author,
    )

    @Test
    fun `h264 with aac into mp4 copies both streams`() {
        val args = build("MP4")
        assertEquals(
            inputs() + listOf(
                "-c:v", "copy", "-c:a", "copy",
                "-movflags", "+faststart",
                "-metadata", "title=Clip",
            ) + out.absolutePath,
            args,
        )
        assertFalse("stream copies keep the source pixel format", args.contains("-pix_fmt"))
    }

    @Test
    fun `vp9 with opus into webm copies both streams`() {
        assertEquals(
            inputs() + listOf(
                "-c:v", "copy", "-c:a", "copy",
                "-metadata", "title=Clip",
            ) + out.absolutePath,
            build("WEBM", videoCodec = "vp9", audioCodec = "opus"),
        )
    }

    @Test
    fun `h264 with aac into mkv copies both streams`() {
        assertEquals(
            inputs() + listOf(
                "-c:v", "copy", "-c:a", "copy",
                "-metadata", "title=Clip",
            ) + out.absolutePath,
            build("MKV"),
        )
    }

    @Test
    fun `h264 with aac into mov copies both streams`() {
        assertEquals(
            inputs() + listOf(
                "-c:v", "copy", "-c:a", "copy",
                "-movflags", "+faststart",
                "-metadata", "title=Clip",
            ) + out.absolutePath,
            build("MOV"),
        )
    }

    @Test
    fun `vp9 into mp4 copies the video and re-encodes the opus audio`() {
        val args = build("MP4", videoCodec = "vp9", audioCodec = "opus", audioKbps = 132)

        assertTrue(args.windowed(2).contains(listOf("-c:v", "copy")))
        assertTrue(args.windowed(2).contains(listOf("-c:a", "aac")))
        assertTrue(args.windowed(2).contains(listOf("-b:a", "132k")))
    }

    @Test
    fun `vp9 into mov re-encodes the video`() {
        val args = build("MOV", videoCodec = "vp9", audioCodec = "opus")

        assertTrue(args.windowed(2).contains(listOf("-c:v", "libx264")))
        assertFalse(args.windowed(2).contains(listOf("-c:v", "copy")))
        assertTrue(
            "10-bit/4:4:4 sources need yuv420p for hardware decoders",
            args.windowed(2).contains(listOf("-pix_fmt", "yuv420p"))
        )
    }

    @Test
    fun `h264 into webm re-encodes video to vp9 and audio to opus`() {
        val args = build("WEBM", videoCodec = "h264", audioCodec = "aac")

        assertTrue(args.windowed(2).contains(listOf("-c:v", "libvpx-vp9")))
        assertTrue(args.windowed(2).contains(listOf("-c:a", "libopus")))
        assertFalse(
            "VP9 re-encodes must not force the H.264 pixel format",
            args.contains("-pix_fmt")
        )
    }

    @Test
    fun `force h264 overrides the copy decision`() {
        val args = build("MP4", strategy = MuxStrategy.FORCE_H264)

        assertTrue(args.windowed(2).contains(listOf("-c:v", "libx264")))
        assertTrue(args.windowed(2).contains(listOf("-pix_fmt", "yuv420p")))
    }

    @Test
    fun `author adds the metadata movflag and tag`() {
        val args = build("MP4", author = "Jane Doe")

        assertTrue(args.windowed(2).contains(listOf("-movflags", "+faststart+use_metadata_tags")))
        assertTrue(args.windowed(2).contains(listOf("-metadata", "artist=Jane Doe")))
    }

    @Test
    fun `blank author keeps the plain faststart flag and no artist tag`() {
        val args = build("MP4", author = "   ")

        assertTrue(args.windowed(2).contains(listOf("-movflags", "+faststart")))
        assertFalse(args.any { it.startsWith("artist=") })
    }

    @Test
    fun `webm never receives a movflags argument`() {
        val args = build("WEBM", videoCodec = "vp9", audioCodec = "opus", author = "Jane Doe")

        assertFalse(args.contains("-movflags"))
    }
}
