package com.socialdl.src.core.cookies

import com.socialdl.src.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureHostPolicyTest {

    private val youtubeHosts = listOf("youtube.com", "youtu.be", "google.com", "gstatic.com")
    private val patterns = listOf(CaptureHostPolicy.GOOGLE_COUNTRY_DOMAIN)

    private fun allowed(host: String?): Boolean =
        CaptureHostPolicy.isAllowedHost(host, youtubeHosts, patterns)

    // ---- allowed hosts ----

    @Test
    fun allowsExactHostAndSubdomains() {
        assertTrue(allowed("www.youtube.com"))
        assertTrue(allowed("m.youtube.com"))
        assertTrue(allowed("youtube.com"))
        assertTrue(allowed("accounts.youtube.com"))
        assertTrue(allowed("accounts.google.com"))
    }

    @Test
    fun allowsGoogleCountryDomains() {
        // The post-2FA redirect can land on a ccTLD account domain.
        assertTrue(allowed("accounts.google.co.in"))
        assertTrue(allowed("myaccount.google.co.in"))
        assertTrue(allowed("google.co.in"))
        assertTrue(allowed("www.google.co.uk"))
        assertTrue(allowed("accounts.google.com.au"))
        assertTrue(allowed("www.google.com.br"))
    }

    @Test
    fun rejectsLookalikeAndUnrelatedHosts() {
        assertFalse(allowed("evil.com"))
        assertFalse(allowed("notyoutube.com"))
        assertFalse(allowed("youtube.com.evil.com"))
        assertFalse(allowed("google.co.in.evil.com"))
        assertFalse(allowed("google.evil.com"))
        assertFalse(allowed("youtube.co"))
        assertFalse(allowed(""))
        assertFalse(allowed(null))
    }

    @Test
    fun toleratesCaseAndTrailingRootDot() {
        assertTrue(allowed("WWW.YouTube.COM."))
        assertEquals("www.youtube.com", CaptureHostPolicy.normalizeHost(" WWW.YouTube.COM. "))
    }

    // ---- URL host extraction ----

    @Test
    fun hostOf_stripsSchemePortUserInfoAndPath() {
        assertEquals("www.youtube.com", CaptureHostPolicy.hostOf("https://www.youtube.com/"))
        assertEquals("accounts.google.com", CaptureHostPolicy.hostOf("https://accounts.google.com:443/v3/signin?hl=en"))
        assertEquals("youtube.com", CaptureHostPolicy.hostOf("youtube.com/feed/subscriptions"))
        assertEquals("youtube.com", CaptureHostPolicy.hostOf("https://user:pass@youtube.com/watch?v=1"))
        assertNull(CaptureHostPolicy.hostOf(null))
        assertNull(CaptureHostPolicy.hostOf("   "))
    }

    // ---- success-origin matching ----

    @Test
    fun successHost_acceptsYoutubeFamilyOnly() {
        val origin = "https://www.youtube.com"
        assertTrue(CaptureHostPolicy.matchesSuccessHost("www.youtube.com", origin))
        assertTrue(CaptureHostPolicy.matchesSuccessHost("youtube.com", origin))
        assertTrue(CaptureHostPolicy.matchesSuccessHost("m.youtube.com", origin))
        assertTrue(CaptureHostPolicy.matchesSuccessHost("music.youtube.com", origin))

        assertFalse(CaptureHostPolicy.matchesSuccessHost("accounts.google.com", origin))
        assertFalse(CaptureHostPolicy.matchesSuccessHost("www.google.com", origin))
        assertFalse(CaptureHostPolicy.matchesSuccessHost("youtube.com.evil.com", origin))
        assertFalse(CaptureHostPolicy.matchesSuccessHost("notyoutube.com", origin))
        assertFalse(CaptureHostPolicy.matchesSuccessHost(null, origin))
    }

    @Test
    fun googleCountryPattern_matchesOnlyGoogleTlds() {
        val pattern = CaptureHostPolicy.GOOGLE_COUNTRY_DOMAIN
        assertTrue(pattern.matches("google.co.in"))
        assertTrue(pattern.matches("accounts.google.com"))
        assertTrue(pattern.matches("www.google.co.uk"))
        assertTrue(pattern.matches("google.com.au"))
        assertTrue(pattern.matches("google.de"))
        assertFalse(pattern.matches("google.evil.com"))
        assertFalse(pattern.matches("notgoogle.com"))
        assertFalse(pattern.matches("google.co.in.evil.com"))
        // Generic three-letter TLDs are not Google country domains.
        assertFalse(pattern.matches("google.xyz"))
        assertFalse(pattern.matches("google.top"))
        assertFalse(pattern.matches("google.biz"))
    }

    @Test
    fun hostOf_rejectsBackslashUserInfoConfusion() {
        // Some parsers see user-info `evil.com\` and report www.youtube.com.
        assertEquals(
            "evil.com",
            CaptureHostPolicy.hostOf("https://evil.com\\@www.youtube.com/"),
        )
        assertFalse(allowed(CaptureHostPolicy.hostOf("https://evil.com\\@www.youtube.com/")))
        assertNull(CaptureHostPolicy.normalizeHost("www.youtube.com\\@evil.com"))
        assertNull(CaptureHostPolicy.normalizeHost("youtube.com\n.evil.com"))
    }

    // ---- platform configs ----

    @Test
    fun youtubeConfig_coversCctldRedirectsAndGoogleAssets() {
        val config = cookieCaptureConfig(Platform.YOUTUBE)
        listOf(
            "www.youtube.com",
            "m.youtube.com",
            "accounts.google.com",
            "accounts.google.co.in",
            "www.google.co.uk",
            "www.gstatic.com",
            "www.recaptcha.net",
        ).forEach { host ->
            assertTrue(
                "expected $host to be allowed",
                CaptureHostPolicy.isAllowedHost(host, config.allowedHosts, config.allowedHostPatterns)
            )
        }
    }

    @Test
    fun instagramConfig_coversLoginOauthAndMetaHosts() {
        val config = cookieCaptureConfig(Platform.INSTAGRAM)
        listOf(
            "www.instagram.com",
            "m.instagram.com",
            "i.instagram.com",
            "www.facebook.com",
            "m.facebook.com",
            "www.meta.com",
            "static.cdninstagram.com",
            "static.xx.fbcdn.net",
            "connect.facebook.net",
        ).forEach { host ->
            assertTrue(
                "expected $host to be allowed",
                CaptureHostPolicy.isAllowedHost(host, config.allowedHosts, config.allowedHostPatterns)
            )
        }
        assertFalse(
            CaptureHostPolicy.isAllowedHost(
                "instagram.com.evil.com",
                config.allowedHosts,
                config.allowedHostPatterns
            )
        )
    }

    @Test
    fun twitterConfig_coversGoogleSsoCountryDomains() {
        val config = cookieCaptureConfig(Platform.TWITTER)
        listOf(
            "x.com",
            "www.x.com",
            "twitter.com",
            "accounts.google.com",
            "accounts.google.co.in",
            "www.google.co.uk",
            "google.de",
        ).forEach { host ->
            assertTrue(
                "expected $host to be allowed",
                CaptureHostPolicy.isAllowedHost(host, config.allowedHosts, config.allowedHostPatterns),
            )
        }
        listOf("google.xyz", "google.top", "google.biz", "google.evil.com").forEach { host ->
            assertFalse(
                "expected $host to be rejected",
                CaptureHostPolicy.isAllowedHost(host, config.allowedHosts, config.allowedHostPatterns),
            )
        }
    }

    @Test
    fun threadsConfig_coversThreadsAndMetaHosts() {
        val config = cookieCaptureConfig(Platform.THREADS)
        listOf(
            "www.threads.com",
            "threads.com",
            "www.threads.net",
            "www.instagram.com",
            "m.facebook.com",
            "www.meta.com",
            "static.cdninstagram.com",
            "static.xx.fbcdn.net",
            "connect.facebook.net",
        ).forEach { host ->
            assertTrue(
                "expected $host to be allowed",
                CaptureHostPolicy.isAllowedHost(host, config.allowedHosts, config.allowedHostPatterns)
            )
        }
        assertFalse(
            CaptureHostPolicy.isAllowedHost(
                "threads.com.evil.com",
                config.allowedHosts,
                config.allowedHostPatterns
            )
        )
    }

    @Test
    fun capturablePlatforms_haveCompleteConfigsAndUnknownFailsClosed() {
        assertEquals(
            listOf(Platform.YOUTUBE, Platform.INSTAGRAM, Platform.TWITTER, Platform.THREADS),
            CAPTURABLE_PLATFORMS,
        )
        CAPTURABLE_PLATFORMS.forEach { platform ->
            assertTrue(supportsCookieCapture(platform))
            val cfg = cookieCaptureConfig(platform)
            assertTrue(cfg.loginUrl.startsWith("https://"))
            assertTrue(cfg.successOrigin.startsWith("https://"))
            assertTrue(cfg.markerCookies.isNotEmpty())
            assertTrue(cfg.harvests.isNotEmpty())
            assertTrue(cfg.allowedHosts.isNotEmpty())
        }
        // ct0 is served logged-out on X and must never be a login marker.
        assertFalse("ct0" in cookieCaptureConfig(Platform.TWITTER).markerCookies)

        assertFalse(supportsCookieCapture(Platform.UNKNOWN))
        assertThrows(IllegalArgumentException::class.java) {
            cookieCaptureConfig(Platform.UNKNOWN)
        }
    }
}
