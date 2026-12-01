package com.socialdl.src.core.download

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class DownloadErrorTest {

    // ---- DownloadError.from() ----

    @Test
    fun `http statuses map to specific user errors`() {
        assertEquals(DownloadError.NotFound, DownloadError.from(HttpStatusException(404, null, "not found")))
        assertEquals(DownloadError.NotFound, DownloadError.from(HttpStatusException(410, null, "gone")))
        assertEquals(DownloadError.AccessDenied, DownloadError.from(HttpStatusException(401, null, "unauthorized")))
        assertEquals(DownloadError.AccessDenied, DownloadError.from(HttpStatusException(403, null, "forbidden")))
        assertEquals(DownloadError.RateLimited, DownloadError.from(HttpStatusException(429, 1000, "slow down")))
        assertEquals(DownloadError.ServerError, DownloadError.from(HttpStatusException(500, null, "oops")))
        assertEquals(DownloadError.ServerError, DownloadError.from(HttpStatusException(503, null, "unavailable")))
    }

    @Test
    fun `storage and permission failures are not reported as network errors`() {
        assertEquals(
            DownloadError.StorageFull,
            DownloadError.from(IOException("write failed: ENOSPC (No space left on device)"))
        )
        assertEquals(
            DownloadError.StorageFull,
            DownloadError.from(InsufficientStorageException(requiredBytes = 2000L, availableBytes = 1000L))
        )
        assertEquals(
            DownloadError.StoragePermission,
            DownloadError.from(SecurityException("MediaStore insert denied"))
        )
    }

    @Test
    fun `range, media type, cancellation, transport, and unknown failures map accurately`() {
        assertEquals(DownloadError.Interrupted, DownloadError.from(CancellationException("stopped")))
        assertEquals(DownloadError.ServerError, DownloadError.from(RangeInvalidException("mismatch")))
        assertEquals(DownloadError.ServerError, DownloadError.from(RangeNotSatisfiableException("416")))
        assertEquals(DownloadError.ServerError, DownloadError.from(RangeNotSupportedException("200")))
        assertEquals(DownloadError.UnsupportedFormat, DownloadError.from(UnsupportedMediaTypeException("audio/webm")))
        assertEquals(DownloadError.ServerError, DownloadError.from(IOException("HTTP error 502")))
        assertEquals(DownloadError.NetworkFailure, DownloadError.from(SocketTimeoutException("timeout")))
        assertEquals(DownloadError.NetworkFailure, DownloadError.from(UnknownHostException("dns")))
        assertEquals(DownloadError.NetworkFailure, DownloadError.from(ConnectException("refused")))
        assertEquals(DownloadError.NetworkFailure, DownloadError.from(SocketException("reset")))
        assertEquals(DownloadError.NetworkFailure, DownloadError.from(IOException("connection reset")))
        assertEquals(DownloadError.Unknown, DownloadError.from(IllegalStateException("unexpected")))
    }

    @Test
    fun `wrapped causes preserve typed classification across cause chain`() {
        val wrappedServer = IOException(
            "Failed to download chunk 0-9 after 5 attempts",
            HttpStatusException(503, null, "HTTP error 503"),
        )
        assertEquals(DownloadError.ServerError, DownloadError.from(wrappedServer))

        val wrappedNotFound = IOException(
            "Failed to download chunk 0-9 after 5 attempts",
            HttpStatusException(404, null, "HTTP error 404"),
        )
        assertEquals(DownloadError.NotFound, DownloadError.from(wrappedNotFound))

        val wrappedStorage = IOException(
            "Failed to download chunk 0-9 after 5 attempts",
            IOException("write failed: ENOSPC (No space left on device)"),
        )
        assertEquals(DownloadError.StorageFull, DownloadError.from(wrappedStorage))
    }

    // ---- isRetryableTransferError() ----

    @Test
    fun `transient network and server errors are retryable`() {
        assertTrue(IOException("connection reset").isRetryableTransferError())
        assertTrue(SocketTimeoutException("timeout").isRetryableTransferError())
        assertTrue(ConnectException("refused").isRetryableTransferError())
        assertTrue(UnknownHostException("dns").isRetryableTransferError())
        assertTrue(SocketException("broken pipe").isRetryableTransferError())
        assertTrue(HttpStatusException(408, null, "timeout").isRetryableTransferError())
        assertTrue(HttpStatusException(429, 1000, "rate limited").isRetryableTransferError())
        assertTrue(HttpStatusException(500, null, "server error").isRetryableTransferError())
        assertTrue(HttpStatusException(503, null, "unavailable").isRetryableTransferError())
    }

    @Test
    fun `permanent client, storage, range, and non-io errors are not retryable`() {
        assertFalse(IOException("write failed: ENOSPC (No space left on device)").isRetryableTransferError())
        assertFalse(HttpStatusException(401, null, "unauthorized").isRetryableTransferError())
        assertFalse(HttpStatusException(403, null, "forbidden").isRetryableTransferError())
        assertFalse(HttpStatusException(404, null, "not found").isRetryableTransferError())
        assertFalse(RangeInvalidException("Content-Range starts at 5, expected 0").isRetryableTransferError())
        assertFalse(RangeNotSatisfiableException("416").isRetryableTransferError())
        assertFalse(RangeNotSupportedException("200").isRetryableTransferError())
        assertFalse(IllegalStateException("bug").isRetryableTransferError())
    }
}
