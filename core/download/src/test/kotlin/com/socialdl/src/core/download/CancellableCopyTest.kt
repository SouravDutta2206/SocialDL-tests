package com.socialdl.src.core.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Phase 5 / finding #5: the export copy must be cancellable between chunks.
 *
 * `InputStream.copyTo` ignores coroutine cancellation entirely — a cancelled
 * WorkManager job would keep copying (and then publish) a multi-hundred-MB file.
 * These tests pin the replacement loop's contract: byte-exact copies, cancellation
 * observed at a chunk boundary, and cancellation never converted into a result.
 */
class CancellableCopyTest {

    @Test
    fun `copies every byte and reports the copied count`() {
        val payload = ByteArray(10_007) { index -> (index % 251).toByte() }
        val output = ByteArrayOutputStream()

        val copied = runBlocking {
            copyStreamCancellable(payload.inputStream(), output, bufferSize = 512)
        }

        assertEquals(payload.size.toLong(), copied)
        assertArrayEquals(payload, output.toByteArray())
    }

    @Test
    fun `stops at the next chunk when the caller is cancelled`() {
        val chunkSize = 32
        val totalChunks = 8
        val job = Job()
        var reads = 0
        val input = object : InputStream() {
            override fun read(): Int = -1

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (reads == totalChunks) return -1
                reads++
                b.fill(0x41.toByte(), off, off + chunkSize)
                // Cancel while the first chunk is being handed to the copy loop:
                // the loop's next cancellation check must stop it before chunk 2.
                if (reads == 1) job.cancel()
                return chunkSize
            }
        }
        val output = ByteArrayOutputStream()

        assertThrows(CancellationException::class.java) {
            runBlocking {
                withContext(job) {
                    copyStreamCancellable(input, output, bufferSize = chunkSize)
                }
            }
        }

        assertTrue("the caller's job must be cancelled", job.isCancelled)
        assertEquals("exactly the first chunk must have been written", chunkSize, output.size())
        assertTrue("the copy must stop short of the full input", output.size() < totalChunks * chunkSize)
    }

    @Test
    fun `propagates stream read failures unchanged`() {
        val expected = IOException("connection reset by peer")
        val input = object : InputStream() {
            override fun read(): Int = -1

            override fun read(b: ByteArray, off: Int, len: Int): Int = throw expected
        }
        val output = ByteArrayOutputStream()

        val thrown = assertThrows(IOException::class.java) {
            runBlocking { copyStreamCancellable(input, output) }
        }

        assertEquals("the read failure must not be wrapped or translated", expected.message, thrown.message)
        assertEquals(0, output.size())
    }
}
