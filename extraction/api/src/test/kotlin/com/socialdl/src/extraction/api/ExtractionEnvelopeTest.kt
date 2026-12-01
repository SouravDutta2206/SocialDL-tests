package com.socialdl.src.extraction.api

import com.socialdl.src.core.model.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionEnvelopeTest {

    @Test
    fun `success payload is the envelope with no wrapper`() {
        val envelope = decodeEnvelope("""{"shortcode":"abc","items":[{"url":"https://cdn/x.jpg"}]}""")
        assertTrue(envelope is ExtractionEnvelope.Success)
        val obj = (envelope as ExtractionEnvelope.Success).payload.jsonObject
        assertEquals("abc", obj["shortcode"]?.jsonPrimitive?.content)
    }

    @Test
    fun `failure envelope carries kind detail and debug log`() {
        val envelope = decodeEnvelope(
            """{"error":"rate_limited","detail":"429","debug_log":"line1\nline2"}"""
        ) as ExtractionEnvelope.Failure
        assertEquals("rate_limited", envelope.kind)
        assertEquals("429", envelope.detail)
        assertEquals("line1\nline2", envelope.debugLog)
    }

    @Test
    fun `malformed payload becomes a null-kind failure`() {
        val envelope = decodeEnvelope("not json") as ExtractionEnvelope.Failure
        assertEquals(null, envelope.kind)
    }

    @Test
    fun `error kinds map to typed errors`() {
        val platform = Platform.INSTAGRAM
        assertTrue(mapErrorKind("auth_wall", "login", platform) is ExtractionError.AuthWallDetected)
        assertTrue(mapErrorKind("rate_limited", null, platform) is ExtractionError.RateLimited)
        assertTrue(mapErrorKind("network", "dns", platform) is ExtractionError.NetworkFailure)
        assertTrue(mapErrorKind("unavailable", "gone", platform) is ExtractionError.ContentUnavailable)
        assertTrue(mapErrorKind(null, null, platform) is ExtractionError.ContentUnavailable)
    }

    @Test
    fun `no_media kind maps to NoDownloadableMedia with its detail`() {
        val error = mapErrorKind(
            "no_media",
            "This tweet contains no downloadable media",
            Platform.TWITTER,
        )
        assertTrue(error is ExtractionError.NoDownloadableMedia)
        assertEquals("This tweet contains no downloadable media", error.message)
        assertTrue(
            mapErrorKind("no_media", null, Platform.INSTAGRAM) is ExtractionError.NoDownloadableMedia
        )
    }

    @Test
    fun `explicit json null error is treated as absent`() {
        val envelope = decodeEnvelope("""{"error":null,"shortcode":"abc","items":[]}""")
        assertTrue("error:null must not fabricate a Failure", envelope is ExtractionEnvelope.Success)
        val obj = (envelope as ExtractionEnvelope.Success).payload.jsonObject
        assertEquals("abc", obj["shortcode"]?.jsonPrimitive?.content)
    }

    @Test
    fun `explicit json null detail and debug log become null`() {
        val envelope = decodeEnvelope(
            """{"error":"unavailable","detail":null,"debug_log":null}"""
        ) as ExtractionEnvelope.Failure
        assertEquals("unavailable", envelope.kind)
        assertEquals(null, envelope.detail)
        assertEquals(null, envelope.debugLog)
    }

    @Test
    fun `auth wall carries the platform for recapture routing`() {
        val error = mapErrorKind("auth_wall", "login", Platform.INSTAGRAM)
            as ExtractionError.AuthWallDetected
        assertEquals(Platform.INSTAGRAM, error.platform)
    }

    @Test
    fun `failure envelope keeps the raw object for platform diagnostics`() {
        val envelope = decodeEnvelope(
            """{"error":"unavailable","js_diagnostics":{"warnings":[]}}"""
        ) as ExtractionEnvelope.Failure

        assertEquals("unavailable", envelope.raw?.get("error")?.jsonPrimitive?.content)
        assertTrue(envelope.raw?.containsKey("js_diagnostics") == true)
    }

    @Test
    fun `malformed payload has no raw object`() {
        val envelope = decodeEnvelope("not json") as ExtractionEnvelope.Failure
        assertNull(envelope.raw)
    }

    // ---- runEnvelopeExtraction ----

    private suspend fun runWith(
        fetchRawJson: suspend () -> String,
        mapSuccess: suspend (JsonElement) -> ExtractionResult = {
            ExtractionResult.Success(emptyList())
        },
        onFailureEnvelope: (ExtractionEnvelope.Failure) -> Unit = {},
        isBridgeException: (Throwable) -> Boolean = { false },
    ): ExtractionResult = runEnvelopeExtraction(
        tag = "TestExtractor",
        platform = Platform.INSTAGRAM,
        url = "https://instagram.com/p/abc",
        bridgeErrorMessage = "Couldn't process Instagram's response",
        isBridgeException = isBridgeException,
        onFailureEnvelope = onFailureEnvelope,
        fetchRawJson = fetchRawJson,
        mapSuccess = mapSuccess,
    )

    @Test
    fun `runEnvelopeExtraction maps a success payload through mapSuccess`() = runTest {
        var receivedPayload: JsonElement? = null

        val result = runWith(
            fetchRawJson = { """{"shortcode":"abc","items":[]}""" },
            mapSuccess = { payload ->
                receivedPayload = payload
                ExtractionResult.Success(emptyList())
            },
        )

        assertTrue(result is ExtractionResult.Success)
        assertEquals(
            "abc",
            (receivedPayload as JsonObject)["shortcode"]?.jsonPrimitive?.content
        )
    }

    @Test
    fun `runEnvelopeExtraction reports failure envelopes and invokes the hook`() = runTest {
        var observed: ExtractionEnvelope.Failure? = null

        val result = runWith(
            fetchRawJson = {
                """{"error":"rate_limited","detail":"429","debug_log":"line"}"""
            },
            onFailureEnvelope = { observed = it },
        )

        assertEquals("rate_limited", observed?.kind)
        assertEquals("429", observed?.detail)
        assertEquals("line", observed?.debugLog)
        assertTrue(result is ExtractionResult.Error)
        assertTrue((result as ExtractionResult.Error).cause is ExtractionError.RateLimited)
    }

    @Test
    fun `runEnvelopeExtraction maps timeouts to the typed timeout error`() = runTest {
        val result = runWith(
            fetchRawJson = {
                withTimeout(1L) { delay(1_000L) }
                "{}"
            },
        )

        assertTrue(result is ExtractionResult.Error)
        assertTrue((result as ExtractionResult.Error).cause is ExtractionError.Timeout)
    }

    @Test
    fun `runEnvelopeExtraction rethrows cancellation instead of returning an error`() = runTest {
        val cancellation = CancellationException("user cancelled")
        var propagated: Throwable? = null

        try {
            runWith(fetchRawJson = { throw cancellation })
        } catch (e: CancellationException) {
            propagated = e
        }

        assertSame(cancellation, propagated)
    }

    @Test
    fun `runEnvelopeExtraction maps bridge exceptions to the generic message`() = runTest {
        val bridgeFailure = IllegalStateException("traceback details")

        val result = runWith(
            fetchRawJson = { throw bridgeFailure },
            isBridgeException = { it === bridgeFailure },
        )

        assertTrue(result is ExtractionResult.Error)
        val error = (result as ExtractionResult.Error).cause
        assertTrue(error is ExtractionError.ParsingFailed)
        assertEquals("Couldn't process Instagram's response", error.message)
    }

    @Test
    fun `runEnvelopeExtraction maps generic exceptions to their message`() = runTest {
        val result = runWith(
            fetchRawJson = { throw IllegalArgumentException("bad payload") },
            isBridgeException = { it is IllegalStateException },
        )

        assertTrue(result is ExtractionResult.Error)
        val error = (result as ExtractionResult.Error).cause
        assertTrue(error is ExtractionError.ParsingFailed)
        assertEquals("bad payload", error.message)
    }

    @Test
    fun `runEnvelopeExtraction maps malformed non-json to ParsingFailed`() = runTest {
        val result = runWith(fetchRawJson = { "not json" })

        assertTrue(result is ExtractionResult.Error)
        assertTrue((result as ExtractionResult.Error).cause is ExtractionError.ParsingFailed)
    }
}
