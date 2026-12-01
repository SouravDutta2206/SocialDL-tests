"""Dependency-free unit tests for ``yt_dlp_bridge.extract``.

Run: ``python -m unittest discover -s python/tests -v``
"""

import importlib
import json
import os
import types
import unittest
from unittest import mock

from _stubs import build_ytdlp_stubs, sandboxed_modules


class YtDlpBridgeTest(unittest.TestCase):
    """URL guards, JS runtime probe caching, format filtering, retry, and envelopes."""

    @classmethod
    def setUpClass(cls):
        cls.stubs = build_ytdlp_stubs()
        cls._sandbox = sandboxed_modules(
            cls.stubs["modules"], ("yt_dlp_bridge.extract",)
        )
        cls._sandbox.__enter__()
        cls.addClassCleanup(cls._sandbox.__exit__, None, None, None)
        cls.bridge = importlib.import_module("yt_dlp_bridge.extract")

    def setUp(self):
        self.yt_cls = self.stubs["YoutubeDL"]
        self.yt_cls.instances.clear()
        self.yt_cls.info_factory = staticmethod(lambda url: {})
        self.yt_cls.entered = 0
        self.yt_cls.exited = 0
        self.bridge._JS_RUNTIME_PROBE_CACHE.clear()

    # ---- URL classification ----

    def test_channel_and_feed_urls_are_rejected_before_yt_dlp_runs(self):
        for url in (
            "https://www.youtube.com/@somechannel",
            "https://youtube.com/channel/UCabc123",
            "https://m.youtube.com/c/SomeName",
            "https://www.youtube.com/user/someuser/videos",
            "https://www.youtube.com/feed/subscriptions",
        ):
            envelope = json.loads(self.bridge.extract(url))
            self.assertEqual(envelope["error"], "unavailable")
            self.assertIn("Channel URLs are not supported", envelope["detail"])

        self.assertEqual(self.yt_cls.instances, [])

    def test_is_playlist_url_distinguishes_playlist_from_watch_with_list(self):
        self.assertTrue(self.bridge._is_playlist_url("https://www.youtube.com/playlist?list=PL123"))
        self.assertTrue(self.bridge._is_playlist_url("https://music.youtube.com/watch?list=PL123"))
        self.assertFalse(self.bridge._is_playlist_url("https://www.youtube.com/watch?v=abc&list=PL123"))
        self.assertFalse(self.bridge._is_playlist_url("https://youtu.be/abc?list=PL123"))

    def test_strip_list_param_keeps_video_id_and_other_params(self):
        self.assertEqual(
            "https://www.youtube.com/watch?v=ID&t=10",
            self.bridge._strip_list_param("https://www.youtube.com/watch?v=ID&list=PL123&t=10"),
        )
        self.assertEqual(
            "https://www.youtube.com/watch?v=ID",
            self.bridge._strip_list_param("https://www.youtube.com/watch?list=PL123&v=ID"),
        )
        self.assertEqual(
            "https://www.youtube.com/watch?v=ID#frag",
            self.bridge._strip_list_param("https://www.youtube.com/watch?v=ID&List=PL123#frag"),
        )

    # ---- Warmup, native env & JS runtime probing ----

    def test_warmup_closes_ydl_via_context_manager(self):
        self.bridge.warmup()

        self.assertEqual(len(self.yt_cls.instances), 1)
        self.assertEqual(self.yt_cls.entered, 1)
        self.assertEqual(self.yt_cls.exited, 1)

    def test_ensure_native_env_deduplicates_ld_library_path(self):
        with mock.patch.dict(os.environ, {"LD_LIBRARY_PATH": "/existing" + os.pathsep + "/native"}, clear=False):
            self.bridge._ensure_native_env("/native" + os.pathsep + "/extra")
            self.assertEqual(
                os.environ["LD_LIBRARY_PATH"],
                os.pathsep.join(["/native", "/extra", "/existing"]),
            )
            self.assertEqual(os.environ["OPENSSL_CONF"], "/dev/null")

    def test_js_runtime_probe_does_not_cache_missing_or_failed_runtime(self):
        with mock.patch.object(self.bridge, "_resolve_node_runtime", return_value=None):
            diag = self.bridge._probe_js_runtime("/not/there", None)
        self.assertIsNone(diag["runtime"])
        self.assertEqual(self.bridge._JS_RUNTIME_PROBE_CACHE, {})

        with mock.patch.object(
            self.bridge, "_resolve_node_runtime", return_value="/fake/node"
        ), mock.patch.object(
            self.bridge.subprocess, "run", side_effect=OSError("exec failed")
        ):
            diag = self.bridge._probe_js_runtime("/fake/node", None)
        self.assertEqual("node", diag["runtime"])
        self.assertFalse(diag["exec_ok"])
        self.assertEqual(self.bridge._JS_RUNTIME_PROBE_CACHE, {})

    def test_js_runtime_probe_caches_healthy_runtime(self):
        completed = types.SimpleNamespace(returncode=0, stdout="v22.11.0\n", stderr="")
        with mock.patch.object(
            self.bridge, "_resolve_node_runtime", return_value="/fake/node"
        ), mock.patch.object(
            self.bridge.subprocess, "run", return_value=completed
        ):
            first = self.bridge._probe_js_runtime("/fake/node", None)

        self.assertEqual("node", first["runtime"])
        self.assertTrue(first["exec_ok"])
        self.assertEqual(first["version"], "v22.11.0")
        self.assertEqual(self.bridge._JS_RUNTIME_PROBE_CACHE["/fake/node|"], first)

        with mock.patch.object(
            self.bridge,
            "_resolve_node_runtime",
            side_effect=AssertionError("healthy probes must be cached"),
        ):
            second = self.bridge._probe_js_runtime("/fake/node", None)
        self.assertIs(second, first)

    def test_extract_resolves_node_runtime_only_once_after_native_env(self):
        completed = types.SimpleNamespace(returncode=0, stdout="v22.11.0\n", stderr="")
        events = []

        def fake_ensure_native_env(ld_library_path):
            events.append(("ensure_env", ld_library_path))

        def fake_run(args, **kwargs):
            events.append(("run", tuple(args)))
            return completed

        with mock.patch.object(
            self.bridge, "_resolve_node_runtime", return_value="/fake/node"
        ) as resolve, mock.patch.object(
            self.bridge, "_ensure_native_env", side_effect=fake_ensure_native_env
        ) as ensure_native_env, mock.patch.object(
            self.bridge.subprocess, "run", side_effect=fake_run
        ):
            self.bridge.extract(
                "https://www.youtube.com/watch?v=vid123",
                native_ld_library_path="/native/libs",
            )

        resolve.assert_called_once_with(None, None)
        ensure_native_env.assert_called_once_with("/native/libs")
        self.assertEqual(
            events,
            [
                ("ensure_env", "/native/libs"),
                ("run", ("/fake/node", "--version")),
            ],
        )
        self.assertEqual(
            self.yt_cls.instances[-1].opts["js_runtimes"],
            {"node": {"path": "/fake/node"}},
        )

    def test_debug_log_collector_caps_ring_buffer_at_max_lines(self):
        collector = self.bridge._DebugLogCollector()
        for i in range(250):
            collector.debug(f"line-{i}")
        self.assertEqual(len(collector.lines), collector.MAX_LINES)
        self.assertEqual(collector.lines[0], "line-50")
        self.assertEqual(collector.lines[-1], "line-249")

    # ---- Extraction, retries, normalization & envelopes ----

    def test_no_info_envelope_carries_debug_log_and_js_diagnostics(self):
        self.yt_cls.info_factory = staticmethod(lambda url: None)
        degraded = {
            "runtime": None,
            "path": None,
            "version": None,
            "exec_ok": None,
            "min_supported": "22.0.0",
            "ejs_package": False,
        }
        with mock.patch.object(self.bridge, "_probe_js_runtime", return_value=degraded):
            envelope = json.loads(
                self.bridge.extract("https://www.youtube.com/watch?v=vid123")
            )

        self.assertEqual(envelope["error"], "no_info")
        self.assertIn("fake extraction log line", envelope["debug_log"])
        self.assertIsNone(envelope["js_diagnostics"]["runtime"])
        self.assertEqual(envelope["js_diagnostics"]["min_supported"], "22.0.0")
        self.assertEqual(envelope["js_diagnostics"]["warnings"], [])

    def test_playlist_extraction_is_capped_and_single_video_is_not(self):
        self.yt_cls.info_factory = staticmethod(
            lambda url: {"_type": "playlist", "title": "List", "entries": [None, {"id": "v1", "formats": []}]}
        )
        playlist_payload = json.loads(
            self.bridge.extract("https://www.youtube.com/playlist?list=PL123")
        )
        self.assertTrue(playlist_payload["is_playlist"])
        self.assertEqual(len(playlist_payload["entries"]), 1)
        self.assertEqual(self.yt_cls.instances[-1].opts["playlistend"], 200)

        self.yt_cls.info_factory = staticmethod(
            lambda url: {"id": "vid123", "title": "Video", "formats": [], "thumbnails": []}
        )
        single_payload = json.loads(
            self.bridge.extract("https://www.youtube.com/watch?v=vid123")
        )
        self.assertEqual(single_payload["id"], "vid123")
        self.assertNotIn("playlistend", self.yt_cls.instances[-1].opts)

    def test_anonymous_bot_check_retries_with_android_clients(self):
        download_error = self.stubs["DownloadError"]
        attempts = {"count": 0}

        def fake_info(url):
            attempts["count"] += 1
            if attempts["count"] == 1:
                raise download_error("Sign in to confirm you're not a bot.")
            return {"id": "vid123", "title": "Video", "formats": [], "thumbnails": []}

        self.yt_cls.info_factory = staticmethod(fake_info)

        payload = json.loads(
            self.bridge.extract("https://www.youtube.com/watch?v=vid123")
        )

        self.assertEqual(payload["id"], "vid123")
        self.assertEqual(len(self.yt_cls.instances), 2)
        self.assertEqual(
            self.yt_cls.instances[1].opts["extractor_args"],
            {"youtube": {"player_client": ["android_vr", "android"]}},
        )

    def test_authenticated_bot_check_does_not_retry_android_clients(self):
        download_error = self.stubs["DownloadError"]

        def fake_info(url):
            raise download_error("Sign in to confirm you're not a bot.")

        self.yt_cls.info_factory = staticmethod(fake_info)

        payload = json.loads(
            self.bridge.extract(
                "https://www.youtube.com/watch?v=vid123",
                cookiefile="/tmp/cookies.txt",
            )
        )

        self.assertEqual(payload["error"], "auth_wall")
        self.assertEqual(len(self.yt_cls.instances), 1)

    def test_unexpected_exception_maps_to_exception_envelope(self):
        def boom(url):
            raise RuntimeError("unexpected boom")

        self.yt_cls.info_factory = staticmethod(boom)
        envelope = json.loads(self.bridge.extract("https://www.youtube.com/watch?v=vid123"))
        self.assertEqual(envelope["error"], "exception")
        self.assertIn("unexpected boom", envelope["detail"])

    def test_normalize_filters_storyboards_drm_and_non_http_protocols(self):
        payload = self.bridge._normalize_single_entry(
            {
                "id": "vid123",
                "title": "Sample",
                "formats": [
                    {"format_id": "sb0", "vcodec": "none", "acodec": "none", "protocol": "https", "url": "https://x/sb"},
                    {"format_id": "drm", "vcodec": "avc1", "acodec": "none", "has_drm": True, "protocol": "https", "url": "https://x/drm"},
                    {"format_id": "hls", "vcodec": "avc1", "acodec": "mp4a", "protocol": "m3u8_native", "url": "https://x/hls.m3u8"},
                    {"format_id": "18", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a", "protocol": "https", "url": "https://x/18.mp4"},
                    {"format_id": "140", "ext": "m4a", "vcodec": "none", "acodec": "mp4a", "protocol": "http", "url": "http://x/140.m4a"},
                ],
            }
        )

        self.assertEqual(["18", "140"], [fmt["format_id"] for fmt in payload["formats"]])

    def test_thumbnail_entries_without_url_are_ignored(self):
        payload = self.bridge._normalize_single_entry(
            {
                "id": "vid123",
                "thumbnails": [
                    {"height": 400},
                    None,
                    "junk",
                    {"height": 720, "url": "https://i.ytimg.com/best.jpg"},
                ],
            }
        )
        self.assertEqual("https://i.ytimg.com/best.jpg", payload["thumbnail_url"])

        fallback = self.bridge._normalize_single_entry(
            {
                "id": "vid123",
                "thumbnail": "https://i.ytimg.com/fallback.jpg",
                "thumbnails": [{"height": 400}, None],
            }
        )
        self.assertEqual("https://i.ytimg.com/fallback.jpg", fallback["thumbnail_url"])

        no_thumb = self.bridge._normalize_single_entry(
            {"id": "vid123", "thumbnails": [{"height": 400}]}
        )
        self.assertIsNone(no_thumb["thumbnail_url"])


if __name__ == "__main__":
    unittest.main()
