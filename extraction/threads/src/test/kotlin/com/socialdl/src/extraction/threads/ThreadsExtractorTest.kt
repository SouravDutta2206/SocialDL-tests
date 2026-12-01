package com.socialdl.src.extraction.threads

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.common.util.ThumbnailCache
import com.socialdl.src.core.cookies.CookieStore
import com.socialdl.src.core.model.Platform
import com.socialdl.src.extraction.api.ExtractionError
import com.socialdl.src.extraction.api.ExtractionResult
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ThreadsExtractorTest {

    private lateinit var extractor: ThreadsExtractor

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        extractor = ThreadsExtractor(
            context = context,
            cookieStore = NoOpCookieStore(),
            thumbnailCache = FakeThumbnailCache(),
        )
    }

    @Test
    fun `unsupported url returns UnsupportedUrl`() = runTest {
        val result = extractor.extract("https://www.youtube.com/watch?v=123")

        assertTrue(result is ExtractionResult.Error)
        assertTrue((result as ExtractionResult.Error).cause is ExtractionError.UnsupportedUrl)
    }

    @Test
    fun `decodeAndMap maps valid media, loginWall, script error, text-only, and malformed json`() = runTest {
        val url = "https://www.threads.com/@alice/post/ABC123"

        val ok = extractor.decodeAndMap(
            """{"status":"ok","kind":"photo","author":"@alice","caption":"Hi","items":[{"kind":"photo","url":"https://cdn/p.jpg","w":1080,"h":1080}]}""",
            url,
        )
        assertTrue(ok is ExtractionResult.Success)
        assertEquals(1, (ok as ExtractionResult.Success).items.size)

        val loginWall = extractor.decodeAndMap(
            """{"status":"no_media","kind":"none","loginWall":true,"items":[]}""",
            url,
        )
        val authErr = (loginWall as ExtractionResult.Error).cause
        assertTrue(authErr is ExtractionError.AuthWallDetected)
        assertEquals(Platform.THREADS, (authErr as ExtractionError.AuthWallDetected).platform)

        val scriptError = extractor.decodeAndMap(
            """{"status":"error","kind":"none","loginWall":false,"items":[]}""",
            url,
        )
        assertTrue((scriptError as ExtractionResult.Error).cause is ExtractionError.ParsingFailed)

        val textOnly = extractor.decodeAndMap(
            """{"status":"no_media","kind":"none","loginWall":false,"items":[]}""",
            url,
        )
        assertTrue((textOnly as ExtractionResult.Error).cause is ExtractionError.NoDownloadableMedia)

        val malformed = extractor.decodeAndMap("not json", url)
        assertTrue((malformed as ExtractionResult.Error).cause is ExtractionError.ParsingFailed)
    }

    private class FakeThumbnailCache : ThumbnailCache(null, OkHttpClient()) {
        override suspend fun store(sourceUrl: String?): String? = sourceUrl
    }

    private class NoOpCookieStore : CookieStore {
        override fun jarState(platform: Platform): CookieStore.JarState? = null
        override suspend fun save(platform: Platform, jarContent: String) = Unit
        override suspend fun clear(platform: Platform) = Unit
        override suspend fun importNetscapeFile(platform: Platform, uri: Uri): String? = null
        override suspend fun exportNetscapeFile(platform: Platform, uri: Uri): String? = null
        override suspend fun <T> withCookieFile(platform: Platform, block: suspend (String?) -> T): T = block(null)
    }
}
