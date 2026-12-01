package com.socialdl.src.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaContainerTest {

    private fun format(
        kind: FormatKind = FormatKind.VIDEO,
        container: String = "MP4",
        codec: String? = null,
        requiresMuxing: Boolean = false,
    ) = MediaFormat(
        id = "test",
        kind = kind,
        container = container,
        label = "test",
        codec = codec,
        requiresMuxing = requiresMuxing,
    )

    @Test
    fun `audio offers every conversion target and defaults to the native one`() {
        val webm = format(kind = FormatKind.AUDIO, container = "WEBM", codec = "opus")

        assertEquals(MediaContainer.audioTargets, MediaContainer.optionsFor(webm))
        assertEquals(MediaContainer.OPUS, MediaContainer.recommendedFor(webm))
        assertTrue(MediaContainer.isCompatible(webm, "opus"))
        assertTrue(MediaContainer.isCompatible(webm, "wav"))
        assertFalse(MediaContainer.isCompatible(webm, "mp4"))
    }

    @Test
    fun `audio default container always matches the source codec`() {
        assertEquals(
            MediaContainer.OPUS,
            MediaContainer.recommendedFor(format(kind = FormatKind.AUDIO, container = "WEBM", codec = "opus"))
        )
        assertEquals(
            MediaContainer.M4A,
            MediaContainer.recommendedFor(format(kind = FormatKind.AUDIO, container = "M4A", codec = "mp4a.40.2"))
        )
        assertEquals(
            MediaContainer.M4A,
            MediaContainer.recommendedFor(format(kind = FormatKind.AUDIO, container = "MP4", codec = "aac"))
        )
        assertEquals(
            MediaContainer.MP3,
            MediaContainer.recommendedFor(format(kind = FormatKind.AUDIO, container = "MP3", codec = "mp3"))
        )
        assertEquals(
            MediaContainer.FLAC,
            MediaContainer.recommendedFor(format(kind = FormatKind.AUDIO, container = "FLAC", codec = "flac"))
        )
        assertEquals(
            MediaContainer.WAV,
            MediaContainer.recommendedFor(format(kind = FormatKind.AUDIO, container = "WAV", codec = "pcm_s16le"))
        )
        // Unknown/blank source: OPUS is the safe encode target.
        assertEquals(
            MediaContainer.OPUS,
            MediaContainer.recommendedFor(format(kind = FormatKind.AUDIO, container = "", codec = null))
        )
    }

    @Test
    fun `codec table covers every audio target`() {
        assertEquals("opus", MediaContainer.codecOf(MediaContainer.OPUS))
        assertEquals("aac", MediaContainer.codecOf(MediaContainer.M4A))
        assertEquals("mp3", MediaContainer.codecOf(MediaContainer.MP3))
        assertEquals("flac", MediaContainer.codecOf(MediaContainer.FLAC))
        assertEquals("pcm_s16le", MediaContainer.codecOf(MediaContainer.WAV))
        assertNull(MediaContainer.codecOf(MediaContainer.MP4))
    }

    @Test
    fun `webm audio and wildcard fallbacks are not exportable`() {
        assertFalse(MediaContainer.isExportableMimeType("WEBM", FormatKind.AUDIO))
        assertTrue(MediaContainer.isExportableMimeType("WEBM", FormatKind.VIDEO))
        assertTrue(MediaContainer.isExportableMimeType("OPUS", FormatKind.AUDIO))
        assertTrue(MediaContainer.isExportableMimeType("WAV", FormatKind.AUDIO))
        assertFalse(MediaContainer.isExportableMimeType("nonsense", FormatKind.AUDIO))
        assertFalse(MediaContainer.isExportableMimeType(null, FormatKind.VIDEO))
    }

    @Test
    fun `video offers the four output containers and keeps the native default`() {
        val h264 = format(container = "MP4", codec = "avc1.640028", requiresMuxing = true)
        val vp9 = format(container = "WEBM", codec = "vp9", requiresMuxing = true)

        assertEquals(MediaContainer.videoTargets, MediaContainer.optionsFor(h264))
        assertEquals(MediaContainer.videoTargets, MediaContainer.optionsFor(vp9))
        assertEquals(MediaContainer.MP4, MediaContainer.recommendedFor(h264))
        assertEquals(MediaContainer.WEBM, MediaContainer.recommendedFor(vp9))
        // Every listed target is selectable; the worker re-encodes only when it must.
        assertTrue(MediaContainer.isCompatible(h264, "webm"))
        assertTrue(MediaContainer.isCompatible(vp9, "mp4"))
    }

    @Test
    fun `unknown muxed codec still defaults to mkv`() {
        val unknown = format(container = "MP4", codec = null, requiresMuxing = true)

        assertEquals(MediaContainer.MKV, MediaContainer.recommendedFor(unknown))
        assertEquals(MediaContainer.videoTargets, MediaContainer.optionsFor(unknown))
    }

    @Test
    fun `video copyability recognizes yt-dlp and iso-bmff codec strings`() {
        // ISO-BMFF/Matroska spellings reported by yt-dlp and gallery-dl.
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MP4, "AV01.0.08M.08"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.WEBM, "AV01.0.08M.08"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MP4, "vp09.00.51.08"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.WEBM, "vp09.00.51.08"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MOV, "hev1.1.6.L93.B0"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MP4, "H.264"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MOV, "H.264"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MP4, "H.265"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MOV, "H.265"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.WEBM, "vp8"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.WEBM, "vp08"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MKV, "vp8"))
        assertFalse(MediaContainer.videoCopyable(MediaContainer.MP4, "vp8"))
        assertFalse(MediaContainer.videoCopyable(MediaContainer.MOV, "vp8"))
    }

    @Test
    fun `audio copyability recognizes iso-bmff aac codec strings`() {
        assertTrue(MediaContainer.audioCopyable(MediaContainer.MP4, "mp4a.40.2"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.M4A, "mp4a.40.2"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.MOV, "mp4a.40.2"))
    }

    @Test
    fun `video copyability matches the device-verified matrix`() {
        // Container copies: MP4/MKV take everything; MOV rejects VP9/AV1; WEBM takes VP9/AV1 only.
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MP4, "h264"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MP4, "hevc"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MP4, "vp9"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MP4, "av1"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MOV, "h264"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MOV, "hevc"))
        assertFalse(MediaContainer.videoCopyable(MediaContainer.MOV, "vp9"))
        assertFalse(MediaContainer.videoCopyable(MediaContainer.MOV, "av1"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.WEBM, "vp9"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.WEBM, "av1"))
        assertFalse(MediaContainer.videoCopyable(MediaContainer.WEBM, "h264"))
        assertFalse(MediaContainer.videoCopyable(MediaContainer.WEBM, "hevc"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MKV, "vp9"))
        assertTrue(MediaContainer.videoCopyable(MediaContainer.MKV, "h264"))
        assertFalse(MediaContainer.videoCopyable(MediaContainer.MP4, null))
    }

    @Test
    fun `audio copyability matches the container rules`() {
        assertTrue(MediaContainer.audioCopyable(MediaContainer.MP4, "aac"))
        assertFalse(MediaContainer.audioCopyable(MediaContainer.MP4, "opus"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.MOV, "pcm_s16le"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.MOV, "alac"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.WEBM, "opus"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.WEBM, "vorbis"))
        assertFalse(MediaContainer.audioCopyable(MediaContainer.WEBM, "aac"))
        // Matroska copies anything.
        assertTrue(MediaContainer.audioCopyable(MediaContainer.MKV, "opus"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.MKV, "aac"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.MKV, "unknown_codec"))
        // Conversion targets keep the audio pipeline's behaviour.
        assertTrue(MediaContainer.audioCopyable(MediaContainer.OPUS, "opus"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.M4A, "aac"))
        assertTrue(MediaContainer.audioCopyable(MediaContainer.WAV, "pcm_s16le"))
        assertFalse(MediaContainer.audioCopyable(MediaContainer.OPUS, "aac"))
    }

    @Test
    fun `webm audio gets an audio mime type`() {
        assertEquals("audio/webm", MediaContainer.mimeTypeFor("WEBM", FormatKind.AUDIO))
        assertEquals("video/webm", MediaContainer.mimeTypeFor("WEBM", FormatKind.VIDEO))
        assertEquals("audio/mp4", MediaContainer.mimeTypeFor("M4A", FormatKind.AUDIO))
        assertEquals("image/webp", MediaContainer.mimeTypeFor("WEBP", FormatKind.IMAGE))
    }

    @Test
    fun `url extension is used when it is a known container`() {
        assertEquals(
            MediaContainer.WEBP,
            MediaContainer.fromUrl("https://cdn.example/photo.webp?size=large", MediaContainer.JPEG)
        )
        assertEquals(
            MediaContainer.JPEG,
            MediaContainer.fromUrl("https://cdn.example/no-extension", MediaContainer.JPEG)
        )
    }

    @Test
    fun `url container detection never matches host or directory extensions`() {
        assertEquals(
            MediaContainer.JPEG,
            MediaContainer.fromUrl("https://example.mov", MediaContainer.JPEG)
        )
        assertEquals(
            MediaContainer.JPEG,
            MediaContainer.fromUrl("https://example.mov/", MediaContainer.JPEG)
        )
        assertEquals(
            MediaContainer.JPEG,
            MediaContainer.fromUrl("https://example.mov/media", MediaContainer.JPEG)
        )
        assertEquals(
            MediaContainer.JPEG,
            MediaContainer.fromUrl("https://cdn.example/dir.mp4/media", MediaContainer.JPEG)
        )
        assertEquals(
            MediaContainer.JPEG,
            MediaContainer.fromUrl("https://cdn.example/dir.mp4/no-ext", MediaContainer.JPEG)
        )
        // The actual file extension still wins over a directory that carries one.
        assertEquals(
            MediaContainer.MP4,
            MediaContainer.fromUrl("https://cdn.example/dir.mov/clip.mp4", MediaContainer.JPEG)
        )
    }

    @Test
    fun `url container detection handles unencoded characters and query strings`() {
        assertEquals(
            MediaContainer.MP4,
            MediaContainer.fromUrl(
                "https://cdn.example/file with space.mp4?q=1",
                MediaContainer.JPEG
            )
        )
    }

    @Test
    fun `url container detection falls back for blank urls`() {
        assertEquals(MediaContainer.JPEG, MediaContainer.fromUrl(null, MediaContainer.JPEG))
        assertEquals(MediaContainer.JPEG, MediaContainer.fromUrl("", MediaContainer.JPEG))
        assertEquals(MediaContainer.JPEG, MediaContainer.fromUrl("   ", MediaContainer.JPEG))
    }

    @Test
    fun `jpeg alias canonicalizes to jpg`() {
        assertEquals(MediaContainer.JPEG, MediaContainer.from("JPEG"))
        assertEquals("jpg", MediaContainer.extensionOf("jpeg"))
    }
}
