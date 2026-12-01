package com.socialdl.src.core.download

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.socialdl.src.core.database.SocialDLDatabase
import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.MediaFormat
import com.socialdl.src.core.model.MediaItem
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.settings.AppSettings
import com.socialdl.src.core.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Phase 3 / finding #3 on a physical device: real Android SQLite (Room) plus the
 * real production [WorkManagerDownloadScheduler].
 *
 * The JVM suite fakes the scheduler, so it cannot catch a broken production
 * enqueue (wrong/missing tag, duplicate work request, request never handed to
 * WorkManager). Here the assertion is made against WorkManager itself: exactly
 * one WorkRequest may exist for a coalesced `(sourceUrl, carouselIndex, formatId)`
 * identity, and the request must carry the job id as its tag.
 *
 * The enqueued [DownloadWorker] cannot be constructed in this test APK (it needs
 * the app's Hilt worker factory), so WorkManager marks the work failed — that is
 * irrelevant to the assertion, which only counts the requests that were created.
 */
@RunWith(AndroidJUnit4::class)
class DownloadEnqueueCoalescingDeviceTest {

    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private lateinit var database: SocialDLDatabase
    private lateinit var manager: DownloadManager
    private val createdJobIds = mutableSetOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        workManager = ensureWorkManager(context)
        database = Room.inMemoryDatabaseBuilder(context, SocialDLDatabase::class.java).build()
        manager = DownloadManager(
            context = context,
            jobRepository = DownloadJobRepository(
                database = database,
                jobDao = database.downloadJobDao(),
                downloadDao = database.downloadDao(),
            ),
            settingsRepository = FakeSettingsRepository(),
            workScheduler = WorkManagerDownloadScheduler(context),
            storageSpaceChecker = StorageSpaceChecker(context),
        )
    }

    @After
    fun tearDown() {
        createdJobIds.forEach { jobId ->
            runCatching { workManager.cancelAllWorkByTag(jobId).result.get(5, TimeUnit.SECONDS) }
        }
        database.close()
    }

    @Test
    fun concurrentIdenticalEnqueuesProduceOneJobAndOneWorkRequest() {
        val ids = runBlocking {
            withContext(Dispatchers.Default) {
                (1..5)
                    .map { async { manager.enqueueDownload(mediaItem, VIDEO_FORMAT) } }
                    .awaitAll()
            }
        }

        assertEquals("every caller must receive the winning job id", 1, ids.distinct().size)
        val jobId = ids.first()
        createdJobIds += jobId

        val rows = runBlocking {
            database.downloadJobDao().observeActiveJobs().first()
                .filter { it.sourceUrl == SOURCE_URL }
        }
        assertEquals("exactly one active row may exist", 1, rows.size)

        val infos = awaitWorkInfos(jobId)
        assertEquals("exactly one WorkRequest may be enqueued, got $infos", 1, infos.size)
        assertTrue(
            "the WorkRequest must be tagged with the job id",
            infos.single().tags.contains(jobId),
        )
    }

    @Test
    fun repeatedEnqueueReturnsTheExistingJobAndDoesNotEnqueueAgain() {
        val firstId = runBlocking { manager.enqueueDownload(mediaItem, VIDEO_FORMAT) }
        createdJobIds += firstId
        val secondId = runBlocking { manager.enqueueDownload(mediaItem, VIDEO_FORMAT) }

        assertEquals(firstId, secondId)
        assertEquals(
            "a duplicate request must not create a second WorkRequest",
            1,
            awaitWorkInfos(firstId).size,
        )
    }

    @Test
    fun differentFormatIdsEnqueueSeparateJobsOnDevice() {
        val videoId = runBlocking { manager.enqueueDownload(mediaItem, VIDEO_FORMAT) }
        createdJobIds += videoId
        val audioId = runBlocking { manager.enqueueDownload(mediaItem, AUDIO_FORMAT) }
        createdJobIds += audioId

        assertNotEquals(videoId, audioId)
        assertEquals(1, awaitWorkInfos(videoId).size)
        assertEquals(1, awaitWorkInfos(audioId).size)

        val rows = runBlocking {
            database.downloadJobDao().observeActiveJobs().first()
                .filter { it.sourceUrl == SOURCE_URL }
        }
        assertEquals(setOf(videoId, audioId), rows.map { it.id }.toSet())
    }

    /**
     * WorkManager persists the WorkSpec asynchronously on its task executor, so a
     * query issued immediately after `enqueue()` may still be empty. Poll until the
     * request appears, then let the executor drain so a stray second request would
     * also be visible before the count is asserted.
     */
    private fun awaitWorkInfos(jobId: String): List<WorkInfo> {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val infos = workManager.getWorkInfosByTag(jobId).get(5, TimeUnit.SECONDS)
            if (infos.isNotEmpty()) {
                Thread.sleep(SETTLE_MS)
                return workManager.getWorkInfosByTag(jobId).get(5, TimeUnit.SECONDS)
            }
            Thread.sleep(POLL_MS)
        }
        return emptyList()
    }

    private fun ensureWorkManager(context: Context): WorkManager = try {
        // The androidx.startup initializer normally creates the default instance.
        WorkManager.getInstance(context)
    } catch (_: IllegalStateException) {
        WorkManager.initialize(context, Configuration.Builder().build())
        WorkManager.getInstance(context)
    }

    private val mediaItem = MediaItem(
        platform = Platform.YOUTUBE,
        sourceUrl = SOURCE_URL,
        title = "Phase 3 device test item",
        carouselIndex = 0,
        videoFormats = listOf(VIDEO_FORMAT),
        audioFormats = listOf(AUDIO_FORMAT),
    )

    private class FakeSettingsRepository : SettingsRepository {
        override val appSettings: Flow<AppSettings> = MutableStateFlow(AppSettings())
        override val maxConcurrentDownloads: Flow<Int> = MutableStateFlow(3)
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
        const val SOURCE_URL = "https://www.youtube.com/watch?v=phase3-device"
        const val POLL_MS = 100L
        const val SETTLE_MS = 750L

        val VIDEO_FORMAT = MediaFormat(
            id = "format-video",
            kind = FormatKind.VIDEO,
            container = "MP4",
            label = "1080P",
            directUrl = "https://cdn.example.com/video.mp4",
        )

        val AUDIO_FORMAT = MediaFormat(
            id = "format-audio",
            kind = FormatKind.AUDIO,
            container = "M4A",
            label = "128kbps",
            directUrl = "https://cdn.example.com/audio.m4a",
        )
    }
}
