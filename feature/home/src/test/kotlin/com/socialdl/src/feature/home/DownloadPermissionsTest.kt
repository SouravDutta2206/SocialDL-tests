package com.socialdl.src.feature.home

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4 / finding #4.
 *
 * Permissions are asked once on first launch ([RequestStartupPermissions]); the
 * download path only enforces the storage grant the MediaStore export needs.
 */
class DownloadPermissionsTest {

    // --- first-launch prompt -------------------------------------------------

    @Test
    fun `api 24 first launch asks for storage when it is not granted`() {
        assertEquals(listOf(STORAGE), startupPermissions(sdkInt = 24, isGranted = { false }))
    }

    @Test
    fun `api 28 first launch skips storage when it is already granted`() {
        assertEquals(
            emptyList<String>(),
            startupPermissions(sdkInt = 28) { it == STORAGE },
        )
    }

    @Test
    fun `api 33 first launch asks for notifications when they are not granted`() {
        assertEquals(listOf(NOTIFICATIONS), startupPermissions(sdkInt = 33, isGranted = { false }))
    }

    @Test
    fun `api 33 first launch asks for nothing when notifications are granted`() {
        assertEquals(
            emptyList<String>(),
            startupPermissions(sdkInt = 33) { it == NOTIFICATIONS },
        )
    }

    @Test
    fun `api 36 never asks for storage, only for notifications`() {
        assertEquals(listOf(NOTIFICATIONS), startupPermissions(sdkInt = 36, isGranted = { false }))
    }

    @Test
    fun `api 28 never asks for notifications`() {
        assertEquals(listOf(STORAGE), startupPermissions(sdkInt = 28, isGranted = { false }))
    }

    // --- download-time gate --------------------------------------------------

    @Test
    fun `api 24 with storage granted starts the download`() {
        assertTrue(canStartDownload(storageGranted = true, sdkInt = 24))
    }

    @Test
    fun `api 24 with storage denied blocks the download`() {
        assertFalse(canStartDownload(storageGranted = false, sdkInt = 24))
    }

    @Test
    fun `api 28 with storage denied blocks the download`() {
        assertFalse(canStartDownload(storageGranted = false, sdkInt = 28))
    }

    @Test
    fun `api 29 and above never gates on storage`() {
        assertTrue(canStartDownload(storageGranted = false, sdkInt = 29))
        assertTrue(canStartDownload(storageGranted = false, sdkInt = 35))
    }

    private companion object {
        val STORAGE = Manifest.permission.WRITE_EXTERNAL_STORAGE
        val NOTIFICATIONS = Manifest.permission.POST_NOTIFICATIONS
    }
}
