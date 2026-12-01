package com.socialdl.src.extraction.instagram

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InstagramExtractorTest {

    private lateinit var pythonEngine: RecordingPythonEngine
    private lateinit var cookieStore: FakeCookieStore
    private lateinit var extractor: InstagramExtractor

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        pythonEngine = RecordingPythonEngine()
        cookieStore = FakeCookieStore()
        extractor = InstagramExtractor(
            pythonEngine = pythonEngine,
            cookieStore = cookieStore,
            thumbnailCache = FakeThumbnailCache(),
            context = context,
        )
    }

    @Test
    fun `unsupported url fails before touching cookie store or python`() = runTest {
        val result = extractor.extract("https://www.youtube.com/watch?v=abc")

        assertTrue(result is ExtractionResult.Error)
        assertTrue((result as ExtractionResult.Error).cause is ExtractionError.UnsupportedUrl)
        assertTrue(pythonEngine.calls.isEmpty())
    }

    @Test
    fun `signed-in jar routes to gallery_dl_bridge with cookie path and user agent`() = runTest {
        cookieStore.cookiePath = "/tmp/instagram_cookies.txt"
        pythonEngine.resultJson = """
            {
              "shortcode": "ABC",
              "caption": "Hello",
              "owner": "alice",
              "items": [
                {"index": 1, "media_type": "video", "url": "https://cdn/v.mp4", "thumbnail_url": "https://cdn/p.jpg"}
              ]
            }
        """.trimIndent()

        val result = extractor.extract("instagram.com/reel/ABC/")

        assertTrue(result is ExtractionResult.Success)
        val item = (result as ExtractionResult.Success).items.single()
        assertEquals(Platform.INSTAGRAM, item.platform)
        assertEquals("Hello", item.title)

        val call = pythonEngine.calls.single()
        assertEquals("gallery_dl_bridge.extract", call.module)
        assertEquals("extract", call.function)
        assertEquals("https://instagram.com/reel/ABC/", call.args[0])
        assertEquals("/tmp/instagram_cookies.txt", call.args[1])
        assertTrue((call.args[2] as String).isNotBlank())
    }

    @Test
    fun `signed-out state routes to anonymous instaloader_bridge`() = runTest {
        cookieStore.cookiePath = null
        pythonEngine.resultJson = """
            {
              "shortcode": "XYZ",
              "caption": "Public photo",
              "owner": "bob",
              "items": [
                {"index": 1, "media_type": "image", "url": "https://cdn/photo.jpg"}
              ]
            }
        """.trimIndent()

        val result = extractor.extract("https://www.instagram.com/p/XYZ/")

        assertTrue(result is ExtractionResult.Success)
        val call = pythonEngine.calls.single()
        assertEquals("instaloader_bridge.extract", call.module)
        assertEquals(listOf<Any?>("https://www.instagram.com/p/XYZ/"), call.args)
    }

    @Test
    fun `empty items, error envelopes, and python exceptions map to typed errors without leaking tracebacks`() = runTest {
        pythonEngine.resultJson = """{"shortcode":"ABC","items":[]}"""
        val noMedia = extractor.extract("https://www.instagram.com/p/ABC/")
        assertTrue((noMedia as ExtractionResult.Error).cause is ExtractionError.NoDownloadableMedia)

        pythonEngine.resultJson = """{"error":"auth_wall","detail":"Sign in"}"""
        val authWall = extractor.extract("https://www.instagram.com/p/ABC/")
        val authErr = (authWall as ExtractionResult.Error).cause
        assertTrue(authErr is ExtractionError.AuthWallDetected)
        assertEquals(Platform.INSTAGRAM, (authErr as ExtractionError.AuthWallDetected).platform)

        pythonEngine.throwError = PythonExecutionException(traceback = "Traceback: secret internal line")
        val pyErr = extractor.extract("https://www.instagram.com/p/ABC/")
        val cause = (pyErr as ExtractionResult.Error).cause
        assertTrue(cause is ExtractionError.ParsingFailed)
        assertFalse(cause.message.contains("secret internal line"))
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
