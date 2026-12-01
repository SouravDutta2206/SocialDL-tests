package com.socialdl.src.core.database

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.database.di.DatabaseModule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies every Room migration shipped by [DatabaseModule]:
 * - Full v2 → v3 → v4 → v5 → v6 upgrade path preserving download history and indices
 * - v5 → v6 table rebuild dropping the five unused `download_jobs` columns while keeping
 *   every surviving row byte-for-byte and rebuilding both indices.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DatabaseMigrationsTest {

    private var openHelper: SupportSQLiteOpenHelper? = null

    @After
    fun tearDown() {
        openHelper?.close()
        openHelper = null
    }

    private fun openDbAtVersion(version: Int, onCreateSql: (SupportSQLiteDatabase) -> Unit): SupportSQLiteDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) = onCreateSql(db)
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        openHelper = helper
        return helper.writableDatabase
    }

    @Test
    fun `full migration chain v2 to v6 preserves history and creates final schema`() {
        val db = openDbAtVersion(2) {
            it.execSQL(CREATE_V2_DOWNLOAD_HISTORY)
            it.execSQL(INSERT_V2_HISTORY_ROW)
        }

        DatabaseModule.MIGRATION_2_3.migrate(db)
        assertTrue("v3 must create download_jobs", columnNames(db, "download_jobs").contains("workId"))
        assertTrue("index_download_jobs_status" in indexNames(db, "download_jobs"))
        assertTrue("index_download_jobs_sourceUrl" in indexNames(db, "download_jobs"))

        DatabaseModule.MIGRATION_3_4.migrate(db)
        assertTrue("formatId" in columnNames(db, "download_jobs"))
        assertTrue("formatKind" in columnNames(db, "download_history"))
        assertTrue("mimeType" in columnNames(db, "download_history"))
        assertTrue("index_download_history_completedAt" in indexNames(db, "download_history"))

        DatabaseModule.MIGRATION_4_5.migrate(db)
        assertTrue("missingSince" in columnNames(db, "download_history"))

        DatabaseModule.MIGRATION_5_6.migrate(db)
        assertEquals(V6_JOB_COLUMNS, columnNames(db, "download_jobs"))
        assertTrue("index_download_jobs_status" in indexNames(db, "download_jobs"))
        assertTrue("index_download_jobs_sourceUrl" in indexNames(db, "download_jobs"))

        val historyRow = readSingleRow(db, "download_history")
        assertEquals("hist-1", historyRow["id"])
        assertEquals("YOUTUBE", historyRow["platform"])
        assertEquals("Saved Video", historyRow["title"])
        assertEquals("", historyRow["formatKind"])
        assertEquals("", historyRow["mimeType"])
        assertEquals(null, historyRow["missingSince"])
    }

    @Test
    fun `v5 to v6 migration drops the five unused columns and preserves every row and index`() {
        val db = openDbAtVersion(5) {
            it.execSQL(CREATE_V5_DOWNLOAD_JOBS)
            it.execSQL(CREATE_V5_STATUS_INDEX)
            it.execSQL(CREATE_V5_SOURCE_URL_INDEX)
            it.execSQL(INSERT_V5_ROW)
        }

        val columnsBefore = columnNames(db, "download_jobs")
        assertEquals(V5_COLUMN_COUNT, columnsBefore.size)
        DROPPED_COLUMNS.forEach { dropped ->
            assertTrue("v5 fixture must contain $dropped", dropped in columnsBefore)
        }

        DatabaseModule.MIGRATION_5_6.migrate(db)

        val columnsAfter = columnNames(db, "download_jobs")
        DROPPED_COLUMNS.forEach { dropped ->
            assertFalse("migration must drop $dropped", dropped in columnsAfter)
        }
        assertEquals("only the 26 used columns may remain", V6_JOB_COLUMNS, columnsAfter)
        assertEquals("every surviving value must be copied verbatim", EXPECTED_V6_ROW, readSingleRow(db, "download_jobs"))

        val indices = indexNames(db, "download_jobs")
        assertTrue("index_download_jobs_status" in indices)
        assertTrue("index_download_jobs_sourceUrl" in indices)
    }

    private fun columnNames(db: SupportSQLiteDatabase, table: String): List<String> {
        val names = mutableListOf<String>()
        db.query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) names += cursor.getString(nameIndex)
        }
        return names
    }

    private fun indexNames(db: SupportSQLiteDatabase, table: String): Set<String> {
        val names = mutableSetOf<String>()
        db.query("PRAGMA index_list(`$table`)").use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) names += cursor.getString(nameIndex)
        }
        return names
    }

    private fun readSingleRow(db: SupportSQLiteDatabase, table: String): Map<String, String?> {
        val row = LinkedHashMap<String, String?>()
        db.query("SELECT * FROM `$table`").use { cursor ->
            assertEquals("exactly one row must survive", 1, cursor.count)
            assertTrue("the migrated row must exist", cursor.moveToFirst())
            cursor.columnNames.forEachIndexed { index, name -> row[name] = cursor.getString(index) }
        }
        return row
    }

    private companion object {
        const val V5_COLUMN_COUNT = 31

        val DROPPED_COLUMNS = listOf("workId", "groupId", "outputUri", "fileSizeBytes", "audioContainer")

        val V6_JOB_COLUMNS = listOf(
            "id",
            "sourceUrl",
            "title",
            "author",
            "thumbnailUrl",
            "platform",
            "carouselIndex",
            "formatId",
            "formatLabel",
            "formatKind",
            "container",
            "status",
            "progress",
            "downloadedBytes",
            "totalBytes",
            "errorMessage",
            "pendingUri",
            "directUrl",
            "requiresMuxing",
            "audioDirectUrl",
            "muxStrategy",
            "videoChunkSize",
            "audioChunkSize",
            "isPlaceholder",
            "createdAt",
            "updatedAt",
        )

        val EXPECTED_V6_ROW = linkedMapOf(
            "id" to "job-migration",
            "sourceUrl" to "https://www.youtube.com/watch?v=migration",
            "title" to "Migration job",
            "author" to "someone",
            "thumbnailUrl" to "https://cdn.example.com/thumb.jpg",
            "platform" to "YOUTUBE",
            "carouselIndex" to "2",
            "formatId" to "137",
            "formatLabel" to "1080P",
            "formatKind" to "VIDEO",
            "container" to "MP4",
            "status" to "DOWNLOADING",
            "progress" to "0.5",
            "downloadedBytes" to "1024",
            "totalBytes" to "2048",
            "errorMessage" to null,
            "pendingUri" to "content://media/external/video/media/2",
            "directUrl" to "https://cdn.example.com/video",
            "requiresMuxing" to "1",
            "audioDirectUrl" to "https://cdn.example.com/audio",
            "muxStrategy" to "FORCE_H264",
            "videoChunkSize" to "10485760",
            "audioChunkSize" to "2097152",
            "isPlaceholder" to "0",
            "createdAt" to "111",
            "updatedAt" to "222",
        )

        const val CREATE_V2_DOWNLOAD_HISTORY =
            "CREATE TABLE IF NOT EXISTS `download_history` (" +
                "`id` TEXT NOT NULL, " +
                "`platform` TEXT NOT NULL, " +
                "`sourceUrl` TEXT NOT NULL, " +
                "`title` TEXT NOT NULL, " +
                "`author` TEXT, " +
                "`thumbnailUrl` TEXT, " +
                "`localUri` TEXT NOT NULL, " +
                "`formatLabel` TEXT NOT NULL, " +
                "`container` TEXT NOT NULL, " +
                "`fileSizeBytes` INTEGER NOT NULL, " +
                "`completedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`id`))"

        const val INSERT_V2_HISTORY_ROW =
            "INSERT INTO `download_history` (" +
                "id, platform, sourceUrl, title, author, thumbnailUrl, localUri, " +
                "formatLabel, container, fileSizeBytes, completedAt) VALUES (" +
                "'hist-1', 'YOUTUBE', 'https://youtube.com/watch?v=1', 'Saved Video', 'Author', " +
                "NULL, 'content://media/external/video/media/1', '1080P', 'MP4', 4096, 1000)"

        const val CREATE_V5_DOWNLOAD_JOBS =
            "CREATE TABLE IF NOT EXISTS `download_jobs` (" +
                "`id` TEXT NOT NULL, " +
                "`workId` TEXT, " +
                "`sourceUrl` TEXT NOT NULL, " +
                "`title` TEXT NOT NULL, " +
                "`author` TEXT, " +
                "`thumbnailUrl` TEXT, " +
                "`platform` TEXT NOT NULL, " +
                "`carouselIndex` INTEGER NOT NULL, " +
                "`formatId` TEXT NOT NULL, " +
                "`formatLabel` TEXT NOT NULL, " +
                "`formatKind` TEXT NOT NULL, " +
                "`container` TEXT NOT NULL, " +
                "`groupId` TEXT, " +
                "`status` TEXT NOT NULL, " +
                "`progress` REAL NOT NULL, " +
                "`downloadedBytes` INTEGER NOT NULL, " +
                "`totalBytes` INTEGER, " +
                "`errorMessage` TEXT, " +
                "`outputUri` TEXT, " +
                "`fileSizeBytes` INTEGER NOT NULL, " +
                "`pendingUri` TEXT, " +
                "`directUrl` TEXT, " +
                "`requiresMuxing` INTEGER NOT NULL, " +
                "`audioDirectUrl` TEXT, " +
                "`audioContainer` TEXT, " +
                "`muxStrategy` TEXT, " +
                "`videoChunkSize` INTEGER NOT NULL, " +
                "`audioChunkSize` INTEGER NOT NULL, " +
                "`isPlaceholder` INTEGER NOT NULL, " +
                "`createdAt` INTEGER NOT NULL, " +
                "`updatedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`id`))"

        const val CREATE_V5_STATUS_INDEX =
            "CREATE INDEX IF NOT EXISTS `index_download_jobs_status` ON `download_jobs` (`status`)"

        const val CREATE_V5_SOURCE_URL_INDEX =
            "CREATE INDEX IF NOT EXISTS `index_download_jobs_sourceUrl` ON `download_jobs` (`sourceUrl`)"

        const val INSERT_V5_ROW =
            "INSERT INTO `download_jobs` (" +
                "id, workId, sourceUrl, title, author, thumbnailUrl, platform, carouselIndex, " +
                "formatId, formatLabel, formatKind, container, groupId, status, progress, " +
                "downloadedBytes, totalBytes, errorMessage, outputUri, fileSizeBytes, pendingUri, " +
                "directUrl, requiresMuxing, audioDirectUrl, audioContainer, muxStrategy, " +
                "videoChunkSize, audioChunkSize, isPlaceholder, createdAt, updatedAt) VALUES (" +
                "'job-migration', 'work-1', 'https://www.youtube.com/watch?v=migration', " +
                "'Migration job', 'someone', 'https://cdn.example.com/thumb.jpg', 'YOUTUBE', 2, " +
                "'137', '1080P', 'VIDEO', 'MP4', 'group-1', 'DOWNLOADING', 0.5, " +
                "1024, 2048, NULL, 'content://media/external/video/media/1', 2048, " +
                "'content://media/external/video/media/2', 'https://cdn.example.com/video', 1, " +
                "'https://cdn.example.com/audio', 'M4A', 'FORCE_H264', 10485760, 2097152, 0, 111, 222" +
                ")"
    }
}
