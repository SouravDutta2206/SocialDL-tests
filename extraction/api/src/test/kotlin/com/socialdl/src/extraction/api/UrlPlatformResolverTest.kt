package com.socialdl.src.extraction.api

import com.socialdl.src.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UrlPlatformResolverTest {

    @Test
    fun resolvesYouTubeUrls() {
        val urls = listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://youtube.com/shorts/abc123XYZ",
            "https://m.youtube.com/watch?v=5l-r3Z_t09k",
            "youtube.com/watch?v=5l-r3Z_t09k",
            "https://www.youtube.com/live/jfKfPfyJRdk?feature=share",
            "https://www.youtube.com/playlist?list=PLlod7FbJsGt2_BMNSlq99j_bYr6xAbBD0",
            "youtube.com/playlist?list=PL123abc-_",
            "https://www.youtube.com/embed/jfKfPfyJRdk",
            "https://www.youtube.com/v/dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            "youtube.com:443/watch?v=dQw4w9WgXcQ",
        )
        urls.forEach { url ->
            assertEquals("expected YOUTUBE for $url", Platform.YOUTUBE, UrlPlatformResolver.resolvePlatform(url))
        }
    }

    @Test
    fun resolvesInstagramUrls() {
        val urls = listOf(
            "https://www.instagram.com/p/DFxyz123abc/",
            "https://instagram.com/reel/C8x7yZ_123/",
            "https://www.instagram.com/reels/C8x7yZ_123/",
            "https://www.instagram.com/tv/C8x7yZ_123/",
            "https://www.instagram.com/stories/some.user/12345678/",
            "https://www.instagram.com/stories/na.me_user/987654321/",
            "instagram.com/stories/some.user.name/12345678?utm_source=ig_web",
        )
        urls.forEach { url ->
            assertEquals("expected INSTAGRAM for $url", Platform.INSTAGRAM, UrlPlatformResolver.resolvePlatform(url))
        }
    }

    @Test
    fun resolvesTwitterUrls() {
        val urls = listOf(
            "https://twitter.com/user/status/1234567890123456789",
            "https://x.com/user/status/1234567890123456789",
            "https://t.co/abcXYZ123",
            "https://x.com/i/web/status/1718953707222096203",
            "https://twitter.com/i/status/1718953707222096203",
            "t.co/abcXYZ123",
            "https://mobile.twitter.com/user/status/1234567890123456789",
        )
        urls.forEach { url ->
            assertEquals("expected TWITTER for $url", Platform.TWITTER, UrlPlatformResolver.resolvePlatform(url))
        }
    }

    @Test
    fun resolvesThreadsUrls() {
        val urls = listOf(
            "https://www.threads.net/@zuck/post/DFxyz123",
            "https://threads.net/share/post123",
            "https://www.threads.com/@user/post/DWuWFWoDEm6",
            "https://www.threads.net/t/DSIL57Wjyfz",
            "threads.com/share/abc123",
            "threads.net/post/xyz789",
        )
        urls.forEach { url ->
            assertEquals("expected THREADS for $url", Platform.THREADS, UrlPlatformResolver.resolvePlatform(url))
        }
    }

    @Test
    fun rejectsUnknownSpoofedAndNonHttpUrls() {
        val urls = listOf(
            "https://example.com/some/video",
            "",
            "https://youtube.com.evil.com/watch?v=x",
            "https://l.example.com/redirect?target=https://youtu.be/xyz",
            "javascript:youtube.com/watch?v=dQw4w9WgXcQ",
            "intent://youtube.com/watch?v=dQw4w9WgXcQ",
            "ftp://youtube.com/watch?v=dQw4w9WgXcQ",
            "content://x.com/user/status/1234567890",
            "mailto:user@youtube.com",
            "javascript:443@youtube.com/",
        )
        urls.forEach { url ->
            assertEquals("expected UNKNOWN for $url", Platform.UNKNOWN, UrlPlatformResolver.resolvePlatform(url))
        }
    }

    @Test
    fun extractsUrlFromSharedText() {
        assertNull(UrlPlatformResolver.extractUrl("   "))
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ?si=abc",
            UrlPlatformResolver.extractUrl("Check out this video!\nhttps://youtu.be/dQw4w9WgXcQ?si=abc")
        )
        assertEquals(
            "https://www.instagram.com/reel/C8x7yZ_123/",
            UrlPlatformResolver.extractUrl("Watch (https://www.instagram.com/reel/C8x7yZ_123/).")
        )
        assertEquals(
            "https://x.com/user/status/1234567890",
            UrlPlatformResolver.extractUrl("Shared from https://example.com -> https://x.com/user/status/1234567890")
        )
        assertEquals(
            "youtu.be/dQw4w9WgXcQ",
            UrlPlatformResolver.extractUrl("Check out youtu.be/dQw4w9WgXcQ!")
        )
        assertEquals(
            "https://example.com/wiki/Foo_(bar)",
            UrlPlatformResolver.extractUrl("See https://example.com/wiki/Foo_(bar).")
        )
        assertEquals(
            "just some plain text",
            UrlPlatformResolver.extractUrl("  just some plain text  ")
        )
    }
}
