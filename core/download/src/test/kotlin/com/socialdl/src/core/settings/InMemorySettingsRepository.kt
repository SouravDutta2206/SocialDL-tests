package com.socialdl.src.core.settings

import com.socialdl.src.core.model.Platform
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * In-memory [SettingsRepository] backed by [MutableStateFlow], suitable for tests and fakes.
 */
open class InMemorySettingsRepository(
    initial: AppSettings = AppSettings(),
    startupPermissionsRequested: Boolean = true,
) : SettingsRepository {

    protected val state = MutableStateFlow(initial)
    private val startupPromptState = MutableStateFlow(startupPermissionsRequested)

    override val appSettings: Flow<AppSettings> = state

    override val startupPermissionsRequested: Flow<Boolean> = startupPromptState

    override suspend fun setMaxConcurrentDownloads(max: Int) {
        state.update { it.copy(maxConcurrentDownloads = clampConcurrentDownloads(max)) }
    }

    override suspend fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        state.update { it.copy(wifiOnlyDownloads = wifiOnly) }
    }

    override suspend fun setForceH264Transcode(force: Boolean) {
        state.update { it.copy(forceH264Transcode = force) }
    }

    override suspend fun setStartupPermissionsRequested(requested: Boolean) {
        startupPromptState.value = requested
    }

    override suspend fun setAudioFolderUri(uri: String?) {
        val normalized = normalizeFolderUri(uri)
        state.update { it.copy(audioFolderUri = normalized) }
    }

    override suspend fun setVideoFolderUri(uri: String?) {
        val normalized = normalizeFolderUri(uri)
        state.update { it.copy(videoFolderUri = normalized) }
    }

    override suspend fun setImageFolderUri(uri: String?) {
        val normalized = normalizeFolderUri(uri)
        state.update { it.copy(imageFolderUri = normalized) }
    }

    override suspend fun setCheckAvailableStorage(enabled: Boolean) {
        state.update { it.copy(checkAvailableStorage = enabled) }
    }

    override suspend fun setTrimFilenames(enabled: Boolean) {
        state.update { it.copy(trimFilenames = enabled) }
    }

    override suspend fun setMaxConcurrentFragments(max: Int) {
        state.update { it.copy(maxConcurrentFragments = clampConcurrentFragments(max)) }
    }

    override suspend fun setSaveQuickSharedMedia(enabled: Boolean) {
        state.update { it.copy(saveQuickSharedMedia = enabled) }
    }

    override suspend fun setUseCookies(enabled: Boolean) {
        state.update { it.copy(useCookies = enabled) }
    }

    override suspend fun setPlatformCookieEnabled(platform: Platform, enabled: Boolean) {
        if (platform == Platform.UNKNOWN) return
        state.update { current ->
            val updated = if (enabled) {
                current.disabledCookiePlatforms - platform
            } else {
                current.disabledCookiePlatforms + platform
            }
            current.copy(disabledCookiePlatforms = updated)
        }
    }

    private fun normalizeFolderUri(uri: String?): String? =
        uri?.trim()?.takeIf { it.isNotEmpty() }
}
