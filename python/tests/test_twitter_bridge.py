"""Dependency-free unit tests for ``twitter_bridge.extract``.

Run: ``python -m unittest discover -s python/tests -v``
"""

import importlib
import json
import types
import unittest
from unittest import mock

from _stubs import (
    GalleryMessages,
    build_gallery_stubs,
    build_requests_stub,
    sandboxed_modules,
)


class _FakeHttpResponse:
    def __init__(self, status_code=200, json_body=None, text=""):
        self.status_code = status_code
        self._json_body = json_body
        self.text = text if text else (json.dumps(json_body) if json_body is not None else "")

    def json(self):
        if isinstance(self._json_body, Exception):
            raise self._json_body
        return self._json_body


class TwitterBridgeTest(unittest.TestCase):
    """URL normalization, gallery-dl + syndication routing, parsing, and failure envelopes."""

    @classmethod
    def setUpClass(cls):
        cls.gallery_stubs = build_gallery_stubs()
        cls.requests_stub = build_requests_stub()
        stub_modules = {}
        stub_modules.update(cls.gallery_stubs["modules"])
        stub_modules.update(cls.requests_stub["modules"])
        cls._sandbox = sandboxed_modules(
            stub_modules,
            ("common.gallery_dl_util", "twitter_bridge.extract"),
        )
        cls._sandbox.__enter__()
        cls.addClassCleanup(cls._sandbox.__exit__, None, None, None)
        cls.bridge = importlib.import_module("twitter_bridge.extract")

    def setUp(self):
        self.gallery_stubs["config"].events.clear()
        self.gallery_stubs["config"].values.clear()
        self.gallery_stubs["finder"].calls.clear()
        self.gallery_stubs["finder"].impl = None

    # ---- URL normalization & ID extraction ----

    def test_mobile_and_uppercase_hosts_normalize_to_x_dot_com(self):
        self.assertEqual(
            "https://x.com/User/status/1234567890",
            self.bridge._normalize_url("HTTPS://MOBILE.Twitter.com/User/status/1234567890"),
        )
        self.assertEqual(
            "https://x.com/i/web/status/1718953707222096203",
            self.bridge._normalize_url("https://m.x.com/i/web/status/1718953707222096203"),
        )

    def test_tco_substring_in_path_is_not_resolved(self):
        with mock.patch.object(self.bridge.requests, "get") as get:
            normalized = self.bridge._normalize_url(
                "https://evil.example/redirect?target=https://t.co/abc123"
            )
        get.assert_not_called()
        self.assertIn("evil.example", normalized)

    def test_tco_host_is_resolved_with_a_streamed_closed_request(self):
        class _Response:
            url = "https://x.com/user/status/42?s=20"

            def __enter__(self):
                return self

            def __exit__(self, *exc_info):
                return False

        calls = []

        def fake_get(url, **kwargs):
            calls.append((url, kwargs))
            return _Response()

        with mock.patch.object(self.bridge.requests, "get", side_effect=fake_get):
            normalized = self.bridge._normalize_url("t.co/abc123")

        self.assertEqual("https://x.com/user/status/42?s=20", normalized)
        self.assertEqual(1, len(calls))
        self.assertEqual("https://t.co/abc123", calls[0][0])
        self.assertTrue(calls[0][1]["stream"], "t.co resolution must not buffer the body")
        self.assertTrue(calls[0][1]["allow_redirects"])

    def test_unsupported_url_returns_unavailable(self):
        envelope = json.loads(self.bridge.extract("https://x.com/someuser"))
        self.assertEqual("unavailable", envelope["error"])
        self.assertIn("Unsupported Twitter/X URL", envelope["detail"])

    # ---- Image & video variant helpers ----

    def test_large_image_upgrades_name_param_and_preserves_query_and_fragment(self):
        self.assertEqual(
            "https://pbs.twimg.com/media/x.jpg?format=jpg&name=orig",
            self.bridge._large_image(
                "https://pbs.twimg.com/media/x.jpg?format=jpg&name=small"
            ),
        )
        self.assertEqual(
            "https://pbs.twimg.com/media/x.jpg?format=jpg&name=orig",
            self.bridge._large_image("https://pbs.twimg.com/media/x.jpg?format=jpg"),
        )
        self.assertEqual(
            "https://pbs.twimg.com/media/x.jpg?name=orig",
            self.bridge._large_image("https://pbs.twimg.com/media/x.jpg"),
        )
        self.assertEqual(
            "https://pbs.twimg.com/media/x.jpg?format=jpg&name=orig#frag",
            self.bridge._large_image(
                "https://pbs.twimg.com/media/x.jpg?format=jpg&name=small#frag"
            ),
        )
        self.assertEqual("", self.bridge._large_image(""))
        self.assertIsNone(self.bridge._large_image(None))

    def test_hls_variants_are_filtered_and_mp4s_sorted_best_first(self):
        parsed = self.bridge._extract_video_variants(
            [
                {
                    "content_type": "application/x-mpegURL",
                    "url": "https://video.twimg.com/pl/master.m3u8",
                },
                {
                    "content_type": "VIDEO/MP4",
                    "bitrate": 832000,
                    "url": "https://video.twimg.com/vid/640x360/lo.mp4",
                },
                {
                    "content_type": "video/mp4",
                    "bitrate": 2176000,
                    "url": "https://video.twimg.com/vid/avc1/1280x720/hi.mp4",
                },
                {"url": "https://video.twimg.com/b.M3U8?token=1"},
                None,
            ]
        )

        self.assertEqual(
            [
                "https://video.twimg.com/vid/avc1/1280x720/hi.mp4",
                "https://video.twimg.com/vid/640x360/lo.mp4",
            ],
            [variant["url"] for variant in parsed],
        )
        self.assertEqual("720p", parsed[0]["res_label"])
        self.assertEqual("1280x720", parsed[0]["quality"])

    def test_gif_fallback_skips_non_dict_and_hls_variants(self):
        items = self.bridge._parse_fallback_media(
            {
                "video": {
                    "contentType": "gif",
                    "variants": [
                        None,
                        {
                            "content_type": "application/x-mpegURL",
                            "url": "https://video.twimg.com/g/master.m3u8",
                        },
                        {"src": "https://video.twimg.com/tweet_video/gif.mp4"},
                    ],
                }
            }
        )

        self.assertEqual(1, len(items))
        self.assertEqual("animated_gif", items[0]["media_type"])
        self.assertEqual("https://video.twimg.com/tweet_video/gif.mp4", items[0]["url"])

    def test_clean_tweet_text_expands_urls_and_strips_mentions_and_media_links(self):
        cleaned = self.bridge._clean_tweet_text(
            text="@alice @bob Check https://t.co/link https://t.co/pic",
            entities={
                "urls": [{"url": "https://t.co/link", "expanded_url": "https://example.com"}],
                "media": [{"url": "https://t.co/pic"}],
            },
            parent={"in_reply_to_screen_name": "alice", "user": {"screen_name": "bob"}},
        )
        self.assertEqual("Check https://example.com", cleaned)

    # ---- Syndication engine ----

    def test_syndication_extracts_mixed_media_details_without_cookies(self):
        body = {
            "user": {"screen_name": "creator"},
            "text": "Hello world https://t.co/pic",
            "entities": {"media": [{"url": "https://t.co/pic"}]},
            "mediaDetails": [
                {"type": "photo", "media_url_https": "https://pbs.twimg.com/media/p1.jpg?format=jpg&name=small"},
                {
                    "type": "video",
                    "media_url_https": "https://pbs.twimg.com/poster.jpg",
                    "video_info": {
                        "variants": [
                            {"content_type": "video/mp4", "bitrate": 832000, "url": "https://video.twimg.com/vid/640x360/a.mp4"},
                            {"content_type": "video/mp4", "bitrate": 2176000, "url": "https://video.twimg.com/vid/1280x720/b.mp4"},
                        ]
                    },
                },
            ],
        }
        with mock.patch.object(
            self.bridge.requests, "get", return_value=_FakeHttpResponse(200, body)
        ):
            payload = json.loads(self.bridge.extract("https://x.com/creator/status/999"))

        self.assertEqual("syndication", payload["engine"])
        self.assertEqual("999", payload["shortcode"])
        self.assertEqual("creator", payload["owner"])
        self.assertEqual("Hello world", payload["caption"])
        self.assertEqual(2, len(payload["items"]))
        self.assertEqual("image", payload["items"][0]["media_type"])
        self.assertTrue(payload["items"][0]["url"].endswith("name=orig"))
        self.assertEqual("video", payload["items"][1]["media_type"])
        self.assertEqual("https://video.twimg.com/vid/1280x720/b.mp4", payload["items"][1]["url"])
        self.assertTrue(payload["items"][1]["thumbnail_url"].endswith("name=orig"))

    def test_syndication_maps_http_and_tombstone_errors(self):
        cases = [
            (_FakeHttpResponse(404), "unavailable"),
            (_FakeHttpResponse(429), "rate_limited"),
            (_FakeHttpResponse(503), "network"),
            (_FakeHttpResponse(200, text='{"__typename":"TweetTombstone"}'), "unavailable"),
            (_FakeHttpResponse(200, json_body=ValueError("bad json"), text="not json"), "unavailable"),
            (_FakeHttpResponse(200, json_body={"text": "text only"}), "no_media"),
        ]
        for response, expected_error in cases:
            with mock.patch.object(self.bridge.requests, "get", return_value=response):
                envelope = json.loads(self.bridge.extract("https://x.com/u/status/123"))
            self.assertEqual(expected_error, envelope["error"])

        with mock.patch.object(
            self.bridge.requests,
            "get",
            side_effect=self.requests_stub["RequestException"]("timeout"),
        ):
            envelope = json.loads(self.bridge.extract("https://x.com/u/status/123"))
        self.assertEqual("network", envelope["error"])

    # ---- gallery-dl engine & fallback routing ----

    def test_gallery_dl_pairs_video_preview_poster_without_emitting_preview_card(self):
        self.gallery_stubs["finder"].impl = lambda url: [
            (GalleryMessages.Directory, "", {"tweet_id": 42, "content": "clip", "author": {"name": "alice"}}),
            (
                GalleryMessages.Url,
                "https://video.twimg.com/vid/1280x720/clip.mp4",
                {"type": "video", "width": 1280, "height": 720, "bitrate": 2000000, "duration": 10.5},
            ),
            (
                GalleryMessages.Url,
                "https://pbs.twimg.com/poster.jpg",
                {"type": "preview"},
            ),
        ]

        payload = json.loads(
            self.bridge.extract("https://x.com/alice/status/42", cookiefile="jar.txt")
        )

        self.assertEqual("gallery-dl", payload["engine"])
        self.assertEqual(1, len(payload["items"]))
        self.assertEqual("video", payload["items"][0]["media_type"])
        self.assertEqual("https://pbs.twimg.com/poster.jpg", payload["items"][0]["thumbnail_url"])
        self.assertEqual(10.5, payload["items"][0]["duration"])

    def test_text_only_tweet_returns_no_media_without_syndication_retry(self):
        failure = self.bridge._Failure(
            self.bridge.NO_MEDIA, "This tweet contains no downloadable media"
        )
        with mock.patch.object(self.bridge, "_via_gallery_dl", side_effect=failure):
            with mock.patch.object(self.bridge, "_via_syndication") as syndication:
                envelope = json.loads(
                    self.bridge.extract(
                        "https://x.com/user/status/1234567890", cookiefile="jar.txt"
                    )
                )

        self.assertEqual("no_media", envelope["error"])
        syndication.assert_not_called()

    def test_gallery_dl_auth_failure_promotes_to_auth_wall_when_syndication_unavailable(self):
        with mock.patch.object(
            self.bridge, "_via_gallery_dl", side_effect=RuntimeError("HTTP 401: Unauthorized")
        ), mock.patch.object(
            self.bridge.requests, "get", return_value=_FakeHttpResponse(404)
        ):
            envelope = json.loads(
                self.bridge.extract("https://x.com/user/status/1234567890", cookiefile="jar.txt")
            )

        self.assertEqual("auth_wall", envelope["error"])
        self.assertIn("no longer valid", envelope["detail"])

    def test_gallery_dl_failure_falls_back_to_syndication_for_public_tweet(self):
        body = {
            "user": {"screen_name": "bob"},
            "text": "public photo",
            "mediaDetails": [{"type": "photo", "media_url_https": "https://pbs.twimg.com/media/a.jpg"}],
        }
        with mock.patch.object(
            self.bridge, "_via_gallery_dl", side_effect=RuntimeError("transient error")
        ), mock.patch.object(
            self.bridge.requests, "get", return_value=_FakeHttpResponse(200, body)
        ):
            payload = json.loads(
                self.bridge.extract("https://x.com/bob/status/1234567890", cookiefile="jar.txt")
            )

        self.assertEqual("syndication", payload["engine"])
        self.assertEqual(1, len(payload["items"]))

    # ---- Unexpected failure envelope classification ----

    def test_failure_envelope_classification_rules(self):
        self.assertEqual(
            "unavailable",
            json.loads(
                self.bridge._failure_envelope(
                    RuntimeError("Failed to load tweet 142900401403999"), None
                )
            )["error"],
        )
        self.assertEqual(
            "rate_limited",
            json.loads(
                self.bridge._failure_envelope(
                    RuntimeError("HTTP Error 429: Too Many Requests"), "jar.txt"
                )
            )["error"],
        )
        for message in ("HTTP Error 401: Unauthorized", "status code: 403"):
            envelope = json.loads(
                self.bridge._failure_envelope(RuntimeError(message), "jar.txt")
            )
            self.assertEqual("auth_wall", envelope["error"], message)


if __name__ == "__main__":
    unittest.main()
