package com.socialdl.src.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class NativeRuntimeTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun unzipWritesNestedEntries() {
        val zip = zipOf("usr/lib/libz.so.1.3.1" to "library", "usr/lib/libz.so.1" to "libz.so.1.3.1")
        val destination = temp.newFolder("runtime")

        NativeRuntime.unzip(zip, destination)

        assertEquals("library", File(destination, "usr/lib/libz.so.1.3.1").readText())
        assertEquals("libz.so.1.3.1", File(destination, "usr/lib/libz.so.1").readText())
    }

    @Test
    fun unzipRejectsEntriesThatEscapeTheDestination() {
        val zip = zipOf("../escaped.txt" to "nope")
        val root = temp.newFolder("root")

        val failure = runCatching { NativeRuntime.unzip(zip, File(root, "runtime")) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertFalse(File(root, "escaped.txt").exists())
    }

    @Test
    fun unzipAcceptsDotSlashRootDirectoryAndNestedEntries() {
        // Real payloads contain a "./" directory entry for the archive root and
        // nested paths such as "./usr/lib/libz.so.1".
        val zip = zipOf("./" to "", "./usr/lib/libz.so.1" to "library")
        val destination = temp.newFolder("runtime")

        NativeRuntime.unzip(zip, destination)

        assertEquals("library", File(destination, "usr/lib/libz.so.1").readText())
    }

    @Test
    fun unzipRejectsSiblingPrefixEscapes() {
        // A plain startsWith(destination) check would accept "runtime-evil" for a
        // destination called "runtime"; the separator-anchored root must reject it.
        val zip = zipOf("../runtime-evil/escaped.txt" to "nope")
        val root = temp.newFolder("root")
        val destination = File(root, "runtime")

        val failure = runCatching { NativeRuntime.unzip(zip, destination) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertFalse(File(root, "runtime-evil/escaped.txt").exists())
    }

    @Test
    fun anInvalidHelperDoesNotPruneTheWorkingBundledRuntime() {
        val root = temp.newFolder("native_runtime")
        // An already-prepared bundled runtime that must survive the failed helper.
        val bundled = File(root, "ffmpeg/bundled")
        File(bundled, "usr/lib").mkdirs()
        File(bundled, "usr/lib/libz.so.1").writeText("library")
        File(bundled, ".ready").writeText("layout=9")

        val runtime = NativeRuntime.prepare(
            runtimeRoot = root,
            spec = NativeComponents.FFMPEG,
            source = NativeComponentSource(
                kind = NativeSourceKind.HELPER,
                key = "helper-1",
                nativeLibraryDir = temp.newFolder("helper_native"),
                version = "1.0",
            ),
            is64Bit = true,
            // Stand-in for "the helper APK's executable is missing/not ELF".
            readyCheck = { error("helper runtime is unusable") },
        )

        assertNull(runtime)
        assertTrue(
            "an unusable helper must not delete the working bundled runtime",
            File(bundled, ".ready").exists(),
        )
        assertTrue(
            "bundled libraries must be preserved",
            File(bundled, "usr/lib/libz.so.1").exists(),
        )
    }

    @Test
    fun parsesFfmpegVersionBanner() {
        assertEquals(
            "9.1",
            NativeComponents.FFMPEG.parseVersion(
                "ffmpeg version 9.1 Copyright (c) 2000-2026 the FFmpeg developers\nbuilt with clang"
            ),
        )
        assertEquals(
            "n7.1.1-5-g1234abcd",
            NativeComponents.FFMPEG.parseVersion("ffmpeg version n7.1.1-5-g1234abcd Copyright"),
        )
        assertNull(NativeComponents.FFMPEG.parseVersion("unexpected output"))
    }

    @Test
    fun parsesNodeVersionOutput() {
        assertEquals("26.13.1", NativeComponents.NODE.parseVersion("v26.13.1\n"))
        assertEquals("25.3.0", NativeComponents.NODE.parseVersion("25.3.0"))
        assertNull(NativeComponents.NODE.parseVersion("not a version"))
    }

    @Test
    fun prepareProbesAndCachesVersionWhenSourceVersionIsUnknown() {
        val root = temp.newFolder("native_runtime")
        var probeCalls = 0
        val source = NativeComponentSource(
            kind = NativeSourceKind.BUNDLED,
            key = "bundled",
            nativeLibraryDir = temp.newFolder("bundled_native"),
            version = UNKNOWN_NATIVE_VERSION,
        )

        val first = NativeRuntime.prepare(
            runtimeRoot = root,
            spec = NativeComponents.FFMPEG,
            source = source,
            is64Bit = true,
            readyCheck = {},
            versionProbe = {
                probeCalls++
                "9.1"
            },
        )
        val second = NativeRuntime.prepare(
            runtimeRoot = root,
            spec = NativeComponents.FFMPEG,
            source = source,
            is64Bit = true,
            readyCheck = {},
            versionProbe = {
                probeCalls++
                "should-not-run"
            },
        )

        assertEquals("9.1", first?.source?.version)
        assertEquals("9.1", second?.source?.version)
        assertEquals(1, probeCalls)
    }

    @Test
    fun preparePrunesStaleSourceAndUnknownComponentDirectoriesOnSuccess() {
        val root = temp.newFolder("native_runtime")
        val staleSource = File(root, "ffmpeg/helper-old").apply { mkdirs(); File(this, "stale").writeText("x") }
        val unknownComponent = File(root, "obsolete").apply { mkdirs(); File(this, "junk").writeText("y") }
        val source = NativeComponentSource(
            kind = NativeSourceKind.BUNDLED,
            key = "bundled",
            nativeLibraryDir = temp.newFolder("bundled_native"),
            version = "7.1.1",
        )

        val resolved = NativeRuntime.prepare(
            runtimeRoot = root,
            spec = NativeComponents.FFMPEG,
            source = source,
            is64Bit = true,
            readyCheck = {},
        )

        assertTrue(resolved != null)
        assertFalse("stale source dir must be pruned", staleSource.exists())
        assertFalse("unknown component dir must be pruned", unknownComponent.exists())
    }

    @Test
    fun binaryProviderDefaultsGracefullyWhenResolverIsUnavailable() {
        val provider = object : NativeBinaryProvider(NativeComponents.FFMPEG, resolver = null) {}

        assertNull(provider.resolveRuntime())
        assertFalse(provider.isAvailable())
        assertEquals(NativeComponents.FFMPEG.executableName, provider.path())
        assertTrue(provider.environment().isEmpty())
        assertEquals("", provider.librarySearchPath())
    }

    private fun zipOf(vararg entries: Pair<String, String>): File {
        val file = temp.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, text) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }
}
