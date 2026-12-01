package com.socialdl.src.extraction.twitter

import android.net.Uri
import com.socialdl.src.core.common.util.ThumbnailCache
import com.socialdl.src.core.cookies.CookieStore
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.python.PythonEngine
import com.socialdl.src.core.python.PythonExecutionException
import com.socialdl.src.extraction.api.ExtractionError
import com.socialdl.src.extraction.api.ExtractionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TwitterExtractorTest {

    private lateinit var pythonEngine: RecordingPythonEngine
    private lateinit var cookieStore: FakeCookieStore
    private lateinit var extractor: TwitterExtractor

    @Before
    fun setUp() {
        pythonEngine = RecordingPythonEngine()
        cookieStore = FakeCookieStore()
        extractor = TwitterExtractor(
            pythonEngine = pythonEngine,
            cookieStore = cookieStore,
            thumbnailCache = FakeThumbnailCache(),
        )
    }

    @Test
    fun `unsupported url returns UnsupportedUrl without invoking python`() = runTest {
        val result = extractor.extract("https://www.instagram.com/p/abc/")

        assertTrue(result is ExtractionResult.Error)
        assertTrue((result as ExtractionResult.Error).cause is ExtractionError.UnsupportedUrl)
        assertTrue(pythonEngine.calls.isEmpty())
    }

    @Test
    fun `passes normalized url and optional cookie path to twitter_bridge and maps media`() = runTest {
        cookieStore.cookiePath = "/tmp/twitter.txt"
        pythonEngine.resultJson = """
            {
              "shortcode": "123",
              "caption": "Clip",
              "owner": "alice",
              "engine": "gallery-dl",
              "items": [
                {
                  "index": 1,
                  "media_type": "video",
                  "url": "https://video.twimg.com/clip.mp4",
                  "thumbnail_url": "https://pbs.twimg.com/poster.jpg",
                  "variants": [
                    {"url": "https://video.twimg.com/clip.mp4", "res_label": "720p", "quality": "1280x720", "width": 1280, "height": 720}
                  ]
                }
              ]
            }
        """.trimIndent()

        val result = extractor.extract("x.com/alice/status/123")

        assertTrue(result is ExtractionResult.Success)
        val item = (result as ExtractionResult.Success).items.single()
        assertEquals(Platform.TWITTER, item.platform)
        assertEquals("Clip", item.title)

        val call = pythonEngine.calls.single()
        assertEquals("twitter_bridge.extract", call.module)
        assertEquals(listOf<Any?>("https://x.com/alice/status/123", "/tmp/twitter.txt"), call.args)
    }

    @Test
    fun `empty items, error envelopes, and python exceptions map to typed errors`() = runTest {
        pythonEngine.resultJson = """{"shortcode":"123","items":[]}"""
        val empty = extractor.extract("https://x.com/alice/status/123")
        assertTrue((empty as ExtractionResult.Error).cause is ExtractionError.NoDownloadableMedia)

        pythonEngine.resultJson = """{"error":"rate_limited","detail":"429"}"""
        val rateLimited = extractor.extract("https://x.com/alice/status/123")
        assertTrue((rateLimited as ExtractionResult.Error).cause is ExtractionError.RateLimited)

        pythonEngine.throwError = PythonExecutionException(traceback = "Traceback: private details")
        val pyErr = extractor.extract("https://x.com/alice/status/123")
        val cause = (pyErr as ExtractionResult.Error).cause
        assertTrue(cause is ExtractionError.ParsingFailed)
        assertFalse(cause.message.contains("private details"))
    }

    private data class Call(val module: String, val function: String, val args: List<Any?>)

    private class RecordingPythonEngine : PythonEngine(Dispatchers.Unconfined) {
        val calls = mutableListOf<Call>()
        var resultJson: String = "{}"
        var throwError: Throwable? = null

        override suspend fun <T> run(
            module: String,
            function: String,
            vararg args: Any?,
            timeoutMs: Long,
            redactArgs: Boolean,
            parse: (String) -> T,
        ): T {
            calls += Call(module, function, args.toList())
            throwError?.let { throw it }
            return parse(resultJson)
        }
    }

    private class FakeThumbnailCache : ThumbnailCache(null, OkHttpClient()) {
        override suspend fun store(sourceUrl: String?): String? = sourceUrl
    }

    private class FakeCookieStore : CookieStore {
        var cookiePath: String? = null
        override fun jarState(platform: Platform): CookieStore.JarState? =
            cookiePath?.let { CookieStore.JarState(0L) }
        override suspend fun save(platform: Platform, jarContent: String) = Unit
        override suspend fun clear(platform: Platform) = Unit
        override suspend fun importNetscapeFile(platform: Platform, uri: Uri): String? = null
        override suspend fun exportNetscapeFile(platform: Platform, uri: Uri): String? = null
        override suspend fun <T> withCookieFile(platform: Platform, block: suspend (String?) -> T): T =
            block(cookiePath)
    }
}
