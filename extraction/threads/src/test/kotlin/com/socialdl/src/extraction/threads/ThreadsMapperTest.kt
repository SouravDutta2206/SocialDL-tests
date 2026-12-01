package com.socialdl.src.extraction.threads

import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.Platform
import com.socialdl.src.extraction.api.ExtractionJson
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadsMapperTest {

    @Test
    fun normalizeThreadsUrl_canonicalizesThreadsNetAndBareDomain() {
        assertEquals(
            "https://www.threads.com/@user/post/DWuWFWoDEm6",
            normalizeThreadsUrl("http://threads.net/@user/post/DWuWFWoDEm6")
        )
        assertEquals(
            "https://www.threads.com/@user/post/DWuWFWoDEm6?xmt=1",
            normalizeThreadsUrl("threads.com/@user/post/DWuWFWoDEm6?xmt=1")
        )
        assertEquals(
            "https://www.threads.com/t/DSIL57Wjyfz",
            normalizeThreadsUrl("www.threads.net/t/DSIL57Wjyfz")
        )
    }

    @Test
    fun normalizeThreadsUrl_preservesPercentEncodingWithoutDoubleEncoding() {
        assertEquals(
            "https://www.threads.com/@user%40example.com/post/ABC%3D123?ref=a%3Db",
            normalizeThreadsUrl("https://threads.net/@user%40example.com/post/ABC%3D123?ref=a%3Db")
        )
        assertEquals(
            "https://www.threads.com/@u.1/post/XYZ%3D%3D#frag%40x",
            normalizeThreadsUrl("www.threads.net/@u.1/post/XYZ%3D%3D#frag%40x")
        )
    }

    @Test
    fun mapThreadsItems_singlePhotoMapsMetadataAndContainer() = runTest {
        val raw = """
            {
              "status": "ok",
              "kind": "photo",
              "shortcode": "ABC123",
              "author": "@alice",
              "caption": "Sunset over the bay",
              "items": [
                {
                  "kind": "photo",
                  "pk": "3868126247088035852",
                  "url": "https://scontent.cdninstagram.com/v/t51.2885-15/12345_n.webp?stp=dst-webp",
                  "w": 1440,
                  "h": 2160,
                  "cover": true
                }
              ]
            }
        """.trimIndent()
        val dto = ExtractionJson.decodeFromString<ThreadsExtractionDto>(raw)
        val cached = mutableListOf<String?>()

        val items = mapThreadsItems(dto, "https://www.threads.com/@alice/post/ABC123") { url ->
            cached += url
            "file:///cache/thumb.webp"
        }

        assertEquals(1, items.size)
        val item = items.first()
        assertEquals(Platform.THREADS, item.platform)
        assertEquals("Sunset over the bay", item.title)
        assertEquals("@alice", item.author)
        assertFalse(item.isCarousel)
        assertNull(item.carouselIndex)
        assertEquals("file:///cache/thumb.webp", item.thumbnailUrl)
        assertEquals(1, item.imageFormats.size)
        val fmt = item.imageFormats.first()
        assertEquals(FormatKind.IMAGE, fmt.kind)
        assertEquals("WEBP", fmt.container)
        assertEquals(2160, fmt.height)
        assertEquals("WEBP (1440x2160)", fmt.label)
        assertEquals(listOf("https://scontent.cdninstagram.com/v/t51.2885-15/12345_n.webp?stp=dst-webp"), cached)
    }

    @Test
    fun mapThreadsItems_carouselUsesOneBasedIndicesAndCachesEveryThumbnail() = runTest {
        val dto = ThreadsExtractionDto(
            status = "ok",
            kind = "carousel",
            shortcode = "DWuWFWoDEm6",
            items = listOf(
                ThreadsItemDto(kind = "photo", pk = "1001", url = "https://cdn.fbcdn.net/img1.jpg", w = 2160, h = 1440, cover = true),
                ThreadsItemDto(kind = "photo", pk = "1002", url = "https://cdn.fbcdn.net/img2.jpg", w = 1616, h = 1080, cover = false),
                ThreadsItemDto(kind = "photo", pk = "1003", url = "https://cdn.fbcdn.net/img3.png", w = 1080, h = 1080, cover = false),
            )
        )

        val items = mapThreadsItems(dto, "https://www.threads.com/@domenic.boernicke/post/DWuWFWoDEm6") { url ->
            "file:///cache/${url?.substringAfterLast('/')}"
        }

        assertEquals(3, items.size)
        assertEquals(listOf(1, 2, 3), items.map { it.carouselIndex })
        assertTrue(items.all { it.isCarousel })
        assertEquals("@domenic.boernicke", items[0].author)
        assertEquals("file:///cache/img1.jpg", items[0].thumbnailUrl)
        assertEquals("file:///cache/img2.jpg", items[1].thumbnailUrl)
        assertEquals("file:///cache/img3.png", items[2].thumbnailUrl)
        assertEquals(listOf("JPG", "JPG", "PNG"), items.map { it.imageFormats.first().container })
    }

    @Test
    fun mapThreadsItems_videoUsesPosterAndNeverCachesMp4AsThumbnail() = runTest {
        val videoWithPoster = ThreadsExtractionDto(
            status = "ok",
            kind = "video",
            shortcode = "DSIL57Wjyfz",
            author = "@aresfyz",
            items = listOf(
                ThreadsItemDto(
                    kind = "video",
                    url = "https://video.fbcdn.net/o1/v/t16/f2/m84/clip.mp4?oe=6AF52559",
                    posterUrl = "https://scontent.fbcdn.net/poster.jpg",
                    w = 1280,
                    h = 720,
                    duration = 59.6,
                    cover = true,
                )
            )
        )

        val cachedUrls = mutableListOf<String?>()
        val withPosterResult = mapThreadsItems(videoWithPoster, "https://www.threads.com/@aresfyz/post/DSIL57Wjyfz") { url ->
            cachedUrls += url
            "file:///cache/poster.jpg"
        }

        assertEquals(1, withPosterResult.size)
        val vid = withPosterResult.first()
        assertEquals("file:///cache/poster.jpg", vid.thumbnailUrl)
        assertEquals(60, vid.durationSeconds)
        assertEquals(1, vid.videoFormats.size)
        assertEquals(FormatKind.VIDEO, vid.videoFormats.first().kind)
        assertEquals("MP4", vid.videoFormats.first().container)
        assertFalse(vid.videoFormats.first().requiresMuxing)
        assertEquals(listOf("https://scontent.fbcdn.net/poster.jpg"), cachedUrls)

        // When no poster is available, thumbnailUrl must remain null (never the .mp4 URL).
        val videoWithoutPoster = videoWithPoster.copy(
            items = listOf(videoWithPoster.items.first().copy(posterUrl = null))
        )
        val noPosterCached = mutableListOf<String?>()
        val withoutPosterResult = mapThreadsItems(videoWithoutPoster, "https://www.threads.com/@aresfyz/post/DSIL57Wjyfz") { url ->
            noPosterCached += url
            "should_not_be_called"
        }

        assertEquals(1, withoutPosterResult.size)
        assertNull(withoutPosterResult.first().thumbnailUrl)
        assertTrue(noPosterCached.isEmpty())
    }

    @Test
    fun mapThreadsItems_mixedCarouselPreservesVideosAndPhotosInOrder() = runTest {
        val mixed = ThreadsExtractionDto(
            status = "ok",
            kind = "carousel",
            shortcode = "MIXED123",
            author = "@creator",
            items = listOf(
                ThreadsItemDto(kind = "photo", pk = "1", url = "https://cdn.fbcdn.net/p1.jpg", w = 1080, h = 1350),
                ThreadsItemDto(
                    kind = "video",
                    pk = "2",
                    url = "https://video.fbcdn.net/v1.mp4?oe=1",
                    posterUrl = "https://cdn.fbcdn.net/v1_poster.jpg",
                    w = 720,
                    h = 1280,
                    duration = 12.0,
                ),
                ThreadsItemDto(kind = "photo", pk = "3", url = "https://cdn.fbcdn.net/p2.jpg", w = 1080, h = 1350),
            )
        )

        val items = mapThreadsItems(mixed, "https://www.threads.com/@creator/post/MIXED123") { url ->
            "file:///cache/${url?.substringAfterLast('/')}"
        }

        assertEquals(3, items.size)
        assertEquals(listOf(1, 2, 3), items.map { it.carouselIndex })
        assertTrue(items.all { it.isCarousel })
        assertEquals(1, items[0].imageFormats.size)
        assertEquals(1, items[1].videoFormats.size)
        assertEquals("file:///cache/v1_poster.jpg", items[1].thumbnailUrl)
        assertEquals(1, items[2].imageFormats.size)
    }

    @Test
    fun mapThreadsItems_textOnlyOrNoMediaReturnsEmptyList() = runTest {
        val noMedia = ThreadsExtractionDto(status = "no_media", kind = "none", items = emptyList())
        assertTrue(mapThreadsItems(noMedia, "https://www.threads.com/@user/post/TEXTONLY") { it }.isEmpty())
    }

    @Test
    fun parseNetscapeCookies_preservesDomainPathSecureAndHttpOnly() {
        val lines = listOf(
            "# Netscape HTTP Cookie File",
            "",
            "#HttpOnly_.threads.com\tTRUE\t/\tTRUE\t2145916800\tsessionid\tabc%3D123",
            ".instagram.com\tTRUE\t/api\tTRUE\t2145916800\tds_user_id\t42",
            "www.threads.com\tFALSE\t/\tFALSE\t0\tdpr\t2",
            "malformed\tline",
        )

        val parsed = parseNetscapeCookies(lines)
        assertEquals(3, parsed.size)

        assertEquals("https://threads.com", parsed[0].url)
        assertEquals(
            "sessionid=abc%3D123; Path=/; Domain=.threads.com; Secure; HttpOnly",
            parsed[0].setCookieHeader
        )
        assertEquals(
            "sessionid=; Path=/; Domain=.threads.com; Max-Age=0; Secure; HttpOnly",
            parsed[0].expiredSetCookieHeader
        )

        assertEquals("https://instagram.com", parsed[1].url)
        assertEquals(
            "ds_user_id=42; Path=/api; Domain=.instagram.com; Secure",
            parsed[1].setCookieHeader
        )

        assertEquals("http://www.threads.com", parsed[2].url)
        assertEquals("dpr=2; Path=/", parsed[2].setCookieHeader)
        assertEquals("dpr=; Path=/; Max-Age=0", parsed[2].expiredSetCookieHeader)
    }

    @Test
    fun parseNetscapeCookies_keepsValidRowWithEmptyValue() {
        // `trim()` used to eat the value column's separating tab, truncating this
        // valid 7-column row to 6 and silently dropping the cookie.
        val lines = listOf(
            "# Netscape HTTP Cookie File",
            "www.threads.com\tFALSE\t/\tFALSE\t0\tdpr\t",
            "\t\t\t\t\t\t",
        )

        val parsed = parseNetscapeCookies(lines)
        assertEquals(1, parsed.size)
        assertEquals("http://www.threads.com", parsed[0].url)
        assertEquals("dpr=; Path=/", parsed[0].setCookieHeader)
        assertEquals("dpr=; Path=/; Max-Age=0", parsed[0].expiredSetCookieHeader)
    }

    @Test
    fun parseNetscapeCookies_skipsExpiredRowsAndKeepsSessionAndFutureCookies() {
        val now = 1_700_000_000L
        val lines = listOf(
            "www.threads.com\tFALSE\t/\tFALSE\t1600000000\texpired\tgone",
            "www.threads.com\tFALSE\t/\tFALSE\t0\tsession\tkept",
            "www.threads.com\tFALSE\t/\tFALSE\t1800000000\tfuture\tkept-too",
            "www.threads.com\tFALSE\t/\tFALSE\t-1\tnegative\tgone",
            "www.threads.com\tFALSE\t/\tFALSE\tnot-a-number\tmalformed\tskipped",
            "www.threads.com\tFALSE\t/\tFALSE\t${now - 1}\tjust-expired\tgone",
            "www.threads.com\tFALSE\t/\tFALSE\t${now + 1}\tjust-future\tkept-three",
        )

        val parsed = parseNetscapeCookies(lines, nowEpochSeconds = now)

        assertEquals(
            listOf("session", "future", "just-future"),
            parsed.map { it.name },
        )
        assertEquals("session=kept; Path=/", parsed[0].setCookieHeader)
    }

    @Test
    fun parseNetscapeCookies_defaultClockDropsPastExpiry() {
        val lines = listOf(
            "www.threads.com\tFALSE\t/\tFALSE\t1\told\tvalue",
            "www.threads.com\tFALSE\t/\tFALSE\t0\tsession\tvalue",
        )

        val parsed = parseNetscapeCookies(lines)

        assertEquals(listOf("session"), parsed.map { it.name })
    }

    @Test
    fun dtoDeserialization_parsesLoginWallFlag() {
        val dto = ExtractionJson.decodeFromString<ThreadsExtractionDto>(
            """{"status":"no_media","kind":"none","loginWall":true,"items":[]}"""
        )
        assertTrue(dto.loginWall)
        assertTrue(dto.items.isEmpty())
    }
}
