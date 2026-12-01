package com.socialdl.src.core.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * MockWebServer-backed tests for ChunkedDownloader (R-H.1):
 * single-stream fallback, chunked Range/Content-Range math, HTTP 416 handling,
 * validator checks, retry/backoff, concurrent fragments, and stop-request behavior.
 */
class ChunkedDownloaderTest {

    private lateinit var server: MockWebServer
    private lateinit var downloader: ChunkedDownloader
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        downloader = ChunkedDownloader(OkHttpClient())
        tempDir = Files.createTempDirectory("chunked").toFile()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun newFile(name: String) = File(tempDir, name)

    private fun patternedBody(count: Int): ByteArray = ByteArray(count) { i -> (i % 256).toByte() }

    private fun withServer(block: (MockWebServer) -> Unit) {
        val local = MockWebServer()
        local.start()
        try {
            block(local)
        } finally {
            local.shutdown()
        }
    }

    private data class RequestedRange(val start: Long, val end: Long)

    private fun requestRange(request: RecordedRequest): RequestedRange? =
        Regex("bytes=(\\d+)-(\\d+)").find(request.getHeader("Range") ?: "")
            ?.let { match ->
                RequestedRange(
                    start = match.groupValues[1].toLong(),
                    end = match.groupValues[2].toLong(),
                )
            }

    private fun rangeStart(request: RecordedRequest): Long =
        Regex("bytes=(\\d+)-").find(request.getHeader("Range") ?: "")
            ?.groupValues?.get(1)?.toLong() ?: 0L

    private fun rangeResponse(payload: ByteArray, range: RequestedRange): MockResponse =
        MockResponse()
            .setResponseCode(206)
            .setHeader("Content-Range", "bytes ${range.start}-${range.end}/${payload.size}")
            .setBody(Buffer().write(payload.copyOfRange(range.start.toInt(), (range.end + 1).toInt())))

    private class RangeDispatcher(private val payload: ByteArray) : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val rangeHeader = request.getHeader("Range") ?: run {
                return MockResponse().setResponseCode(200)
                    .setBody(Buffer().write(payload))
            }
            val match = Regex("bytes=(\\d+)-(\\d+)").find(rangeHeader) ?: return MockResponse().setResponseCode(500)
            val start = match.groupValues[1].toLong()
            val end = match.groupValues[2].toLong()
            if (start >= payload.size) {
                return MockResponse().setResponseCode(416)
            }
            val slice = payload.copyOfRange(start.toInt(), (end + 1).coerceAtMost(payload.size.toLong()).toInt())
            return MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                .setBody(Buffer().write(slice))
        }
    }

    // ---- Protocol header parsing ----

    @Test
    fun contentRangeParsers_rejectMalformedHeaders() {
        assertEquals(ContentRange(0, 99, 1000), parseContentRange("bytes 0-99/1000"))
        assertEquals(ContentRange(10, 19, null), parseContentRange("  BYTES 10-19/*  "))
        listOf(null, "   ", "items 0-9/10", "bytes 10-5/100", "bytes 0-100/100").forEach { header ->
            assertNull("expected null for $header", parseContentRange(header))
        }

        assertEquals(0L, parseUnsatisfiedRangeTotal("bytes */0"))
        assertEquals(4096L, parseUnsatisfiedRangeTotal("  BYTES */ 4096 "))
        listOf(null, "bytes 0-99/100", "bytes */*").forEach { header ->
            assertNull("expected null for $header", parseUnsatisfiedRangeTotal(header))
        }
    }

    // ---- Single-stream & chunked happy paths ----

    @Test
    fun download_singleStream_writesWholeBodyAndReportsProgress() {
        val payload = patternedBody(4_096)
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))

        val destination = newFile("single.bin")
        val progressSamples = mutableListOf<Pair<Long, Long?>>()

        runBlocking {
            downloader.download(
                url = server.url("/media.bin").toString(),
                destination = destination,
                chunkSizeBytes = 0L,
                platform = "TWITTER",
                isStopped = { false }
            ) { written, total -> progressSamples.add(written to total) }
        }

        assertTrue(payload.contentEquals(destination.readBytes()))
        assertEquals(payload.size.toLong() to payload.size.toLong(), progressSamples.last())
    }

    @Test
    fun download_chunked_reassemblesRangeSlicesWithContentRangeTotal() {
        val payload = patternedBody(1_000)
        server.dispatcher = RangeDispatcher(payload)

        val destination = newFile("chunked.bin")
        val progressSamples = mutableListOf<Pair<Long, Long?>>()

        runBlocking {
            downloader.download(
                url = server.url("/big.bin").toString(),
                destination = destination,
                chunkSizeBytes = 250L,
                platform = "YOUTUBE",
                isStopped = { false }
            ) { written, total -> progressSamples.add(written to total) }
        }

        assertTrue(payload.contentEquals(destination.readBytes()))
        assertEquals(1_000L to 1_000L, progressSamples.last())
        val written = progressSamples.map { it.first }
        assertEquals(written.sorted(), written)
    }

    // ---- HTTP 416 handling (table-driven) ----

    @Test
    fun download_chunked_416CompletesOnlyWhenUnsatisfiedTotalMatchesWrittenBytes() {
        // Case 1: empty object proven by bytes */0 at offset 0.
        withServer { local ->
            local.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */0")
            }
            val dest = newFile("four16-empty.bin")
            runBlocking {
                downloader.download(local.url("/empty.bin").toString(), dest, 250L, "YOUTUBE", { false }) { _, _ -> }
            }
            assertTrue(dest.exists())
            assertEquals(0L, dest.length())
        }

        // Case 2: unknown total on chunk 0, then 416 bytes */250 confirms EOF.
        withServer { local ->
            val payload = patternedBody(250)
            local.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (rangeStart(request) == 0L) {
                        MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes 0-249/*")
                            .setBody(Buffer().write(payload))
                    } else {
                        MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */250")
                    }
            }
            val dest = newFile("four16-after-chunk.bin")
            runBlocking {
                downloader.download(local.url("/after-chunk.bin").toString(), dest, 250L, "YOUTUBE", { false }) { _, _ -> }
            }
            assertTrue(payload.contentEquals(dest.readBytes()))
            assertEquals(250L, dest.length())
        }
    }

    @Test
    fun download_chunked_416FailsWhenUnprovenConflictingOrTotalKnown() {
        data class Case(
            val name: String,
            val expectedBytes: Long,
            val dispatcher: Dispatcher,
        )

        val cases = listOf(
            Case(
                name = "bare-416-no-header",
                expectedBytes = 0L,
                dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(416)
                },
            ),
            Case(
                name = "conflicting-total-after-unknown",
                expectedBytes = 250L,
                dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (rangeStart(request) == 0L) {
                            MockResponse().setResponseCode(206)
                                .setHeader("Content-Range", "bytes 0-249/*")
                                .setBody(Buffer().write(patternedBody(250)))
                        } else {
                            MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */100")
                        }
                },
            ),
            Case(
                name = "known-total-must-not-loop",
                expectedBytes = 250L,
                dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (rangeStart(request) == 0L) {
                            MockResponse().setResponseCode(206)
                                .setHeader("Content-Range", "bytes 0-249/1000")
                                .setBody(Buffer().write(patternedBody(250)))
                        } else {
                            MockResponse().setResponseCode(416)
                        }
                },
            ),
        )

        cases.forEach { case ->
            withServer { local ->
                local.dispatcher = case.dispatcher
                val dest = newFile("416-${case.name}.bin")
                val failure = runCatching {
                    runBlocking {
                        downloader.download(local.url("/${case.name}").toString(), dest, 250L, "YOUTUBE", { false }) { _, _ -> }
                    }
                }.exceptionOrNull()

                assertTrue("${case.name}: expected RangeNotSatisfiableException, was $failure", failure is RangeNotSatisfiableException)
                assertEquals("${case.name}: bytes", case.expectedBytes, dest.length())
            }
        }
    }

    // ---- 200 fallback & resumed-200 rejection ----

    @Test(timeout = 10_000)
    fun download_chunked_initial200FallsBackToSingleStreamInOneRequest() {
        data class Case(val name: String, val payload: ByteArray, val response: MockResponse)

        val fixedPayload = patternedBody(3_072)
        val chunkedPayload = patternedBody(2_048)
        val cases = listOf(
            Case("fixed-length", fixedPayload, MockResponse().setResponseCode(200).setBody(Buffer().write(fixedPayload))),
            Case("chunked-body", chunkedPayload, MockResponse().setResponseCode(200).setChunkedBody(Buffer().write(chunkedPayload), 512)),
            Case("zero-length", ByteArray(0), MockResponse().setResponseCode(200).setHeader("Content-Length", "0")),
        )

        cases.forEach { case ->
            withServer { local ->
                local.enqueue(case.response)
                val dest = newFile("fallback-${case.name}.bin")
                runBlocking {
                    downloader.download(local.url("/${case.name}").toString(), dest, 1_000L, "INSTAGRAM", { false }) { _, _ -> }
                }
                assertTrue("${case.name}: payload mismatch", case.payload.contentEquals(dest.readBytes()))
                assertEquals("${case.name}: request count", 1, local.requestCount)
            }
        }
    }

    @Test
    fun download_chunked_200OnResumedChunkFailsFastInsteadOfRetrying() {
        val payload = patternedBody(4_000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (rangeStart(request) == 0L) {
                    MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-999/4000")
                        .setBody(Buffer().write(patternedBody(1_000)))
                } else {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(payload))
                }
        }

        val failure = runCatching {
            runBlocking {
                downloader.download(server.url("/rangeless.bin").toString(), newFile("twohundred-resume.bin"), 1_000L, "YOUTUBE", { false }) { _, _ -> }
            }
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals(2, server.requestCount)
    }

    // ---- Retries, permanent errors & cancellation ----

    @Test
    fun download_retriesTransientServerErrorsWithBackoff_thenSucceeds() {
        val payload = patternedBody(512)
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-511/512")
                .setBody(Buffer().write(payload))
        )

        val destination = newFile("retry.bin")
        runBlocking {
            downloader.download(server.url("/flaky.bin").toString(), destination, 512L, "YOUTUBE", { false }) { _, _ -> }
        }

        assertTrue(payload.contentEquals(destination.readBytes()))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun download_givesUpAfterMaxRetriesPerChunk_andFails() {
        repeat(5) { server.enqueue(MockResponse().setResponseCode(500)) }

        val failure = runCatching {
            runBlocking {
                downloader.download(server.url("/doomed.bin").toString(), newFile("giverup.bin"), 512L, "YOUTUBE", { false }) { _, _ -> }
            }
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals(5, server.requestCount)
    }

    @Test
    fun download_doesNotRetryPermanentHttpErrors() {
        server.enqueue(MockResponse().setResponseCode(404))

        val failure = runCatching {
            runBlocking {
                downloader.download(server.url("/gone.bin").toString(), newFile("notfound.bin"), 0L, "YOUTUBE", { false }) { _, _ -> }
            }
        }.exceptionOrNull()

        assertTrue(failure is HttpStatusException)
        assertEquals(404, (failure as HttpStatusException).code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun download_stoppedRequestSignalsCancellationPromptly() {
        val failure = runCatching {
            runBlocking {
                downloader.download(server.url("/stopped.bin").toString(), newFile("stopped.bin"), 0L, "YOUTUBE", { true }) { _, _ -> }
            }
        }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals("Download was stopped", failure?.message)
        assertEquals(0, server.requestCount)
    }

    // ---- Range & body length validation (table-driven) ----

    @Test
    fun download_chunkedRejectsMalformedRangeOrBodyLength() {
        data class Case(val name: String, val chunkSize: Long, val response: MockResponse)

        val cases = listOf(
            Case(
                name = "mismatched-start",
                chunkSize = 10L,
                response = MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 5-9/100")
                    .setBody(Buffer().write(patternedBody(5))),
            ),
            Case(
                name = "overlong-body",
                chunkSize = 5L,
                response = MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-4/100")
                    .setBody(Buffer().write(patternedBody(10))),
            ),
            Case(
                name = "short-body",
                chunkSize = 10L,
                response = MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-9/100")
                    .setBody(Buffer().write(patternedBody(5))),
            ),
            Case(
                name = "short-chunked-body",
                chunkSize = 10L,
                response = MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-9/100")
                    .setChunkedBody(Buffer().write(patternedBody(5)), 2),
            ),
            Case(
                name = "body-longer-than-claimed-range",
                chunkSize = 250L,
                response = MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-99/1000")
                    .setBody(Buffer().write(patternedBody(200))),
            ),
            Case(
                name = "chunked-body-longer-than-claimed-range",
                chunkSize = 5L,
                response = MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-4/100")
                    .setChunkedBody(Buffer().write(patternedBody(10)), 2),
            ),
        )

        cases.forEach { case ->
            withServer { local ->
                local.enqueue(case.response)
                val dest = newFile("invalid-${case.name}.bin")
                val failure = runCatching {
                    runBlocking {
                        downloader.download(local.url("/${case.name}").toString(), dest, case.chunkSize, "YOUTUBE", { false }) { _, _ -> }
                    }
                }.exceptionOrNull()

                assertTrue("${case.name}: expected RangeInvalidException, was $failure", failure is RangeInvalidException)
                assertEquals("${case.name}: request count", 1, local.requestCount)
            }
        }
    }

    @Test
    fun download_chunkedAcceptsShorterClaimedRangeAndContinuesAtActualOffset() {
        val payload = patternedBody(1_000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = requestRange(request) ?: return MockResponse().setResponseCode(500)
                val end = if (range.start == 0L) 99L else minOf(range.end, payload.size - 1L)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes ${range.start}-$end/${payload.size}")
                    .setBody(Buffer().write(payload.copyOfRange(range.start.toInt(), (end + 1).toInt())))
            }
        }

        val destination = newFile("short-claim.bin")
        runBlocking {
            downloader.download(server.url("/short-claim.bin").toString(), destination, 250L, "YOUTUBE", { false }) { _, _ -> }
        }

        assertTrue(payload.contentEquals(destination.readBytes()))
        assertEquals("bytes=0-249", server.takeRequest().getHeader("Range"))
        assertEquals("bytes=100-349", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun download_chunkedRejectsTotalChangeAndAllowsUnknownTransitions() {
        // Total changes from 1000 to 500 -> fail.
        withServer { local ->
            local.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (rangeStart(request)) {
                    0L -> MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-249/1000").setBody(Buffer().write(patternedBody(250)))
                    250L -> MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 250-499/500").setBody(Buffer().write(patternedBody(250)))
                    else -> MockResponse().setResponseCode(500)
                }
            }
            val dest = newFile("total-change.bin")
            val failure = runCatching {
                runBlocking {
                    downloader.download(local.url("/total-change.bin").toString(), dest, 250L, "YOUTUBE", { false }) { _, _ -> }
                }
            }.exceptionOrNull()
            assertTrue(failure is RangeInvalidException)
            assertEquals(2, local.requestCount)
            assertEquals(250L, dest.length())
        }

        // Unknown->Known and Known->Unknown transitions both succeed.
        val payload = patternedBody(500)
        listOf(
            "unknown-then-known" to ("bytes 0-249/*" to "bytes 250-499/500"),
            "known-then-unknown" to ("bytes 0-249/500" to "bytes 250-499/*"),
        ).forEach { (name, headers) ->
            withServer { local ->
                local.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (rangeStart(request)) {
                        0L -> MockResponse().setResponseCode(206).setHeader("Content-Range", headers.first).setBody(Buffer().write(payload.copyOfRange(0, 250)))
                        250L -> MockResponse().setResponseCode(206).setHeader("Content-Range", headers.second).setBody(Buffer().write(payload.copyOfRange(250, 500)))
                        else -> MockResponse().setResponseCode(500)
                    }
                }
                val dest = newFile("$name.bin")
                runBlocking {
                    downloader.download(local.url("/$name.bin").toString(), dest, 250L, "YOUTUBE", { false }) { _, _ -> }
                }
                assertTrue("$name: payload mismatch", payload.contentEquals(dest.readBytes()))
                assertEquals(500L, dest.length())
            }
        }
    }

    // ---- ETag / Last-Modified / If-Range validator policies ----

    @Test
    fun download_chunkedRejectsRepresentationChangeOn200AndChangedValidatorsOn206() {
        val payload = patternedBody(1_000)

        // Case 1: Strong ETag -> server answers 200 on chunk 2 (If-Range mismatch).
        withServer { local ->
            local.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (rangeStart(request) == 0L) {
                        MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes 0-249/1000")
                            .setHeader("ETag", "\"v1\"")
                            .setBody(Buffer().write(payload.copyOfRange(0, 250)))
                    } else {
                        MockResponse().setResponseCode(200).setBody(Buffer().write(payload))
                    }
            }
            val dest = newFile("rep-change.bin")
            val failure = runCatching {
                runBlocking { downloader.download(local.url("/rep-change").toString(), dest, 250L, "YOUTUBE", { false }) { _, _ -> } }
            }.exceptionOrNull()
            assertTrue(failure is RangeNotSupportedException)
            assertEquals(250L, dest.length())
            local.takeRequest()
            assertEquals("\"v1\"", local.takeRequest().getHeader("If-Range"))
        }

        // Case 2 & 3: Changed ETag or Last-Modified on later 206 -> RangeInvalidException.
        data class ValidatorChange(
            val name: String,
            val header: String,
            val first: String,
            val second: String,
            val expectedIfRange: String?,
        )
        listOf(
            ValidatorChange("etag", "ETag", "\"v1\"", "\"v2\"", "\"v1\""),
            ValidatorChange("last-modified", "Last-Modified", "Wed, 21 Oct 2015 07:28:00 GMT", "Thu, 22 Oct 2015 07:28:00 GMT", null),
        ).forEach { case ->
            withServer { local ->
                local.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (rangeStart(request)) {
                        0L -> MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes 0-249/1000")
                            .setHeader(case.header, case.first)
                            .setBody(Buffer().write(payload.copyOfRange(0, 250)))
                        250L -> MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes 250-499/1000")
                            .setHeader(case.header, case.second)
                            .setBody(Buffer().write(payload.copyOfRange(250, 500)))
                        else -> MockResponse().setResponseCode(500)
                    }
                }
                val dest = newFile("${case.name}-change.bin")
                val failure = runCatching {
                    runBlocking { downloader.download(local.url("/${case.name}").toString(), dest, 250L, "YOUTUBE", { false }) { _, _ -> } }
                }.exceptionOrNull()
                assertTrue("${case.name}: expected RangeInvalidException, was $failure", failure is RangeInvalidException)
                assertEquals(250L, dest.length())
                local.takeRequest()
                assertEquals(case.expectedIfRange, local.takeRequest().getHeader("If-Range"))
            }
        }
    }

    @Test
    fun download_chunkedHandlesWeakAndOmittedValidators() {
        val payload = patternedBody(1_000)
        val lastModified = "Wed, 21 Oct 2015 07:28:00 GMT"

        data class Case(
            val name: String,
            val expectNoIfRange: Boolean,
            val applyHeaders: MockResponse.(Long) -> Unit,
        )

        listOf(
            Case("last-modified-only", expectNoIfRange = true) { _ ->
                setHeader("Last-Modified", lastModified)
            },
            Case("weak-etag-and-last-modified", expectNoIfRange = true) { _ ->
                setHeader("ETag", "W/\"v1\"")
                setHeader("Last-Modified", lastModified)
            },
            Case("omitted-etag-on-later-206", expectNoIfRange = false) { start ->
                if (start == 0L) setHeader("ETag", "\"v1\"")
            },
        ).forEach { case ->
            withServer { local ->
                local.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val start = rangeStart(request)
                        val end = minOf(start + 249L, payload.size - 1L)
                        return MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                            .apply { case.applyHeaders(this, start) }
                            .setBody(Buffer().write(payload.copyOfRange(start.toInt(), (end + 1).toInt())))
                    }
                }
                val dest = newFile("${case.name}.bin")
                runBlocking {
                    downloader.download(local.url("/${case.name}").toString(), dest, 250L, "YOUTUBE", { false }) { _, _ -> }
                }
                assertTrue("${case.name}: payload mismatch", payload.contentEquals(dest.readBytes()))
                if (case.expectNoIfRange) {
                    repeat(local.requestCount) {
                        assertNull("${case.name}: unexpected If-Range", local.takeRequest().getHeader("If-Range"))
                    }
                }
            }
        }
    }

    // ---- Concurrent fragments ----

    private class OverlappingRangeDispatcher(private val payload: ByteArray) : Dispatcher() {
        private val active = AtomicInteger(0)
        val peakActive = AtomicInteger(0)
        private val overlap = CountDownLatch(2)

        override fun dispatch(request: RecordedRequest): MockResponse {
            val match = Regex("bytes=(\\d+)-(\\d+)").find(request.getHeader("Range") ?: "")
                ?: return MockResponse().setResponseCode(400)
            val start = match.groupValues[1].toLong()
            val end = match.groupValues[2].toLong().coerceAtMost(payload.size - 1L)
            if (start > 0L) {
                val current = active.incrementAndGet()
                peakActive.accumulateAndGet(current) { first, second -> maxOf(first, second) }
                overlap.countDown()
                try {
                    overlap.await(5, TimeUnit.SECONDS)
                } finally {
                    active.decrementAndGet()
                }
            }
            return MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                .setBody(Buffer().write(payload.copyOfRange(start.toInt(), (end + 1).toInt())))
        }
    }

    @Test(timeout = 20_000)
    fun download_concurrentFragments_reassemblesPayloadWithOverlappingRequests() {
        val payload = patternedBody(4_000)
        val dispatcher = OverlappingRangeDispatcher(payload)
        server.dispatcher = dispatcher

        val destination = newFile("concurrent.bin")
        val progressSamples = CopyOnWriteArrayList<Pair<Long, Long?>>()

        runBlocking {
            downloader.download(
                url = server.url("/concurrent.bin").toString(),
                destination = destination,
                chunkSizeBytes = 250L,
                platform = "YOUTUBE",
                isStopped = { false },
                maxConcurrentFragments = 3,
            ) { written, total -> progressSamples.add(written to total) }
        }

        assertTrue(payload.contentEquals(destination.readBytes()))
        assertTrue("expected overlapping fragment requests, peak=${dispatcher.peakActive.get()}", dispatcher.peakActive.get() > 1)
        assertEquals(16, server.requestCount)
        assertEquals(4_000L to 4_000L, progressSamples.last())
    }

    @Test(timeout = 30_000)
    fun download_concurrentFragments_retriesOneChunkWithoutCorruptingAdjacentChunks() {
        val payload = patternedBody(2_000)
        val failedOnce = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = requestRange(request) ?: return MockResponse().setResponseCode(500)
                if (range.start == 750L && failedOnce.compareAndSet(false, true)) {
                    return MockResponse().setResponseCode(500)
                }
                return rangeResponse(payload, range)
            }
        }

        val destination = newFile("concurrent-retry.bin")
        val progressSamples = CopyOnWriteArrayList<Pair<Long, Long?>>()

        runBlocking {
            downloader.download(
                url = server.url("/concurrent-retry.bin").toString(),
                destination = destination,
                chunkSizeBytes = 250L,
                platform = "YOUTUBE",
                isStopped = { false },
                maxConcurrentFragments = 3,
            ) { written, total -> progressSamples.add(written to total) }
        }

        assertTrue(payload.contentEquals(destination.readBytes()))
        assertEquals(9, server.requestCount)
        assertTrue(progressSamples.all { (written, total) -> written <= 2_000L && total == 2_000L })
        assertEquals(2_000L to 2_000L, progressSamples.last())
    }

    @Test(timeout = 30_000)
    fun download_concurrentFragments_rewritesPartialChunkAfterConnectionDrop() {
        val payload = patternedBody(1_000)
        val partialOnce = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = requestRange(request) ?: return MockResponse().setResponseCode(500)
                val response = rangeResponse(payload, range)
                return if (range.start == 500L && partialOnce.compareAndSet(false, true)) {
                    response.setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    response
                }
            }
        }

        val destination = newFile("concurrent-partial.bin")
        val progressSamples = CopyOnWriteArrayList<Pair<Long, Long?>>()

        runBlocking {
            downloader.download(
                url = server.url("/concurrent-partial.bin").toString(),
                destination = destination,
                chunkSizeBytes = 250L,
                platform = "YOUTUBE",
                isStopped = { false },
                maxConcurrentFragments = 3,
            ) { written, total -> progressSamples.add(written to total) }
        }

        assertTrue(payload.contentEquals(destination.readBytes()))
        assertEquals(5, server.requestCount)
        assertTrue(progressSamples.all { it.first <= 1_000L })
        assertEquals(1_000L to 1_000L, progressSamples.last())
    }

    @Test(timeout = 30_000)
    fun download_concurrentFragments_failsOnChangedEtagAndAbortsSiblingCalls() {
        val payload = patternedBody(2_000)
        val failingChunkServed = AtomicBoolean(false)
        val releaseBlocked = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = requestRange(request) ?: return MockResponse().setResponseCode(500)
                val slice = Buffer().write(payload.copyOfRange(range.start.toInt(), (range.end + 1).toInt()))
                val bodyResponse = MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes ${range.start}-${range.end}/${payload.size}")
                if (range.start == 0L) {
                    return bodyResponse.setHeader("ETag", "\"v1\"").setBody(slice)
                }
                if (failingChunkServed.compareAndSet(false, true)) {
                    return bodyResponse.setHeader("ETag", "\"v2\"").setBody(slice)
                }
                releaseBlocked.await(10, TimeUnit.SECONDS)
                return bodyResponse.setHeader("ETag", "\"v1\"").setBody(slice)
            }
        }

        var failure: Throwable? = null
        try {
            runBlocking {
                downloader.download(
                    url = server.url("/concurrent-etag.bin").toString(),
                    destination = newFile("concurrent-etag.bin"),
                    chunkSizeBytes = 250L,
                    platform = "YOUTUBE",
                    isStopped = { false },
                    maxConcurrentFragments = 3,
                ) { _, _ -> }
            }
        } catch (e: Throwable) {
            failure = e
        } finally {
            releaseBlocked.countDown()
        }

        assertTrue("expected RangeInvalidException, was $failure", failure is RangeInvalidException)
        assertTrue("served ${server.requestCount} requests", server.requestCount < 8)
    }

    @Test(timeout = 30_000)
    fun download_concurrentFragments_stopSignalCancelsWorkersPromptly() {
        val payload = patternedBody(4_000)
        val stopped = AtomicBoolean(false)
        val concurrentRequests = CountDownLatch(2)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = requestRange(request) ?: return MockResponse().setResponseCode(500)
                val response = rangeResponse(payload, range)
                if (range.start == 0L) return response
                concurrentRequests.countDown()
                return response.throttleBody(16, 100, TimeUnit.MILLISECONDS)
            }
        }

        val failure = AtomicReference<Throwable?>(null)
        val startedAt = System.currentTimeMillis()
        runBlocking {
            val job = launch(Dispatchers.IO) {
                try {
                    downloader.download(
                        url = server.url("/concurrent-stop.bin").toString(),
                        destination = newFile("concurrent-stop.bin"),
                        chunkSizeBytes = 250L,
                        platform = "YOUTUBE",
                        isStopped = { stopped.get() },
                        maxConcurrentFragments = 3,
                    ) { _, _ -> }
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            assertTrue("concurrent range requests never overlapped", concurrentRequests.await(5, TimeUnit.SECONDS))
            stopped.set(true)
            job.join()
        }

        assertTrue("expected CancellationException, was ${failure.get()}", failure.get() is CancellationException)
        assertTrue("cancellation took too long", System.currentTimeMillis() - startedAt < 5_000L)
    }
}
