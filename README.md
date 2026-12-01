# SocialDL-tests

External test suite for **[SocialDL](https://github.com/SouravDutta2206/SocialDL)**.

Keeping tests in this companion repository keeps the main `SocialDL` repo clean while allowing both GitHub Actions and local builds to attach and run the full Android/Kotlin and Python bridge test suites on demand without copying files into the main working tree.

## Structure

Paths mirror the exact module layout of `SocialDL`:

- `core/*/src/test/` — JVM unit tests for core modules
- `core/download/src/androidTest/` — Android instrumented device tests
- `extraction/*/src/test/` — Extractor & mapper unit tests
- `feature/*/src/test/` — Feature ViewModel & permission unit tests
- `python/tests/` — Dependency-free Python bridge unit tests

## Running Locally

Clone `SocialDL-tests` alongside your `SocialDL` (or `SocialDLApp`) checkout:

```text
Projects/
  SocialDLApp/
  SocialDL-tests/
```

### Android Unit Tests (from `SocialDLApp`)

Pass `-Psocialdl.testsDir` (or set the `SOCIALDL_TESTS_DIR` environment variable):

```sh
# Debug unit tests
./gradlew testDebugUnitTest -Psocialdl.testsDir=../SocialDL-tests

# Release unit tests (same as CI)
./gradlew testReleaseUnitTest -Psocialdl.testsDir=../SocialDL-tests

# Android instrumented tests (requires connected device / emulator)
./gradlew connectedDebugAndroidTest -Psocialdl.testsDir=../SocialDL-tests
```

### Python Bridge Unit Tests

```sh
# From SocialDLApp (Linux/macOS)
SOCIALDL_PYTHON_SRC=python/src/main/python python -m unittest discover -s ../SocialDL-tests/python/tests -v

# From SocialDLApp (PowerShell)
$env:SOCIALDL_PYTHON_SRC = "python/src/main/python"
python -m unittest discover -s ../SocialDL-tests/python/tests -v

# Or directly from SocialDL-tests (auto-detects sibling ../SocialDLApp or ../SocialDL)
python -m unittest discover -s python/tests -v
```

## CI Integration

`SocialDL`'s `.github/workflows/release.yml` automatically checks out `SouravDutta2206/SocialDL-tests` into `.external-tests`, runs the Python unit tests, and executes `./gradlew testReleaseUnitTest -Psocialdl.testsDir=.external-tests --no-daemon` before building release APKs.

## License

MIT — see [LICENSE](LICENSE).
