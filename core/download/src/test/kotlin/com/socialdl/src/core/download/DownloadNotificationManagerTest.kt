package com.socialdl.src.core.download

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.model.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Pins the foreground notification text and progress mode: a known total shows a
 * determinate percent, an unknown total never invents one, and the mux/export
 * phases are indeterminate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadNotificationManagerTest {

    private lateinit var manager: DownloadNotificationManager

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        manager = DownloadNotificationManager(context)
    }

    private fun buildNotification(
        status: DownloadStatus,
        progress: Float,
        downloadedBytes: Long,
        totalBytes: Long?,
    ): Notification = manager.buildForegroundInfo(
        jobId = UUID.randomUUID().toString(),
        title = "Test download",
        status = status,
        progress = progress,
        downloadedBytes = downloadedBytes,
        totalBytes = totalBytes,
    ).notification

    private fun Notification.text(): String =
        extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test
    fun `known total shows size and percent with determinate progress`() {
        val notification = buildNotification(
            status = DownloadStatus.DOWNLOADING,
            progress = 0.5f,
            downloadedBytes = 5L * 1024 * 1024,
            totalBytes = 10L * 1024 * 1024,
        )
        val text = notification.text()

        assertTrue("expected byte count and total: $text", text.contains("5.0 MB of 10.0 MB"))
        assertTrue("expected percent: $text", text.contains("(50%)"))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(50, notification.extras.getInt(Notification.EXTRA_PROGRESS))
    }

    @Test
    fun `unknown total shows downloaded bytes without percent and indeterminate progress`() {
        val notification = buildNotification(
            status = DownloadStatus.DOWNLOADING,
            progress = 0f,
            downloadedBytes = 2L * 1024 * 1024,
            totalBytes = null,
        )
        val text = notification.text()

        assertTrue("expected downloaded byte count: $text", text.contains("2.0 MB downloaded"))
        assertFalse("unknown total must not invent a percent: $text", text.contains("%"))
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
    }

    @Test
    fun `zero total is treated as unknown and zero bytes reads as downloading`() {
        val zeroBytes = buildNotification(
            status = DownloadStatus.QUEUED,
            progress = 0f,
            downloadedBytes = 0L,
            totalBytes = 0L,
        )
        assertEquals("Downloading...", zeroBytes.text())
        assertTrue(zeroBytes.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))

        val someBytes = buildNotification(
            status = DownloadStatus.DOWNLOADING,
            progress = 0f,
            downloadedBytes = 1024L,
            totalBytes = 0L,
        )
        val someText = someBytes.text()

        assertTrue("expected downloaded byte count: $someText", someText.contains("1.0 KB downloaded"))
        assertFalse("zero total must not invent a percent: $someText", someText.contains("%"))
        assertTrue(someBytes.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
    }

    @Test
    fun `muxing and exporting show indeterminate progress`() {
        for (status in listOf(DownloadStatus.MUXING, DownloadStatus.EXPORTING)) {
            val notification = buildNotification(
                status = status,
                progress = 0.95f,
                downloadedBytes = 1024L,
                totalBytes = 2048L,
            )

            assertTrue(
                "$status must use an indeterminate bar",
                notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)
            )
        }
    }
}
