"""Desktop unit tests for common.overlay (sys.path injection + live hot-reload).

Run: ``SOCIALDL_PYTHON_SRC=python/src/main/python python -m unittest discover -s ../SocialDL-tests/python/tests -v``
"""

import importlib
import importlib.metadata
import json
import os
import sys
import tempfile
import unittest

import _stubs  # noqa: F401 - ensures python/src/main/python is on sys.path

from common import overlay  # noqa: E402


def _write(path, content):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(content)


def _create_dummy_gallery_dl(root, version, broken=False):
    pkg = os.path.join(root, "gallery_dl")
    if broken:
        _write(os.path.join(pkg, "__init__.py"), "raise RuntimeError('corrupt release')\n")
        return
    _write(os.path.join(pkg, "__init__.py"), "")
    _write(os.path.join(pkg, "version.py"), f'__version__ = "{version}"\n')
    _write(
        os.path.join(pkg, "exception.py"),
        "class GalleryDLError(Exception): pass\n"
        "class HttpError(GalleryDLError):\n"
        "    def __init__(self, status=500): self.status = status\n"
        "class NoExtractorError(GalleryDLError): pass\n"
        "class AuthenticationError(GalleryDLError): pass\n"
        "class AuthorizationError(GalleryDLError): pass\n"
        "class NotFoundError(GalleryDLError): pass\n",
    )
    _write(
        os.path.join(pkg, "config.py"),
        "_CFG = {}\n"
        "def clear(): _CFG.clear()\n"
        "def set(path, key, value): _CFG[(path, key)] = value\n",
    )
    _write(os.path.join(pkg, "extractor", "__init__.py"), "def find(url): return []\n")
    _write(
        os.path.join(pkg, "extractor", "message.py"),
        "class Message:\n    Directory = 2\n    Url = 3\n",
    )


def _create_dummy_ejs(root, version):
    pkg = os.path.join(root, "yt_dlp_ejs")
    _write(os.path.join(pkg, "__init__.py"), f'__version__ = "{version}"\n')
    _write(os.path.join(pkg, "yt", "__init__.py"), "")
    _write(os.path.join(pkg, "yt", "solver", "__init__.py"), f'SOLVER_VER = "{version}"\n')
    dist = os.path.join(root, f"yt_dlp_ejs-{version}.dist-info")
    _write(
        os.path.join(dist, "METADATA"),
        f"Metadata-Version: 2.1\nName: yt-dlp-ejs\nVersion: {version}\n",
    )


class OverlayHotReloadTest(unittest.TestCase):

    def setUp(self):
        self._orig_path = list(sys.path)
        self._orig_modules = dict(sys.modules)

    def tearDown(self):
        sys.path[:] = self._orig_path
        for name in list(sys.modules.keys()):
            if name not in self._orig_modules:
                sys.modules.pop(name, None)
        for name, mod in self._orig_modules.items():
            sys.modules[name] = mod
        importlib.invalidate_caches()

    def test_hot_reload_updates_library_and_rebinds_dependent_bridge_exceptions(self):
        with tempfile.TemporaryDirectory() as tmp:
            v1_dir = os.path.join(tmp, "gdl_v1")
            v2_dir = os.path.join(tmp, "gdl_v2")
            _create_dummy_gallery_dl(v1_dir, "1.32.21")
            _create_dummy_gallery_dl(v2_dir, "1.32.22")

            # Start on v1
            res1 = json.loads(overlay.hot_reload("gallery-dl", v1_dir, None))
            self.assertTrue(res1["ok"], res1)
            self.assertEqual(res1["version"], "1.32.21")

            bridge_v1 = importlib.import_module("gallery_dl_bridge.extract")
            err_v1 = bridge_v1.gd_exc.HttpError(429)
            self.assertIsInstance(err_v1, bridge_v1.gd_exc.HttpError)

            # Live hot-reload to v2
            res2 = json.loads(overlay.hot_reload("gallery-dl", v2_dir, v1_dir))
            self.assertTrue(res2["ok"], res2)
            self.assertEqual(res2["version"], "1.32.22")

            # Re-imported bridge must hold v2's exception class, matching live gallery_dl.exception
            bridge_v2 = importlib.import_module("gallery_dl_bridge.extract")
            live_exc = importlib.import_module("gallery_dl.exception")
            self.assertIs(bridge_v2.gd_exc.HttpError, live_exc.HttpError)
            self.assertIsNot(bridge_v1.gd_exc.HttpError, live_exc.HttpError)

    def test_hot_reload_updates_dist_info_metadata_for_yt_dlp_ejs(self):
        with tempfile.TemporaryDirectory() as tmp:
            v1_dir = os.path.join(tmp, "ejs_080")
            v2_dir = os.path.join(tmp, "ejs_090")
            _create_dummy_ejs(v1_dir, "0.8.0")
            _create_dummy_ejs(v2_dir, "0.9.0")

            res1 = json.loads(overlay.hot_reload("yt-dlp-ejs", v1_dir, None))
            self.assertTrue(res1["ok"], res1)
            self.assertEqual(res1["version"], "0.8.0")
            self.assertEqual(importlib.metadata.version("yt-dlp-ejs"), "0.8.0")

            res2 = json.loads(overlay.hot_reload("yt-dlp-ejs", v2_dir, v1_dir))
            self.assertTrue(res2["ok"], res2)
            self.assertEqual(res2["version"], "0.9.0")
            self.assertEqual(importlib.metadata.version("yt-dlp-ejs"), "0.9.0")

    def test_hot_reload_rolls_back_on_broken_package(self):
        with tempfile.TemporaryDirectory() as tmp:
            good_dir = os.path.join(tmp, "gdl_good")
            bad_dir = os.path.join(tmp, "gdl_bad")
            _create_dummy_gallery_dl(good_dir, "1.32.22")
            _create_dummy_gallery_dl(bad_dir, "1.32.99", broken=True)

            ok = json.loads(overlay.hot_reload("gallery-dl", good_dir, None))
            self.assertTrue(ok["ok"], ok)

            failed = json.loads(overlay.hot_reload("gallery-dl", bad_dir, good_dir))
            self.assertFalse(failed["ok"])
            self.assertIn("corrupt release", failed["error"])

            # Previous working version must still be active on sys.path & sys.modules
            import gallery_dl.version
            self.assertEqual(gallery_dl.version.__version__, "1.32.22")
            self.assertNotIn(os.path.normpath(bad_dir), [os.path.normpath(p) for p in sys.path])


if __name__ == "__main__":
    unittest.main()
