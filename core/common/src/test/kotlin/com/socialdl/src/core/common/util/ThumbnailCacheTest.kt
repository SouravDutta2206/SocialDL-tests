package com.socialdl.src.core.common.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import java.io.File

/**
 * JVM tests for ThumbnailCache (R-H.4): .tmp-aware cap eviction, the per-hash lock
 * that serializes concurrent stores of the same URL, and thumbnail extension
 * resolution (MIME first, URL path as fallback).
 */
class ThumbnailCacheTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var dir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dir = temp.newFolder("cache")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun newCache(): ThumbnailCache = ThumbnailCache(null, OkHttpClient()).apply { useDirectoryForTest(dir) }

    private fun enqueueImage(body: ByteArray, code: Int = 200) {
        server.enqueue(
            MockResponse()
                .setResponseCode(code)
                .addHeader("Content-Type", "image/jpeg")
                .setBody(Buffer().write(body))
        )
    }

    private fun bytesOf(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    @Test
    fun store_downloadsAndCachesFile() {
        enqueueImage(bytesOf("JPEGDATA"))
        val cache = newCache()
        val url = server.url("/t.jpg").toString()

        val uri = runBlocking { cache.store(url) }

        val files = dir.listFiles { _, name -> !name.endsWith(".tmp") }!!.toList()
        assertEquals(1, files.size)
        assertEquals("JPEGDATA", files[0].readText())
        assertEquals("file://${files[0].absolutePath}", uri)
    }

    @Test
    fun store_concurrentSameUrl_storesExactlyOneFile() {
        enqueueImage(bytesOf("JPEGDATA"))
        val cache = newCache()
        val url = server.url("/race.jpg").toString()

        val (a, b) = runBlocking {
            val first = async(Dispatchers.IO) { cache.store(url) }
            val second = async(Dispatchers.IO) { cache.store(url) }
            first.await() to second.await()
        }

        val files = dir.listFiles { _, name -> !name.endsWith(".tmp") }!!.toList()
        assertEquals(1, files.size)
        assertEquals(a, b)
    }

    @Test
    fun store_fallsBackToSourceUrlOnServerError() {
        enqueueImage(ByteArray(0), code = 500)
        val cache = newCache()
        val url = server.url("/oops.jpg").toString()

        val uri = runBlocking { cache.store(url) }

        assertEquals(url, uri)
        assertEquals(0, dir.listFiles()?.size)
    }

    @Test
    fun store_passthroughForNonHttpSchemes() {
        val cache = newCache()

        val fileUri = runBlocking { cache.store("file:///tmp/x.jpg") }
        assertEquals("file:///tmp/x.jpg", fileUri)
    }

    @Test
    fun extensionFor_prefersTheResponseMimeOverTheUrlExtension() {
        val cache = newCache()

        // A CDN can serve WebP/JPEG bytes from a ".png" URL; the MIME wins.
        assertEquals("webp", cache.extensionFor("image/webp", "https://x/a.png"))
        assertEquals("jpg", cache.extensionFor("image/jpeg", "https://x/a.png"))
        assertEquals("png", cache.extensionFor("image/png", "https://x/a.webp"))
        assertEquals("gif", cache.extensionFor("image/gif", "https://x/a.jpg"))
    }

    @Test
    fun extensionFor_fallsBackToTheUrlPathWhenMimeIsEmptyOrUnknown() {
        val cache = newCache()

        // Only the URL *path* counts: query values must not pick the extension.
        assertEquals("webp", cache.extensionFor("", "https://x/a.webp?fmt=png"))
        assertEquals("png", cache.extensionFor("", "https://x/a.png#frag"))
        assertEquals("jpg", cache.extensionFor("application/octet-stream", "https://x/a.jpeg"))
        assertEquals("jpg", cache.extensionFor("", "https://x/no-extension"))
        assertEquals("jpg", cache.extensionFor("", "https://x/a.bin"))
    }

    @Test
    fun enforceCacheCap_neverEvictsTempFiles() {
        val cache = newCache()
        cache.maxCacheSizeBytes = 1_000L
        // Initialize the directory once so the startup cleanup of stale .tmp files
        // (deliberately aggressive for real crash leftovers) does not remove the
        // fixture this test is about to create.
        cache.enforceCacheCap()

        // Order: .tmp is the OLDEST — it must survive because eviction skips .tmp.
        File(dir, "old.tmp").apply { writeText("t") }.setLastModified(1_000L)
        File(dir, "hash_a.jpg").apply { writeText("x".repeat(600)) }.setLastModified(2_000L)
        File(dir, "hash_b.jpg").apply { writeText("x".repeat(600)) }.setLastModified(3_000L)

        cache.enforceCacheCap()

        assertTrue(File(dir, "old.tmp").exists())
        assertTrue(File(dir, "hash_b.jpg").exists()) // newest non-tmp survives
        assertFalse(File(dir, "hash_a.jpg").exists()) // oldest non-tmp evicted
    }

    @Test
    fun enforceCacheCap_capNotReachedLeavesEverything() {
        val cache = newCache()
        val tmp = File(dir, "hash_b.tmp").apply { writeText("y") }
        File(dir, "hash_a.jpg").writeText("x".repeat(100))

        cache.enforceCacheCap()

        assertTrue(File(dir, "hash_a.jpg").exists())
        assertTrue(tmp.exists())
    }

    @Test
    fun store_recoversWhenTheCacheDirectoryIsDeletedMidSession() {
        val cache = newCache()
        enqueueImage(bytesOf("FIRST"))
        val first = runBlocking { cache.store(server.url("/one.jpg").toString()) }
        assertTrue(first!!.startsWith("file://"))

        // Simulate the OS clearing the app cache while the process keeps running.
        assertTrue(dir.deleteRecursively())

        enqueueImage(bytesOf("SECOND"))
        val second = runBlocking { cache.store(server.url("/two.jpg").toString()) }

        assertTrue("a store after a cache clear must not return the raw URL: $second", second!!.startsWith("file://"))
        assertTrue(File(second.removePrefix("file://")).exists())
    }

    @Test
    fun enforceCacheCap_protectedFileIsNotEvictedByItsOwnStore() {
        val cache = newCache()
        cache.maxCacheSizeBytes = 100L
        // Initialize the directory (and its startup temp cleanup) first.
        cache.enforceCacheCap()

        val protected = File(dir, "hash_new.jpg").apply { writeText("n".repeat(60)) }
        protected.setLastModified(1_000L) // oldest: eviction would start here
        val other = File(dir, "hash_old.jpg").apply { writeText("o".repeat(60)) }
        other.setLastModified(2_000L)

        cache.enforceCacheCap(protectedFile = protected)

        assertTrue("the just-stored file must survive its own cap check", protected.exists())
        assertFalse("another file is evicted to get back under the cap", other.exists())
    }

    @Test
    fun enforceCacheCap_defaultArgumentKeepsExistingCallSitesWorking() {
        val cache = newCache()
        cache.maxCacheSizeBytes = 100L
        cache.enforceCacheCap()

        File(dir, "a.jpg").apply { writeText("x".repeat(60)) }.setLastModified(1_000L)
        File(dir, "b.jpg").apply { writeText("x".repeat(60)) }.setLastModified(2_000L)

        cache.enforceCacheCap()

        assertFalse(File(dir, "a.jpg").exists())
        assertTrue(File(dir, "b.jpg").exists())
    }
}
