package com.socialdl.src.core.common.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for string/duration/size formatting and clipboard URL normalization.
 */
class ExtensionsTest {

    // ---- ensureHttps ----

    @Test
    fun `blank and whitespace-only input stays empty`() {
        assertEquals("", "".ensureHttps())
        assertEquals("", "   ".ensureHttps())
        assertEquals("", "\n\t ".ensureHttps())
    }

    @Test
    fun `uppercase https scheme is normalized to lowercase`() {
        assertEquals("https://x.com", "HTTPS://x.com".ensureHttps())
        assertEquals("https://x.com", "HtTpS://x.com".ensureHttps())
    }

    @Test
    fun `http scheme is upgraded to https`() {
        assertEquals("https://x.com", "http://x.com".ensureHttps())
        assertEquals("https://x.com", "HTTP://x.com".ensureHttps())
    }

    @Test
    fun `dropped-leading-h typo is healed`() {
        assertEquals("https://x.com", "ttps://x.com".ensureHttps())
        assertEquals("https://x.com", "TTPS://x.com".ensureHttps())
    }

    @Test
    fun `bare domain gets an https prefix`() {
        assertEquals("https://x.com", "x.com".ensureHttps())
        assertEquals("https://x.com/path?q=1", "  x.com/path?q=1  ".ensureHttps())
    }

    @Test
    fun `already valid https url is unchanged`() {
        assertEquals("https://x.com/path", "https://x.com/path".ensureHttps())
    }

    // ---- toTimeString ----

    @Test
    fun `toTimeString formats null, non-positive, sub-hour, and multi-hour durations`() {
        assertEquals("0:00", null.toTimeString())
        assertEquals("0:00", (-10).toTimeString())
        assertEquals("0:00", 0.toTimeString())
        assertEquals("0:05", 5.toTimeString())
        assertEquals("1:05", 65.toTimeString())
        assertEquals("59:59", 3599.toTimeString())
        assertEquals("1:00:00", 3600.toTimeString())
        assertEquals("2:05:09", (2 * 3600 + 5 * 60 + 9).toTimeString())
    }

    // ---- toHumanReadableSize ----

    @Test
    fun `toHumanReadableSize formats null, non-positive, and byte-to-terabyte units`() {
        assertEquals("~ unknown", null.toHumanReadableSize())
        assertEquals("~ unknown", (-1L).toHumanReadableSize())
        assertEquals("~ unknown", 0L.toHumanReadableSize())
        assertEquals("512.0 B", 512L.toHumanReadableSize())
        assertEquals("1.0 KB", 1024L.toHumanReadableSize())
        assertEquals("1.5 MB", (1024L * 1024L * 3 / 2).toHumanReadableSize())
        assertEquals("2.0 GB", (2L * 1024L * 1024L * 1024L).toHumanReadableSize())
        assertEquals("1.0 TB", (1024L * 1024L * 1024L * 1024L).toHumanReadableSize())
    }
}
