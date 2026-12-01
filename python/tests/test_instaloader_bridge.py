"""Dependency-free unit tests for the anonymous Instagram bridge (``instaloader_bridge.extract``).

Run: ``python -m unittest discover -s python/tests -v``
"""

import importlib
import json
import unittest
from unittest import mock

from _stubs import build_instaloader_stubs, sandboxed_modules

from common.envelope import (  # noqa: E402
    AUTH_WALL,
    NETWORK,
    NO_MEDIA,
    RATE_LIMITED,
    UNAVAILABLE,
)

_MISSING = object()
_THUMB_URL = "https://cdn.example/thumb.jpg"
_VIDEO_URL = "https://cdn.example/video.mp4"


class _SidecarNode:
    """Stand-in for ``instaloader.PostSidecarNode``."""

    def __init__(self, *, is_video, video_duration=_MISSING):
        self.is_video = is_video
        self.video_url = _VIDEO_URL if is_video else None
        self.display_url = _THUMB_URL
        if video_duration is not _MISSING:
            self.video_duration = video_duration


class _Post:
    """Stand-in for ``instaloader.Post`` with only the fields ``_normalize`` reads."""

    def __init__(self, typename, *, nodes=(), video_duration=None):
        self.typename = typename
        self._nodes = list(nodes)
        self.video_duration = video_duration
        self.video_url = _VIDEO_URL
        self.url = _THUMB_URL
        self.shortcode = "ABC123"
        self.caption = "caption"
        self.owner_username = "owner"

    def get_sidecar_nodes(self):
        return list(self._nodes)


class _InstaloaderSandboxMixin:
    @classmethod
    def setUpClass(cls):
        cls.stubs = build_instaloader_stubs()
        cls._sandbox = sandboxed_modules(
            cls.stubs["modules"], ("instaloader_bridge.extract",)
        )
        cls._sandbox.__enter__()
        cls.addClassCleanup(cls._sandbox.__exit__, None, None, None)
        cls.extract = importlib.import_module("instaloader_bridge.extract")

    def setUp(self):
        self.stubs["Instaloader"].instances.clear()


class FailureClassificationTest(_InstaloaderSandboxMixin, unittest.TestCase):
    """Rate limits stay rate_limited; auth walls stay auth_wall; IDs never spoof statuses."""

    def kind(self, error):
        return json.loads(self.extract._failure_envelope(error))["error"]

    def test_rate_limit_text_and_typed_exceptions_are_rate_limited(self):
        self.assertEqual(
            self.kind(Exception("Please wait a few minutes before you try again.")),
            RATE_LIMITED,
        )
        self.assertEqual(
            self.kind(Exception("JSON Query to graphql/query: HTTP error 429: Too Many Requests")),
            RATE_LIMITED,
        )
        self.assertEqual(
            self.kind(self.stubs["TooManyRequestsException"]("try again later")),
            RATE_LIMITED,
        )

    def test_rate_limit_wins_over_metadata_failure_text(self):
        self.assertEqual(
            self.kind(Exception(
                "Fetching Post metadata failed. HTTP error 429: Too Many Requests"
            )),
            RATE_LIMITED,
        )

    def test_auth_wall_markers_and_401_are_auth_wall(self):
        self.assertEqual(self.kind(Exception("Login required")), AUTH_WALL)
        self.assertEqual(self.kind(Exception("Private profile")), AUTH_WALL)
        self.assertEqual(self.kind(Exception("HTTP error 401: Unauthorized")), AUTH_WALL)

    def test_empty_metadata_network_and_unknown_failures(self):
        self.assertEqual(
            self.kind(Exception("Fetching Post metadata failed.")),
            UNAVAILABLE,
        )
        self.assertEqual(self.kind(Exception("getaddrinfo failed")), NETWORK)
        self.assertEqual(self.kind(Exception("something unexpected")), UNAVAILABLE)

    def test_status_digits_inside_ids_are_not_rate_limits_or_auth_walls(self):
        self.assertEqual(
            self.kind(Exception("Fetching Post metadata failed for 142900401403999.")),
            UNAVAILABLE,
        )
        self.assertEqual(
            self.kind(Exception("video abc401 unavailable")),
            UNAVAILABLE,
        )


class ExtractFlowTest(_InstaloaderSandboxMixin, unittest.TestCase):
    """Entry-point routing, bounded transport settings, stories rejection, and typed exceptions."""

    def test_loader_uses_bounded_request_timeout_and_retries(self):
        envelope = json.loads(
            self.extract.extract("https://www.instagram.com/p/ABC123/")
        )

        self.assertEqual(envelope["error"], AUTH_WALL)
        self.assertEqual(len(self.stubs["Instaloader"].instances), 1)
        self.assertEqual(
            self.stubs["Instaloader"].instances[0].kwargs,
            {
                "quiet": True,
                "request_timeout": 20.0,
                "max_connection_attempts": 2,
            },
        )

    def test_stories_url_is_auth_wall_without_calling_instaloader(self):
        for url in (
            "https://www.instagram.com/stories/some.user/12345678/",
            "https://instagram.com/stories/na.me_user/987654321",
        ):
            envelope = json.loads(self.extract.extract(url))
            self.assertEqual(envelope["error"], AUTH_WALL, url)
            self.assertIn("stories require a signed-in session", envelope["detail"])

        self.assertEqual(self.stubs["Instaloader"].instances, [])

    def test_unsupported_url_without_shortcode_is_unavailable(self):
        envelope = json.loads(self.extract.extract("https://www.instagram.com/some.user/"))
        self.assertEqual(envelope["error"], UNAVAILABLE)
        self.assertIn("Unsupported Instagram URL", envelope["detail"])

    def test_private_profile_and_missing_profile_typed_exceptions(self):
        with mock.patch.object(
            self.extract.instaloader.Post,
            "from_shortcode",
            side_effect=self.stubs["PrivateProfileNotFollowedException"]("private"),
        ):
            envelope = json.loads(self.extract.extract("https://www.instagram.com/p/ABC123/"))
        self.assertEqual(envelope["error"], AUTH_WALL)
        self.assertIn("private", envelope["detail"])

        with mock.patch.object(
            self.extract.instaloader.Post,
            "from_shortcode",
            side_effect=self.stubs["ProfileNotExistsException"]("gone"),
        ):
            envelope = json.loads(self.extract.extract("https://www.instagram.com/p/ABC123/"))
        self.assertEqual(envelope["error"], UNAVAILABLE)
        self.assertIn("no longer exists", envelope["detail"])

    def test_post_with_no_media_is_no_media(self):
        with mock.patch.object(
            self.extract.instaloader.Post,
            "from_shortcode",
            return_value=_Post("GraphSidecar", nodes=[]),
        ):
            envelope = json.loads(self.extract.extract("https://www.instagram.com/p/ABC123/"))

        self.assertEqual(envelope["error"], NO_MEDIA)

    def test_successful_post_returns_flat_payload(self):
        with mock.patch.object(
            self.extract.instaloader.Post,
            "from_shortcode",
            return_value=_Post("GraphVideo", video_duration=15.0),
        ):
            payload = json.loads(self.extract.extract("https://www.instagram.com/reel/ABC123/"))

        self.assertEqual(payload["shortcode"], "ABC123")
        self.assertEqual(len(payload["items"]), 1)
        self.assertEqual(payload["items"][0]["media_type"], "video")
        self.assertEqual(payload["items"][0]["duration"], 15.0)


class SidecarDurationTest(_InstaloaderSandboxMixin, unittest.TestCase):
    """Carousel videos use their own duration, never the parent post's."""

    def items(self, post):
        return self.extract._normalize(post)["items"]

    def test_node_with_duration_uses_that_value(self):
        post = _Post(
            "GraphSidecar",
            video_duration=42.0,
            nodes=[_SidecarNode(is_video=True, video_duration=7.5)],
        )
        self.assertEqual(self.items(post)[0]["duration"], 7.5)

    def test_node_without_duration_does_not_inherit_parent_duration(self):
        post = _Post(
            "GraphSidecar",
            video_duration=42.0,
            nodes=[_SidecarNode(is_video=True)],
        )
        self.assertIsNone(self.items(post)[0]["duration"])

    def test_image_node_has_no_duration(self):
        post = _Post(
            "GraphSidecar",
            video_duration=42.0,
            nodes=[_SidecarNode(is_video=False)],
        )
        self.assertIsNone(self.items(post)[0]["duration"])

    def test_mixed_carousel_keeps_per_node_durations(self):
        post = _Post(
            "GraphSidecar",
            video_duration=42.0,
            nodes=[
                _SidecarNode(is_video=True, video_duration=7.5),
                _SidecarNode(is_video=True),
                _SidecarNode(is_video=False),
            ],
        )
        items = self.items(post)
        self.assertEqual(
            [item["media_type"] for item in items],
            ["video", "video", "image"],
        )
        self.assertEqual(
            [item["duration"] for item in items],
            [7.5, None, None],
        )

    def test_single_video_keeps_post_duration_and_single_image_drops_it(self):
        self.assertEqual(self.items(_Post("GraphVideo", video_duration=12.5))[0]["duration"], 12.5)
        self.assertIsNone(self.items(_Post("GraphImage", video_duration=42.0))[0]["duration"])

    def test_payload_keeps_shared_envelope_shape(self):
        post = _Post("GraphSidecar", nodes=[_SidecarNode(is_video=True)])
        payload = self.extract._normalize(post)
        self.assertEqual(payload["shortcode"], "ABC123")
        self.assertEqual(payload["owner"], "owner")
        self.assertEqual(
            set(payload["items"][0]),
            {"index", "media_type", "url", "thumbnail_url", "duration"},
        )


if __name__ == "__main__":
    unittest.main()
