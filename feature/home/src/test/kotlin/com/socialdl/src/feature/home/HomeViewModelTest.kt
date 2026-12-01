package com.socialdl.src.feature.home

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.common.util.UiMessage
import com.socialdl.src.core.database.SocialDLDatabase
import com.socialdl.src.core.download.DownloadJobRepository
import com.socialdl.src.core.download.DownloadManager
import com.socialdl.src.core.download.DownloadWorkScheduler
import com.socialdl.src.core.download.StorageSpaceChecker
import com.socialdl.src.core.model.BatchDownloadEntry
import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.MediaFormat
import com.socialdl.src.core.model.MediaItem
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.model.uiKey
import com.socialdl.src.core.settings.AppSettings
import com.socialdl.src.core.settings.SettingsRepository
import com.socialdl.src.extraction.api.ExtractionError
import com.socialdl.src.extraction.api.ExtractionResult
import com.socialdl.src.extraction.api.ExtractorRegistry
import com.socialdl.src.extraction.api.MediaExtractor
import com.socialdl.src.extraction.api.PlatformCapabilities
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HomeViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private lateinit var database: SocialDLDatabase
    private lateinit var scheduler: RecordingScheduler
    private lateinit var downloadManager: DownloadManager
    private lateinit var ytExtractor: StubExtractor
    private lateinit var igExtractor: StubExtractor
    private lateinit var viewModel: HomeViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, SocialDLDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        scheduler = RecordingScheduler()
        downloadManager = buildDownloadManager(availableBytes = Long.MAX_VALUE)
        ytExtractor = StubExtractor(
            platform = Platform.YOUTUBE,
            capabilities = PlatformCapabilities(showsFormatPicker = true),
        )
        igExtractor = StubExtractor(
            platform = Platform.INSTAGRAM,
            capabilities = PlatformCapabilities(showsFormatPicker = false),
        )
        viewModel = HomeViewModel(
            appContext = context,
            extractorRegistry = ExtractorRegistry(setOf(ytExtractor, igExtractor)),
            downloadManager = downloadManager,
        )
    }

    @After
    fun tearDown() {
        database.close()
        Dispatchers.resetMain()
    }

    private fun buildDownloadManager(availableBytes: Long): DownloadManager = DownloadManager(
        context = context,
        jobRepository = DownloadJobRepository(database, database.downloadJobDao(), database.downloadDao()),
        settingsRepository = FakeSettingsRepository(),
        workScheduler = scheduler,
        storageSpaceChecker = StorageSpaceChecker { availableBytes },
    )

    @Test
    fun `submitQuery rejects unsupported links and handles missing extractor`() = runTest(testDispatcher) {
        val messages = mutableListOf<UiMessage>()
        val job = launch(testDispatcher) { viewModel.messages.toList(messages) }

        viewModel.submitQuery("   ")
        assertTrue(messages.isEmpty())

        viewModel.submitQuery("https://example.com/not-supported")
        assertTrue(messages.last().isError)
        assertTrue(messages.last().message.contains("Unsupported link", ignoreCase = true))

        // Twitter has no extractor registered in this test fixture.
        viewModel.submitQuery("https://x.com/user/status/123")
        assertTrue(messages.last().isError)
        assertTrue(messages.last().message.contains("TWITTER", ignoreCase = true))

        job.cancel()
    }

    @Test
    fun `submitQuery populates items, deduplicates uiKeys, clears query, and sets showsFormatPicker`() = runTest(testDispatcher) {
        val item = sampleItem(Platform.INSTAGRAM, "https://www.instagram.com/p/abc/", title = "Photo")
        igExtractor.result = ExtractionResult.Success(listOf(item, item)) // duplicate uiKey

        viewModel.onQueryChange("https://www.instagram.com/p/abc/")
        viewModel.submitQuery("https://www.instagram.com/p/abc/")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isLoading)
        assertEquals("", state.query)
        assertFalse(state.showsFormatPicker)
        assertEquals(1, state.mediaItems.size)
        assertEquals("Photo", state.mediaItems.single().title)
    }

    @Test
    fun `onSharedUrlReceived populates query and triggers extraction`() = runTest(testDispatcher) {
        val url = "https://www.youtube.com/watch?v=shared123"
        val item = sampleItem(Platform.YOUTUBE, url, title = "Shared Video")
        ytExtractor.result = ExtractionResult.Success(listOf(item))

        viewModel.onSharedUrlReceived("  $url  ")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isLoading)
        assertEquals("", state.query)
        assertEquals(1, state.mediaItems.size)
        assertEquals("Shared Video", state.mediaItems.single().title)
    }

    @Test
    fun `onSharedUrlReceived keeps unsupported text in query and posts error`() = runTest(testDispatcher) {
        val messages = mutableListOf<UiMessage>()
        val job = launch(testDispatcher) { viewModel.messages.toList(messages) }

        viewModel.onSharedUrlReceived("https://example.com/unsupported")
        advanceUntilIdle()

        assertEquals("https://example.com/unsupported", viewModel.uiState.value.query)
        assertTrue(messages.last().isError)
        job.cancel()
    }

    @Test
    fun `auth wall sets recapture state and onAuthSignInCompleted auto-retries extraction`() = runTest(testDispatcher) {
        val url = "https://www.youtube.com/watch?v=restricted"
        ytExtractor.result = ExtractionResult.Error(ExtractionError.AuthWallDetected(Platform.YOUTUBE, "Sign in"))

        viewModel.submitQuery(url)
        advanceUntilIdle()

        assertEquals(url, viewModel.uiState.value.authWallUrl)
        assertEquals(Platform.YOUTUBE, viewModel.uiState.value.authWallPlatform)

        // Now user completes sign-in -> auto-retry succeeds and clears auth wall state.
        ytExtractor.result = ExtractionResult.Success(listOf(sampleItem(Platform.YOUTUBE, url, title = "Unlocked")))
        viewModel.onAuthSignInCompleted()
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.authWallUrl)
        assertNull(viewModel.uiState.value.authWallPlatform)
        assertEquals("Unlocked", viewModel.uiState.value.mediaItems.single().title)
    }

    @Test
    fun `resolveItemFormats resolves placeholder, updates matching card, and clears spinner`() = runTest(testDispatcher) {
        val url = "https://www.youtube.com/watch?v=vid1"
        val placeholder = MediaItem(
            platform = Platform.YOUTUBE,
            sourceUrl = url,
            title = "Track 1",
            carouselIndex = 1,
            videoFormats = listOf(MediaFormat.PLACEHOLDER_BEST_VIDEO),
        )
        ytExtractor.result = ExtractionResult.Success(listOf(placeholder))
        viewModel.submitQuery(url)
        advanceUntilIdle()

        val concrete = sampleItem(Platform.YOUTUBE, url, title = "Track 1")
        ytExtractor.result = ExtractionResult.Success(listOf(concrete))
        var callbackItem: MediaItem? = null

        viewModel.resolveItemFormats(placeholder, placeholder.uiKey()) { resolved ->
            callbackItem = resolved
        }
        advanceUntilIdle()

        assertNull(viewModel.resolvingItemId.value)
        assertFalse(callbackItem!!.isPlaceholder)
        assertEquals(1, callbackItem!!.carouselIndex)
        assertFalse(viewModel.uiState.value.mediaItems.single().isPlaceholder)
    }

    @Test
    fun `startDirectDownload, enqueueSingleDownload, and enqueueBatchDownload handle success and insufficient storage`() = runBlocking {
        downloadManager.awaitStartupReconciled()

        val noFormats = MediaItem(Platform.INSTAGRAM, "https://instagram.com/p/empty/", "Empty")
        val noMediaMsg = async(start = CoroutineStart.UNDISPATCHED) { viewModel.messages.first() }
        viewModel.startDirectDownload(noFormats)
        assertTrue(withTimeout(5_000) { noMediaMsg.await() }.isError)

        val item = sampleItem(Platform.YOUTUBE, "https://youtube.com/watch?v=ok", title = "Clip")
        val queuedMsg = async(start = CoroutineStart.UNDISPATCHED) { viewModel.messages.first() }
        viewModel.startDirectDownload(item)
        assertFalse(withTimeout(5_000) { queuedMsg.await() }.isError)
        assertEquals(1, scheduler.enqueued.size)

        // Insufficient storage posts error message without enqueueing.
        val tightManager = buildDownloadManager(availableBytes = 100L)
        tightManager.awaitStartupReconciled()
        val tightVm = HomeViewModel(context, ExtractorRegistry(setOf(ytExtractor)), tightManager)
        val bigFormat = VIDEO_FORMAT.copy(approxSizeBytes = 5_000L)

        val singleErr = async(start = CoroutineStart.UNDISPATCHED) { tightVm.messages.first() }
        tightVm.enqueueSingleDownload(item, bigFormat)
        val singleMessage = withTimeout(5_000) { singleErr.await() }
        assertTrue(singleMessage.isError)
        assertTrue(singleMessage.message.contains("storage", ignoreCase = true))

        val batchErr = async(start = CoroutineStart.UNDISPATCHED) { tightVm.messages.first() }
        tightVm.enqueueBatchDownload(listOf(BatchDownloadEntry(item, bigFormat)))
        assertTrue(withTimeout(5_000) { batchErr.await() }.isError)
    }

    private fun sampleItem(platform: Platform, url: String, title: String) = MediaItem(
        platform = platform,
        sourceUrl = url,
        title = title,
        videoFormats = listOf(VIDEO_FORMAT),
    )

    private class StubExtractor(
        override val platform: Platform,
        override val capabilities: PlatformCapabilities = PlatformCapabilities(),
    ) : MediaExtractor {
        var result: ExtractionResult = ExtractionResult.Success(emptyList())
        override suspend fun extract(url: String): ExtractionResult = result
    }

    private class RecordingScheduler : DownloadWorkScheduler {
        val enqueued = mutableListOf<String>()
        override suspend fun enqueue(jobId: String, wifiOnly: Boolean) { enqueued += jobId }
        override suspend fun cancel(jobId: String) = Unit
    }

    private class FakeSettingsRepository : SettingsRepository {
        override val appSettings: Flow<AppSettings> = MutableStateFlow(AppSettings())
        override val maxConcurrentDownloads: Flow<Int> = MutableStateFlow(2)
        override val wifiOnlyDownloads: Flow<Boolean> = MutableStateFlow(false)
        override val forceH264Transcode: Flow<Boolean> = MutableStateFlow(false)
        override val startupPermissionsRequested: Flow<Boolean> = MutableStateFlow(true)
        override suspend fun setMaxConcurrentDownloads(max: Int) = Unit
        override suspend fun setWifiOnlyDownloads(wifiOnly: Boolean) = Unit
        override suspend fun setForceH264Transcode(force: Boolean) = Unit
        override suspend fun setStartupPermissionsRequested(requested: Boolean) = Unit
        override suspend fun setAudioFolderUri(uri: String?) = Unit
        override suspend fun setVideoFolderUri(uri: String?) = Unit
        override suspend fun setImageFolderUri(uri: String?) = Unit
        override suspend fun setCheckAvailableStorage(enabled: Boolean) = Unit
        override suspend fun setTrimFilenames(enabled: Boolean) = Unit
        override suspend fun setMaxConcurrentFragments(max: Int) = Unit
        override suspend fun setUseCookies(enabled: Boolean) = Unit
        override suspend fun setPlatformCookieEnabled(platform: Platform, enabled: Boolean) = Unit
    }

    private companion object {
        val VIDEO_FORMAT = MediaFormat(
            id = "18",
            kind = FormatKind.VIDEO,
            container = "MP4",
            label = "720P",
            directUrl = "https://cdn.example/video.mp4",
        )
    }
}
