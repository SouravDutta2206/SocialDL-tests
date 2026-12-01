package com.socialdl.src.extraction.api

import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.MediaFormat
import com.socialdl.src.core.model.MediaItem
import com.socialdl.src.core.model.Platform
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarouselItemMapperTest {

    private data class Slide(
        val url: String?,
        val video: Boolean = false,
        val poster: String? = null,
        val duration: Double? = null,
    )

    private suspend fun mapSlides(
        slides: List<Slide>,
        store: suspend (String?) -> String? = { it },
        cacheImageDirectUrl: Boolean = false,
        carouselIndexOf: (index: Int, slide: Slide) -> Int = { index, _ -> index + 1 },
    ): List<MediaItem> = mapCarouselMediaItems(
        items = slides,
        platform = Platform.INSTAGRAM,
        sourceUrl = "https://example.com/post/1",
        title = "Post",
        author = "someone",
        storeThumbnail = store,
        directUrlOf = { it.url },
        isVideoOf = { it.video },
        posterUrlOf = { it.poster },
        durationOf = { it.duration },
        carouselIndexOf = carouselIndexOf,
        cacheImageDirectUrl = cacheImageDirectUrl,
        videoFormatsOf = { index, _, directUrl ->
            listOf(
                singleDirectFormat(
                    id = "video_${index + 1}",
                    directUrl = directUrl,
                    isVideo = true,
                    label = "Video",
                )
            )
        },
        imageFormatsOf = { index, _, directUrl ->
            listOf(
                singleDirectFormat(
                    id = "image_${index + 1}",
                    directUrl = directUrl,
                    isVideo = false,
                    label = "Image",
                )
            )
        },
    )

    @Test
    fun `singleDirectFormat follows the direct url extension`() {
        val image = singleDirectFormat(
            id = "image_1",
            directUrl = "https://cdn.example/photo.webp?x=1",
            isVideo = false,
            label = "Image",
        )
        assertEquals(FormatKind.IMAGE, image.kind)
        assertEquals("WEBP", image.container)
        assertFalse(image.requiresMuxing)

        val video = singleDirectFormat(
            id = "video_1",
            directUrl = "https://cdn.example/clip.bin",
            isVideo = true,
            label = "Video",
        )
        assertEquals(FormatKind.VIDEO, video.kind)
        assertEquals("MP4", video.container)
    }

    @Test
    fun `blank urls are filtered before the carousel check`() = runTest {
        val items = mapSlides(
            listOf(
                Slide("https://cdn.example/a.jpg"),
                Slide("   "),
            )
        )

        assertEquals(1, items.size)
        assertFalse(items.single().isCarousel)
        assertNull(items.single().carouselIndex)
    }

    @Test
    fun `numbering is one based after blank urls are dropped`() = runTest {
        val items = mapSlides(
            listOf(
                Slide(null),
                Slide("https://cdn.example/a.jpg"),
            )
        )

        assertEquals(1, items.size)
        assertEquals("image_1", items.single().imageFormats.single().id)
    }

    @Test
    fun `a real carousel keeps one based indices`() = runTest {
        val items = mapSlides(
            listOf(
                Slide("https://cdn.example/a.jpg"),
                Slide("https://cdn.example/b.jpg"),
            )
        )

        assertEquals(listOf(1, 2), items.map { it.carouselIndex })
        assertTrue(items.all { it.isCarousel })
    }

    @Test
    fun `carousel index strategy is delegated to the caller`() = runTest {
        val items = mapSlides(
            listOf(
                Slide("https://cdn.example/a.jpg"),
                Slide("https://cdn.example/b.jpg"),
            ),
            carouselIndexOf = { index, _ -> 100 + index },
        )

        assertEquals(listOf(100, 101), items.map { it.carouselIndex })
    }

    @Test
    fun `video without a poster stays thumb-less and never caches its mp4`() = runTest {
        val cached = mutableListOf<String?>()

        val item = mapSlides(
            listOf(Slide("https://cdn.example/clip.mp4", video = true)),
            store = { url ->
                cached += url
                "file:///cache/should-not-happen"
            },
        ).single()

        assertNull(item.thumbnailUrl)
        assertTrue(cached.isEmpty())
    }

    @Test
    fun `video poster is cached and used as the thumbnail`() = runTest {
        val cached = mutableListOf<String?>()

        val item = mapSlides(
            listOf(
                Slide(
                    "https://cdn.example/clip.mp4",
                    video = true,
                    poster = "https://cdn.example/poster.jpg",
                )
            ),
            store = { url ->
                cached += url
                url?.let { "file:///cache/poster.jpg" }
            },
        ).single()

        assertEquals("file:///cache/poster.jpg", item.thumbnailUrl)
        assertEquals(listOf<String?>("https://cdn.example/poster.jpg"), cached)
    }

    @Test
    fun `image falls back to its direct url without caching when the flag is off`() = runTest {
        val cached = mutableListOf<String?>()

        val item = mapSlides(
            listOf(Slide("https://cdn.example/a.jpg")),
            store = { url ->
                cached += url
                "file:///cache/a.jpg"
            },
            cacheImageDirectUrl = false,
        ).single()

        assertEquals("https://cdn.example/a.jpg", item.thumbnailUrl)
        assertTrue(cached.isEmpty())
    }

    @Test
    fun `image caches its direct url when the flag is on`() = runTest {
        val cached = mutableListOf<String?>()

        val item = mapSlides(
            listOf(Slide("https://cdn.example/a.jpg")),
            store = { url ->
                cached += url
                url?.let { "file:///cache/a.jpg" }
            },
            cacheImageDirectUrl = true,
        ).single()

        assertEquals("file:///cache/a.jpg", item.thumbnailUrl)
        assertEquals(listOf<String?>("https://cdn.example/a.jpg"), cached)
    }

    @Test
    fun `an image poster wins over the direct url fallback`() = runTest {
        val cached = mutableListOf<String?>()

        val item = mapSlides(
            listOf(
                Slide(
                    "https://cdn.example/a.jpg",
                    poster = "https://cdn.example/a_poster.jpg",
                )
            ),
            store = { url ->
                cached += url
                url?.let { "file:///cache/poster.jpg" }
            },
            cacheImageDirectUrl = true,
        ).single()

        assertEquals("file:///cache/poster.jpg", item.thumbnailUrl)
        assertEquals(listOf<String?>("https://cdn.example/a_poster.jpg"), cached)
    }

    @Test
    fun `duration applies only to video items and rounds`() = runTest {
        val items = mapSlides(
            listOf(
                Slide("https://cdn.example/clip.mp4", video = true, duration = 12.4),
                Slide("https://cdn.example/a.jpg", duration = 30.0),
                Slide("https://cdn.example/clip2.mp4", video = true, duration = 0.2),
            )
        )

        assertEquals(12, items[0].durationSeconds)
        assertNull(items[1].durationSeconds)
        assertNull(items[2].durationSeconds)
    }

    @Test
    fun `formats are only attached to their own media kind`() = runTest {
        val items = mapSlides(
            listOf(
                Slide("https://cdn.example/clip.mp4", video = true),
                Slide("https://cdn.example/a.jpg"),
            )
        )

        assertTrue(items[0].imageFormats.isEmpty())
        assertEquals(FormatKind.VIDEO, items[0].videoFormats.single().kind)
        assertTrue(items[1].videoFormats.isEmpty())
        assertEquals(FormatKind.IMAGE, items[1].imageFormats.single().kind)
    }

    @Test
    fun `custom video formats are used verbatim`() = runTest {
        val custom = MediaFormat(
            id = "custom",
            kind = FormatKind.VIDEO,
            container = "MP4",
            label = "720p",
            directUrl = "https://cdn.example/clip.mp4",
        )

        val items = mapCarouselMediaItems(
            items = listOf(Slide("https://cdn.example/clip.mp4", video = true)),
            platform = Platform.TWITTER,
            sourceUrl = "https://x.com/user/status/1",
            title = "Post",
            author = null,
            storeThumbnail = { it },
            directUrlOf = { it.url },
            isVideoOf = { it.video },
            posterUrlOf = { it.poster },
            videoFormatsOf = { _, _, _ -> listOf(custom) },
            imageFormatsOf = { _, _, _ -> emptyList() },
        ).single()

        assertEquals(custom, items.videoFormats.single())
    }
}
