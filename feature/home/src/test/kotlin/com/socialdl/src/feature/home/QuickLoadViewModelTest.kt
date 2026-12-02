package com.socialdl.src.feature.home

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.database.SocialDLDatabase
import com.socialdl.src.core.download.ChunkedDownloader
import com.socialdl.src.core.download.DownloadJobRepository
import com.socialdl.src.core.download.DownloadManager
import com.socialdl.src.core.download.DownloadWorkScheduler
import com.socialdl.src.core.download.MediaStoreExporter
import com.socialdl.src.core.download.MediaStoreGateway
import com.socialdl.src.core.download.QuickShareCache
import com.socialdl.src.core.download.QuickShareManager
import com.socialdl.src.core.download.StorageSpaceChecker
import com.socialdl.src.core.model.BatchDownloadEntry
import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.MediaFormat
import com.socialdl.src.core.model.MediaItem
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.settings.InMemorySettingsRepository
import com.socialdl.src.extraction.api.ExtractionError
import com.socialdl.src.extraction.api.ExtractionResult
import com.socialdl.src.extraction.api.ExtractorRegistry
import com.socialdl.src.extraction.api.MediaExtractor
import com.socialdl.src.extraction.api.PlatformCapabilities
import com.socialdl.src.feature.home.quickload.QuickLoadEvent
import com.socialdl.src.feature.home.quickload.QuickLoadSheetMode
import com.socialdl.src.feature.home.quickload.QuickLoadViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QuickLoadViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private lateinit var database: SocialDLDatabase
    private lateinit var scheduler: RecordingWorkScheduler
    private lateinit var ytExtractor: StubExtractor
    private lateinit var igExtractor: StubExtractor
    private lateinit var xExtractor: StubExtractor
    private lateinit var threadsExtractor: StubExtractor

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, SocialDLDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        scheduler = RecordingWorkScheduler()
        ytExtractor = StubExtractor(Platform.YOUTUBE, PlatformCapabilities(showsFormatPicker = true))
        igExtractor = StubExtractor(Platform.INSTAGRAM, PlatformCapabilities(showsFormatPicker = false))
        xExtractor = StubExtractor(Platform.TWITTER, PlatformCapabilities(showsFormatPicker = false))
        threadsExtractor = StubExtractor(Platform.THREADS, PlatformCapabilities(showsFormatPicker = false))
    }

    @After
    fun tearDown() {
        File(context.cacheDir, QuickShareCache.CACHE_DIR_NAME).deleteRecursively()
        database.close()
        Dispatchers.resetMain()
    }

    private data class Fixture(
        val viewModel: QuickLoadViewModel,
        val downloadManager: DownloadManager,
        val quickShareCache: QuickShareCache,
    )

    private fun buildFixture(
        availableBytes: Long = Long.MAX_VALUE,
        okHttpClient: OkHttpClient = OkHttpClient(),
    ): Fixture {
        val settings = InMemorySettingsRepository()
        val storageChecker = StorageSpaceChecker { availableBytes }
        val downloadManager = DownloadManager(
            context = context,
            jobRepository = DownloadJobRepository(database, database.downloadJobDao(), database.downloadDao()),
            settingsRepository = settings,
            workScheduler = scheduler,
            storageSpaceChecker = storageChecker,
        )
        val quickShareCache = QuickShareCache(context)
        val quickShareManager = QuickShareManager(
            appContext = context,
            chunkedDownloader = ChunkedDownloader(okHttpClient),
            mediaStoreExporter = MediaStoreExporter(NoopGateway()),
            downloadDao = database.downloadDao(),
            settingsRepository = settings,
            storageSpaceChecker = storageChecker,
            quickShareCache = quickShareCache,
        ).also { manager ->
            QuickShareManager::class.java.getDeclaredField("fileUriProvider").apply {
                isAccessible = true
                set(manager, { _: Context, file: File ->
                    Uri.parse("content://com.socialdl.src.fileprovider/quick_share/${file.name}")
                })
            }
        }
        return Fixture(
            viewModel = QuickLoadViewModel(
                appContext = context,
                extractorRegistry = ExtractorRegistry(setOf(ytExtractor, igExtractor, xExtractor, threadsExtractor)),
                downloadManager = downloadManager,
                quickShareManager = quickShareManager,
            ),
            downloadManager = downloadManager,
            quickShareCache = quickShareCache,
        )
    }

    private fun buildViewModel(availableBytes: Long = Long.MAX_VALUE): QuickLoadViewModel =
        buildFixture(availableBytes).viewModel

    @Test
    fun `YouTube single video opens FormatPicker and playlist opens Batch without row share`() = runTest(testDispatcher) {
        val viewModel = buildViewModel()

        val singleVideo = MediaItem(
            platform = Platform.YOUTUBE,
            sourceUrl = "https://www.youtube.com/watch?v=abc123",
            title = "Single Video",
            videoFormats = listOf(videoFormat("137", "1080p")),
        )
        ytExtractor.nextResult = ExtractionResult.Success(listOf(singleVideo))

        viewModel.loadUrl(singleVideo.sourceUrl)
        advanceUntilIdle()

        val singleMode = viewModel.uiState.value.mode
        assertTrue(singleMode is QuickLoadSheetMode.FormatPicker)
        assertEquals(singleVideo, (singleMode as QuickLoadSheetMode.FormatPicker).item)

        val playlistItems = listOf(
            MediaItem(
                platform = Platform.YOUTUBE,
                sourceUrl = "https://www.youtube.com/watch?v=v1",
                title = "Playlist Item 1",
                videoFormats = listOf(MediaFormat.PLACEHOLDER_BEST_VIDEO),
            ),
            MediaItem(
                platform = Platform.YOUTUBE,
                sourceUrl = "https://www.youtube.com/watch?v=v2",
                title = "Playlist Item 2",
                videoFormats = listOf(MediaFormat.PLACEHOLDER_BEST_VIDEO),
            ),
        )
        ytExtractor.nextResult = ExtractionResult.Success(playlistItems)

        viewModel.loadUrl("https://www.youtube.com/playlist?list=PL123")
        advanceUntilIdle()

        val playlistMode = viewModel.uiState.value.mode as QuickLoadSheetMode.Batch
        assertTrue(playlistMode.showsFormatPicker)
        assertFalse("YouTube playlist must not show row share button", playlistMode.enableRowShare)
        assertEquals(2, playlistMode.items.size)
    }

    @Test
    fun `Instagram, X, and Threads always open Batch sheet with row share enabled even for single post`() = runTest(testDispatcher) {
        val viewModel = buildViewModel()

        val singleIg = MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = "https://www.instagram.com/p/single/",
            title = "Single IG Post",
            imageFormats = listOf(imageFormat("img_1")),
        )
        igExtractor.nextResult = ExtractionResult.Success(listOf(singleIg))
        viewModel.loadUrl(singleIg.sourceUrl)
        advanceUntilIdle()

        val igMode = viewModel.uiState.value.mode as QuickLoadSheetMode.Batch
        assertFalse(igMode.showsFormatPicker)
        assertTrue("Non-YouTube Quick Load must enable row share button", igMode.enableRowShare)
        assertEquals(1, igMode.items.size)

        val xCarousel = listOf(
            MediaItem(
                platform = Platform.TWITTER,
                sourceUrl = "https://x.com/user/status/999",
                title = "X Post",
                isCarousel = true,
                carouselIndex = 1,
                imageFormats = listOf(imageFormat("img_1")),
            ),
            MediaItem(
                platform = Platform.TWITTER,
                sourceUrl = "https://x.com/user/status/999",
                title = "X Post",
                isCarousel = true,
                carouselIndex = 2,
                videoFormats = listOf(videoFormat("vid_2", "720p")),
            ),
        )
        xExtractor.nextResult = ExtractionResult.Success(xCarousel)
        viewModel.loadUrl("https://x.com/user/status/999")
        advanceUntilIdle()

        val xMode = viewModel.uiState.value.mode as QuickLoadSheetMode.Batch
        assertFalse(xMode.showsFormatPicker)
        assertTrue(xMode.enableRowShare)
        assertEquals(2, xMode.items.size)

        val singleThreads = MediaItem(
            platform = Platform.THREADS,
            sourceUrl = "https://www.threads.net/@user/post/xyz",
            title = "Threads Post",
            videoFormats = listOf(videoFormat("vid_1", "Video")),
        )
        threadsExtractor.nextResult = ExtractionResult.Success(listOf(singleThreads))
        viewModel.loadUrl(singleThreads.sourceUrl)
        advanceUntilIdle()

        val threadsMode = viewModel.uiState.value.mode as QuickLoadSheetMode.Batch
        assertFalse(threadsMode.showsFormatPicker)
        assertTrue(threadsMode.enableRowShare)
        assertEquals(1, threadsMode.items.size)
    }

    @Test
    fun `loadRequest skips duplicate extraction across rotation for same requestId`() = runTest(testDispatcher) {
        val viewModel = buildViewModel()
        val item = MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = "https://www.instagram.com/p/rotate/",
            title = "Rotate Test",
            imageFormats = listOf(imageFormat("img_1")),
        )
        igExtractor.nextResult = ExtractionResult.Success(listOf(item))

        viewModel.loadRequest(requestId = 42L, rawUrl = item.sourceUrl)
        advanceUntilIdle()
        viewModel.loadRequest(requestId = 42L, rawUrl = item.sourceUrl)
        advanceUntilIdle()

        assertEquals(1, igExtractor.extractCalls)
    }

    @Test
    fun `auth wall surfaces sign-in error state and batch download minimizes and closes`() = runBlocking {
        val (viewModel, downloadManager) = buildFixture()
        downloadManager.awaitStartupReconciled()

        igExtractor.nextResult = ExtractionResult.Error(
            ExtractionError.AuthWallDetected(Platform.INSTAGRAM, "Sign in required")
        )
        viewModel.loadUrl("https://www.instagram.com/p/private/")

        val authError = viewModel.uiState.value.mode as QuickLoadSheetMode.Error
        assertEquals(Platform.INSTAGRAM, authError.authWallPlatform)
        assertFalse(authError.canRetry)

        // Now load a valid post and confirm top Download minimizes sheet and closes.
        val format = imageFormat("img_1")
        val item = MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = "https://www.instagram.com/p/public/",
            title = "Public Post",
            imageFormats = listOf(format),
        )
        igExtractor.nextResult = ExtractionResult.Success(listOf(item))
        viewModel.loadUrl(item.sourceUrl)

        val eventDeferred = async(start = CoroutineStart.UNDISPATCHED) { viewModel.events.first() }
        viewModel.enqueueBatchDownload(listOf(BatchDownloadEntry(mediaItem = item, selectedFormat = format)))
        val event = withTimeout(5_000) { eventDeferred.await() }

        assertEquals(QuickLoadSheetMode.Dismissing, viewModel.uiState.value.mode)
        assertEquals(1, scheduler.enqueuedJobIds.size)
        assertTrue(event is QuickLoadEvent.ShowToastAndClose)
    }

    @Test
    fun `insufficient storage restores sheet mode and emits error toast without closing`() = runBlocking {
        val (viewModel, downloadManager) = buildFixture(availableBytes = 100L)
        downloadManager.awaitStartupReconciled()

        val hugeFormat = videoFormat("vid_1", "1080p").copy(approxSizeBytes = 500_000_000L)
        val item = MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = "https://www.instagram.com/p/huge/",
            title = "Huge Video",
            videoFormats = listOf(hugeFormat),
        )
        igExtractor.nextResult = ExtractionResult.Success(listOf(item))
        viewModel.loadUrl(item.sourceUrl)

        val eventDeferred = async(start = CoroutineStart.UNDISPATCHED) { viewModel.events.first() }
        viewModel.enqueueBatchDownload(listOf(BatchDownloadEntry(mediaItem = item, selectedFormat = hugeFormat)))
        val event = withTimeout(5_000) { eventDeferred.await() }

        assertTrue("Sheet should remain open on storage failure", viewModel.uiState.value.mode is QuickLoadSheetMode.Batch)
        assertTrue(event is QuickLoadEvent.ShowToast && event.message.contains("storage", ignoreCase = true))
    }

    @Test
    fun `re-tapping shareItem on prepared cached item re-pins file and avoids second HTTP download`() = runBlocking {
        val requestCount = AtomicInteger(0)
        val (viewModel, downloadManager, quickShareCache) = buildFixture(
            okHttpClient = syntheticMediaClient(requestCount),
        )
        downloadManager.awaitStartupReconciled()

        val item = MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = "https://www.instagram.com/p/share_reuse/",
            title = "Share Reuse",
            imageFormats = listOf(imageFormat("img_reuse")),
        )

        val firstEventDeferred = async(start = CoroutineStart.UNDISPATCHED) { viewModel.events.first() }
        viewModel.shareItem(item, itemKey = "row_1")
        val firstEvent = withTimeout(5_000) { firstEventDeferred.await() } as QuickLoadEvent.LaunchShareChooser
        val cachedFile = firstEvent.payload.cachedFile
        assertNotNull(cachedFile)
        assertTrue(cachedFile!!.exists())
        assertEquals(1, requestCount.get())

        // Closing chooser unpins the file; re-tapping must re-pin it without re-downloading.
        viewModel.onShareChooserClosed()

        val secondEventDeferred = async(start = CoroutineStart.UNDISPATCHED) { viewModel.events.first() }
        viewModel.shareItem(item, itemKey = "row_1")
        val secondEvent = withTimeout(5_000) { secondEventDeferred.await() } as QuickLoadEvent.LaunchShareChooser

        assertEquals(1, requestCount.get())
        assertEquals(firstEvent.payload.shareUri, secondEvent.payload.shareUri)
        assertEquals(cachedFile, secondEvent.payload.cachedFile)

        // While re-pinned (active share), an expired timestamp must survive cleanupStale().
        expireCacheFile(cachedFile)
        quickShareCache.cleanupStale()
        assertTrue("Re-pinned cached file must survive cleanupStale while active", cachedFile.exists())
    }

    @Test
    fun `onShareChooserClosed unpins active share payload without UI-held state`() = runBlocking {
        val requestCount = AtomicInteger(0)
        val (viewModel, downloadManager, quickShareCache) = buildFixture(
            okHttpClient = syntheticMediaClient(requestCount),
        )
        downloadManager.awaitStartupReconciled()

        val item = MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = "https://www.instagram.com/p/share_close/",
            title = "Share Close",
            imageFormats = listOf(imageFormat("img_close")),
        )

        val eventDeferred = async(start = CoroutineStart.UNDISPATCHED) { viewModel.events.first() }
        viewModel.shareItem(item, itemKey = "row_close")
        val event = withTimeout(5_000) { eventDeferred.await() } as QuickLoadEvent.LaunchShareChooser
        val cachedFile = event.payload.cachedFile!!

        // While active, cleanupStale must retain the pinned file even when expired.
        expireCacheFile(cachedFile)
        quickShareCache.cleanupStale()
        assertTrue("Active share payload must stay pinned before chooser closes", cachedFile.exists())

        // Calling no-arg onShareChooserClosed() unpins the VM-tracked payload.
        viewModel.onShareChooserClosed()
        expireCacheFile(cachedFile)
        quickShareCache.cleanupStale()
        assertFalse("Unpinned expired file must be swept after onShareChooserClosed()", cachedFile.exists())
    }

    @Test
    fun `deleting cached file externally before re-tap triggers fresh download`() = runBlocking {
        val requestCount = AtomicInteger(0)
        val (viewModel, downloadManager, _) = buildFixture(
            okHttpClient = syntheticMediaClient(requestCount),
        )
        downloadManager.awaitStartupReconciled()

        val item = MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = "https://www.instagram.com/p/share_deleted/",
            title = "Share Deleted",
            imageFormats = listOf(imageFormat("img_deleted")),
        )

        val firstEventDeferred = async(start = CoroutineStart.UNDISPATCHED) { viewModel.events.first() }
        viewModel.shareItem(item, itemKey = "row_deleted")
        val firstEvent = withTimeout(5_000) { firstEventDeferred.await() } as QuickLoadEvent.LaunchShareChooser
        val firstFile = firstEvent.payload.cachedFile!!
        assertEquals(1, requestCount.get())
        assertTrue(firstFile.exists())

        viewModel.onShareChooserClosed()
        assertTrue("External cache deletion should succeed", firstFile.delete())
        assertFalse(firstFile.exists())

        val secondEventDeferred = async(start = CoroutineStart.UNDISPATCHED) { viewModel.events.first() }
        viewModel.shareItem(item, itemKey = "row_deleted")
        val secondEvent = withTimeout(5_000) { secondEventDeferred.await() } as QuickLoadEvent.LaunchShareChooser
        val secondFile = secondEvent.payload.cachedFile!!

        assertEquals(2, requestCount.get())
        assertTrue("Freshly re-downloaded cached file must exist", secondFile.exists())
    }

    private fun syntheticMediaClient(
        requestCount: AtomicInteger,
        payloadBytes: ByteArray = "synthetic-media-bytes".toByteArray(),
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            requestCount.incrementAndGet()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Length", payloadBytes.size.toString())
                .body(payloadBytes.toResponseBody("image/jpeg".toMediaType()))
                .build()
        }
        .build()

    private fun expireCacheFile(file: File) {
        val expiredTimestamp = System.currentTimeMillis() - QuickShareCache.DEFAULT_FILE_TTL_MS - 60_000L
        assertTrue("Failed to backdate cache file timestamp", file.setLastModified(expiredTimestamp))
    }

    private fun videoFormat(id: String, label: String) = MediaFormat(
        id = id,
        kind = FormatKind.VIDEO,
        container = "MP4",
        label = label,
        directUrl = "https://cdn.example.com/$id.mp4",
        requiresMuxing = false,
    )

    private fun imageFormat(id: String) = MediaFormat(
        id = id,
        kind = FormatKind.IMAGE,
        container = "JPG",
        label = "Image",
        directUrl = "https://cdn.example.com/$id.jpg",
        requiresMuxing = false,
    )

    private class StubExtractor(
        override val platform: Platform,
        override val capabilities: PlatformCapabilities,
    ) : MediaExtractor {
        var extractCalls = 0
        var nextResult: ExtractionResult = ExtractionResult.Success(emptyList())
        override suspend fun extract(url: String): ExtractionResult {
            extractCalls++
            return nextResult
        }
    }

    private class RecordingWorkScheduler : DownloadWorkScheduler {
        val enqueuedJobIds = mutableListOf<String>()
        override suspend fun enqueue(jobId: String, wifiOnly: Boolean) {
            enqueuedJobIds += jobId
        }
        override suspend fun cancel(jobId: String) = Unit
    }

    private class NoopGateway : MediaStoreGateway {
        override fun insert(collection: Uri, values: ContentValues): Uri = Uri.parse("content://media/1")
        override fun openOutputStream(uri: Uri): OutputStream = ByteArrayOutputStream()
        override fun update(uri: Uri, values: ContentValues, selection: String?, selectionArgs: Array<String>?): Int = 1
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 1
        override fun createDocument(treeUri: Uri, mimeType: String, displayName: String): Uri = Uri.parse("content://doc/1")
        override fun deleteDocument(uri: Uri): Boolean = true
    }
}
