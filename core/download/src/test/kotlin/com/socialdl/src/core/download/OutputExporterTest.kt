package com.socialdl.src.core.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.database.SocialDLDatabase
import com.socialdl.src.core.database.entity.DownloadJobEntity
import com.socialdl.src.core.model.DownloadStatus
import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.settings.AppSettings
import com.socialdl.src.core.settings.SettingsRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OutputExporterTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var database: SocialDLDatabase
    private lateinit var repository: DownloadJobRepository
    private lateinit var eventBus: DownloadEventBus
    private lateinit var gateway: FakeGateway
    private lateinit var settings: FakeSettingsRepository
    private lateinit var exporter: OutputExporter

    private val pendingUri = Uri.parse("content://media/external/video/media/99")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, SocialDLDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = DownloadJobRepository(database, database.downloadJobDao(), database.downloadDao())
        eventBus = DownloadEventBus()
        gateway = FakeGateway(pendingUri)
        settings = FakeSettingsRepository()
        exporter = OutputExporter(
            appContext = context,
            jobRepository = repository,
            mediaStoreExporter = MediaStoreExporter(gateway),
            notificationManager = DownloadNotificationManager(context),
            eventBus = eventBus,
            settingsRepository = settings,
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `happy path transitions to EXPORTING, persists history, removes job row, and emits Completed`() = runTest {
        val job = activeJob()
        repository.insertJob(job)
        val file = payloadFile("video-bytes")
        val events = mutableListOf<DownloadEvent>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            eventBus.events.toList(events)
        }
        var onExportingCalled = false

        val ok = exporter.exportAndPersist(job, file, resolvedStreams()) {
            onExportingCalled = true
        }
        collector.cancel()

        assertTrue(ok)
        assertTrue(onExportingCalled)
        assertNull("active job row must be deleted on completion", repository.getJob(job.id))

        val history = database.downloadDao().getAllHistory().first()
        assertEquals(1, history.size)
        assertEquals(pendingUri.toString(), history.single().localUri)
        assertEquals("video/mp4", history.single().mimeType)
        assertEquals(file.length(), history.single().fileSizeBytes)

        assertEquals(1, events.size)
        val completed = events.single() as DownloadEvent.Completed
        assertEquals(job.id, completed.jobId)
        assertEquals(job.title, completed.title)
    }

    @Test
    fun `aborts silently without touching MediaStore when job was cancelled before export`() = runTest {
        val job = activeJob()
        // Intentionally not inserted -> simulates instant-cancel row deletion.

        val ok = exporter.exportAndPersist(job, payloadFile("data"), resolvedStreams())

        assertFalse(ok)
        assertTrue(gateway.insertedValues.isEmpty())
        assertTrue(database.downloadDao().getAllHistory().first().isEmpty())
    }

    @Test
    fun `marks job FAILED with ExportFailed when MediaStore export returns null while job is active`() = runTest {
        val job = activeJob()
        repository.insertJob(job)
        gateway.insertResult = null

        val ok = exporter.exportAndPersist(job, payloadFile("data"), resolvedStreams())

        assertFalse(ok)
        val stored = repository.getJob(job.id)!!
        assertEquals(DownloadStatus.FAILED, stored.status)
        assertEquals(DownloadError.ExportFailed.userMessage, stored.errorMessage)
        assertTrue(database.downloadDao().getAllHistory().first().isEmpty())
    }

    @Test
    fun `cancelling before publish deletes the pending MediaStore row and leaves no history`() = runTest {
        val job = activeJob()
        repository.insertJob(job)
        gateway.onOpenOutputStream = {
            // Simulate user tapping Cancel while the file copy is in progress.
            database.downloadJobDao().deleteJob(job.id)
        }

        val ok = exporter.exportAndPersist(job, payloadFile("data"), resolvedStreams())

        assertFalse(ok)
        assertEquals(listOf(pendingUri), gateway.deletedUris)
        assertTrue("refused publish must never clear IS_PENDING", gateway.updatedValues.isEmpty())
        assertNull(repository.getJob(job.id))
        assertTrue(database.downloadDao().getAllHistory().first().isEmpty())
    }

    @Test
    fun `routes custom SAF folder uri matching format kind`() = runTest {
        val customAudioTree = "content://com.example.documents/tree/music"
        val docUri = Uri.parse("$customAudioTree/document/song")
        settings.state.value = AppSettings(audioFolderUri = customAudioTree)
        gateway.createDocumentResult = docUri

        val job = activeJob(formatKind = FormatKind.AUDIO.name, container = "OPUS")
        repository.insertJob(job)

        val ok = exporter.exportAndPersist(
            job = job,
            finalFile = payloadFile("audio-bytes"),
            resolved = resolvedStreams(formatKind = FormatKind.AUDIO, container = "OPUS"),
        )

        assertTrue(ok)
        assertEquals(Uri.parse(customAudioTree), gateway.createdDocuments.single().first)
        assertEquals(docUri.toString(), database.downloadDao().getAllHistory().first().single().localUri)
    }

    private fun payloadFile(content: String): File =
        temp.newFile("out-${System.nanoTime()}.bin").apply { writeText(content) }

    private fun activeJob(
        id: String = "job-export-1",
        formatKind: String = FormatKind.VIDEO.name,
        container: String = "MP4",
    ) = DownloadJobEntity(
        id = id,
        sourceUrl = "https://youtube.com/watch?v=export",
        title = "Export Test",
        platform = Platform.YOUTUBE.name,
        carouselIndex = 0,
        formatId = "18",
        formatLabel = "720P",
        formatKind = formatKind,
        container = container,
        status = DownloadStatus.DOWNLOADING,
        createdAt = 1L,
        updatedAt = 1L,
    )

    private fun resolvedStreams(
        formatKind: FormatKind = FormatKind.VIDEO,
        container: String = "MP4",
    ) = ResolvedStreams(
        directUrl = "https://cdn.example/media",
        audioDirectUrl = "",
        requiresMuxing = false,
        videoChunkSize = 0L,
        audioChunkSize = 0L,
        muxStrategy = null,
        container = container,
        formatKind = formatKind,
        formatLabel = "720P",
        formatId = "18",
    )

    private class FakeGateway(insertedUri: Uri) : MediaStoreGateway {
        var insertResult: Uri? = insertedUri
        var createDocumentResult: Uri? = null
        var onOpenOutputStream: (suspend () -> Unit)? = null

        val insertedValues = mutableListOf<ContentValues>()
        val updatedValues = mutableListOf<ContentValues>()
        val deletedUris = mutableListOf<Uri>()
        val createdDocuments = mutableListOf<Triple<Uri, String, String>>()

        override fun insert(collection: Uri, values: ContentValues): Uri? {
            insertedValues += ContentValues(values)
            return insertResult
        }

        override fun openOutputStream(uri: Uri): OutputStream {
            onOpenOutputStream?.let { hook -> kotlinx.coroutines.runBlocking { hook() } }
            return ByteArrayOutputStream()
        }

        override fun update(uri: Uri, values: ContentValues, selection: String?, selectionArgs: Array<String>?): Int {
            updatedValues += ContentValues(values)
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int {
            deletedUris += uri
            return 1
        }

        override fun createDocument(treeUri: Uri, mimeType: String, displayName: String): Uri? {
            createdDocuments += Triple(treeUri, mimeType, displayName)
            return createDocumentResult
        }

        override fun deleteDocument(uri: Uri): Boolean = true
    }

    private class FakeSettingsRepository : SettingsRepository {
        val state = MutableStateFlow(AppSettings())
        override val appSettings: Flow<AppSettings> = state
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
