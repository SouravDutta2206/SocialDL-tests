package com.socialdl.src.core.python.updater

import com.socialdl.src.core.model.LibraryChannel
import com.socialdl.src.core.model.LibrarySourceConfig
import com.socialdl.src.core.model.LibraryUpdateOutcome
import com.socialdl.src.core.model.Platform
import com.socialdl.src.core.model.PythonLibraryId
import com.socialdl.src.core.python.PythonEngine
import com.socialdl.src.core.settings.AUTO_UPDATE_LAUNCH_COOLDOWN_MS
import com.socialdl.src.core.settings.AppSettings
import com.socialdl.src.core.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PythonLibraryUpdaterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder().build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ── VersionComparator ────────────────────────────────────────────────────

    @Test
    fun `version comparator handles calver semver and prereleases`() {
        assertTrue(VersionComparator.isNewer("2026.12.04.051144", "2026.11.23"))
        assertTrue(VersionComparator.isNewer("v1.32.22", "1.32.21"))
        assertTrue(VersionComparator.isNewer("4.16", "4.16rc1"))
        assertTrue(VersionComparator.isNewer("4.16rc1", "4.16b1"))
        assertTrue(VersionComparator.isNewer("1.2.0", "1.2.0-beta1"))
        assertEquals(0, VersionComparator.compare("v0.8.0", "0.8.0"))
        assertFalse(VersionComparator.isNewer("2026.11.23", "2026.11.23"))
    }

    // ── CustomRepoParser ─────────────────────────────────────────────────────

    @Test
    fun `custom repo parser accepts github codeberg and shorthand`() {
        val gh = CustomRepoParser.parse("https://github.com/alice/my-yt-dlp/tree/fix-2026").getOrThrow()
        assertEquals(GitForge.GITHUB, gh.repo.forge)
        assertEquals("alice/my-yt-dlp", gh.repo.slug)
        assertEquals("fix-2026", gh.ref)

        val cb = CustomRepoParser.parse("https://codeberg.org/bob/gallery-dl/src/branch/dev").getOrThrow()
        assertEquals(GitForge.CODEBERG, cb.repo.forge)
        assertEquals("bob/gallery-dl", cb.repo.slug)
        assertEquals("dev", cb.ref)

        val short = CustomRepoParser.parse("bob/gallery-dl", defaultForge = GitForge.CODEBERG).getOrThrow()
        assertEquals(GitForge.CODEBERG, short.repo.forge)
    }

    @Test
    fun `custom repo parser rejects http unsupported hosts and traversal`() {
        assertTrue(CustomRepoParser.parse("http://github.com/a/b").isFailure)
        assertTrue(CustomRepoParser.parse("https://evil.example/a/b").isFailure)
        assertTrue(CustomRepoParser.parse("https://github.com/a/b", explicitRef = "../main").isFailure)
        assertTrue(CustomRepoParser.parse("").isFailure)
    }

    // ── ForgeReleaseResolver ─────────────────────────────────────────────────

    @Test
    fun `yt-dlp resolver honors redirect checksums and python 3_11 lock`() {
        val base = server.url("").toString().trimEnd('/')
        val fakeHash = "a".repeat(64)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/yt-dlp/yt-dlp/releases/latest" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "$base/yt-dlp/yt-dlp/releases/tag/2027.11.01")
                "/yt-dlp/yt-dlp/releases/download/2027.11.01/_update_spec" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("lockV2 yt-dlp/yt-dlp 2027.10.15 zip Python 3\\.11\n")
                "/yt-dlp/yt-dlp/releases/download/2027.10.15/SHA2-256SUMS" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("$fakeHash  yt-dlp\n")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val resolver = ForgeReleaseResolver(httpClient = client, baseUrlOverride = base)

        val artifact = resolver.resolveOfficial(PythonLibraryId.YT_DLP, LibraryChannel.STABLE, pythonVersion = "3.11").getOrThrow()
        assertEquals("2027.10.15", artifact.version)
        assertEquals("2027.10.15", artifact.pythonLockCapTag)
        assertEquals(fakeHash, artifact.expectedSha256)
        assertEquals(ArtifactKind.YTDLP_ZIPAPP, artifact.artifactKind)
    }

    @Test
    fun `gallery-dl official stable resolves codeberg wheel and SHA256SUMS`() {
        val base = server.url("").toString().trimEnd('/')
        val wheelHash = "b".repeat(64)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/mikf/gallery-dl/releases/latest" -> MockResponse()
                    .setResponseCode(303)
                    .setHeader("Location", "/mikf/gallery-dl/releases/tag/v1.32.22")
                "/mikf/gallery-dl/releases/download/v1.32.22/gallery_dl-1.32.22-py3-none-any.whl" ->
                    MockResponse().setResponseCode(200)
                "/mikf/gallery-dl/releases/download/v1.32.22/SHA256SUMS" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("$wheelHash  gallery_dl-1.32.22-py3-none-any.whl\n")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val resolver = ForgeReleaseResolver(httpClient = client, baseUrlOverride = base)

        val artifact = resolver.resolveOfficial(PythonLibraryId.GALLERY_DL, LibraryChannel.STABLE).getOrThrow()
        assertEquals("1.32.22", artifact.version)
        assertEquals(ArtifactKind.WHEEL, artifact.artifactKind)
        assertEquals(wheelHash, artifact.expectedSha256)
    }

    @Test
    fun `custom yt-dlp-ejs repo without whl returns clear error`() {
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/repos/alice/ejs-fork/releases/latest" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"tag_name":"0.9.0","assets":[{"name":"source-only.tar.gz","browser_download_url":"$base/x"}]}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val resolver = ForgeReleaseResolver(client, baseUrlOverride = base)
        val parsed = CustomRepoParser.parse("https://github.com/alice/ejs-fork").getOrThrow()
        val result = resolver.resolveCustom(PythonLibraryId.YT_DLP_EJS, parsed)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains(".whl", ignoreCase = true))
    }

    @Test
    fun `app update resolver picks latest stable release and matching abi apk`() {
        val base = server.url("").toString().trimEnd('/')
        val apkHash = "c".repeat(64)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/repos/SouravDutta2206/SocialDL/releases/latest" -> MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "tag_name": "v1.2.0",
                          "prerelease": false,
                          "html_url": "$base/stable",
                          "assets": [
                            {"name":"SocialDL-1.2.0-x86_64.apk","browser_download_url":"$base/x86_64.apk","size":2048},
                            {"name":"SocialDL-1.2.0-x86.apk","browser_download_url":"$base/x86.apk","size":2048},
                            {"name":"SocialDL-1.2.0-arm64-v8a.apk","browser_download_url":"$base/stable.apk","size":2048},
                            {"name":"SHA256SUMS.txt","browser_download_url":"$base/sums.txt","size":100}
                          ]
                        }
                        """.trimIndent()
                    )
                "/sums.txt" -> MockResponse().setResponseCode(200).setBody("$apkHash  SocialDL-1.2.0-arm64-v8a.apk\n")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val resolver = ForgeReleaseResolver(client, baseUrlOverride = base)
        val stable = resolver.resolveAppUpdate("1.1.0", "arm64-v8a").getOrThrow()
        assertNotNull(stable)
        assertEquals("1.2.0", stable!!.version)
        assertEquals(apkHash, stable.expectedSha256)

        val x86 = resolver.resolveAppUpdate("1.1.0", "x86").getOrThrow()
        assertEquals("SocialDL-1.2.0-x86.apk", x86?.apkAssetName)

        val upToDate = resolver.resolveAppUpdate("1.2.0", "arm64-v8a").getOrThrow()
        assertNull(upToDate)
    }

    // ── PythonOverlayStore ───────────────────────────────────────────────────

    @Test
    fun `overlay store extracts zipapp with shebang preamble and rejects zip slip`() {
        val store = PythonOverlayStore(tempFolder.newFolder("overrides")) { "2026.11.23" }

        // Zipapp with shebang preamble
        val zipappFile = File(tempFolder.root, "yt-dlp")
        zipappFile.writeBytes(
            "#!/usr/bin/env python3\n".toByteArray() + buildZipBytes(
                mapOf(
                    "__main__.py" to "print('cli')",
                    "yt_dlp/__init__.py" to "",
                    "yt_dlp/version.py" to "__version__ = '2026.12.04'\n",
                )
            )
        )
        val expectedSha = UpdateUtils.sha256Hex(zipappFile)
        val staged = store.stageArchive(
            library = PythonLibraryId.YT_DLP,
            archiveFile = zipappFile,
            artifactKind = ArtifactKind.YTDLP_ZIPAPP,
            versionKey = "2026.12.04",
            expectedSha256 = expectedSha,
        )
        assertTrue(File(staged, "yt_dlp/version.py").isFile)
        assertFalse(File(staged, "__main__.py").exists())

        // Zip-Slip rejection
        val evilZip = File(tempFolder.root, "evil.zip")
        evilZip.writeBytes(
            buildZipBytes(
                mapOf(
                    "yt_dlp/__init__.py" to "",
                    "yt_dlp/../../escape.py" to "bad",
                )
            )
        )
        val failed = runCatching {
            store.stageArchive(PythonLibraryId.YT_DLP, evilZip, ArtifactKind.YTDLP_ZIPAPP, "bad")
        }.isFailure
        assertTrue(failed)
    }

    @Test
    fun `overlay store enforces APK upgrade floor for release channels but preserves custom forks`() {
        val overridesDir = tempFolder.newFolder("overrides_floor")
        var bundled = "1.32.21"
        val store = PythonOverlayStore(overridesDir) { bundled }

        val whl = File(tempFolder.root, "gdl.whl")
        whl.writeBytes(
            buildZipBytes(
                mapOf(
                    "gallery_dl/__init__.py" to "",
                    "gallery_dl/version.py" to "__version__ = '1.32.22'\n",
                    "gallery_dl-1.32.22.dist-info/METADATA" to "Name: gallery-dl\nVersion: 1.32.22\n",
                )
            )
        )
        val dir = store.stageArchive(PythonLibraryId.GALLERY_DL, whl, ArtifactKind.WHEEL, "1.32.22")
        store.commitActive(
            PythonLibraryId.GALLERY_DL,
            ActiveOverlayMetadata(
                libraryId = PythonLibraryId.GALLERY_DL.id,
                version = "1.32.22",
                channel = LibraryChannel.STABLE,
                dirName = dir.name,
                repoSlug = "mikf/gallery-dl",
            )
        )
        assertNotNull(store.pruneIfSupersededByBundled(PythonLibraryId.GALLERY_DL))

        // Simulate APK upgrade bundling 1.32.22 -> stale release override must be pruned
        bundled = "1.32.22"
        assertNull(store.pruneIfSupersededByBundled(PythonLibraryId.GALLERY_DL))

        // Custom fork stays active even when bundled matches
        val customDir = store.stageArchive(PythonLibraryId.GALLERY_DL, whl, ArtifactKind.WHEEL, "fork")
        store.commitActive(
            PythonLibraryId.GALLERY_DL,
            ActiveOverlayMetadata(
                libraryId = PythonLibraryId.GALLERY_DL.id,
                version = "main@deadbeef",
                channel = LibraryChannel.CUSTOM,
                dirName = customDir.name,
                repoSlug = "alice/gallery-dl",
                commitSha = "deadbeef",
            )
        )
        assertNotNull(store.pruneIfSupersededByBundled(PythonLibraryId.GALLERY_DL))
    }

    // ── PythonLibraryUpdateManager (Cooldown + Idle + Rollback) ──────────────

    @Test
    fun `launch auto update respects 12h cooldown and idle downloads guard`() = runTest {
        val base = server.url("").toString().trimEnd('/')
        val archiveBytes = buildZipBytes(
            mapOf(
                "instaloader-v4.17.0/instaloader/__init__.py" to "__version__ = '4.17.0'\n",
            )
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/instaloader/instaloader/releases/latest" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "$base/instaloader/instaloader/releases/tag/v4.17.0")
                "/instaloader/instaloader/archive/refs/tags/v4.17.0.zip" -> MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(archiveBytes))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val initialSources = PythonLibraryId.entries.associateWith { lib ->
            LibrarySourceConfig(
                channel = lib.defaultChannel,
                autoUpdateEnabled = (lib == PythonLibraryId.INSTALOADER),
            )
        }
        val settings = FakeSettingsRepo(
            AppSettings(
                lastLibraryAutoUpdateCheckAt = 1_000_000L,
                librarySources = initialSources,
            )
        )
        var now = 1_000_000L + (AUTO_UPDATE_LAUNCH_COOLDOWN_MS / 2)
        var downloadsActive = false

        val fakeEngine = FakeReloadPythonEngine(responseJson = """{"ok":true,"version":"4.17.0"}""")
        val manager = PythonLibraryUpdateManager(
            cacheRoot = tempFolder.newFolder("cache"),
            httpClient = client,
            settingsRepository = settings,
            resolver = ForgeReleaseResolver(client, baseUrlOverride = base),
            overlayStore = PythonOverlayStore(tempFolder.newFolder("ov")) { "4.16.1" },
            pythonEngine = fakeEngine,
            activeDownloadsGuard = ActiveDownloadsGuard { downloadsActive },
            clock = { now },
        )

        // Within 12h cooldown -> skipped
        assertTrue(manager.runAutoUpdates(enforceCooldown = true).isEmpty())

        // Past 12h cooldown, but downloads active -> skipped
        now = 1_000_000L + AUTO_UPDATE_LAUNCH_COOLDOWN_MS + 1_000L
        downloadsActive = true
        assertTrue(manager.runAutoUpdates(enforceCooldown = true).isEmpty())

        // Past cooldown and idle -> updates & hot-reloads Instaloader
        downloadsActive = false
        val outcomes = manager.runAutoUpdates(enforceCooldown = true)
        assertEquals(1, outcomes.size)
        assertTrue(outcomes.first() is LibraryUpdateOutcome.Updated)
        assertEquals("4.17.0", (outcomes.first() as LibraryUpdateOutcome.Updated).toVersion)
        assertEquals(1, fakeEngine.exclusiveCalls)
    }

    @Test
    fun `failed hot reload rolls back and quarantines broken version`() = runTest {
        val base = server.url("").toString().trimEnd('/')
        val archiveBytes = buildZipBytes(
            mapOf(
                "instaloader-v4.99.0/instaloader/__init__.py" to "raise RuntimeError('boom')\n",
            )
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/instaloader/instaloader/releases/latest" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "$base/instaloader/instaloader/releases/tag/v4.99.0")
                "/instaloader/instaloader/archive/refs/tags/v4.99.0.zip" -> MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(archiveBytes))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val store = PythonOverlayStore(tempFolder.newFolder("ov_rb")) { "4.16.1" }
        val settings = FakeSettingsRepo(AppSettings())
        val fakeEngine = FakeReloadPythonEngine(responseJson = """{"ok":false,"error":"RuntimeError: boom"}""")
        val manager = PythonLibraryUpdateManager(
            cacheRoot = tempFolder.newFolder("cache_rb"),
            httpClient = client,
            settingsRepository = settings,
            resolver = ForgeReleaseResolver(client, baseUrlOverride = base),
            overlayStore = store,
            pythonEngine = fakeEngine,
            activeDownloadsGuard = ActiveDownloadsGuard { false },
            clock = { 5_000L },
        )

        val outcome = manager.updateLibrary(PythonLibraryId.INSTALOADER, respectQuarantine = true)
        assertTrue(outcome is LibraryUpdateOutcome.Failed)
        assertNull(store.readActive(PythonLibraryId.INSTALOADER))

        // Subsequent auto-update with respectQuarantine=true skips the broken build
        val second = manager.updateLibrary(PythonLibraryId.INSTALOADER, respectQuarantine = true)
        assertTrue(second is LibraryUpdateOutcome.NoChange)
        assertTrue((second as LibraryUpdateOutcome.NoChange).message.contains("Skipped", ignoreCase = true))
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun buildZipBytes(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private class FakeReloadPythonEngine(
        private val responseJson: String,
    ) : PythonEngine(Dispatchers.Unconfined) {
        var exclusiveCalls = 0
        override suspend fun runExclusive(
            module: String,
            function: String,
            vararg args: Any?,
            timeoutMs: Long,
        ): String {
            exclusiveCalls++
            return responseJson
        }
    }

    private class FakeSettingsRepo(initial: AppSettings) : SettingsRepository {
        private val state = MutableStateFlow(initial)
        override val appSettings: Flow<AppSettings> = state
        override val startupPermissionsRequested: Flow<Boolean> = MutableStateFlow(false)
        override suspend fun setMaxConcurrentDownloads(max: Int) {}
        override suspend fun setWifiOnlyDownloads(wifiOnly: Boolean) {}
        override suspend fun setForceH264Transcode(force: Boolean) {}
        override suspend fun setStartupPermissionsRequested(requested: Boolean) {}
        override suspend fun setAudioFolderUri(uri: String?) {}
        override suspend fun setVideoFolderUri(uri: String?) {}
        override suspend fun setImageFolderUri(uri: String?) {}
        override suspend fun setCheckAvailableStorage(enabled: Boolean) {}
        override suspend fun setTrimFilenames(enabled: Boolean) {}
        override suspend fun setMaxConcurrentFragments(max: Int) {}
        override suspend fun setSaveQuickSharedMedia(enabled: Boolean) {}
        override suspend fun setUseCookies(enabled: Boolean) {}
        override suspend fun setPlatformCookieEnabled(platform: Platform, enabled: Boolean) {}
        override suspend fun setLastLibraryAutoUpdateCheckAt(timestampMs: Long) {
            state.update { it.copy(lastLibraryAutoUpdateCheckAt = timestampMs) }
        }
        override suspend fun updateLibrarySource(
            library: PythonLibraryId,
            transform: (LibrarySourceConfig) -> LibrarySourceConfig,
        ) {
            state.update { current ->
                val updated = transform(current.sourceConfigFor(library))
                current.copy(librarySources = current.librarySources + (library to updated))
            }
        }
    }
}
