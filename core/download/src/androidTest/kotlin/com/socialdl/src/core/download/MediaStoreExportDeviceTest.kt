package com.socialdl.src.core.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.socialdl.src.core.model.FormatKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.OutputStream

/**
 * Phase 5 / finding #5 against the real MediaStore provider.
 *
 * The JVM suite fakes [MediaStoreGateway], so it proves the exporter's decision
 * logic but not that `ContentResolver.delete` actually removes the pending row on
 * a device. These tests use the production gateway and assert on the provider
 * itself: a cancelled copy must leave no row, a refused publish must leave no row,
 * and a successful export must be published (IS_PENDING=0) with the bytes intact.
 *
 * Cancellation is made deterministic by a gateway that cancels the caller after a
 * fixed number of bytes has been written to the real output stream — no timing.
 */
@RunWith(AndroidJUnit4::class)
class MediaStoreExportDeviceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val resolver get() = context.contentResolver
    private val insertedUris = mutableListOf<Uri>()

    @After
    fun tearDown() {
        insertedUris.forEach { uri -> runCatching { resolver.delete(uri, null, null) } }
    }

    @Test
    fun successfulExportPublishesARealMediaStoreRow() = runBlocking {
        val bytes = payload(512 * 1024)
        val recorder = RecordingGateway(ContentResolverMediaStoreGateway(resolver))

        val uri = MediaStoreExporter(recorder).export(
            file = payloadFile(bytes),
            title = "SocialDL device export",
            container = "MP4",
            kind = FormatKind.VIDEO,
            onPendingRowCreated = { pending ->
                val row = rowAt(pending)
                assertNotNull("the row must exist while the copy runs", row)
                assertEquals("the row must stay pending during the copy", 1, row!!.isPending)
                true
            },
            onBeforePublish = { true },
        )

        assertNotNull("a successful export must return its URI", uri)
        insertedUris += uri!!
        val row = rowAt(uri!!)
        assertNotNull("the published row must still exist", row)
        assertEquals("a successful export must clear IS_PENDING", 0, row!!.isPending)
        assertEquals("the published size must match the source", bytes.size.toLong(), row.size)
        assertArrayEquals("the published bytes must be intact", bytes, readAll(uri!!))
    }

    @Test
    fun refusedPublishDeletesTheRealRow() = runBlocking {
        val recorder = RecordingGateway(ContentResolverMediaStoreGateway(resolver))

        val uri = MediaStoreExporter(recorder).export(
            file = payloadFile(payload(256 * 1024)),
            title = "SocialDL device export",
            container = "MP4",
            kind = FormatKind.VIDEO,
            onPendingRowCreated = { true },
            onBeforePublish = { false },
        )

        assertNull("a refused publish must not return a URI", uri)
        val inserted = recorder.lastInserted
        assertNotNull("the export must have created a row first", inserted)
        insertedUris += inserted!!
        assertNull("a refused publish must delete the pending row", rowAt(inserted!!))
    }

    @Test
    fun cancellationDuringTheCopyDeletesTheRealRow() {
        val bytes = payload(8 * 1024 * 1024)
        val recorder = RecordingGateway(ContentResolverMediaStoreGateway(resolver))
        val job = Job()
        val gateway = CancellingGateway(
            delegate = recorder,
            cancelAfterBytes = 1024 * 1024,
            cancel = { job.cancel() },
        )

        assertThrows(CancellationException::class.java) {
            runBlocking {
                withContext(job) {
                    MediaStoreExporter(gateway).export(
                        file = payloadFile(bytes),
                        title = "SocialDL cancelled export",
                        container = "MP4",
                        kind = FormatKind.VIDEO,
                        onPendingRowCreated = { true },
                        onBeforePublish = { true },
                    )
                }
            }
        }

        val inserted = recorder.lastInserted
        assertNotNull("the export must have created a row before being cancelled", inserted)
        insertedUris += inserted!!
        assertNull("a cancelled export must delete its pending row", rowAt(inserted!!))
    }

    // ---- helpers ----

    private data class Row(val isPending: Int, val size: Long)

    private fun rowAt(uri: Uri): Row? = resolver.query(
        uri,
        arrayOf(MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE),
        null,
        null,
        null,
    )?.use { cursor ->
        if (!cursor.moveToFirst()) return null
        Row(
            isPending = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)),
            size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)),
        )
    }

    private fun readAll(uri: Uri): ByteArray =
        resolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)

    private fun payload(size: Int): ByteArray = ByteArray(size) { index -> (index % 251).toByte() }

    private fun payloadFile(bytes: ByteArray): File =
        File(context.cacheDir, "export-device-test.mp4").apply { writeBytes(bytes) }

    /** Captures the URI the export inserted so the provider can be queried afterwards. */
    private class RecordingGateway(
        private val delegate: MediaStoreGateway,
    ) : MediaStoreGateway by delegate {

        var lastInserted: Uri? = null

        override fun insert(collection: Uri, values: ContentValues): Uri? =
            delegate.insert(collection, values).also { lastInserted = it }
    }

    /**
     * Wraps the real output stream and cancels the caller once [cancelAfterBytes]
     * has been written. Deterministic: the copy loop's next cancellation check
     * fires immediately after the cancelling write.
     */
    private class CancellingGateway(
        private val delegate: MediaStoreGateway,
        private val cancelAfterBytes: Long,
        private val cancel: () -> Unit,
    ) : MediaStoreGateway by delegate {

        private var written = 0L
        private var cancelled = false

        override fun openOutputStream(uri: Uri): OutputStream? {
            val real = delegate.openOutputStream(uri) ?: return null
            return object : OutputStream() {
                override fun write(b: Int) {
                    real.write(b)
                    accountFor(1)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    real.write(b, off, len)
                    accountFor(len)
                }

                override fun flush() = real.flush()

                override fun close() = real.close()
            }
        }

        private fun accountFor(bytes: Int) {
            written += bytes
            if (!cancelled && written >= cancelAfterBytes) {
                cancelled = true
                cancel()
            }
        }
    }
}
