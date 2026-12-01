package com.socialdl.src.core.download

import com.socialdl.src.core.model.MediaContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * Pins the argv for every target: copy vs encode, bitrate propagation, and which
 * containers get cover art (and how).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ConvertArgsTest {

    private val source = File("source.tmp")
    private val cover = File("cover.jpg")
    private val output = File("output.bin")

    private fun build(
        target: MediaContainer,
        codec: String? = "opus",
        bitrate: Int? = 132,
        title: String? = "Operation Blade",
        artist: String? = "Monster Siren Records",
        coverFile: File? = null,
        pictureBlock: String? = null,
    ): List<String> = ConvertArgs.build(
        source = source,
        output = output,
        target = target,
        sourceCodec = codec,
        bitrateKbps = bitrate,
        title = title,
        artist = artist,
        cover = coverFile,
        pictureBlock = pictureBlock,
    )

    private fun List<String>.hasSequence(vararg expected: String): Boolean =
        windowed(expected.size).any { it == expected.toList() }

    @Test
    fun `matching codec is a stream copy`() {
        val args = build(MediaContainer.OPUS)

        assertTrue(args.hasSequence("-c:a", "copy"))
        assertFalse(args.contains("libopus"))
    }

    @Test
    fun `different codec encodes at the measured source bitrate`() {
        val args = build(MediaContainer.M4A, codec = "opus", bitrate = 131)

        assertTrue(args.hasSequence("-c:a", "aac"))
        assertTrue(args.hasSequence("-b:a", "131k"))
        assertTrue(args.hasSequence("-f", "ipod"))
        assertFalse(args.hasSequence("-c:a", "copy"))
    }

    @Test
    fun `opus keeps its art in metadata and never mounts a picture stream`() {
        val args = build(MediaContainer.OPUS, coverFile = cover, pictureBlock = "BLOCK")

        assertTrue(args.hasSequence("-metadata", "METADATA_BLOCK_PICTURE=BLOCK"))
        assertFalse(args.contains(cover.absolutePath))
        assertFalse(args.hasSequence("-map", "1:v:0"))
        assertFalse(args.contains("attached_pic"))
    }

    @Test
    fun `wav gets tags but no cover arguments at all`() {
        val args = build(MediaContainer.WAV, coverFile = cover, pictureBlock = "BLOCK")

        assertTrue(args.hasSequence("-c:a", "pcm_s16le"))
        assertFalse(args.contains(cover.absolutePath))
        assertFalse(args.contains("attached_pic"))
        assertFalse(args.any { it.startsWith("METADATA_BLOCK_PICTURE") })
        assertTrue(args.hasSequence("-metadata", "title=Operation Blade"))
    }

    @Test
    fun `m4a mp3 and flac mount the cover as an attached picture`() {
        listOf(MediaContainer.M4A, MediaContainer.MP3, MediaContainer.FLAC).forEach { target ->
            val args = build(target, coverFile = cover)

            assertTrue("$target should embed the cover", args.contains(cover.absolutePath))
            assertTrue(
                "$target should mark the picture stream",
                args.hasSequence("-disposition:v:0", "attached_pic")
            )
            assertFalse(
                "$target should not use the Ogg metadata block",
                args.any { it.startsWith("METADATA_BLOCK_PICTURE") }
            )
        }
    }

    @Test
    fun `mp3 adds the id3v2 version and flac pins 16 bit samples`() {
        assertTrue(build(MediaContainer.MP3).hasSequence("-id3v2_version", "3"))
        assertTrue(build(MediaContainer.FLAC).hasSequence("-sample_fmt", "s16"))
    }

    @Test
    fun `lossless targets never receive a bitrate`() {
        listOf(MediaContainer.FLAC, MediaContainer.WAV).forEach { target ->
            assertFalse("$target must not take -b:a", build(target).contains("-b:a"))
        }
    }

    @Test
    fun `opus encodes to 48 kHz with constrained vbr`() {
        val args = build(MediaContainer.OPUS, codec = "aac", bitrate = 128)

        assertTrue(args.hasSequence("-c:a", "libopus"))
        assertTrue(args.hasSequence("-b:a", "128k"))
        assertTrue(args.hasSequence("-vbr", "constrained"))
        assertTrue(args.hasSequence("-ar", "48000"))
    }

    @Test
    fun `blank title or artist is not written`() {
        val args = build(MediaContainer.OPUS, title = "  ", artist = null)

        assertFalse(args.any { it.startsWith("title=") })
        assertFalse(args.any { it.startsWith("artist=") })
    }

    @Test
    fun `picture block is a big-endian flac picture with zero dimensions`() {        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)
        val block = Base64.getDecoder().decode(ConvertArgs.pictureBlock(jpeg))
        val buffer = ByteBuffer.wrap(block).order(ByteOrder.BIG_ENDIAN)

        assertEquals("front cover", 3, buffer.int)
        val mime = ByteArray(buffer.int)
        buffer.get(mime)
        assertEquals("image/jpeg", String(mime, Charsets.US_ASCII))
        assertEquals("description length", 0, buffer.int)
        assertEquals("width", 0, buffer.int)
        assertEquals("height", 0, buffer.int)
        assertEquals("depth", 24, buffer.int)
        assertEquals("palette size", 0, buffer.int)
        assertEquals("data length", jpeg.size, buffer.int)
        val data = ByteArray(jpeg.size)
        buffer.get(data)
        assertTrue("payload is the jpeg verbatim", data.contentEquals(jpeg))
        assertFalse("no trailing bytes", buffer.hasRemaining())
    }

    private fun buildVideo(
        target: MediaContainer,
        videoCodec: String? = "h264",
        audioCodec: String? = "aac",
        audioKbps: Int? = 128,
        title: String? = "Clip",
        artist: String? = null,
    ): List<String> = ConvertArgs.buildVideo(
        source = source,
        output = output,
        target = target,
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        audioBitrateKbps = audioKbps,
        title = title,
        artist = artist,
    )

    @Test
    fun `video into mkv copies every stream`() {
        val args = buildVideo(MediaContainer.MKV, audioCodec = "opus")

        assertTrue(args.windowed(2).contains(listOf("-c:v", "copy")))
        assertTrue(args.windowed(2).contains(listOf("-c:a", "copy")))
    }

    @Test
    fun `video into webm re-encodes h264 and aac`() {
        val args = buildVideo(MediaContainer.WEBM)

        assertTrue(args.windowed(2).contains(listOf("-c:v", "libvpx-vp9")))
        assertTrue(args.windowed(2).contains(listOf("-c:a", "libopus")))
        assertFalse(
            "VP9 re-encodes must not force the H.264 pixel format",
            args.contains("-pix_fmt")
        )
    }

    @Test
    fun `video into mov copies h264 and re-encodes vp9`() {
        val copy = buildVideo(MediaContainer.MOV, videoCodec = "h264")
        assertTrue(copy.windowed(2).contains(listOf("-c:v", "copy")))
        assertFalse("stream copies keep the source pixel format", copy.contains("-pix_fmt"))

        val reencoded = buildVideo(MediaContainer.MOV, videoCodec = "vp9", audioCodec = "opus")
        assertTrue(reencoded.windowed(2).contains(listOf("-c:v", "libx264")))
        assertTrue(
            "10-bit/4:4:4 sources need yuv420p for hardware decoders",
            reencoded.windowed(2).contains(listOf("-pix_fmt", "yuv420p"))
        )
    }

    @Test
    fun `video into mp4 keeps vp9 video and re-encodes opus audio`() {
        val args = buildVideo(MediaContainer.MP4, videoCodec = "vp9", audioCodec = "opus", audioKbps = 132)

        assertTrue(args.windowed(2).contains(listOf("-c:v", "copy")))
        assertTrue(args.windowed(2).contains(listOf("-c:a", "aac")))
        assertTrue(args.windowed(2).contains(listOf("-b:a", "132k")))
    }

    @Test
    fun `a silent video gets no audio mapping or codec args`() {
        val args = buildVideo(MediaContainer.MP4, audioCodec = null)

        assertFalse(args.windowed(2).contains(listOf("-map", "0:a:0")))
        assertFalse(args.contains("-c:a"))
    }

    @Test
    fun `only iso bmff video containers get faststart`() {
        assertTrue(buildVideo(MediaContainer.MP4).windowed(2).contains(listOf("-movflags", "+faststart")))
        assertTrue(buildVideo(MediaContainer.MOV).windowed(2).contains(listOf("-movflags", "+faststart")))
        assertFalse(buildVideo(MediaContainer.MKV).contains("-movflags"))
        assertFalse(buildVideo(MediaContainer.WEBM, "vp9", "opus").contains("-movflags"))
    }
}
