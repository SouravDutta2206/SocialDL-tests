"""Shared dependency-free stubs and module sandboxing for Python bridge unit tests.

All Python bridge tests run in CI without pip-installing ``gallery-dl``,
``yt-dlp``, ``instaloader``, or ``requests``. Each test module installs minimal
in-process stubs via ``sandboxed_modules`` and restores ``sys.modules`` cleanly
on teardown.
"""

import contextlib
import os
import sys
import types

def _resolve_python_src_dir():
    env_src = os.environ.get("SOCIALDL_PYTHON_SRC")
    if env_src:
        return os.path.abspath(env_src)

    env_app = os.environ.get("SOCIALDL_APP_DIR")
    if env_app:
        return os.path.abspath(os.path.join(env_app, "python", "src", "main", "python"))

    tests_dir = os.path.dirname(os.path.abspath(__file__))
    repo_root = os.path.abspath(os.path.join(tests_dir, "..", ".."))
    candidates = [
        os.path.abspath(os.path.join(tests_dir, "..", "src", "main", "python")),
        os.path.abspath(os.path.join(repo_root, "..", "SocialDLApp", "python", "src", "main", "python")),
        os.path.abspath(os.path.join(repo_root, "..", "SocialDL", "python", "src", "main", "python")),
    ]
    for candidate in candidates:
        if os.path.isdir(candidate):
            return candidate
    return candidates[0]


PYTHON_SRC_DIR = _resolve_python_src_dir()
if not os.path.isdir(PYTHON_SRC_DIR):
    raise RuntimeError(
        f"Could not locate SocialDL Python sources at '{PYTHON_SRC_DIR}'. "
        "Set SOCIALDL_PYTHON_SRC=/path/to/SocialDL/python/src/main/python "
        "or SOCIALDL_APP_DIR=/path/to/SocialDL."
    )
if PYTHON_SRC_DIR not in sys.path:
    sys.path.insert(0, PYTHON_SRC_DIR)

_MISSING = object()


@contextlib.contextmanager
def sandboxed_modules(stub_modules, reload_names):
    """Installs stub modules and re-imports ``reload_names`` inside the sandbox."""
    saved_stubs = {name: sys.modules.get(name, _MISSING) for name in stub_modules}
    saved_targets = {}
    saved_attrs = {}

    for name in reload_names:
        saved_targets[name] = sys.modules.get(name, _MISSING)
        sys.modules.pop(name, None)
        parent_name, _, child = name.rpartition(".")
        parent = sys.modules.get(parent_name) if parent_name else None
        if parent is not None and hasattr(parent, child):
            saved_attrs[name] = getattr(parent, child)
            delattr(parent, child)
        else:
            saved_attrs[name] = _MISSING

    sys.modules.update(stub_modules)

    try:
        yield
    finally:
        for name, module in saved_targets.items():
            if module is _MISSING:
                sys.modules.pop(name, None)
            else:
                sys.modules[name] = module
        for name, attr in saved_attrs.items():
            parent_name, _, child = name.rpartition(".")
            parent = sys.modules.get(parent_name) if parent_name else None
            if parent is None:
                continue
            restored = sys.modules.get(name)
            if attr is not _MISSING:
                setattr(parent, child, attr)
            elif restored is not None:
                setattr(parent, child, restored)
            elif hasattr(parent, child):
                delattr(parent, child)
        for name, module in saved_stubs.items():
            if module is _MISSING:
                sys.modules.pop(name, None)
            else:
                sys.modules[name] = module


class FakeGalleryConfig:
    """Records every global-config mutation gallery-dl's ``config`` receives."""

    def __init__(self):
        self.events = []
        self.values = {}

    def clear(self):
        self.events.append(("clear",))
        self.values.clear()

    def set(self, path, key, value):
        path = tuple(path)
        self.events.append(("set", path, key, value))
        self.values[(path, key)] = value

    def setg(self, key, value):
        self.set(("extractor",), key, value)

    def get(self, path, key, default=None):
        return self.values.get((tuple(path), key), default)


class FakeGalleryFinder:
    """Callable stand-in for ``gallery_dl.extractor.find``."""

    def __init__(self, no_extractor_error):
        self._no_extractor_error = no_extractor_error
        self.calls = []
        self.impl = None

    def __call__(self, url):
        self.calls.append(url)
        if self.impl is not None:
            return self.impl(url)
        raise self._no_extractor_error(url)


class GalleryMessages:
    Directory = 0
    Url = 1


def build_gallery_stubs():
    """Minimal ``gallery_dl`` package shaped like the bridge's imports."""
    config_module = FakeGalleryConfig()

    class NoExtractorError(Exception):
        pass

    class AuthenticationError(Exception):
        pass

    class AuthorizationError(Exception):
        pass

    class NotFoundError(Exception):
        pass

    class HttpError(Exception):
        def __init__(self, message="", status=None):
            super().__init__(message)
            self.status = status

    exception_module = types.ModuleType("gallery_dl.exception")
    exception_module.NoExtractorError = NoExtractorError
    exception_module.AuthenticationError = AuthenticationError
    exception_module.AuthorizationError = AuthorizationError
    exception_module.NotFoundError = NotFoundError
    exception_module.HttpError = HttpError

    message_module = types.ModuleType("gallery_dl.extractor.message")
    message_module.Message = GalleryMessages

    finder = FakeGalleryFinder(NoExtractorError)
    extractor_module = types.ModuleType("gallery_dl.extractor")
    extractor_module.__path__ = []
    extractor_module.find = finder
    extractor_module.message = message_module

    gallery_module = types.ModuleType("gallery_dl")
    gallery_module.__path__ = []
    gallery_module.config = config_module
    gallery_module.exception = exception_module
    gallery_module.extractor = extractor_module

    return {
        "modules": {
            "gallery_dl": gallery_module,
            "gallery_dl.exception": exception_module,
            "gallery_dl.extractor": extractor_module,
            "gallery_dl.extractor.message": message_module,
        },
        "config": config_module,
        "finder": finder,
        "NoExtractorError": NoExtractorError,
        "AuthenticationError": AuthenticationError,
        "AuthorizationError": AuthorizationError,
        "NotFoundError": NotFoundError,
        "HttpError": HttpError,
    }


class FakeYoutubeDL:
    """Stand-in for ``yt_dlp.YoutubeDL`` that records options and skips the network."""

    instances = []
    info_factory = staticmethod(lambda url: {})
    entered = 0
    exited = 0

    def __init__(self, opts):
        self.opts = opts
        self.extract_calls = []
        type(self).instances.append(self)

    def __enter__(self):
        type(self).entered += 1
        return self

    def __exit__(self, *exc_info):
        type(self).exited += 1
        return False

    def extract_info(self, url, download=False):
        self.extract_calls.append((url, download))
        logger = self.opts.get("logger")
        if logger is not None:
            logger.debug("[youtube] fake extraction log line")
        return type(self).info_factory(url)

    def get_info_extractor(self, name):
        return object()


def build_ytdlp_stubs():
    class DownloadError(Exception):
        pass

    utils_module = types.ModuleType("yt_dlp.utils")
    utils_module.DownloadError = DownloadError

    class YoutubeDL(FakeYoutubeDL):
        instances = []
        info_factory = staticmethod(lambda url: {})
        entered = 0
        exited = 0

    ytdlp_module = types.ModuleType("yt_dlp")
    ytdlp_module.__path__ = []
    ytdlp_module.utils = utils_module
    ytdlp_module.YoutubeDL = YoutubeDL

    return {
        "modules": {
            "yt_dlp": ytdlp_module,
            "yt_dlp.utils": utils_module,
        },
        "YoutubeDL": YoutubeDL,
        "DownloadError": DownloadError,
    }


def build_instaloader_stubs():
    class FakeInstaloader:
        instances = []

        def __init__(self, **kwargs):
            self.kwargs = kwargs
            self.context = object()
            type(self).instances.append(self)

    class PrivateProfileNotFollowedException(Exception):
        pass

    class LoginRequiredException(Exception):
        pass

    class ProfileNotExistsException(Exception):
        pass

    class TooManyRequestsException(Exception):
        pass

    class Post:
        @staticmethod
        def from_shortcode(context, shortcode):
            raise LoginRequiredException("login required")

    module = types.ModuleType("instaloader")
    module.Instaloader = FakeInstaloader
    module.Post = Post
    module.PrivateProfileNotFollowedException = PrivateProfileNotFollowedException
    module.LoginRequiredException = LoginRequiredException
    module.ProfileNotExistsException = ProfileNotExistsException
    module.TooManyRequestsException = TooManyRequestsException

    return {
        "modules": {"instaloader": module},
        "Instaloader": FakeInstaloader,
        "Post": Post,
        "PrivateProfileNotFollowedException": PrivateProfileNotFollowedException,
        "LoginRequiredException": LoginRequiredException,
        "ProfileNotExistsException": ProfileNotExistsException,
        "TooManyRequestsException": TooManyRequestsException,
    }


def build_requests_stub():
    """Minimal ``requests`` stub so twitter_bridge tests run without third-party deps."""
    class RequestException(Exception):
        pass

    module = types.ModuleType("requests")
    module.RequestException = RequestException

    def _unexpected_get(*args, **kwargs):
        raise AssertionError(f"Unexpected network call: requests.get({args}, {kwargs})")

    module.get = _unexpected_get
    return {
        "modules": {"requests": module},
        "module": module,
        "RequestException": RequestException,
    }
