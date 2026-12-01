package com.socialdl.src.core.database

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.database.dao.DownloadDao
import com.socialdl.src.core.database.entity.DownloadHistoryEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * In-memory Room tests for [DownloadDao]: history CRUD, completion-time ordering,
 * and chunked bulk operations beyond SQLite's bind-variable limit (~999).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadDaoTest {

    private lateinit var database: SocialDLDatabase
    private lateinit var dao: DownloadDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, SocialDLDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.downloadDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `getAllHistory returns newest completed items first and supports single lookup and delete`() = runTest {
        val older = historyRow(1, completedAt = 100L)
        val newer = historyRow(2, completedAt = 500L)
        dao.insertHistory(older)
        dao.insertHistory(newer)

        val all = dao.getAllHistory().first()
        assertEquals(listOf(newer.id, older.id), all.map { it.id })
        assertEquals(older, dao.getHistoryById(older.id))

        dao.deleteHistory(older.id)
        assertNull(dao.getHistoryById(older.id))
        assertEquals(listOf(newer.id), dao.getAllHistory().first().map { it.id })
    }

    @Test
    fun `marking and clearing more than the bind limit updates every row`() = runTest {
        val rows = insertRows(ROW_COUNT)
        val ids = rows.map { it.id }

        dao.markMissingInChunks(ids, missingSince = 123L)

        val marked = dao.getAllHistory().first()
        assertEquals(ROW_COUNT, marked.size)
        assertTrue("every row must be flagged", marked.all { it.missingSince == 123L })

        dao.clearMissingInChunks(ids)

        val cleared = dao.getAllHistory().first()
        assertEquals(ROW_COUNT, cleared.size)
        assertTrue("every row must be un-flagged", cleared.all { it.missingSince == null })
    }

    @Test
    fun `marking and clearing a subset leaves the other rows untouched`() = runTest {
        val rows = insertRows(ROW_COUNT)
        val even = rows.filterIndexed { index, _ -> index % 2 == 0 }
        val odd = rows.filterIndexed { index, _ -> index % 2 != 0 }

        dao.markMissingInChunks(even.map { it.id }, missingSince = 456L)

        val marked = dao.getAllHistory().first().associateBy { it.id }
        assertTrue("selected rows must be flagged", even.all { marked.getValue(it.id).missingSince == 456L })
        assertTrue("other rows must stay unflagged", odd.all { marked.getValue(it.id).missingSince == null })

        // 550 ids spans two chunks: 500 + 50.
        val partiallyCleared = even.take(550)
        dao.clearMissingInChunks(partiallyCleared.map { it.id })

        val afterClear = dao.getAllHistory().first().associateBy { it.id }
        assertTrue(partiallyCleared.all { afterClear.getValue(it.id).missingSince == null })
        assertTrue(even.drop(550).all { afterClear.getValue(it.id).missingSince == 456L })
        assertTrue(odd.all { afterClear.getValue(it.id).missingSince == null })
    }

    @Test
    fun `deleting more than the bind limit removes every row`() = runTest {
        val rows = insertRows(ROW_COUNT)

        dao.deleteHistoryInChunks(rows.map { it.id })

        assertTrue(dao.getAllHistory().first().isEmpty())
    }

    private suspend fun insertRows(count: Int): List<DownloadHistoryEntity> {
        val rows = (0 until count).map { historyRow(it, completedAt = it.toLong()) }
        database.withTransaction {
            rows.forEach { dao.insertHistory(it) }
        }
        return rows
    }

    private fun historyRow(index: Int, completedAt: Long) = DownloadHistoryEntity(
        id = "history-${index.toString().padStart(4, '0')}",
        platform = "YOUTUBE",
        sourceUrl = "https://example.com/watch?v=$index",
        title = "Item $index",
        author = null,
        thumbnailUrl = null,
        localUri = "content://media/external/video/media/$index",
        formatLabel = "1080P",
        container = "MP4",
        fileSizeBytes = 1024L,
        completedAt = completedAt,
    )

    private companion object {
        /** > 2 * SQLITE_BIND_LIMIT (500): three chunks. */
        const val ROW_COUNT = 1_100
    }
}
