package com.socialdl.src.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaFormatSelectorTest {

    @Test
    fun `video height cap picks closest at or below target and prefers copyable codec`() {
        val v1080Av1 = video("v1080", 1080, "av01.0.08M.08")
        val v720Av1 = video("v720_av1", 720, "av01.0.08M.08")
        val v720H264 = video("v720_h264", 720, "avc1.64001F")
        val v480 = video("v480", 480, "vp09.00.31.08")
        val item = mediaItem(video = listOf(v1080Av1, v720Av1, v720H264, v480))

        assertEquals(v720H264, MediaFormatSelector.select(item, FormatKind.VIDEO, targetHeight = 720, preferredContainer = MediaContainer.MOV))
        assertEquals(v720Av1, MediaFormatSelector.select(item, FormatKind.VIDEO, targetHeight = 720, preferredContainer = MediaContainer.WEBM))
        assertEquals(v480, MediaFormatSelector.select(item, FormatKind.VIDEO, targetHeight = 600))
        // Best without cap never downgrades height just for container preference.
        assertEquals(v1080Av1, MediaFormatSelector.select(item, FormatKind.VIDEO, preferredContainer = MediaContainer.MOV))
    }

    @Test
    fun `video height cap falls back to lowest available above cap when none fit`() {
        val v1080 = video("v1080", 1080, "avc1.640028")
        val v720 = video("v720", 720, "avc1.64001F")
        val item = mediaItem(video = listOf(v1080, v720))

        assertEquals(v720, MediaFormatSelector.select(item, FormatKind.VIDEO, targetHeight = 360))
    }

    @Test
    fun `audio bitrate cap applies VBR tolerance for realistic YouTube streams`() {
        val a162Opus = audio("251_hi", 162, "opus")
        val a134Opus = audio("251", 134, "opus")
        val a129Aac = audio("140", 129, "mp4a.40.2")
        val a70Opus = audio("250", 70, "opus")
        val item = mediaItem(audio = listOf(a162Opus, a134Opus, a129Aac, a70Opus))

        // ~128kbps matches [120..136] instead of plunging to 70kbps.
        assertEquals(a134Opus, MediaFormatSelector.select(item, FormatKind.AUDIO, targetBitrateKbps = 128))
        // With M4A container preference, picks 129kbps AAC (lossless copy) over 134kbps Opus.
        assertEquals(
            a129Aac,
            MediaFormatSelector.select(item, FormatKind.AUDIO, targetBitrateKbps = 128, preferredContainer = MediaContainer.M4A),
        )
        // With OPUS container preference, picks 134kbps Opus.
        assertEquals(
            a134Opus,
            MediaFormatSelector.select(item, FormatKind.AUDIO, targetBitrateKbps = 128, preferredContainer = MediaContainer.OPUS),
        )
        // ~160kbps matches 162kbps Opus within 6% VBR tolerance.
        assertEquals(a162Opus, MediaFormatSelector.select(item, FormatKind.AUDIO, targetBitrateKbps = 160))
    }

    @Test
    fun `audio bitrate cap falls back below then lowest above when band is empty`() {
        val a160 = audio("a160", 160, "opus")
        val a70 = audio("a70", 70, "opus")
        val a50 = audio("a50", 50, "opus")
        val item = mediaItem(audio = listOf(a160, a70, a50))

        assertEquals(a70, MediaFormatSelector.select(item, FormatKind.AUDIO, targetBitrateKbps = 128))
        assertEquals(a50, MediaFormatSelector.select(item, FormatKind.AUDIO, targetBitrateKbps = 32))
        assertNull(MediaFormatSelector.select(mediaItem(), FormatKind.AUDIO, targetBitrateKbps = 128))
    }

    private fun mediaItem(
        video: List<MediaFormat> = emptyList(),
        audio: List<MediaFormat> = emptyList(),
    ) = MediaItem(
        platform = Platform.YOUTUBE,
        sourceUrl = "https://www.youtube.com/watch?v=test",
        title = "Test",
        videoFormats = video,
        audioFormats = audio,
    )

    private fun video(id: String, height: Int, codec: String) = MediaFormat(
        id = id,
        kind = FormatKind.VIDEO,
        container = "MP4",
        label = "${height}P",
        codec = codec,
        height = height,
        directUrl = "https://cdn.example/$id",
    )

    private fun audio(id: String, bitrateKbps: Int, codec: String) = MediaFormat(
        id = id,
        kind = FormatKind.AUDIO,
        container = if (codec.startsWith("mp4a")) "M4A" else "WEBM",
        label = "${bitrateKbps}kbps",
        codec = codec,
        bitrateKbps = bitrateKbps,
        directUrl = "https://cdn.example/$id",
    )
}
