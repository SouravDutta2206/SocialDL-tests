"""Dependency-free unit tests for ``common.gallery_dl_util`` and ``gallery_dl_bridge.extract``.

Run: ``python -m unittest discover -s python/tests -v``
"""

import importlib
import json
import threading
import time
import unittest

from _stubs import GalleryMessages, build_gallery_stubs, sandboxed_modules

_GALLERY_MODULES = ("common.gallery_dl_util", "gallery_dl_bridge.extract")


class GalleryDlUtilTest(unittest.TestCase):
    """Process-global config isolation, defaults, and concurrency locking."""

    @classmethod
    def setUpClass(cls):
        cls.stubs = build_gallery_stubs()
        cls._sandbox = sandboxed_modules(
            cls.stubs["modules"], ("common.gallery_dl_util",)
        )
        cls._sandbox.__enter__()
        cls.addClassCleanup(cls._sandbox.__exit__, None, None, None)
        cls.util = importlib.import_module("common.gallery_dl_util")

    def setUp(self):
        self.config = self.stubs["config"]
        self.config.events.clear()
        self.config.values.clear()
        self.finder = self.stubs["finder"]
        self.finder.calls.clear()
        self.finder.impl = None

    def test_configures_cookies_user_agent_timeout_retries_and_site_options(self):
        self.finder.impl = lambda url: [
            (GalleryMessages.Directory, "", {"post_shortcode": "ABC"}),
            (GalleryMessages.Url, "https://cdn.example/media.jpg", {"num": 1}),
        ]

        post, files = self.util.extract_messages(
            "https://www.instagram.com/p/ABC/",
            cookiefile="jar.txt",
            user_agent="UA",
            extractor_section="instagram",
            extractor_options={"videos": "merged", "audio": False},
            timeout=12,
            retries=1,
        )

        self.assertEqual(post, {"post_shortcode": "ABC"})
        self.assertEqual(files, [("https://cdn.example/media.jpg", {"num": 1})])
        self.assertEqual(self.finder.calls, ["https://www.instagram.com/p/ABC/"])
        self.assertEqual(
            self.config.events,
            [
                ("clear",),
                ("set", ("extractor",), "cookies", "jar.txt"),
                ("set", ("extractor",), "user-agent", "UA"),
                ("set", ("extractor",), "timeout", 12),
                ("set", ("extractor",), "retries", 1),
                ("set", ("extractor", "instagram"), "videos", "merged"),
                ("set", ("extractor", "instagram"), "audio", False),
            ],
        )

    def test_defaults_bound_timeout_and_retries(self):
        self.finder.impl = lambda url: []
        self.util.extract_messages("https://x.com/u/status/1")

        self.assertIn(("set", ("extractor",), "timeout", 20), self.config.events)
        self.assertIn(("set", ("extractor",), "retries", 2), self.config.events)
        self.assertNotIn("cookies", [event[2] for event in self.config.events if event[0] == "set"])

    def test_missing_extractor_raises_no_extractor_error(self):
        with self.assertRaises(self.stubs["NoExtractorError"]):
            self.util.extract_messages("https://example.com/not-a-site")

    def test_none_finder_result_raises_no_extractor_error(self):
        self.finder.impl = lambda url: None
        with self.assertRaises(self.stubs["NoExtractorError"]):
            self.util.extract_messages("https://example.com/not-a-site")

    def test_concurrent_extractions_never_observe_each_others_cookies(self):
        seen = []
        barrier = threading.Barrier(2)

        def works(url):
            def generator():
                time.sleep(0.05)
                seen.append((url, self.config.get(("extractor",), "cookies")))
                yield (GalleryMessages.Url, url + ".jpg", {})
            return generator()

        self.finder.impl = works
        errors = []

        def run(url, jar):
            try:
                barrier.wait(timeout=5)
                self.util.extract_messages(url, cookiefile=jar)
            except Exception as error:
                errors.append(error)

        threads = [
            threading.Thread(target=run, args=("https://a.example/1", "jar_a.txt")),
            threading.Thread(target=run, args=("https://b.example/2", "jar_b.txt")),
        ]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(timeout=10)

        self.assertEqual(errors, [])
        self.assertEqual(
            sorted(seen),
            [
                ("https://a.example/1", "jar_a.txt"),
                ("https://b.example/2", "jar_b.txt"),
            ],
        )


class GalleryDlBridgeTest(unittest.TestCase):
    """URL guards, payload normalization, and failure classification for Instagram."""

    @classmethod
    def setUpClass(cls):
        cls.stubs = build_gallery_stubs()
        cls._sandbox = sandboxed_modules(cls.stubs["modules"], _GALLERY_MODULES)
        cls._sandbox.__enter__()
        cls.addClassCleanup(cls._sandbox.__exit__, None, None, None)
        cls.bridge = importlib.import_module("gallery_dl_bridge.extract")

    def setUp(self):
        self.config = self.stubs["config"]
        self.config.events.clear()
        self.config.values.clear()
        self.finder = self.stubs["finder"]
        self.finder.calls.clear()
        self.finder.impl = None

    def test_profile_and_feed_urls_are_rejected_without_calling_gallery_dl(self):
        for url in (
            "https://www.instagram.com/some.user/",
            "https://www.instagram.com/explore/tags/cats/",
            "https://www.instagram.com/",
            "",
            None,
        ):
            envelope = json.loads(self.bridge.extract(url))
            self.assertEqual(envelope["error"], "unavailable")
            self.assertIn("only posts, reels, stories, and IGTV links", envelope["detail"])
        self.assertEqual(self.finder.calls, [])

    def test_post_extraction_uses_shared_instagram_options_and_normalizes_carousel(self):
        self.finder.impl = lambda url: [
            (
                GalleryMessages.Directory,
                "",
                {"post_shortcode": "ABC", "description": "cap", "username": "owner"},
            ),
            (
                GalleryMessages.Url,
                "https://cdn.example/clip.mp4?token=1",
                {"num": 1, "video_url": "x", "display_url": "https://cdn.example/poster.jpg", "duration": 9.5},
            ),
            (
                GalleryMessages.Url,
                "https://cdn.example/photo.jpg",
                {"display_url": "https://cdn.example/photo.jpg"},
            ),
        ]

        payload = json.loads(self.bridge.extract(
            "https://www.instagram.com/reel/ABC/",
            cookiefile="jar.txt",
            user_agent="UA",
        ))

        self.assertEqual(payload["shortcode"], "ABC")
        self.assertEqual(payload["caption"], "cap")
        self.assertEqual(payload["owner"], "owner")
        self.assertEqual(len(payload["items"]), 2)
        self.assertEqual(payload["items"][0]["media_type"], "video")
        self.assertEqual(payload["items"][0]["thumbnail_url"], "https://cdn.example/poster.jpg")
        self.assertEqual(payload["items"][0]["duration"], 9.5)
        self.assertEqual(payload["items"][1]["index"], 2)
        self.assertEqual(payload["items"][1]["media_type"], "image")
        self.assertIn(("set", ("extractor", "instagram"), "videos", "merged"), self.config.events)
        self.assertIn(("set", ("extractor", "instagram"), "audio", False), self.config.events)
        self.assertIn(("set", ("extractor",), "cookies", "jar.txt"), self.config.events)

    def test_is_video_detects_metadata_and_extensions(self):
        self.assertTrue(self.bridge._is_video("https://cdn/x.bin", {"video_url": "https://cdn/v.mp4"}))
        self.assertTrue(self.bridge._is_video("https://cdn/x.bin", {"media_type": "VIDEO"}))
        self.assertTrue(self.bridge._is_video("https://cdn/clip.MP4?e=1", {}))
        self.assertTrue(self.bridge._is_video("https://cdn/clip.webm", {}))
        self.assertFalse(self.bridge._is_video("https://cdn/photo.jpg?v=clip.mp4", {}))

    def test_no_extractor_error_is_a_clean_unavailable_envelope(self):
        def raise_no_extractor(url):
            raise self.stubs["NoExtractorError"](url)

        self.finder.impl = raise_no_extractor
        envelope = json.loads(
            self.bridge.extract("https://www.instagram.com/tv/ABC123/")
        )
        self.assertEqual(envelope["error"], "unavailable")
        self.assertIn("only posts, reels, stories, and IGTV links", envelope["detail"])

    def test_empty_post_is_no_media_not_unavailable(self):
        self.finder.impl = lambda url: [
            (GalleryMessages.Directory, "", {"post_shortcode": "ABC"}),
        ]

        envelope = json.loads(self.bridge.extract("https://www.instagram.com/p/ABC/"))
        self.assertEqual("no_media", envelope["error"])

    def test_typed_and_message_failure_envelopes(self):
        auth_err = json.loads(
            self.bridge._failure_envelope(self.stubs["AuthenticationError"]("bad session"), "jar.txt")
        )
        self.assertEqual(auth_err["error"], "auth_wall")

        authz_err = json.loads(
            self.bridge._failure_envelope(self.stubs["AuthorizationError"]("forbidden"), "jar.txt")
        )
        self.assertEqual(authz_err["error"], "auth_wall")

        not_found = json.loads(
            self.bridge._failure_envelope(self.stubs["NotFoundError"]("404"), None)
        )
        self.assertEqual(not_found["error"], "unavailable")

        http_429 = json.loads(
            self.bridge._failure_envelope(self.stubs["HttpError"]("slow down", status=429), "jar.txt")
        )
        self.assertEqual(http_429["error"], "rate_limited")

        http_401 = json.loads(
            self.bridge._failure_envelope(self.stubs["HttpError"]("denied", status=401), "jar.txt")
        )
        self.assertEqual(http_401["error"], "auth_wall")

        redirect_with_cookies = json.loads(
            self.bridge._failure_envelope(RuntimeError("redirect to login page"), "jar.txt")
        )
        self.assertEqual(redirect_with_cookies["error"], "auth_wall")
        self.assertIn("no longer valid", redirect_with_cookies["detail"])

        redirect_without_cookies = json.loads(
            self.bridge._failure_envelope(RuntimeError("redirect to login page"), None)
        )
        self.assertEqual(redirect_without_cookies["error"], "auth_wall")
        self.assertIn("signed-in session", redirect_without_cookies["detail"])

        rate_limit_text = json.loads(
            self.bridge._failure_envelope(
                self.stubs["HttpError"]("HTTP Error 429: Too Many Requests", status=None), None
            )
        )
        self.assertEqual(rate_limit_text["error"], "rate_limited")

        net_err = json.loads(
            self.bridge._failure_envelope(RuntimeError("getaddrinfo failed"), None)
        )
        self.assertEqual(net_err["error"], "network")


if __name__ == "__main__":
    unittest.main()
