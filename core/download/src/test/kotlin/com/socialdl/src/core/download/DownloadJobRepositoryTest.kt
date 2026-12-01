package com.socialdl.src.core.download

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.database.SocialDLDatabase
import com.socialdl.src.core.database.entity.DownloadJobEntity
import com.socialdl.src.core.model.DownloadStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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

/**
 * Phase 3 / finding #3: [DownloadJobRepository.createJobIfNoActiveDuplicate] must
 * be atomic at the DB layer.
 *
 * Runs against a real in-memory Room database (Robolectric) so the actual
 * `BEGIN ... COMMIT` transaction semantics are exercised — a fake DAO could not
 * prove that two concurrent callers cannot both insert.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadJobRepositoryTest {

    private lateinit var database: SocialDLDatabase
    private lateinit var repository: DownloadJobRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, SocialDLDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = DownloadJobRepository(
            database = database,
            jobDao = database.downloadJobDao(),
            downloadDao = database.downloadDao(),
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `inserts a row when no active job exists`() = runTest {
        val stored = repository.createJobIfNoActiveDuplicate(job(id = "job-1"))

        assertEquals("job-1", stored.id)
        assertEquals(listOf("job-1"), rows().map { it.id })
    }

    @Test
    fun `returns the existing active row instead of inserting a second one`() = runTest {
        val first = repository.createJobIfNoActiveDuplicate(job(id = "job-1"))
        val second = repository.createJobIfNoActiveDuplicate(job(id = "job-2"))

        assertEquals("job-1", first.id)
        assertEquals("job-1", second.id)
        assertEquals(listOf("job-1"), rows().map { it.id })
    }

    /**
     * The regression this phase exists for: N callers race on the same identity.
     * Without the transaction each caller's `findActiveDuplicate` can observe an
     * empty table before any insert commits, producing N rows and N worker
     * launches. The transaction must collapse them to exactly one row.
     */
    @Test
    fun `concurrent creates for the same identity insert exactly one row`() = runTest {
        val attempts = 8

        val results = withContext(Dispatchers.Default) {
            (1..attempts)
                .map { index -> async { repository.createJobIfNoActiveDuplicate(job(id = "job-$index")) } }
                .awaitAll()
        }

        assertEquals("every caller must receive the winning id", 1, results.map { it.id }.distinct().size)
        assertEquals("exactly one row may exist", 1, rows().size)
    }

    @Test
    fun `different format ids create separate rows`() = runTest {
        val video = repository.createJobIfNoActiveDuplicate(job(id = "job-video", formatId = "format-video"))
        val audio = repository.createJobIfNoActiveDuplicate(job(id = "job-audio", formatId = "format-audio"))

        assertEquals("job-video", video.id)
        assertEquals("job-audio", audio.id)
        assertEquals(setOf("job-video", "job-audio"), rows().map { it.id }.toSet())
    }

    @Test
    fun `a failed row for the same slot is replaced by the new active row`() = runTest {
        repository.insertJob(job(id = "job-failed", status = DownloadStatus.FAILED))

        val stored = repository.createJobIfNoActiveDuplicate(job(id = "job-retry"))

        assertEquals("job-retry", stored.id)
        assertEquals(listOf("job-retry"), rows().map { it.id })
        assertEquals(DownloadStatus.QUEUED, rows().single().status)
    }

    @Test
    fun `failed rows for other carousel slots are left alone`() = runTest {
        repository.insertJob(
            job(id = "job-failed-other", carouselIndex = 1, status = DownloadStatus.FAILED)
        )

        repository.createJobIfNoActiveDuplicate(job(id = "job-1", carouselIndex = 0))

        assertEquals(
            setOf("job-failed-other", "job-1"),
            rows().map { it.id }.toSet(),
        )
    }

    @Test
    fun `a failed row is replaced even when its format id differs`() = runTest {
        // Destructive replace is keyed on the source/carousel slot, not the stream:
        // retrying with another quality must still clear the old failure card.
        repository.insertJob(job(id = "job-failed", formatId = "format-old", status = DownloadStatus.FAILED))

        repository.createJobIfNoActiveDuplicate(job(id = "job-new", formatId = "format-new"))

        assertEquals(listOf("job-new"), rows().map { it.id })
    }

    @Test
    fun `a running placeholder still coalesces after its format id was rewritten`() = runTest {
        // Enqueue stores placeholder_best_video; JIT resolution later rewrites the
        // row's formatId to the concrete stream ("137"). A second placeholder
        // enqueue must still coalesce by kind, not start a duplicate download.
        repository.insertJob(
            job(
                id = "job-running",
                formatId = "placeholder_best_video",
                isPlaceholder = true,
            )
        )
        database.downloadJobDao().updateResolvedMetadata(
            id = "job-running",
            container = "MP4",
            formatId = "137",
            formatKind = "VIDEO",
            formatLabel = "1080P",
            updatedAt = 2L,
        )

        val second = repository.createJobIfNoActiveDuplicate(
            job(id = "job-duplicate", formatId = "placeholder_best_video", isPlaceholder = true)
        )

        assertEquals("job-running", second.id)
        assertEquals(listOf("job-running"), rows().map { it.id })
    }

    @Test
    fun `a concrete job is not coalesced with a different concrete format`() = runTest {
        repository.insertJob(job(id = "job-137", formatId = "137", isPlaceholder = false))

        val second = repository.createJobIfNoActiveDuplicate(
            job(id = "job-140", formatId = "140", isPlaceholder = false)
        )

        assertEquals("job-140", second.id)
        assertEquals(setOf("job-137", "job-140"), rows().map { it.id }.toSet())
    }

    @Test
    fun `a concrete format still coalesces on the exact same format id`() = runTest {
        repository.insertJob(job(id = "job-137", formatId = "137", isPlaceholder = false))

        val second = repository.createJobIfNoActiveDuplicate(
            job(id = "job-duplicate", formatId = "137", isPlaceholder = false)
        )

        assertEquals("job-137", second.id)
        assertEquals(listOf("job-137"), rows().map { it.id })
    }

    @Test
    fun `registerProgress enforces the legal lifecycle transition graph`() = runTest {
        repository.insertJob(job(id = "job-life", status = DownloadStatus.QUEUED))

        // Invalid progress targets are rejected immediately.
        assertFalse(repository.registerProgress("job-life", DownloadStatus.QUEUED, 0f, 0L, 100L))
        assertFalse(repository.registerProgress("job-life", DownloadStatus.FAILED, 0f, 0L, 100L))
        assertFalse(repository.registerProgress("job-life", DownloadStatus.COMPLETED, 1f, 100L, 100L))

        // Cannot jump directly from QUEUED to MUXING or EXPORTING.
        assertFalse(repository.registerProgress("job-life", DownloadStatus.MUXING, 0.9f, 90L, 100L))
        assertFalse(repository.registerProgress("job-life", DownloadStatus.EXPORTING, 0.95f, 95L, 100L))

        // Legal forward path: QUEUED -> DOWNLOADING -> MUXING -> EXPORTING.
        assertTrue(repository.registerProgress("job-life", DownloadStatus.DOWNLOADING, 0.5f, 50L, 100L))
        assertTrue(repository.registerProgress("job-life", DownloadStatus.MUXING, 0.95f, 95L, 100L))
        // Cannot move backwards from MUXING to DOWNLOADING.
        assertFalse(repository.registerProgress("job-life", DownloadStatus.DOWNLOADING, 0.6f, 60L, 100L))
        assertTrue(repository.registerProgress("job-life", DownloadStatus.EXPORTING, 0.95f, 95L, 100L))
    }

    @Test
    fun `finishJobSuccessfully atomically deletes EXPORTING job and writes history with mime type`() = runTest {
        val entity = job(id = "job-ok", status = DownloadStatus.EXPORTING)
        repository.insertJob(entity)

        val finished = repository.finishJobSuccessfully(entity, "content://media/video/1", fileSizeBytes = 2048L)

        assertTrue(finished)
        assertNull(repository.getJob("job-ok"))
        val history = database.downloadDao().getAllHistory().first()
        assertEquals(1, history.size)
        assertEquals("video/mp4", history.single().mimeType)
        assertEquals("content://media/video/1", history.single().localUri)
    }

    @Test
    fun `finishJobSuccessfully refuses non-exporting or cancelled jobs and writes no history`() = runTest {
        val downloading = job(id = "job-dl", status = DownloadStatus.DOWNLOADING)
        repository.insertJob(downloading)

        assertFalse(repository.finishJobSuccessfully(downloading, "content://media/video/2", fileSizeBytes = 1024L))
        assertEquals(DownloadStatus.DOWNLOADING, repository.getJob("job-dl")?.status)
        assertTrue(database.downloadDao().getAllHistory().first().isEmpty())

        // Cancelled (deleted) row also writes no history.
        repository.deleteJob("job-dl")
        assertFalse(repository.finishJobSuccessfully(downloading, "content://media/video/2", fileSizeBytes = 1024L))
        assertTrue(database.downloadDao().getAllHistory().first().isEmpty())
    }

    @Test
    fun `observeActiveJobs includes FAILED in creation order while getActiveJobs excludes FAILED`() = runTest {
        val dao = database.downloadJobDao()
        dao.insertJob(job(id = "j-late", status = DownloadStatus.DOWNLOADING).copy(createdAt = 300L))
        dao.insertJob(job(id = "j-failed", status = DownloadStatus.FAILED).copy(createdAt = 100L))
        dao.insertJob(job(id = "j-queued", status = DownloadStatus.QUEUED).copy(createdAt = 200L))
        dao.insertJob(job(id = "j-done", status = DownloadStatus.COMPLETED).copy(createdAt = 50L))

        assertEquals(listOf("j-failed", "j-queued", "j-late"), dao.observeActiveJobs().first().map { it.id })
        assertEquals(setOf("j-queued", "j-late"), dao.getActiveJobs().map { it.id }.toSet())
    }

    @Test
    fun `markFailed is idempotent and blocks subsequent progress or metadata writes`() = runTest {
        val dao = database.downloadJobDao()
        dao.insertJob(job(id = "j1", status = DownloadStatus.EXPORTING))
        assertEquals(1, dao.updatePendingUri("j1", "content://pending/1", updatedAt = 2L))
        assertEquals("content://pending/1", dao.getJob("j1")?.pendingUri)

        dao.markFailed("j1", "first failure", updatedAt = 3L)
        dao.markFailed("j1", "second failure", updatedAt = 4L)

        val row = dao.getJob("j1")!!
        assertEquals(DownloadStatus.FAILED, row.status)
        assertEquals("first failure", row.errorMessage)
        assertEquals(3L, row.updatedAt)

        // Failed rows cannot be resurrected by progress ticks or mutated by active-only updates.
        assertFalse(repository.registerProgress("j1", DownloadStatus.DOWNLOADING, 0.5f, 50L, 100L))
        assertEquals(0, dao.updatePendingUri("j1", "content://pending/2", updatedAt = 5L))
        assertEquals(0, dao.updateResolvedMetadata("j1", "WEBM", "248", "VIDEO", "1080P", updatedAt = 5L))
    }

    private suspend fun rows(): List<DownloadJobEntity> =
        database.downloadJobDao().observeActiveJobs().first().filter { it.sourceUrl == SOURCE_URL }

    private fun job(
        id: String,
        formatId: String = FORMAT_ID,
        carouselIndex: Int = 0,
        status: DownloadStatus = DownloadStatus.QUEUED,
        isPlaceholder: Boolean = false,
    ) = DownloadJobEntity(
        id = id,
        sourceUrl = SOURCE_URL,
        title = "Test item",
        platform = "YOUTUBE",
        carouselIndex = carouselIndex,
        formatId = formatId,
        formatLabel = "1080P",
        formatKind = "VIDEO",
        container = "MP4",
        status = status,
        isPlaceholder = isPlaceholder,
        createdAt = 1L,
        updatedAt = 1L,
    )

    private companion object {
        const val SOURCE_URL = "https://www.youtube.com/watch?v=phase3"
        const val FORMAT_ID = "format-1080p"
    }
}
