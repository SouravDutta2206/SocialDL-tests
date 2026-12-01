package com.socialdl.src.core.cookies

import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.settings.AppSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the pure cookie gating predicate (§2.6): the global toggle must
 * be on AND the platform must not be individually disabled.
 */
class CookieStoreGatingTest {

    @Test
    fun globalToggleEnabled_allowsEveryPlatform() {
        val settings = AppSettings(useCookies = true, disabledCookiePlatforms = emptySet())
        Platform.entries.forEach { platform ->
            assertTrue(platform.name, shouldUseCookiesForPlatform(settings, platform))
        }
    }

    @Test
    fun globalToggleDisabled_blocksAllPlatformsEvenWhenIndividuallyEnabled() {
        val settings = AppSettings(useCookies = false, disabledCookiePlatforms = emptySet())
        Platform.entries.forEach { platform ->
            assertFalse(platform.name, shouldUseCookiesForPlatform(settings, platform))
        }
    }

    @Test
    fun perPlatformDisabled_blocksOnlyThatPlatform() {
        val settings = AppSettings(
            useCookies = true,
            disabledCookiePlatforms = setOf(Platform.INSTAGRAM)
        )
        assertFalse(shouldUseCookiesForPlatform(settings, Platform.INSTAGRAM))
        assertTrue(shouldUseCookiesForPlatform(settings, Platform.YOUTUBE))
        assertTrue(shouldUseCookiesForPlatform(settings, Platform.TWITTER))
        assertTrue(shouldUseCookiesForPlatform(settings, Platform.THREADS))
    }

    @Test
    fun multiplePlatformsDisabled_blocksAllOfThem() {
        val settings = AppSettings(
            useCookies = true,
            disabledCookiePlatforms = setOf(Platform.INSTAGRAM, Platform.TWITTER)
        )
        assertFalse(shouldUseCookiesForPlatform(settings, Platform.INSTAGRAM))
        assertFalse(shouldUseCookiesForPlatform(settings, Platform.TWITTER))
        assertTrue(shouldUseCookiesForPlatform(settings, Platform.YOUTUBE))
        assertTrue(shouldUseCookiesForPlatform(settings, Platform.THREADS))
    }
}
