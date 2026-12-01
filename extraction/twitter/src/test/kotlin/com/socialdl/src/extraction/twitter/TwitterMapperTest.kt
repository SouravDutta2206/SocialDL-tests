package com.socialdl.src.extraction.twitter

import com.socialdl.src.core.model.FormatKind
import com.socialdl.src.core.model.Platform
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TwitterMapperTest {

    private val store: suspend (String?) -> String? = { url -> url }

    private fun variant(
        url: String,
        resLabel: String?,
        quality: String?,
        width: Int?,
        height: Int?,
    ) = TwitterVariantDto(
        url = url,
        res_label = resLabel,
        quality = quality,
        width = width,
        height = height,
        content_type = "video/mp4",
    )

    private fun photo(index: Int, url: String) = TwitterItemDto(
        index = index,
        media_type = "image",
        url = url,
    )

    @Test
    fun `single video keeps every variant with the best one first`() = runTest {
        val dto = TwitterResponseDto(
            caption = "a clip",
            owner = "someone",
            items = listOf(
                TwitterItemDto(
                    index = 1,
                    media_type = "video",
                    url = "https://video.twimg.com/vid/1280x720/hi.mp4",
                    thumbnail_url = "https://pbs.twimg.com/poster.jpg",
                    variants = listOf(
                        variant(
                            "https://video.twimg.com/vid/480x270/lo.mp4",
                            "270p", "480x270", 480, 270
                        ),
                        variant(
                            "https://video.twimg.com/vid/1280x720/hi.mp4",
                            "720p", "1280x720", 1280, 720
                        ),
                        variant(
                            "https://video.twimg.com/vid/640x360/mid.mp4",
                            "360p", "640x360", 640, 360
                        ),
                    ),
                )
            ),
        )

        val item = mapTwitterItems(dto, "https://x.com/user/status/1", store).single()

        assertEquals(Platform.TWITTER, item.platform)
        assertFalse(item.isCarousel)
        assertNull(item.carouselIndex)
        assertTrue(item.imageFormats.isEmpty())
        assertEquals(3, item.videoFormats.size)
        assertEquals("720p (1280x720)", item.videoFormats.first().label)
        assertEquals(FormatKind.VIDEO, item.videoFormats.first().kind)
        assertFalse(item.videoFormats.first().requiresMuxing)
        assertTrue(item.videoFormats.first().directUrl!!.endsWith("/hi.mp4"))
        // Poster becomes the card thumbnail.
        assertEquals("https://pbs.twimg.com/poster.jpg", item.thumbnailUrl)
    }

    @Test
    fun `variants sort by height descending regardless of payload order`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(
                TwitterItemDto(
                    index = 1,
                    media_type = "video",
                    url = "https://video.twimg.com/hi.mp4",
                    variants = listOf(
                        variant("https://video.twimg.com/hi.mp4", "720p", "1280x720", 1280, 720),
                        variant("https://video.twimg.com/lo.mp4", "270p", "480x270", 480, 270),
                    ),
                )
            ),
        )

        val formats = mapTwitterItems(dto, "url", store).single().videoFormats

        assertEquals("720p (1280x720)", formats.first().label)
        assertEquals(720, formats.first().height)
    }

    @Test
    fun `four photo album maps to carousel cards with 1-based indices`() = runTest {
        val dto = TwitterResponseDto(
            owner = "someone",
            items = (1..4).map { photo(it, "https://pbs.twimg.com/media/p$it.jpg?name=orig") },
        )

        val items = mapTwitterItems(dto, "https://x.com/user/status/2", store)

        assertEquals(4, items.size)
        assertTrue(items.all { it.isCarousel })
        assertEquals(listOf(1, 2, 3, 4), items.map { it.carouselIndex })
        assertTrue(items.all { it.videoFormats.isEmpty() })
        assertEquals("JPG", items.first().imageFormats.single().container)
        assertEquals("Photo", items.first().imageFormats.single().label)
    }

    @Test
    fun `webp photo keeps its real container instead of jpeg`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(photo(1, "https://pbs.twimg.com/media/photo.webp?name=orig")),
        )

        val format = mapTwitterItems(dto, "url", store).single().imageFormats.single()

        assertEquals("WEBP", format.container)
    }

    @Test
    fun `mixed carousel keeps only the video card with video formats`() = runTest {
        val dto = TwitterResponseDto(
            owner = "someone",
            items = listOf(
                photo(1, "https://pbs.twimg.com/media/a.jpg"),
                photo(2, "https://pbs.twimg.com/media/b.jpg"),
                photo(3, "https://pbs.twimg.com/media/c.jpg"),
                TwitterItemDto(
                    index = 4,
                    media_type = "video",
                    url = "https://video.twimg.com/clip.mp4",
                    variants = listOf(
                        variant("https://video.twimg.com/clip.mp4", "1080p", "1920x1080", 1920, 1080)
                    ),
                ),
            ),
        )

        val items = mapTwitterItems(dto, "url", store)

        assertEquals(4, items.size)
        assertEquals(listOf(1, 2, 3, 4), items.map { it.carouselIndex })
        assertTrue(items.take(3).all { it.videoFormats.isEmpty() })
        assertEquals(FormatKind.VIDEO, items[3].videoFormats.single().kind)
    }

    @Test
    fun `animated gif maps to a video format labelled GIF mp4`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(
                TwitterItemDto(
                    index = 1,
                    media_type = "animated_gif",
                    url = "https://video.twimg.com/tweet_video/gif.mp4",
                    variants = listOf(
                        variant("https://video.twimg.com/tweet_video/gif.mp4", "mp4", "mp4", null, null)
                    ),
                )
            ),
        )

        val item = mapTwitterItems(dto, "url", store).single()

        assertEquals(FormatKind.VIDEO, item.videoFormats.single().kind)
        assertEquals("GIF (MP4)", item.videoFormats.single().label)
        assertEquals("MP4", item.videoFormats.single().container)
        assertTrue(item.imageFormats.isEmpty())
    }

    @Test
    fun `video without variants still maps a downloadable format`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(
                TwitterItemDto(
                    index = 1,
                    media_type = "video",
                    url = "https://video.twimg.com/best.mp4",
                    variants = emptyList(),
                )
            ),
        )

        val format = mapTwitterItems(dto, "url", store).single().videoFormats.single()

        assertEquals(FormatKind.VIDEO, format.kind)
        assertEquals("https://video.twimg.com/best.mp4", format.directUrl)
        assertEquals("MP4", format.container)
    }

    @Test
    fun `video card without a poster stays thumb-less instead of using its mp4 url`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(
                TwitterItemDto(
                    index = 1,
                    media_type = "video",
                    url = "https://video.twimg.com/clip.mp4",
                    variants = listOf(
                        variant("https://video.twimg.com/clip.mp4", "720p", "1280x720", 1280, 720)
                    ),
                )
            ),
        )

        val item = mapTwitterItems(dto, "url", store).single()

        assertNull(item.thumbnailUrl)
        assertEquals("https://video.twimg.com/clip.mp4", item.videoFormats.single().directUrl)
    }

    @Test
    fun `gif card without a poster stays thumb-less instead of using its mp4 url`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(
                TwitterItemDto(
                    index = 1,
                    media_type = "animated_gif",
                    url = "https://video.twimg.com/tweet_video/gif.mp4",
                    variants = listOf(
                        variant("https://video.twimg.com/tweet_video/gif.mp4", "mp4", "mp4", null, null)
                    ),
                )
            ),
        )

        val item = mapTwitterItems(dto, "url", store).single()

        assertNull(item.thumbnailUrl)
        assertEquals("https://video.twimg.com/tweet_video/gif.mp4", item.videoFormats.single().directUrl)
    }

    @Test
    fun `items without a direct url are dropped`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(
                photo(1, ""),
                photo(2, "https://pbs.twimg.com/media/keep.jpg"),
            ),
        )

        val items = mapTwitterItems(dto, "url", store)

        assertEquals(1, items.size)
        assertEquals("https://pbs.twimg.com/media/keep.jpg", items.single().imageFormats.single().directUrl)
    }

    @Test
    fun `a blank item does not make one photo look like a carousel`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(
                photo(0, "https://pbs.twimg.com/media/keep.jpg"),
                photo(0, "   "),
            ),
        )

        val items = mapTwitterItems(dto, "url", store)

        assertEquals(1, items.size)
        assertFalse(items.single().isCarousel)
        assertNull(items.single().carouselIndex)
    }

    @Test
    fun `carousel index falls back to list position when the bridge index is zero`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(
                photo(0, "https://pbs.twimg.com/media/a.jpg"),
                photo(0, "https://pbs.twimg.com/media/b.jpg"),
            ),
        )

        val items = mapTwitterItems(dto, "url", store)

        assertTrue(items.all { it.isCarousel })
        assertEquals(listOf(1, 2), items.map { it.carouselIndex })
    }

    @Test
    fun `variants sharing a quality get unique format ids`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(
                TwitterItemDto(
                    index = 1,
                    media_type = "video",
                    url = "https://video.twimg.com/a.mp4",
                    variants = listOf(
                        variant("https://video.twimg.com/a.mp4", "720p", "1280x720", 1280, 720),
                        variant("https://video.twimg.com/b.mp4", "720p", "1280x720", 1280, 720),
                    ),
                )
            ),
        )

        val formats = mapTwitterItems(dto, "url", store).single().videoFormats

        assertEquals(2, formats.size)
        assertEquals(2, formats.map { it.id }.toSet().size)
        assertEquals(
            setOf("https://video.twimg.com/a.mp4", "https://video.twimg.com/b.mp4"),
            formats.map { it.directUrl }.toSet(),
        )
    }

    @Test
    fun `blank caption falls back to a readable title`() = runTest {
        val dto = TwitterResponseDto(
            caption = "   ",
            items = listOf(photo(1, "https://pbs.twimg.com/media/a.jpg")),
        )

        assertEquals("Twitter/X Post", mapTwitterItems(dto, "url", store).single().title)
    }

    @Test
    fun `thumbnail falls back to the direct url when the poster is absent`() = runTest {
        val dto = TwitterResponseDto(
            items = listOf(photo(1, "https://pbs.twimg.com/media/a.jpg?name=orig")),
        )

        val item = mapTwitterItems(dto, "url", store).single()

        assertEquals("https://pbs.twimg.com/media/a.jpg?name=orig", item.thumbnailUrl)
    }
}
