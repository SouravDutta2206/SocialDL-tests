package com.socialdl.src.core.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.database.SocialDLDatabase
import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.MediaFormat
import com.socialdl.src.core.model.MediaItem
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.settings.InMemorySettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QuickShareManagerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var database: SocialDLDatabase
    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var cache: QuickShareCache
    private lateinit var gateway: RecordingGateway
    private lateinit var settings: InMemorySettingsRepository
    private lateinit var manager: QuickShareManager

    private val exportedUri = Uri.parse("content://media/external/downloads/501")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, SocialDLDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()

        cacheDir = temp.newFolder("quick_share_test")
        cache = QuickShareCache(cacheDir)
        gateway = RecordingGateway(exportedUri)
        settings = InMemorySettingsRepository()
        manager = QuickShareManager(
            appContext = context,
            chunkedDownloader = ChunkedDownloader(OkHttpClient()),
            mediaStoreExporter = MediaStoreExporter(gateway),
            downloadDao = database.downloadDao(),
            settingsRepository = settings,
            storageSpaceChecker = StorageSpaceChecker { Long.MAX_VALUE },
            quickShareCache = cache,
        ).apply {
            fileUriProvider = { _, file ->
                Uri.parse("content://com.socialdl.src.fileprovider/quick_share/${file.name}")
            }
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        database.close()
    }

    @Test
    fun `cache-only mode downloads as-is to cache without touching MediaStore or history`() = runTest {
        val bytes = "instagram-jpeg-bytes".toByteArray()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(bytes))
        )

        val item = sampleItem(directUrl = server.url("/photo.jpg").toString(), kind = FormatKind.IMAGE, container = "JPG")
        val payload = manager.prepareShare(item)

        assertFalse(payload.savedToStorage)
        assertEquals("image/jpeg", payload.mimeType)
        assertTrue(payload.shareUri.toString().startsWith("content://com.socialdl.src.fileprovider/quick_share/"))
        val cachedFile = payload.cachedFile
        assertNotNull(cachedFile)
        assertTrue(cachedFile!!.exists())
        assertArrayEquals(bytes, cachedFile.readBytes())

        // No MediaStore export and no history entry written.
        assertEquals(0, gateway.insertCount)
        assertTrue(database.downloadDao().getAllHistory().first().isEmpty())

        // While pinned (share sheet open), even expired TTL cleanup must keep the file.
        var now = System.currentTimeMillis()
        cache.clock = { now }
        cache.fileTtlMs = 1_000L
        now += 60_000L
        cache.cleanupStale()
        assertTrue("Pinned file must survive cleanup while share chooser is open", cachedFile.exists())

        // Once chooser closes, file becomes eligible and gets swept after TTL.
        manager.markShareClosed(payload)
        cache.cleanupStale()
        assertTrue("Freshly closed file stays within TTL grace window", cachedFile.exists())
        now += 2_000L
        cache.cleanupStale()
        assertFalse("Expired unpinned file must be swept", cachedFile.exists())
    }

    @Test
    fun `save-copy mode exports to storage, records history, deletes cache temp, and shares storage uri`() = runTest {
        settings.setSaveQuickSharedMedia(true)
        val bytes = "threads-mp4-bytes-123456".toByteArray()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(bytes))
        )

        val item = sampleItem(directUrl = server.url("/clip.mp4").toString(), kind = FormatKind.VIDEO, container = "MP4")
        val payload = manager.prepareShare(item)

        assertTrue(payload.savedToStorage)
        assertNull(payload.cachedFile)
        assertEquals(exportedUri, payload.shareUri)
        assertEquals("video/mp4", payload.mimeType)

        // Exported bytes match and temp file was cleaned up immediately.
        assertEquals(1, gateway.insertCount)
        assertArrayEquals(bytes, gateway.writtenBytes.toByteArray())
        assertTrue("Temp cache file must be deleted after save-copy export", cacheDir.listFiles().orEmpty().isEmpty())

        // History entry was recorded for Downloads -> Completed.
        val history = database.downloadDao().getAllHistory().first()
        assertEquals(1, history.size)
        assertEquals(exportedUri.toString(), history.single().localUri)
        assertEquals("video/mp4", history.single().mimeType)
        assertEquals(bytes.size.toLong(), history.single().fileSizeBytes)
        assertEquals(Platform.INSTAGRAM.name, history.single().platform)
    }

    @Test
    fun `cache startup cleanup sweeps orphan tmp files and enforces LRU cap`() {
        var now = 1_000_000L
        cache.clock = { now }
        cache.maxCacheSizeBytes = 10L
        cache.fileTtlMs = 60_000L

        val orphanTmp = File(cacheDir, "orphan.tmp").apply {
            writeBytes(ByteArray(4))
            setLastModified(now)
        }
        val oldest = File(cacheDir, "a.jpg").apply {
            writeBytes(ByteArray(7))
            setLastModified(now - 5_000L)
        }
        val newest = File(cacheDir, "b.jpg").apply {
            writeBytes(ByteArray(7))
            setLastModified(now - 1_000L)
        }

        cache.cleanupOnStartup()

        assertFalse("Orphan .tmp should be removed at startup", orphanTmp.exists())
        assertFalse("Oldest entry should be evicted to respect 10-byte cap", oldest.exists())
        assertTrue("Newest entry fits within 10-byte cap", newest.exists())
    }

    @Test
    fun `pin repins unpinned file past TTL and returns false for deleted file`() {
        var now = 1_000_000L
        cache.clock = { now }
        cache.fileTtlMs = 1_000L

        val tempFile = cache.allocateTempFile().apply { writeBytes("payload".toByteArray()) }
        val committed = cache.commitTempFile(tempFile, "pinned.jpg")

        // Unpin, then re-pin before cleanup.
        cache.markEligibleForCleanup(committed)
        assertTrue(cache.pin(committed))

        now += 60_000L
        cache.cleanupStale()
        assertTrue("Re-pinned file must survive cleanup past TTL", committed.exists())

        // Once unpinned and deleted, pin() must return false.
        cache.markEligibleForCleanup(committed)
        now += 60_000L
        cache.cleanupStale()
        assertFalse(committed.exists())
        assertFalse("pin() must return false if file was already deleted", cache.pin(committed))
    }

    @Test
    fun `repinCachedShare handles saved-to-storage, existing cached, and deleted cached payloads`() = runTest {
        var now = 1_000_000L
        cache.clock = { now }
        cache.fileTtlMs = 1_000L

        // 1. Saved-to-storage payload (cachedFile == null) always returns true.
        val savedPayload = QuickSharePayload(
            shareUri = exportedUri,
            mimeType = "video/mp4",
            title = "Saved",
            cachedFile = null,
            savedToStorage = true,
        )
        assertTrue(manager.repinCachedShare(savedPayload))

        // 2. Existing cached file: re-pinning keeps it alive past TTL.
        val tempFile = cache.allocateTempFile().apply { writeBytes("cached-bytes".toByteArray()) }
        val cachedFile = cache.commitTempFile(tempFile, "cached.jpg")
        val cachedPayload = QuickSharePayload(
            shareUri = Uri.parse("content://com.socialdl.src.fileprovider/quick_share/${cachedFile.name}"),
            mimeType = "image/jpeg",
            title = "Cached",
            cachedFile = cachedFile,
            savedToStorage = false,
        )
        manager.markShareClosed(cachedPayload)
        assertTrue(manager.repinCachedShare(cachedPayload))
        now += 60_000L
        cache.cleanupStale()
        assertTrue("Re-pinned cached payload file must survive cleanup past TTL", cachedFile.exists())

        // 3. Deleted cached file returns false.
        manager.markShareClosed(cachedPayload)
        now += 60_000L
        cache.cleanupStale()
        assertFalse(cachedFile.exists())
        assertFalse(manager.repinCachedShare(cachedPayload))
    }

    @Test
    fun `commitTempFile defers sweeping expired neighbors while sweepCache evicts them and preserves protectedFile`() = runTest {
        var now = 1_000_000L
        cache.clock = { now }
        cache.fileTtlMs = 1_000L

        val expiredNeighbor = File(cacheDir, "expired.jpg").apply {
            writeBytes("old-bytes".toByteArray())
            setLastModified(now - 10_000L)
        }
        val protectedUnpinned = File(cacheDir, "protected.jpg").apply {
            writeBytes("keep-bytes".toByteArray())
            setLastModified(now - 10_000L)
        }

        val tempFile = cache.allocateTempFile().apply { writeBytes("fresh-bytes".toByteArray()) }
        val committed = cache.commitTempFile(tempFile, "fresh.jpg")

        assertTrue("Committed file must exist", committed.exists())
        assertTrue("commitTempFile must not synchronously sweep expired neighbors", expiredNeighbor.exists())

        manager.sweepCache(protectedFile = protectedUnpinned)

        assertFalse("sweepCache must evict expired unpinned files", expiredNeighbor.exists())
        assertTrue("sweepCache must preserve protectedFile even if expired", protectedUnpinned.exists())
        assertTrue("sweepCache must preserve pinned committed file", committed.exists())
    }

    private fun sampleItem(
        directUrl: String,
        kind: FormatKind,
        container: String,
    ): MediaItem {
        val format = MediaFormat(
            id = "direct_1",
            kind = kind,
            container = container,
            label = if (kind == FormatKind.VIDEO) "Video" else "Image",
            directUrl = directUrl,
            requiresMuxing = false,
        )
        return MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = "https://www.instagram.com/p/ABC123/",
            title = "Sample Post",
            author = "@creator",
            videoFormats = if (kind == FormatKind.VIDEO) listOf(format) else emptyList(),
            imageFormats = if (kind == FormatKind.IMAGE) listOf(format) else emptyList(),
        )
    }

    private class RecordingGateway(private val targetUri: Uri) : MediaStoreGateway {
        var insertCount = 0
        val writtenBytes = ByteArrayOutputStream()

        override fun insert(collection: Uri, values: ContentValues): Uri {
            insertCount++
            return targetUri
        }

        override fun openOutputStream(uri: Uri): OutputStream = writtenBytes

        override fun update(
            uri: Uri,
            values: ContentValues,
            selection: String?,
            selectionArgs: Array<String>?,
        ): Int = 1

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 1

        override fun createDocument(treeUri: Uri, mimeType: String, displayName: String): Uri = targetUri

        override fun deleteDocument(uri: Uri): Boolean = true
    }
}
