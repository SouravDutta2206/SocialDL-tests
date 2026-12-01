package com.socialdl.src.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaFormatPlaceholderTest {

    @Test
    fun `placeholderVideo creates best and targeted height placeholders`() {
        val best = MediaFormat.placeholderVideo(null)
        assertEquals(MediaFormat.PLACEHOLDER_BEST_VIDEO, best)
        assertTrue(best.isPlaceholder)
        assertNull(MediaFormat.placeholderTargetHeight(best.id))

        val p720 = MediaFormat.placeholderVideo(720)
        assertEquals("placeholder_video_720", p720.id)
        assertEquals("~720P", p720.label)
        assertEquals(720, p720.height)
        assertEquals(FormatKind.VIDEO, p720.kind)
        assertTrue(p720.isPlaceholder)
        assertEquals(720, MediaFormat.placeholderTargetHeight(p720.id))
        assertNull(MediaFormat.placeholderTargetBitrateKbps(p720.id))
    }

    @Test
    fun `placeholderAudio creates best and targeted bitrate placeholders`() {
        val best = MediaFormat.placeholderAudio(null)
        assertEquals(MediaFormat.PLACEHOLDER_BEST_AUDIO, best)
        assertTrue(best.isPlaceholder)
        assertNull(MediaFormat.placeholderTargetBitrateKbps(best.id))

        val a128 = MediaFormat.placeholderAudio(128)
        assertEquals("placeholder_audio_128", a128.id)
        assertEquals("~128kbps", a128.label)
        assertEquals(128, a128.bitrateKbps)
        assertEquals(FormatKind.AUDIO, a128.kind)
        assertTrue(a128.isPlaceholder)
        assertEquals(128, MediaFormat.placeholderTargetBitrateKbps(a128.id))
        assertNull(MediaFormat.placeholderTargetHeight(a128.id))
    }

    @Test
    fun `non-placeholder and malformed ids return null targets`() {
        val concrete = MediaFormat(id = "137", kind = FormatKind.VIDEO, container = "MP4", label = "1080P")
        assertFalse(concrete.isPlaceholder)
        assertNull(MediaFormat.placeholderTargetHeight("137"))
        assertNull(MediaFormat.placeholderTargetHeight("placeholder_video_abc"))
        assertNull(MediaFormat.placeholderTargetHeight("placeholder_video_0"))
        assertNull(MediaFormat.placeholderTargetBitrateKbps("placeholder_audio_-64"))
    }
}
