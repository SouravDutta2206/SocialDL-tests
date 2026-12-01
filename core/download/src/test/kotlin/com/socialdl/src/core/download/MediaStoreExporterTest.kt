package com.socialdl.src.core.download

import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.settings.DEFAULT_AUDIO_FOLDER_RELATIVE
import com.socialdl.src.core.settings.DEFAULT_IMAGE_FOLDER_RELATIVE
import com.socialdl.src.core.settings.DEFAULT_VIDEO_FOLDER_RELATIVE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Phase 5 / finding #5: export cancellation and publish separation.
 *
 * Runs against a fake [MediaStoreGateway] so every insert/update/delete the
 * exporter performs is observable. The behaviour under test is the guarantee the
 * phase exists for: a cancelled or abandoned export leaves no published row behind,
 * and only the row this export created is ever deleted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MediaStoreExporterTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val pendingUri: Uri = Uri.parse("content://media/external/video/media/42")
    private val treeUri: Uri = Uri.parse("content://com.example.documents/tree/downloads")
    private val documentUri: Uri =
        Uri.parse("content://com.example.documents/tree/downloads/document/exported")

    @Test
    fun `successful export copies the file and clears IS_PENDING exactly once`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        val bytes = payload()
        val file = payloadFile(bytes)

        val uri = export(MediaStoreExporter(store), file)

        assertEquals(pendingUri, uri)
        assertEquals(1, store.insertedValues.size)
        assertEquals(
            "video defaults land under Download/SocialDL/videos",
            DEFAULT_VIDEO_FOLDER_RELATIVE,
            store.insertedValues.single().getAsString(MediaStore.MediaColumns.RELATIVE_PATH),
        )
        assertEquals(
            "Q+ must insert through the Downloads collection for a Download/ path",
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            store.insertedCollections.single(),
        )
        assertEquals(
            1,
            store.insertedValues.single().getAsInteger(MediaStore.MediaColumns.IS_PENDING)!!.toInt(),
        )
        assertArrayEquals("the export must be byte-exact", bytes, store.writtenBytes())
        assertEquals(1, store.updatedValues.size)
        assertEquals(
            0,
            store.updatedValues.single().getAsInteger(MediaStore.MediaColumns.IS_PENDING)!!.toInt(),
        )
        assertTrue("a successful export must not delete its row", store.deletedUris.isEmpty())
    }

    @Test
    fun `cancellation during the copy deletes the row and never publishes`() {
        val store = FakeMediaStoreGateway(pendingUri)
        val bytes = payload()
        val file = payloadFile(bytes)
        val job = Job()
        store.outputStream = object : OutputStream() {
            private var written = 0L

            override fun write(b: ByteArray, off: Int, len: Int) {
                written += len
                if (written >= EXPORT_COPY_BUFFER_SIZE) job.cancel()
            }

            override fun write(b: Int) {
                written += 1
                if (written >= EXPORT_COPY_BUFFER_SIZE) job.cancel()
            }
        }

        val outcome = CompletableDeferred<Result<Uri?>>()
        val caller = CoroutineScope(Dispatchers.Default).launch(job) {
            outcome.complete(runCatching { export(MediaStoreExporter(store), file) })
        }
        val failure = runBlocking { outcome.await() }.exceptionOrNull()
        runBlocking { caller.join() }

        assertTrue(job.isCancelled)
        assertTrue(
            "the exporter must rethrow the cancellation, not report a failed export: $failure",
            failure is CancellationException,
        )
        assertEquals(
            "the row created by this export must be deleted",
            listOf(pendingUri),
            store.deletedUris,
        )
        assertTrue("a cancelled export must never be published", store.updatedValues.isEmpty())
    }

    @Test
    fun `a refused publish deletes the row instead of publishing it`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        val bytes = payload()

        val uri = export(MediaStoreExporter(store), payloadFile(bytes), onBeforePublish = { false })

        assertNull("a refused publish must not return a URI", uri)
        assertEquals(listOf(pendingUri), store.deletedUris)
        assertTrue("a refused publish must not clear IS_PENDING", store.updatedValues.isEmpty())
        assertEquals("the copy itself must have completed", bytes.size, store.writtenBytes().size)
    }

    @Test
    fun `cancellation before publish deletes the row and rethrows`() {
        val store = FakeMediaStoreGateway(pendingUri)

        assertThrows(CancellationException::class.java) {
            runBlocking {
                export(
                    MediaStoreExporter(store),
                    payloadFile(),
                    onBeforePublish = { throw CancellationException("cancelled while copying") },
                )
            }
        }

        assertEquals(listOf(pendingUri), store.deletedUris)
        assertTrue(store.updatedValues.isEmpty())
    }

    @Test
    fun `a failing pending-row callback deletes the row and rethrows`() {
        val store = FakeMediaStoreGateway(pendingUri)
        val failure = IllegalStateException("job row vanished")

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                export(MediaStoreExporter(store), payloadFile(), onPendingRowCreated = { throw failure })
            }
        }

        assertSame(failure, thrown)
        assertEquals(listOf(pendingUri), store.deletedUris)
        assertTrue(store.updatedValues.isEmpty())
        assertEquals("no bytes may be copied for an aborted row", 0, store.writtenBytes().size)
    }

    @Test
    fun `a pending-row callback returning false deletes the row`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)

        val uri = export(MediaStoreExporter(store), payloadFile(), onPendingRowCreated = { false })

        assertNull(uri)
        assertEquals(listOf(pendingUri), store.deletedUris)
        assertTrue(store.updatedValues.isEmpty())
        assertEquals("no bytes may be copied for an aborted row", 0, store.writtenBytes().size)
    }

    @Test
    fun `a missing output stream deletes the row and reports failure`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        store.outputStream = null

        val uri = export(MediaStoreExporter(store), payloadFile())

        assertNull(uri)
        assertEquals(listOf(pendingUri), store.deletedUris)
        assertTrue(store.updatedValues.isEmpty())
    }

    @Test
    fun `a failed copy deletes the row and reports failure`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        val failure = IOException("disk I/O error")
        store.outputStream = object : OutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) = throw failure

            override fun write(b: Int) = throw failure
        }

        val uri = export(MediaStoreExporter(store), payloadFile())

        assertNull("a failed copy is a failure, not a cancellation", uri)
        assertEquals(listOf(pendingUri), store.deletedUris)
        assertTrue("a failed copy must not be published", store.updatedValues.isEmpty())
    }

    @Test
    fun `a copy rejected for missing storage permission deletes the row and rethrows`() {
        val store = FakeMediaStoreGateway(pendingUri)
        val failure = SecurityException("WRITE_EXTERNAL_STORAGE denied")
        store.outputStream = object : OutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) = throw failure

            override fun write(b: Int) = throw failure
        }

        val thrown = assertThrows(SecurityException::class.java) {
            runBlocking { export(MediaStoreExporter(store), payloadFile()) }
        }

        assertSame(failure, thrown)
        assertEquals(
            "the row created by this export must be deleted before rethrowing",
            listOf(pendingUri),
            store.deletedUris,
        )
        assertTrue(store.updatedValues.isEmpty())
    }

    @Test
    fun `a copy that runs out of space deletes the row and rethrows`() {
        val store = FakeMediaStoreGateway(pendingUri)
        val failure = IOException("ENOSPC: No space left on device")
        store.outputStream = object : OutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) = throw failure

            override fun write(b: Int) = throw failure
        }

        val thrown = assertThrows(IOException::class.java) {
            runBlocking { export(MediaStoreExporter(store), payloadFile()) }
        }

        assertSame(failure, thrown)
        assertEquals(listOf(pendingUri), store.deletedUris)
        assertTrue(store.updatedValues.isEmpty())
    }

    @Test
    fun `a permission-denied insert rethrows without creating a row`() {
        val store = FakeMediaStoreGateway(
            pendingUri,
            insertException = SecurityException("storage permission denied"),
        )

        assertThrows(SecurityException::class.java) {
            runBlocking { export(MediaStoreExporter(store), payloadFile()) }
        }

        assertTrue("no row was created", store.deletedUris.isEmpty())
        assertTrue(store.updatedValues.isEmpty())
    }

    @Test
    fun `a row that vanished before publish is not deleted again`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        store.updateResult = 0

        val uri = export(MediaStoreExporter(store), payloadFile())

        assertNull(uri)
        assertEquals(1, store.updatedValues.size)
        assertTrue("nothing to delete when the provider already dropped the row", store.deletedUris.isEmpty())
    }

    @Test
    fun `an insert failure returns null without touching a row`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        store.insertResult = null

        val uri = export(MediaStoreExporter(store), payloadFile())

        assertNull(uri)
        assertTrue(store.deletedUris.isEmpty())
        assertTrue(store.updatedValues.isEmpty())
    }

    @Test
    @Config(sdk = [28])
    fun `pre-Q export publishes without an IS_PENDING update`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        val bytes = payload(4096)
        var pendingCallbackInvoked = false

        val uri = export(
            MediaStoreExporter(store),
            payloadFile(bytes),
            onPendingRowCreated = {
                pendingCallbackInvoked = true
                true
            },
        )

        assertEquals(pendingUri, uri)
        assertFalse("pre-Q has no pending row to persist", pendingCallbackInvoked)
        assertFalse(
            "pre-Q must not write IS_PENDING",
            store.insertedValues.single().containsKey(MediaStore.MediaColumns.IS_PENDING),
        )
        assertTrue("pre-Q has no publish update", store.updatedValues.isEmpty())
        assertArrayEquals(bytes, store.writtenBytes())
        assertTrue(store.deletedUris.isEmpty())
    }

    @Test
    @Config(sdk = [28])
    fun `pre-Q export writes a DATA path under the SocialDL folder`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)

        export(MediaStoreExporter(store), payloadFile())

        val dataPath = store.insertedValues.single()
            .getAsString(MediaStore.MediaColumns.DATA)
        val expectedDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "SocialDL/videos",
        )
        assertTrue(
            "pre-Q needs an explicit DATA path under Download/SocialDL/videos (was $dataPath)",
            dataPath != null && dataPath.startsWith(expectedDir.absolutePath),
        )
        assertTrue(
            "the file must keep its sanitized display name",
            dataPath!!.endsWith(".mp4"),
        )
    }

    @Test
    @Config(sdk = [28])
    fun `pre-Q refused publish deletes the inserted row`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)

        val uri = export(MediaStoreExporter(store), payloadFile(), onBeforePublish = { false })

        assertNull(uri)
        assertEquals(listOf(pendingUri), store.deletedUris)
        assertTrue(store.updatedValues.isEmpty())
    }

    @Test
    fun `image defaults land under Download SocialDL images`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)

        export(
            MediaStoreExporter(store),
            payloadFile(),
            container = "JPG",
            kind = FormatKind.IMAGE,
        )

        val values = store.insertedValues.single()
        assertEquals(
            DEFAULT_IMAGE_FOLDER_RELATIVE,
            values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH),
        )
        assertEquals(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            store.insertedCollections.single(),
        )
        assertTrue(values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!!.endsWith(".jpg"))
    }

    @Test
    fun `a custom tree URI exports a SAF document without pending-row handling`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        store.createDocumentResult = documentUri
        val bytes = payload()
        var pendingCallbackInvoked = false

        val uri = export(
            MediaStoreExporter(store),
            payloadFile(bytes),
            customTreeUri = treeUri,
            onPendingRowCreated = {
                pendingCallbackInvoked = true
                true
            },
        )

        assertEquals(documentUri, uri)
        assertFalse("SAF has no pending row to persist", pendingCallbackInvoked)
        assertTrue("a SAF export must not insert a MediaStore row", store.insertedValues.isEmpty())
        assertTrue("a SAF export must not publish an IS_PENDING row", store.updatedValues.isEmpty())
        assertTrue(store.deletedDocumentUris.isEmpty())
        assertArrayEquals(bytes, store.writtenBytes())

        val (tree, mimeType, displayName) = store.createdDocuments.single()
        assertEquals(treeUri, tree)
        assertEquals("video/mp4", mimeType)
        assertTrue(displayName.endsWith(".mp4"))
    }

    @Test
    fun `SAF cancellation during the copy deletes the created document`() {
        val store = FakeMediaStoreGateway(pendingUri)
        store.createDocumentResult = documentUri
        val job = Job()
        store.outputStream = object : OutputStream() {
            private var written = 0L

            override fun write(b: ByteArray, off: Int, len: Int) {
                written += len
                if (written >= EXPORT_COPY_BUFFER_SIZE) job.cancel()
            }

            override fun write(b: Int) {
                written += 1
                if (written >= EXPORT_COPY_BUFFER_SIZE) job.cancel()
            }
        }

        val outcome = CompletableDeferred<Result<Uri?>>()
        val caller = CoroutineScope(Dispatchers.Default).launch(job) {
            outcome.complete(
                runCatching { export(MediaStoreExporter(store), payloadFile(), customTreeUri = treeUri) }
            )
        }
        val failure = runBlocking { outcome.await() }.exceptionOrNull()
        runBlocking { caller.join() }

        assertTrue(job.isCancelled)
        assertTrue(
            "the exporter must rethrow the cancellation: $failure",
            failure is CancellationException,
        )
        assertEquals(listOf(documentUri), store.deletedDocumentUris)
        assertTrue("a cancelled SAF export never publishes", store.updatedValues.isEmpty())
        assertTrue(store.insertedValues.isEmpty())
    }

    @Test
    fun `a refused SAF publish deletes the created document`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        store.createDocumentResult = documentUri

        val uri = export(
            MediaStoreExporter(store),
            payloadFile(),
            customTreeUri = treeUri,
            onBeforePublish = { false },
        )

        assertNull(uri)
        assertEquals(listOf(documentUri), store.deletedDocumentUris)
        assertTrue(store.updatedValues.isEmpty())
        assertTrue(store.insertedValues.isEmpty())
    }

    @Test
    fun `a missing SAF output stream deletes the created document`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        store.createDocumentResult = documentUri
        store.outputStream = null

        val uri = export(MediaStoreExporter(store), payloadFile(), customTreeUri = treeUri)

        assertNull(uri)
        assertEquals(listOf(documentUri), store.deletedDocumentUris)
        assertTrue(store.updatedValues.isEmpty())
    }

    @Test
    fun `trimmed filenames stay within forty characters and keep the suffix`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        val exporter = MediaStoreExporter(store)
        val longTitle = "This is a deliberately long caption that is far beyond the budget"

        (1..3).forEach { slot ->
            export(
                exporter,
                payloadFile(),
                container = "JPG",
                kind = FormatKind.IMAGE,
                carouselIndex = slot,
                title = longTitle,
                trimFilenames = true,
            )
        }

        val names = store.insertedValues.map { it.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!! }
        assertEquals("every slide keeps its own file", 3, names.toSet().size)
        names.forEachIndexed { index, name ->
            assertTrue(
                "trimmed names must fit in 40 characters (was ${name.length}: $name)",
                name.length <= MAX_TRIMMED_FILENAME_LENGTH,
            )
            assertTrue("the extension must survive trimming: $name", name.endsWith(".jpg"))
            assertTrue(
                "the timestamp must survive trimming: $name",
                Regex("""_\d{8}_\d{6}\.jpg$""").containsMatchIn(name),
            )
            assertTrue(
                "the carousel slot must survive trimming: $name",
                name.contains("_${index + 1}_"),
            )
        }
    }

    @Test
    fun `an untrimmed long filename keeps the full title`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        val title = "A long caption that is allowed to exceed the trimmed filename budget"

        export(MediaStoreExporter(store), payloadFile(), title = title)

        val name = store.insertedValues.single().getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!!
        assertTrue("untrimmed names may exceed 40 characters: $name", name.length > 40)
        assertTrue(name.startsWith("A_long_caption"))
    }

    // ---- helpers ----

    private suspend fun export(
        exporter: MediaStoreExporter,
        file: File,
        container: String = "MP4",
        kind: FormatKind = FormatKind.VIDEO,
        carouselIndex: Int? = null,
        title: String = "clip",
        customTreeUri: Uri? = null,
        trimFilenames: Boolean = false,
        onPendingRowCreated: suspend (Uri) -> Boolean = { true },
        onBeforePublish: suspend () -> Boolean = { true },
    ): Uri? = exporter.export(
        file = file,
        title = title,
        container = container,
        kind = kind,
        carouselIndex = carouselIndex,
        onPendingRowCreated = onPendingRowCreated,
        onBeforePublish = onBeforePublish,
        customTreeUri = customTreeUri,
        trimFilenames = trimFilenames,
    )

    @Test
    fun `audio webm is rejected before any row is created`() {
        val store = FakeMediaStoreGateway(pendingUri)

        assertThrows(UnsupportedMediaTypeException::class.java) {
            runBlocking {
                export(
                    MediaStoreExporter(store),
                    payloadFile(),
                    container = "WEBM",
                    kind = FormatKind.AUDIO,
                )
            }
        }
        assertTrue("the provider must never see the invalid pair", store.insertedValues.isEmpty())
    }

    @Test
    fun `provider rejection returns null and publishes nothing`() {
        val store = FakeMediaStoreGateway(
            pendingUri,
            insertException = IllegalArgumentException("Unsupported MIME type audio/webm"),
        )

        val uri = runBlocking { export(MediaStoreExporter(store), payloadFile()) }

        assertNull(uri)
        assertTrue("a rejected insert never publishes", store.updatedValues.isEmpty())
        assertTrue("a rejected insert has no row to delete", store.deletedUris.isEmpty())
    }

    @Test
    fun `opus audio lands in the downloads collection with its own mime type`() {
        val store = FakeMediaStoreGateway(pendingUri)

        val uri = runBlocking {
            export(
                MediaStoreExporter(store),
                payloadFile(),
                container = "OPUS",
                kind = FormatKind.AUDIO,
            )
        }

        assertEquals(pendingUri, uri)
        val values = store.insertedValues.single()
        assertEquals("audio/ogg", values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals(
            DEFAULT_AUDIO_FOLDER_RELATIVE,
            values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH),
        )
        assertEquals(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            store.insertedCollections.single(),
        )
        assertTrue(
            "the file keeps the .opus extension",
            values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!!.endsWith(".opus"),
        )
    }

    /**
     * Regression: every slide of a carousel carries the post caption as its title and
     * exports within the same second, so a title+timestamp name made all of them
     * insert the same DISPLAY_NAME. MediaProvider then reused one row and each copy
     * overwrote the previous slide — "Download all" published fewer files than items.
     */
    @Test
    fun `carousel siblings export under distinct display names`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        val exporter = MediaStoreExporter(store)

        (1..4).forEach { slot ->
            export(exporter, payloadFile(), container = "JPG", kind = FormatKind.IMAGE, carouselIndex = slot)
        }

        val names = store.insertedValues.map { it.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!! }
        assertEquals("every slide must get its own row", 4, names.size)
        assertEquals("the slides must not share a display name", 4, names.toSet().size)
        (1..4).forEach { slot ->
            val name = names[slot - 1]
            assertTrue("slot $slot must be encoded in '$name'", name.startsWith("clip_${slot}_"))
        }
    }

    @Test
    fun `a single item keeps an unnumbered display name`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)

        export(MediaStoreExporter(store), payloadFile())

        val name = store.insertedValues.single().getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!!
        assertTrue(
            "a non-carousel download must not grow a slot suffix: $name",
            Regex("""clip_\d{8}_\d{6}\.mp4""").matches(name),
        )
    }

    @Test
    fun `a dotted title never becomes a hidden dotfile`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)

        export(MediaStoreExporter(store), payloadFile(), title = "..hidden")

        val name = store.insertedValues.single().getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!!
        assertFalse("the name must not start with a dot: $name", name.startsWith("."))
        assertTrue("the title survives with separators trimmed: $name", name.startsWith("hidden_"))
    }

    @Test
    fun `a title with no usable ascii falls back to a stable hashed name`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        val exporter = MediaStoreExporter(store)

        export(exporter, payloadFile(), title = "日本語の動画")
        export(exporter, payloadFile(), title = "🔥🔥")
        export(exporter, payloadFile(), title = "...")

        val names = store.insertedValues.map { it.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!! }
        assertEquals("every export needs a usable name", 3, names.toSet().size)
        names.forEach { name ->
            assertTrue(
                "non-ASCII-only titles must become media_<hash>_<timestamp>: $name",
                Regex("""media_[0-9a-f]{8}_\d{8}_\d{6}\.mp4""").matches(name),
            )
        }

        // Deterministic: the same title always hashes the same.
        export(exporter, payloadFile(), title = "日本語の動画")
        val repeated = store.insertedValues.last().getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!!
        fun hashOf(name: String): String? =
            Regex("""media_([0-9a-f]{8})_""").find(name)?.groupValues?.get(1)
        assertEquals(hashOf(names[0]), hashOf(repeated))
    }

    @Test
    fun `distinct non-ascii titles sharing ascii letters get distinct names`() = runBlocking {
        val store = FakeMediaStoreGateway(pendingUri)
        val exporter = MediaStoreExporter(store)

        export(exporter, payloadFile(), title = "Café")
        export(exporter, payloadFile(), title = "Cafe\u0301")
        export(exporter, payloadFile(), title = "Cafè")

        val names = store.insertedValues
            .map { it.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!! }
        assertEquals(
            "titles that sanitize to the same ASCII base must be hash-separated",
            3,
            names.toSet().size,
        )
        names.forEach { name ->
            assertTrue("the ASCII base is retained: $name", name.startsWith("Caf"))
        }
    }

    /** More than one copy buffer so the copy loop iterates several times. */
    private fun payload(size: Int = 3 * EXPORT_COPY_BUFFER_SIZE + 17): ByteArray =
        ByteArray(size) { index -> (index % 251).toByte() }

    private fun payloadFile(bytes: ByteArray = payload()): File =
        temporaryFolder.newFile("media-${System.nanoTime()}.tmp").apply { writeBytes(bytes) }

    /** Records every MediaStore operation so deletes and publishes can be asserted exactly. */
    private class FakeMediaStoreGateway(
        private val insertedUri: Uri,
        private val insertException: Exception? = null,
    ) : MediaStoreGateway {

        var insertResult: Uri? = insertedUri
        var outputStream: OutputStream? = ByteArrayOutputStream()
        var updateResult: Int = 1
        var createDocumentResult: Uri? = null

        val insertedCollections = mutableListOf<Uri>()
        val insertedValues = mutableListOf<ContentValues>()
        val updatedValues = mutableListOf<ContentValues>()
        val deletedUris = mutableListOf<Uri>()
        val createdDocuments = mutableListOf<Triple<Uri, String, String>>()
        val deletedDocumentUris = mutableListOf<Uri>()

        fun writtenBytes(): ByteArray =
            (outputStream as? ByteArrayOutputStream)?.toByteArray() ?: ByteArray(0)

        override fun insert(collection: Uri, values: ContentValues): Uri? {
            insertException?.let { throw it }
            insertedCollections += collection
            insertedValues += ContentValues(values)
            return insertResult
        }

        override fun openOutputStream(uri: Uri): OutputStream? = outputStream

        override fun update(
            uri: Uri,
            values: ContentValues,
            selection: String?,
            selectionArgs: Array<String>?,
        ): Int {
            updatedValues += ContentValues(values)
            return updateResult
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int {
            deletedUris += uri
            return 1
        }

        override fun createDocument(treeUri: Uri, mimeType: String, displayName: String): Uri? {
            createdDocuments += Triple(treeUri, mimeType, displayName)
            return createDocumentResult
        }

        override fun deleteDocument(uri: Uri): Boolean {
            deletedDocumentUris += uri
            return true
        }
    }
}
