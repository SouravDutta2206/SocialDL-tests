package com.socialdl.src.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class HelperPackagesTest {

    private val helper = HelperPackage(
        packageName = "com.socialdl.src.helper.ffmpeg",
        versionName = "7.1.1",
        versionCode = 7_010_001L,
        nativeLibraryDir = File("unused"),
        signers = setOf(SIGNER_A),
    )

    @Test
    fun helperPackageNamesMatchTheHelperApkContract() {
        assertEquals("com.socialdl.src.helper.ffmpeg", NativeComponents.FFMPEG.helperPackage)
        assertEquals("com.socialdl.src.helper.node", NativeComponents.NODE.helperPackage)
    }

    @Test
    fun pinnedSignerIsAccepted() {
        assertNull(HelperPackageVerifier.rejectionReason(helper, SIGNER_A, debugBuild = false))
    }

    @Test
    fun unpinnedSignerIsRejected() {
        assertEquals(
            "helper signer is not pinned",
            HelperPackageVerifier.rejectionReason(helper, SIGNER_B, debugBuild = false),
        )
    }

    @Test
    fun pinsIgnoreCaseAndWhitespace() {
        assertNull(HelperPackageVerifier.rejectionReason(helper, " ${SIGNER_A.uppercase()} , ", debugBuild = false))
    }

    @Test
    fun anyListedPinAcceptsTheHelper() {
        assertNull(HelperPackageVerifier.rejectionReason(helper, "$SIGNER_B,$SIGNER_A", debugBuild = false))
    }

    @Test
    fun multiSignedApkRequiresEverySignerToBePinned() {
        val multiSigned = helper.copy(signers = setOf(SIGNER_A, SIGNER_B))

        assertNull(
            "all signers pinned",
            HelperPackageVerifier.rejectionReason(multiSigned, "$SIGNER_A,$SIGNER_B", debugBuild = false),
        )
        assertEquals(
            "one unpinned signer must reject the whole APK",
            "helper signer is not pinned",
            HelperPackageVerifier.rejectionReason(multiSigned, SIGNER_A, debugBuild = false),
        )
    }

    @Test
    fun anApkWithNoReportedSignersIsRejected() {
        val unsigned = helper.copy(signers = emptySet())

        assertEquals(
            "empty signers",
            "helper signer is not pinned",
            HelperPackageVerifier.rejectionReason(unsigned, SIGNER_A, debugBuild = false),
        )
    }

    @Test
    fun unpinnedDebugBuildAcceptsAnySigner() {
        assertNull(HelperPackageVerifier.rejectionReason(helper, "", debugBuild = true))
    }

    @Test
    fun unpinnedReleaseBuildRejectsEverySigner() {
        assertEquals(
            "no helper signer pin configured",
            HelperPackageVerifier.rejectionReason(helper, "", debugBuild = false),
        )
    }

    private companion object {
        const val SIGNER_A = "aa11"
        const val SIGNER_B = "bb22"
    }
}
