package com.socialdl.src.core.download

import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.MediaContainer
import com.socialdl.src.core.model.MediaFormat
import com.socialdl.src.core.model.MediaItem
import com.socialdl.src.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatSelectorTest {

    @Test
    fun `audio placeholder with only video formats resolves to null`() {
        val item = item(video = listOf(format("v1", FormatKind.VIDEO)))

        assertNull(FormatSelector.select(item, FormatKind.AUDIO, "placeholder_best_audio", allowExact = false))
    }

    @Test
    fun `video placeholder with only audio formats resolves to null`() {
        val item = item(audio = listOf(format("a1", FormatKind.AUDIO)))

        assertNull(FormatSelector.select(item, FormatKind.VIDEO, "placeholder_best_video", allowExact = false))
    }

    @Test
    fun `image placeholder with only video formats resolves to null`() {
        val item = item(video = listOf(format("v1", FormatKind.VIDEO)))

        assertNull(FormatSelector.select(item, FormatKind.IMAGE, null, allowExact = false))
    }

    @Test
    fun `audio request returns the first audio format`() {
        val first = format("a1", FormatKind.AUDIO)
        val item = item(
            video = listOf(format("v1", FormatKind.VIDEO)),
            audio = listOf(first, format("a2", FormatKind.AUDIO)),
        )

        assertEquals(
            first,
            FormatSelector.select(
                item,
                FormatKind.AUDIO,
                MediaFormat.PLACEHOLDER_BEST_AUDIO_ID,
                allowExact = false,
            ),
        )
    }

    @Test
    fun `video request returns the first video format`() {
        val first = format("v1", FormatKind.VIDEO)
        val item = item(
            video = listOf(first, format("v2", FormatKind.VIDEO)),
            audio = listOf(format("a1", FormatKind.AUDIO)),
        )

        assertEquals(
            first,
            FormatSelector.select(
                item,
                FormatKind.VIDEO,
                MediaFormat.PLACEHOLDER_BEST_VIDEO_ID,
                allowExact = false,
            ),
        )
    }

    @Test
    fun `image request returns the first image format`() {
        val first = format("i1", FormatKind.IMAGE)
        val item = item(
            video = listOf(format("v1", FormatKind.VIDEO)),
            image = listOf(first, format("i2", FormatKind.IMAGE)),
        )

        assertEquals(first, FormatSelector.select(item, FormatKind.IMAGE, null, allowExact = false))
    }

    @Test
    fun `exact format id of the requested kind wins`() {
        val exact = format("a2", FormatKind.AUDIO)
        val item = item(audio = listOf(format("a1", FormatKind.AUDIO), exact))

        assertEquals(
            exact,
            FormatSelector.select(item, FormatKind.AUDIO, exact.id, allowExact = true),
        )
    }

    @Test
    fun `exact format id of another kind is never returned`() {
        val mismatched = format("a1", FormatKind.AUDIO)
        val video = format("v1", FormatKind.VIDEO)
        val item = item(video = listOf(video), audio = listOf(mismatched))

        val selected = FormatSelector.select(item, FormatKind.VIDEO, mismatched.id, allowExact = true)

        assertEquals(video, selected)
    }

    @Test
    fun `exact format id of another kind with no requested kind formats resolves to null`() {
        val item = item(audio = listOf(format("a1", FormatKind.AUDIO)))

        assertNull(FormatSelector.select(item, FormatKind.VIDEO, "a1", allowExact = true))
    }

    @Test
    fun `exact format id is ignored when allowExact is false`() {
        val first = format("v1", FormatKind.VIDEO)
        val item = item(video = listOf(first, format("v2", FormatKind.VIDEO)))

        assertEquals(
            first,
            FormatSelector.select(item, FormatKind.VIDEO, "v2", allowExact = false),
        )
    }

    @Test
    fun `blank exact format id falls back to the first format of the kind`() {
        val first = format("v1", FormatKind.VIDEO)
        val item = item(video = listOf(first))

        assertEquals(first, FormatSelector.select(item, FormatKind.VIDEO, "  ", allowExact = true))
    }

    @Test
    fun `empty format lists resolve to null`() {
        val item = item()

        assertNull(FormatSelector.select(item, FormatKind.VIDEO, null, allowExact = false))
        assertNull(FormatSelector.select(item, FormatKind.AUDIO, null, allowExact = false))
        assertNull(FormatSelector.select(item, FormatKind.IMAGE, null, allowExact = false))
    }

    @Test
    fun `a stream the CDN refused is skipped for the next candidate`() {
        val refused = format("v1", FormatKind.VIDEO)
        val alternative = format("v2", FormatKind.VIDEO)
        val item = item(video = listOf(refused, alternative))

        val selected = FormatSelector.select(
            item,
            FormatKind.VIDEO,
            MediaFormat.PLACEHOLDER_BEST_VIDEO_ID,
            allowExact = false,
            rejectedFormatId = refused.id,
            rejectedUrl = refused.directUrl,
        )

        assertEquals(alternative, selected)
    }

    @Test
    fun `a refused url is never handed back when another url exists`() {
        val refused = format("v1", FormatKind.VIDEO)
        val alternative = format("v2", FormatKind.VIDEO)
        val item = item(video = listOf(refused, alternative))

        val selected = FormatSelector.select(
            item,
            FormatKind.VIDEO,
            MediaFormat.PLACEHOLDER_BEST_VIDEO_ID,
            allowExact = false,
            rejectedUrl = refused.directUrl,
        )

        assertEquals(alternative, selected)
    }

    @Test
    fun `the refused stream is retried when it is the only candidate`() {
        val only = format("v1", FormatKind.VIDEO)
        val item = item(video = listOf(only))

        val selected = FormatSelector.select(
            item,
            FormatKind.VIDEO,
            MediaFormat.PLACEHOLDER_BEST_VIDEO_ID,
            allowExact = false,
            rejectedFormatId = only.id,
            rejectedUrl = only.directUrl,
        )

        assertEquals("a fresh signature may still work", only, selected)
    }

    @Test
    fun `an explicit pick keeps its exact format after a rejection`() {
        val exact = format("v2", FormatKind.VIDEO)
        val item = item(video = listOf(format("v1", FormatKind.VIDEO), exact))

        val selected = FormatSelector.select(
            item,
            FormatKind.VIDEO,
            exact.id,
            allowExact = true,
            rejectedFormatId = exact.id,
            rejectedUrl = exact.directUrl,
        )

        assertEquals("the user's chosen stream must not silently change", exact, selected)
    }

    @Test
    fun `selection with a blank direct url is not usable`() {
        val format = format("v1", FormatKind.VIDEO, directUrl = " ")

        assertFalse(FormatSelector.isUsable(format, FormatKind.VIDEO))
    }

    @Test
    fun `selection of another kind is not usable`() {
        assertFalse(
            FormatSelector.isUsable(format("a1", FormatKind.AUDIO), FormatKind.VIDEO)
        )
    }

    @Test
    fun `null selection is not usable`() {
        assertFalse(FormatSelector.isUsable(null, FormatKind.VIDEO))
    }

    @Test
    fun `matching kind with a direct url is usable`() {
        assertTrue(
            FormatSelector.isUsable(format("v1", FormatKind.VIDEO), FormatKind.VIDEO)
        )
    }

    @Test
    fun `blank stored kind is rejected instead of defaulting to video`() {
        assertNull(FormatSelector.requestedKindOrNull(""))
        assertNull(FormatSelector.requestedKindOrNull("   "))
    }

    @Test
    fun `unrecognized stored kind is rejected instead of defaulting to video`() {
        assertNull(FormatSelector.requestedKindOrNull("GIF"))
        assertNull(FormatSelector.requestedKindOrNull("unknown"))
    }

    @Test
    fun `valid stored kind is parsed case-insensitively`() {
        assertEquals(FormatKind.AUDIO, FormatSelector.requestedKindOrNull("audio"))
        assertEquals(FormatKind.VIDEO, FormatSelector.requestedKindOrNull("VIDEO"))
        assertEquals(FormatKind.IMAGE, FormatSelector.requestedKindOrNull(" Image "))
    }

    @Test
    fun `video height cap picks closest stream at or below target height`() {
        val v1080 = format("v1080", FormatKind.VIDEO, height = 1080, codec = "av01.0.08M.08")
        val v480 = format("v480", FormatKind.VIDEO, height = 480, codec = "vp09.00.31.08")
        val v360 = format("v360", FormatKind.VIDEO, height = 360, codec = "avc1.42001E")
        val media = item(video = listOf(v1080, v480, v360))

        // Cap at 720p must pick 480p (not 1080p) even though 1080p is closer in raw pixels.
        val selected = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.VIDEO,
            exactFormatId = "placeholder_video_720",
            allowExact = false,
            targetHeight = 720,
        )
        assertEquals(v480, selected)
    }

    @Test
    fun `video height cap falls back to lowest available above cap when nothing fits at or below`() {
        val v1080 = format("v1080", FormatKind.VIDEO, height = 1080)
        val v720 = format("v720", FormatKind.VIDEO, height = 720)
        val media = item(video = listOf(v1080, v720))

        val selected = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.VIDEO,
            exactFormatId = "placeholder_video_360",
            allowExact = false,
            targetHeight = 360,
        )
        assertEquals(v720, selected)
    }

    @Test
    fun `video container preference breaks codec ties at winning height without downgrading resolution`() {
        val v1080Av1 = format("v1080_av1", FormatKind.VIDEO, height = 1080, codec = "av01.0.08M.08")
        val v720Av1 = format("v720_av1", FormatKind.VIDEO, height = 720, codec = "av01.0.08M.08")
        val v720H264 = format("v720_h264", FormatKind.VIDEO, height = 720, codec = "avc1.64001F")
        val media = item(video = listOf(v1080Av1, v720Av1, v720H264))

        // 720p + MOV should prefer H.264 (copyable into MOV) over AV1.
        val movPick = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.VIDEO,
            exactFormatId = "placeholder_video_720",
            allowExact = false,
            targetHeight = 720,
            preferredContainer = MediaContainer.MOV,
        )
        assertEquals(v720H264, movPick)

        // 720p + WEBM should prefer AV1 (copyable into WEBM) over H.264.
        val webmPick = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.VIDEO,
            exactFormatId = "placeholder_video_720",
            allowExact = false,
            targetHeight = 720,
            preferredContainer = MediaContainer.WEBM,
        )
        assertEquals(v720Av1, webmPick)

        // Best + MOV must NOT downgrade from 1080p to 720p just to avoid transcoding.
        val bestMovPick = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.VIDEO,
            exactFormatId = "placeholder_best_video",
            allowExact = false,
            preferredContainer = MediaContainer.MOV,
        )
        assertEquals(v1080Av1, bestMovPick)
    }

    @Test
    fun `video retry excludes refused stream before applying height cap`() {
        val v1080 = format("v1080", FormatKind.VIDEO, height = 1080, codec = "av01.0.08M.08")
        val v720Av1 = format("v720_av1", FormatKind.VIDEO, height = 720, codec = "av01.0.08M.08")
        val v720H264 = format("v720_h264", FormatKind.VIDEO, height = 720, codec = "avc1.64001F")
        val media = item(video = listOf(v1080, v720Av1, v720H264))

        val selected = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.VIDEO,
            exactFormatId = "placeholder_video_720",
            allowExact = false,
            rejectedFormatId = v720Av1.id,
            rejectedUrl = v720Av1.directUrl,
            targetHeight = 720,
        )
        assertEquals(v720H264, selected)
    }

    @Test
    fun `audio bitrate cap picks closest at or below target and prefers copyable codec`() {
        val a160Opus = format("a160_opus", FormatKind.AUDIO, bitrateKbps = 160, codec = "opus")
        val a128Opus = format("a128_opus", FormatKind.AUDIO, bitrateKbps = 128, codec = "opus")
        val a128Aac = format("a128_aac", FormatKind.AUDIO, bitrateKbps = 128, codec = "mp4a.40.2")
        val a64Opus = format("a64_opus", FormatKind.AUDIO, bitrateKbps = 64, codec = "opus")
        val media = item(audio = listOf(a160Opus, a128Opus, a128Aac, a64Opus))

        val capped = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.AUDIO,
            exactFormatId = "placeholder_audio_128",
            allowExact = false,
            targetBitrateKbps = 128,
            preferredContainer = MediaContainer.M4A,
        )
        assertEquals(a128Aac, capped)

        val fallbackAbove = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.AUDIO,
            exactFormatId = "placeholder_audio_48",
            allowExact = false,
            targetBitrateKbps = 48,
        )
        assertEquals(a64Opus, fallbackAbove)
    }

    @Test
    fun `audio bitrate cap applies VBR tolerance and prefers container-copyable codec in band`() {
        val a134Opus = format("a134_opus", FormatKind.AUDIO, bitrateKbps = 134, codec = "opus")
        val a129Aac = format("a129_aac", FormatKind.AUDIO, bitrateKbps = 129, codec = "mp4a.40.2")
        val a70Opus = format("a70_opus", FormatKind.AUDIO, bitrateKbps = 70, codec = "opus")
        val media = item(audio = listOf(a134Opus, a129Aac, a70Opus))

        val m4aPick = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.AUDIO,
            exactFormatId = "placeholder_audio_128",
            allowExact = false,
            targetBitrateKbps = 128,
            preferredContainer = MediaContainer.M4A,
        )
        assertEquals(a129Aac, m4aPick)

        val opusPick = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.AUDIO,
            exactFormatId = "placeholder_audio_128",
            allowExact = false,
            targetBitrateKbps = 128,
            preferredContainer = MediaContainer.OPUS,
        )
        assertEquals(a134Opus, opusPick)

        val defaultPick = FormatSelector.select(
            item = media,
            requestedKind = FormatKind.AUDIO,
            exactFormatId = "placeholder_audio_128",
            allowExact = false,
            targetBitrateKbps = 128,
            preferredContainer = null,
        )
        assertEquals(a134Opus, defaultPick)
    }

    private fun item(
        video: List<MediaFormat> = emptyList(),
        audio: List<MediaFormat> = emptyList(),
        image: List<MediaFormat> = emptyList(),
    ) = MediaItem(
        platform = Platform.INSTAGRAM,
        sourceUrl = "https://www.instagram.com/p/example/",
        title = "Example",
        videoFormats = video,
        audioFormats = audio,
        imageFormats = image,
    )

    private fun format(
        id: String,
        kind: FormatKind,
        directUrl: String? = "https://cdn.example.com/$id",
        height: Int? = null,
        bitrateKbps: Int? = null,
        codec: String? = null,
    ) = MediaFormat(
        id = id,
        kind = kind,
        container = "MP4",
        label = id,
        codec = codec,
        height = height,
        bitrateKbps = bitrateKbps,
        directUrl = directUrl,
    )
}
