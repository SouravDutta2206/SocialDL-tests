package com.socialdl.src.feature.downloads

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.common.util.UiMessage
import com.socialdl.src.core.database.SocialDLDatabase
import com.socialdl.src.core.database.entity.DownloadHistoryEntity
import com.socialdl.src.core.database.entity.DownloadJobEntity
import com.socialdl.src.core.download.DownloadEvent
import com.socialdl.src.core.download.DownloadEventBus
import com.socialdl.src.core.download.DownloadJobRepository
import com.socialdl.src.core.download.DownloadManager
import com.socialdl.src.core.download.DownloadWorkScheduler
import com.socialdl.src.core.download.StorageSpaceChecker
import com.socialdl.src.core.model.DownloadStatus
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.settings.AppSettings
import com.socialdl.src.core.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadsViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private lateinit var database: SocialDLDatabase
    private lateinit var jobRepository: DownloadJobRepository
    private lateinit var scheduler: RecordingScheduler
    private lateinit var downloadManager: DownloadManager
    private lateinit var eventBus: DownloadEventBus

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, SocialDLDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        jobRepository = DownloadJobRepository(database, database.downloadJobDao(), database.downloadDao())
        scheduler = RecordingScheduler()
        downloadManager = DownloadManager(
            context = context,
            jobRepository = jobRepository,
            settingsRepository = FakeSettingsRepository(),
            workScheduler = scheduler,
            storageSpaceChecker = StorageSpaceChecker { Long.MAX_VALUE },
        )
        runBlocking { downloadManager.awaitStartupReconciled() }
        eventBus = DownloadEventBus()
    }

    @After
    fun tearDown() {
        database.close()
        Dispatchers.resetMain()
    }

    private fun createViewModel() = DownloadsViewModel(
        context = context,
        downloadManager = downloadManager,
        downloadDao = database.downloadDao(),
        eventBus = eventBus,
    )

    @Test
    fun `emits completion toast when DownloadEvent Completed arrives`() = runBlocking {
        val vm = createViewModel()
        val messages = mutableListOf<UiMessage>()
        val collector = launch(mainDispatcher) { vm.messages.toList(messages) }

        eventBus.emit(DownloadEvent.Completed("j1", "My Video", "file:///v.mp4", 1024L))

        assertEquals(1, messages.size)
        assertFalse(messages.single().isError)
        assertTrue(messages.single().message.contains("My Video"))
        collector.cancel()
    }

    @Test
    fun `cancelTask routes FAILED to removeFailedJob and active statuses to cancelDownload`() = runBlocking {
        val vm = createViewModel()
        jobRepository.insertJob(jobEntity("active-1", DownloadStatus.DOWNLOADING))
        jobRepository.insertJob(jobEntity("failed-1", DownloadStatus.FAILED))

        vm.cancelTask("active-1", DownloadStatus.DOWNLOADING)
        vm.cancelTask("failed-1", DownloadStatus.FAILED)

        assertNull(jobRepository.getJob("active-1"))
        assertNull(jobRepository.getJob("failed-1"))
        assertTrue("active-1" in scheduler.cancelled)
        assertFalse("failed-1" in scheduler.cancelled)
    }

    @Test
    fun `deleteHistory removes file and database row`() = runBlocking {
        val file = temp.newFile("saved.mp4").apply { writeText("video") }
        val item = historyEntity("h1", file.toURI().toString())
        database.downloadDao().insertHistory(item)
        val vm = createViewModel()

        vm.deleteHistory(item)

        withTimeout(5_000) {
            while (database.downloadDao().getHistoryById("h1") != null) delay(20)
        }
        assertFalse(file.exists())
        assertNull(database.downloadDao().getHistoryById("h1"))
    }

    @Test
    fun `purgeStaleRecords marks missing files on first miss, clears recovered files, and purges expired rows`() = runBlocking {
        val existingFile = temp.newFile("present.mp4").apply { writeText("ok") }
        val missingPath = File(temp.root, "missing-new.mp4").toURI().toString()
        val expiredPath = File(temp.root, "missing-old.mp4").toURI().toString()
        val twoDaysAgo = System.currentTimeMillis() - (48L * 60 * 60 * 1000L)

        database.downloadDao().insertHistory(
            historyEntity("recovered", existingFile.toURI().toString(), missingSince = twoDaysAgo)
        )
        database.downloadDao().insertHistory(
            historyEntity("first-miss", missingPath, missingSince = null)
        )
        database.downloadDao().insertHistory(
            historyEntity("expired", expiredPath, missingSince = twoDaysAgo)
        )

        // Constructing the ViewModel triggers the initial purgeStaleRecords() pass.
        createViewModel()

        withTimeout(5_000) {
            while (database.downloadDao().getHistoryById("expired") != null ||
                database.downloadDao().getHistoryById("first-miss")?.missingSince == null ||
                database.downloadDao().getHistoryById("recovered")?.missingSince != null
            ) {
                delay(20)
            }
        }

        assertNull("recovered item must clear missingSince", database.downloadDao().getHistoryById("recovered")?.missingSince)
        assertNotNull("first miss must be flagged, not deleted", database.downloadDao().getHistoryById("first-miss")?.missingSince)
        assertNull("row missing beyond 24h grace period must be purged", database.downloadDao().getHistoryById("expired"))
    }

    @Test
    fun `uiState combines active jobs and existing history files while hiding non-failed duplicates`() = runBlocking {
        val existingFile = temp.newFile("done.mp4").apply { writeText("bytes") }
        database.downloadDao().insertHistory(historyEntity("same-id", existingFile.toURI().toString()))
        jobRepository.insertJob(jobEntity("same-id", DownloadStatus.EXPORTING))
        jobRepository.insertJob(jobEntity("live-id", DownloadStatus.DOWNLOADING))
        jobRepository.insertJob(jobEntity("failed-id", DownloadStatus.FAILED))

        val vm = createViewModel()
        val state = withTimeout(5_000) {
            vm.uiState.first { it.historyItems.size == 1 && it.activeJobs.size == 2 }
        }

        assertEquals(listOf("same-id"), state.historyItems.map { it.id })
        assertEquals(setOf("live-id", "failed-id"), state.activeJobs.map { it.id }.toSet())
    }

    private fun jobEntity(id: String, status: DownloadStatus) = DownloadJobEntity(
        id = id,
        sourceUrl = "https://youtube.com/watch?v=$id",
        title = "Job $id",
        platform = "YOUTUBE",
        carouselIndex = 0,
        formatId = "18",
        formatLabel = "720P",
        formatKind = "VIDEO",
        container = "MP4",
        status = status,
        createdAt = 1L,
        updatedAt = 1L,
    )

    private fun historyEntity(id: String, localUri: String, missingSince: Long? = null) = DownloadHistoryEntity(
        id = id,
        platform = "YOUTUBE",
        sourceUrl = "https://youtube.com/watch?v=$id",
        title = "History $id",
        author = null,
        thumbnailUrl = null,
        localUri = localUri,
        formatLabel = "720P",
        container = "MP4",
        fileSizeBytes = 1024L,
        completedAt = 100L,
        missingSince = missingSince,
    )

    private class RecordingScheduler : DownloadWorkScheduler {
        val cancelled = mutableListOf<String>()
        override suspend fun enqueue(jobId: String, wifiOnly: Boolean) = Unit
        override suspend fun cancel(jobId: String) { cancelled += jobId }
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
}
