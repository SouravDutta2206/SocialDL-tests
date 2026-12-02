package com.socialdl.src.core.download

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.socialdl.src.core.database.SocialDLDatabase
import com.socialdl.src.core.database.entity.DownloadJobEntity
import com.socialdl.src.core.model.DownloadStatus
import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.MediaFormat
import com.socialdl.src.core.model.MediaItem
import com.socialdl.src.core.model.MuxStrategy
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.settings.InMemorySettingsRepository
import com.socialdl.src.extraction.api.ExtractionResult
import com.socialdl.src.extraction.api.ExtractorRegistry
import com.socialdl.src.extraction.api.MediaExtractor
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
 * Bug #2: a carousel job whose signed URL expired is re-extracted at download
 * time. The refresh must resolve the job's own slide, not the first item the
 * extractor returns.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StreamResolverTest {

    private lateinit var database: SocialDLDatabase
    private lateinit var repository: DownloadJobRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, SocialDLDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = DownloadJobRepository(
            database = database,
            jobDao = database.downloadJobDao(),
            downloadDao = database.downloadDao(),
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `carousel refresh resolves the job's slide instead of the first item`() = runTest {
        val items = (1..4).map { index -> slide(index, carouselIndex = index) }
        val resolver = resolverWith(items)
        val job = carouselJob(carouselIndex = 3)
        repository.insertJob(job)

        val streams = assertReady(resolver.resolve(job))

        assertEquals("https://cdn.example.com/slide-3", streams.directUrl)
    }

    @Test
    fun `carousel refresh falls back to list position when the index is missing`() = runTest {
        // Older extractors leave carouselIndex null; the list order is the only
        // positional hint left.
        val items = (1..4).map { index -> slide(index, carouselIndex = null) }
        val resolver = resolverWith(items)
        val job = carouselJob(carouselIndex = 3)
        repository.insertJob(job)

        val streams = assertReady(resolver.resolve(job))

        assertEquals("https://cdn.example.com/slide-3", streams.directUrl)
    }

    @Test
    fun `non-carousel refresh still resolves the first extracted item`() = runTest {
        val items = (1..3).map { index -> slide(index, carouselIndex = index) }
        val resolver = resolverWith(items)
        val job = carouselJob(carouselIndex = 0)
        repository.insertJob(job)

        val streams = assertReady(resolver.resolve(job))

        assertEquals("https://cdn.example.com/slide-1", streams.directUrl)
    }

    @Test
    fun `rejected audio url is avoided when another audio stream exists`() = runTest {
        val item = MediaItem(
            platform = Platform.YOUTUBE,
            sourceUrl = SOURCE_URL,
            title = "Muxed video",
            videoFormats = listOf(
                MediaFormat(
                    id = FORMAT_ID,
                    kind = FormatKind.VIDEO,
                    container = "MP4",
                    label = "1080P",
                    directUrl = "https://cdn.example.com/video",
                    requiresMuxing = true,
                    pairedAudioFormatId = "audio-1",
                )
            ),
            audioFormats = listOf(
                MediaFormat(
                    id = "audio-1",
                    kind = FormatKind.AUDIO,
                    container = "M4A",
                    label = "128kbps",
                    directUrl = "https://cdn.example.com/audio-1",
                ),
                MediaFormat(
                    id = "audio-2",
                    kind = FormatKind.AUDIO,
                    container = "M4A",
                    label = "160kbps",
                    directUrl = "https://cdn.example.com/audio-2",
                ),
            ),
        )
        val resolver = resolverWith(listOf(item))
        val job = carouselJob(carouselIndex = 0)
        repository.insertJob(job)

        val streams = assertReady(
            resolver.resolve(job, rejectedAudioUrl = "https://cdn.example.com/audio-1")
        )

        assertEquals("https://cdn.example.com/audio-2", streams.audioDirectUrl)
        assertEquals("https://cdn.example.com/video", streams.directUrl)
    }

    @Test
    fun `only one audio stream still falls back to it after a rejection`() = runTest {
        // A refusal must not make the job fail with MissingAudioStream: the single
        // stream may be re-signed by the extraction, so it stays selectable.
        val item = MediaItem(
            platform = Platform.YOUTUBE,
            sourceUrl = SOURCE_URL,
            title = "Muxed video",
            videoFormats = listOf(
                MediaFormat(
                    id = FORMAT_ID,
                    kind = FormatKind.VIDEO,
                    container = "MP4",
                    label = "1080P",
                    directUrl = "https://cdn.example.com/video",
                    requiresMuxing = true,
                    pairedAudioFormatId = "audio-1",
                )
            ),
            audioFormats = listOf(
                MediaFormat(
                    id = "audio-1",
                    kind = FormatKind.AUDIO,
                    container = "M4A",
                    label = "128kbps",
                    directUrl = "https://cdn.example.com/audio-1",
                )
            ),
        )
        val resolver = resolverWith(listOf(item))
        val job = carouselJob(carouselIndex = 0)
        repository.insertJob(job)

        val streams = assertReady(
            resolver.resolve(job, rejectedAudioUrl = "https://cdn.example.com/audio-1")
        )

        assertEquals("https://cdn.example.com/audio-1", streams.audioDirectUrl)
    }

    @Test
    fun `paired audio prefers container-copyable AAC for MP4 output while still respecting rejectedAudioUrl`() = runTest {
        val item = MediaItem(
            platform = Platform.YOUTUBE,
            sourceUrl = SOURCE_URL,
            title = "Muxed H.264 video",
            videoFormats = listOf(
                MediaFormat(
                    id = FORMAT_ID,
                    kind = FormatKind.VIDEO,
                    container = "MP4",
                    label = "1080P",
                    codec = "avc1.640028",
                    directUrl = "https://cdn.example.com/video-h264",
                    requiresMuxing = true,
                    pairedAudioFormatId = "audio-opus",
                )
            ),
            audioFormats = listOf(
                MediaFormat(
                    id = "audio-opus",
                    kind = FormatKind.AUDIO,
                    container = "WEBM",
                    label = "160kbps",
                    codec = "opus",
                    directUrl = "https://cdn.example.com/audio-opus",
                ),
                MediaFormat(
                    id = "audio-aac",
                    kind = FormatKind.AUDIO,
                    container = "M4A",
                    label = "128kbps",
                    codec = "mp4a.40.2",
                    directUrl = "https://cdn.example.com/audio-aac",
                ),
            ),
        )
        val resolver = resolverWith(listOf(item))

        val job1 = carouselJob(carouselIndex = 0).copy(id = "job-mp4-aac", container = "MP4")
        repository.insertJob(job1)
        val initialStreams = assertReady(resolver.resolve(job1))
        assertEquals("MP4", initialStreams.container)
        assertEquals("https://cdn.example.com/audio-aac", initialStreams.audioDirectUrl)

        val job2 = carouselJob(carouselIndex = 0).copy(id = "job-mp4-aac-rejected", container = "MP4")
        repository.insertJob(job2)
        val retryStreams = assertReady(
            resolver.resolve(job2, rejectedAudioUrl = "https://cdn.example.com/audio-aac")
        )
        assertEquals("MP4", retryStreams.container)
        assertEquals("https://cdn.example.com/audio-opus", retryStreams.audioDirectUrl)
    }

    @Test
    fun `invalid stored formatKind fails closed with InvalidFormatKind`() = runTest {
        val badJob = carouselJob(0).copy(formatKind = "UNKNOWN_KIND")
        repository.insertJob(badJob)

        val outcome = resolverWith(emptyList()).resolve(badJob)

        assertEquals(ResolveOutcome.Failed(DownloadError.InvalidFormatKind), outcome)
    }

    @Test
    fun `deleted or already failed job returns Inactive without calling extractor`() = runTest {
        var extractCalled = false
        val extractor = object : MediaExtractor {
            override val platform: Platform = Platform.INSTAGRAM
            override fun supports(url: String): Boolean = true
            override suspend fun extract(url: String): ExtractionResult {
                extractCalled = true
                return ExtractionResult.Success(emptyList())
            }
        }
        val resolver = StreamResolver(ExtractorRegistry(setOf(extractor)), repository, InMemorySettingsRepository())

        val missingJob = carouselJob(0)
        assertEquals(ResolveOutcome.Inactive, resolver.resolve(missingJob))
        assertEquals(false, extractCalled)
    }

    @Test
    fun `non-placeholder job with directUrl and container skips extraction on fast path`() = runTest {
        var extractCalled = false
        val extractor = object : MediaExtractor {
            override val platform: Platform = Platform.INSTAGRAM
            override fun supports(url: String): Boolean = true
            override suspend fun extract(url: String): ExtractionResult {
                extractCalled = true
                return ExtractionResult.Success(emptyList())
            }
        }
        val resolver = StreamResolver(ExtractorRegistry(setOf(extractor)), repository, InMemorySettingsRepository())
        val readyJob = carouselJob(0).copy(
            container = "MP4",
            directUrl = "https://cdn.example.com/fast.mp4",
        )
        repository.insertJob(readyJob)

        val streams = assertReady(resolver.resolve(readyJob))

        assertEquals("https://cdn.example.com/fast.mp4", streams.directUrl)
        assertEquals("MP4", streams.container)
        assertEquals(false, extractCalled)
    }

    @Test
    fun `mux-required job with no audio track fails with MissingAudioStream`() = runTest {
        val videoOnly = MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = SOURCE_URL,
            title = "Video only",
            videoFormats = listOf(
                MediaFormat(
                    id = FORMAT_ID,
                    kind = FormatKind.VIDEO,
                    container = "MP4",
                    label = "1080P",
                    directUrl = "https://cdn.example.com/v.mp4",
                    requiresMuxing = true,
                )
            ),
        )
        val job = carouselJob(0)
        repository.insertJob(job)

        val outcome = resolverWith(listOf(videoOnly)).resolve(job)

        assertEquals(ResolveOutcome.Failed(DownloadError.MissingAudioStream), outcome)
    }

    @Test
    fun `missing extractor, extractor error, and missing requested kind map to typed failures`() = runTest {
        val job = carouselJob(0)
        repository.insertJob(job)

        val noExtractorResolver = StreamResolver(ExtractorRegistry(emptySet()), repository, InMemorySettingsRepository())
        assertEquals(ResolveOutcome.Failed(DownloadError.NoExtractor), noExtractorResolver.resolve(job))

        val failingExtractor = object : MediaExtractor {
            override val platform: Platform = Platform.INSTAGRAM
            override fun supports(url: String): Boolean = true
            override suspend fun extract(url: String): ExtractionResult =
                ExtractionResult.Error(com.socialdl.src.extraction.api.ExtractionError.NetworkFailure("offline"))
        }
        val failingResolver = StreamResolver(ExtractorRegistry(setOf(failingExtractor)), repository, InMemorySettingsRepository())
        assertEquals(ResolveOutcome.Failed(DownloadError.ExtractionFailed), failingResolver.resolve(job))

        // Item only has AUDIO, but job requested VIDEO -> FormatUnavailable.
        val audioOnlyItem = MediaItem(
            platform = Platform.INSTAGRAM,
            sourceUrl = SOURCE_URL,
            title = "Audio only",
            audioFormats = listOf(
                MediaFormat("a1", FormatKind.AUDIO, "M4A", "128k", directUrl = "https://cdn.example/a1")
            ),
        )
        assertEquals(ResolveOutcome.Failed(DownloadError.FormatUnavailable), resolverWith(listOf(audioOnlyItem)).resolve(job))
    }

    @Test
    fun `useSavedSession false invokes extractWithoutSavedSession when supported`() = runTest {
        var anonCalled = false
        val anonItem = slide(1, carouselIndex = null)
        val extractor = object : MediaExtractor {
            override val platform: Platform = Platform.INSTAGRAM
            override fun supports(url: String): Boolean = true
            override suspend fun extract(url: String): ExtractionResult =
                error("should have used anonymous path")
            override suspend fun extractWithoutSavedSession(url: String): ExtractionResult {
                anonCalled = true
                return ExtractionResult.Success(listOf(anonItem))
            }
        }
        val resolver = StreamResolver(ExtractorRegistry(setOf(extractor)), repository, InMemorySettingsRepository())
        val job = carouselJob(0).copy(container = "MP4", directUrl = "https://cdn.example.com/old.mp4")
        repository.insertJob(job)

        val streams = assertReady(resolver.resolve(job, forceRefresh = true, useSavedSession = false))

        assertTrue(anonCalled)
        assertEquals("https://cdn.example.com/slide-1", streams.directUrl)
    }

    @Test
    fun `resolveOutputPlan enforces force-H264 SDR-only policy, container fallback, and placeholder blanks`() {
        val muxedSdr = MediaFormat(
            id = "248",
            kind = FormatKind.VIDEO,
            container = "WEBM",
            label = "1080p",
            codec = "vp9",
            requiresMuxing = true,
            isHdr = false,
        )
        assertEquals(
            OutputPlan("MP4", MuxStrategy.FORCE_H264),
            resolveOutputPlan(muxedSdr, "WEBM", forceH264Setting = true, preserveBlankForPlaceholder = false),
        )
        // HDR and progressive streams must never be force-transcoded to H.264.
        assertEquals(
            OutputPlan("WEBM", null),
            resolveOutputPlan(muxedSdr.copy(isHdr = true), "WEBM", forceH264Setting = true, preserveBlankForPlaceholder = false),
        )
        assertEquals(
            OutputPlan("MKV", null),
            resolveOutputPlan(muxedSdr.copy(requiresMuxing = false), "MKV", forceH264Setting = true, preserveBlankForPlaceholder = false),
        )

        // Explicit compatible container wins; Default or incompatible falls back.
        val audio = MediaFormat(id = "251", kind = FormatKind.AUDIO, container = "WEBM", label = "160k", codec = "opus")
        assertEquals(OutputPlan("MP3", null), resolveOutputPlan(audio, "mp3", forceH264Setting = false, preserveBlankForPlaceholder = false))
        assertEquals(OutputPlan("OPUS", null), resolveOutputPlan(audio, "Default", forceH264Setting = false, preserveBlankForPlaceholder = false))
        assertEquals(OutputPlan("OPUS", null), resolveOutputPlan(audio, "mp4", forceH264Setting = false, preserveBlankForPlaceholder = false))

        // Placeholder preserves blank container only at enqueue time.
        assertEquals("", resolveOutputPlan(MediaFormat.PLACEHOLDER_BEST_VIDEO, null, forceH264Setting = false, preserveBlankForPlaceholder = true).container)
        assertEquals("MP4", resolveOutputPlan(MediaFormat.PLACEHOLDER_BEST_VIDEO, null, forceH264Setting = false, preserveBlankForPlaceholder = false).container)
    }

    private fun resolverWith(items: List<MediaItem>): StreamResolver = StreamResolver(
        extractorRegistry = ExtractorRegistry(setOf(FakeExtractor(items))),
        jobRepository = repository,
        settingsRepository = InMemorySettingsRepository(),
    )

    private fun assertReady(outcome: ResolveOutcome): ResolvedStreams {
        assertTrue("expected a resolved stream but was $outcome", outcome is ResolveOutcome.Ready)
        return (outcome as ResolveOutcome.Ready).streams
    }

    /**
     * One slide of a carousel. Every slide reuses the same persisted format id,
     * so only the chosen MediaItem's URL can prove which slide was resolved.
     */
    private fun slide(index: Int, carouselIndex: Int?): MediaItem = MediaItem(
        platform = Platform.INSTAGRAM,
        sourceUrl = SOURCE_URL,
        title = "Slide $index",
        isCarousel = true,
        carouselIndex = carouselIndex,
        videoFormats = listOf(
            MediaFormat(
                id = FORMAT_ID,
                kind = FormatKind.VIDEO,
                container = "MP4",
                label = "720P",
                directUrl = "https://cdn.example.com/slide-$index",
            )
        ),
    )

    private fun carouselJob(carouselIndex: Int): DownloadJobEntity = DownloadJobEntity(
        id = "job-$carouselIndex",
        sourceUrl = SOURCE_URL,
        title = "Carousel item $carouselIndex",
        platform = Platform.INSTAGRAM.name,
        carouselIndex = carouselIndex,
        formatId = FORMAT_ID,
        formatLabel = "720P",
        formatKind = FormatKind.VIDEO.name,
        // Blank URL forces the JIT re-resolution path under test.
        container = "",
        directUrl = null,
        status = DownloadStatus.QUEUED,
        createdAt = 1L,
        updatedAt = 1L,
    )

    private class FakeExtractor(private val items: List<MediaItem>) : MediaExtractor {
        override val platform: Platform = Platform.INSTAGRAM

        override fun supports(url: String): Boolean = true

        override suspend fun extract(url: String): ExtractionResult =
            ExtractionResult.Success(items)
    }

    private companion object {
        const val SOURCE_URL = "https://www.instagram.com/p/carousel/"
        const val FORMAT_ID = "format-video"
    }
}
