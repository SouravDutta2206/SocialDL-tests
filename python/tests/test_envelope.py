"""Desktop unit tests for the shared bridge envelope and ping smoke endpoint.

Run: ``python -m unittest discover -s python/tests -v``
"""

import json
import unittest

import _stubs  # noqa: F401 - ensures python/src/main/python is on sys.path

from common.envelope import (  # noqa: E402
    AUTH_WALL,
    NETWORK,
    NO_MEDIA,
    RATE_LIMITED,
    UNAVAILABLE,
    classify,
    fail,
    has_http_status,
    succeed,
)
from common.ping import ping  # noqa: E402


class EnvelopeTest(unittest.TestCase):

    def test_success_is_flat(self):
        payload = {"shortcode": "abc", "items": []}
        self.assertEqual(json.loads(succeed(payload)), payload)

    def test_fail_omits_empty_tail(self):
        envelope = json.loads(fail("unavailable", "gone"))
        self.assertEqual(envelope, {"error": "unavailable", "detail": "gone"})

    def test_fail_trims_tail_to_last_forty_lines_and_merges_extra(self):
        lines = ["line%d" % i for i in range(50)]
        envelope = json.loads(fail(
            "auth_wall", "login", tail=lines,
            extra={"js_diagnostics": {"runtime": None}},
        ))
        self.assertEqual(envelope["error"], "auth_wall")
        self.assertEqual(envelope["detail"], "login")
        self.assertEqual(len(envelope["debug_log"].splitlines()), 40)
        self.assertEqual(envelope["debug_log"].splitlines()[0], "line10")
        self.assertEqual(envelope["debug_log"].splitlines()[-1], "line49")
        self.assertIn("js_diagnostics", envelope)

    def test_classify_order_and_defaults(self):
        self.assertEqual(
            classify("Sign in to confirm your age", ("sign in",)), AUTH_WALL
        )
        self.assertEqual(
            classify("HTTP Error 429: Too Many Requests"), RATE_LIMITED
        )
        self.assertEqual(classify("getaddrinfo failed"), NETWORK)
        self.assertEqual(classify("video unavailable"), UNAVAILABLE)
        # yt-dlp wraps permanent 404s in "Unable to download webpage"; the
        # transport marker must not mask the deleted/private classification.
        self.assertEqual(
            classify("Unable to download webpage: HTTP Error 404: Not Found"),
            UNAVAILABLE,
        )
        # Auth markers are bridge-supplied domain knowledge, never shared defaults.
        self.assertEqual(classify("login required"), UNAVAILABLE)

    def test_no_media_kind_is_shared(self):
        self.assertEqual("no_media", NO_MEDIA)

    def test_has_http_status_matches_real_status_contexts(self):
        self.assertTrue(has_http_status("HTTP Error 429", 429))
        self.assertTrue(has_http_status("http 429: too many requests", 429))
        self.assertTrue(has_http_status("HTTP/1.1 429", 429))
        self.assertTrue(has_http_status("HTTP 401: Unauthorized", 401))
        self.assertTrue(has_http_status("401 Unauthorized", 401))
        self.assertTrue(has_http_status("status code: 403", 403))
        self.assertTrue(has_http_status("status=429", 429))
        self.assertTrue(has_http_status("error 403 forbidden", 403))
        self.assertTrue(has_http_status("code 429 rate limit", 429))
        self.assertFalse(has_http_status("something else", 429))
        self.assertFalse(has_http_status(None, 429))
        self.assertFalse(has_http_status("HTTP Error 429"))

    def test_has_http_status_ignores_digits_inside_ids_and_urls(self):
        self.assertFalse(has_http_status("tweet 142900401403999 failed to load", 429))
        self.assertFalse(has_http_status("video abc429 unavailable", 429))
        self.assertFalse(has_http_status("status of 1403 is unknown", 403))
        self.assertFalse(has_http_status("https://cdn.example/401/asset.jpg", 401))
        self.assertFalse(has_http_status("id 4291", 429))
        self.assertFalse(has_http_status("shortcode=429", 429))
        self.assertFalse(has_http_status("video_code=403", 403))

    def test_classify_does_not_misread_status_digits_in_ids(self):
        self.assertEqual(classify("tweet 142900401403999 failed"), UNAVAILABLE)
        self.assertEqual(classify("video abc429 unavailable"), UNAVAILABLE)
        self.assertEqual(
            classify("HTTP Error 429: Too Many Requests"), RATE_LIMITED
        )

    def test_classify_honours_auth_statuses_without_bare_substrings(self):
        self.assertEqual(classify("HTTP 401: Unauthorized", auth_statuses=(401,)), AUTH_WALL)
        self.assertEqual(classify("status code: 403", auth_statuses=(403,)), AUTH_WALL)
        self.assertEqual(classify("video abc403 failed", auth_statuses=(403,)), UNAVAILABLE)


class PingTest(unittest.TestCase):

    def test_ping_returns_ok_json_with_echoed_message(self):
        default_payload = json.loads(ping())
        self.assertEqual(default_payload["status"], "ok")
        self.assertEqual(default_payload["pong"], "pong")
        self.assertEqual(default_payload["runtime"], "chaquopy_python_3.11")

        custom_payload = json.loads(ping("boot-check"))
        self.assertEqual(custom_payload["pong"], "boot-check")


if __name__ == "__main__":
    unittest.main()
