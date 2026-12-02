/*
 * Copyright (C) 2026 The ExpressiveOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.omnirom.omnistyle

import android.app.WallpaperManager
import android.content.Context
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface WallpaperSelectionTarget {
    data class Local(val item: LocalWallpaperItem) : WallpaperSelectionTarget
    data class Remote(val item: RemoteMediaItem) : WallpaperSelectionTarget
}

internal sealed interface OmniStyleOpEvent {
    data object WallpaperApplied : OmniStyleOpEvent
    data object WallpaperApplyFailed : OmniStyleOpEvent
    data object WallpaperSaved : OmniStyleOpEvent
    data object WallpaperSaveFailed : OmniStyleOpEvent
    data class RemoteHeaderApplied(val fileName: String) : OmniStyleOpEvent
    data object RemoteHeaderApplyFailed : OmniStyleOpEvent
    data object RemoteHeaderSaved : OmniStyleOpEvent
    data object RemoteHeaderSaveFailed : OmniStyleOpEvent
}

/**
 * Application-scoped coordinator for wallpaper and header download/apply/save operations so
 * long-running network and WallpaperManager IPC work survives Activity configuration changes
 * (rotation, font scale, theme toggles) without aborting mid-flight.
 */
internal object OmniStyleOperations {
    private const val TAG = "OmniStyleOps"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _applyingWallKey = MutableStateFlow<String?>(null)
    val applyingWallKey: StateFlow<String?> = _applyingWallKey.asStateFlow()

    private val _savingWallKey = MutableStateFlow<String?>(null)
    val savingWallKey: StateFlow<String?> = _savingWallKey.asStateFlow()

    private val _busyHeaderFileName = MutableStateFlow<String?>(null)
    val busyHeaderFileName: StateFlow<String?> = _busyHeaderFileName.asStateFlow()

    private val _events = MutableSharedFlow<OmniStyleOpEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<OmniStyleOpEvent> = _events.asSharedFlow()

    fun applyWallpaper(context: Context, target: WallpaperSelectionTarget, flags: Int) {
        if (_applyingWallKey.value != null) return
        val appContext = context.applicationContext
        val key = when (target) {
            is WallpaperSelectionTarget.Local -> target.item.imageName
            is WallpaperSelectionTarget.Remote -> target.item.fileName
        }
        _applyingWallKey.value = key
        scope.launch {
            val success = withContext(Dispatchers.IO) {
                HeaderRepository.runCatchingCancellable {
                    val wpm = WallpaperManager.getInstance(appContext)
                    when (target) {
                        is WallpaperSelectionTarget.Local -> {
                            wpm.setResource(target.item.resId, flags)
                        }

                        is WallpaperSelectionTarget.Remote -> {
                            val cached = HeaderRepository.downloadToCacheFile(
                                context = appContext,
                                url = target.item.fullUrl,
                                prefix = "wall_",
                            ) ?: error("Failed downloading remote wallpaper")
                            try {
                                cached.inputStream().buffered().use { stream ->
                                    wpm.setStream(stream, null, true, flags)
                                }
                            } finally {
                                runCatching { cached.delete() }
                            }
                        }
                    }
                    true
                }.onFailure { e ->
                    Log.w(TAG, "Failed applying wallpaper $key", e)
                }.getOrDefault(false)
            }
            _applyingWallKey.value = null
            _events.tryEmit(
                if (success) OmniStyleOpEvent.WallpaperApplied else OmniStyleOpEvent.WallpaperApplyFailed
            )
        }
    }

    fun saveWallpaper(context: Context, target: WallpaperSelectionTarget) {
        if (_savingWallKey.value != null) return
        val appContext = context.applicationContext
        val key = when (target) {
            is WallpaperSelectionTarget.Local -> target.item.imageName
            is WallpaperSelectionTarget.Remote -> target.item.fileName
        }
        _savingWallKey.value = key
        scope.launch {
            val saved = when (target) {
                is WallpaperSelectionTarget.Local -> HeaderRepository.savePackageDrawableToPictures(
                    context = appContext,
                    packageName = target.item.packageName,
                    resId = target.item.resId,
                    imageName = target.item.imageName,
                )

                is WallpaperSelectionTarget.Remote -> HeaderRepository.downloadToPictures(
                    context = appContext,
                    url = target.item.fullUrl,
                    fileName = target.item.fileName,
                )
            }
            _savingWallKey.value = null
            _events.tryEmit(
                if (saved != null) OmniStyleOpEvent.WallpaperSaved else OmniStyleOpEvent.WallpaperSaveFailed
            )
        }
    }

    fun applyRemoteHeader(context: Context, item: RemoteMediaItem) {
        if (_busyHeaderFileName.value != null) return
        val appContext = context.applicationContext
        _busyHeaderFileName.value = item.fileName
        scope.launch {
            val contentUri = HeaderRepository.downloadToDurableHeaderUri(
                context = appContext,
                url = item.fullUrl,
                fileName = item.fileName,
            )
            _busyHeaderFileName.value = null
            if (contentUri != null) {
                val uriString = contentUri.toString()
                val written = try {
                    HeaderRepository.saveAppliedRemoteHeader(appContext, item.fileName, uriString)
                    Settings.System.putString(
                        appContext.contentResolver,
                        Settings.System.STATUS_BAR_CUSTOM_HEADER_PROVIDER,
                        "file",
                    )
                    Settings.System.putString(
                        appContext.contentResolver,
                        Settings.System.STATUS_BAR_FILE_HEADER_IMAGE,
                        uriString,
                    )
                    true
                } catch (e: SecurityException) {
                    Log.w(TAG, "Unable to write Settings.System for remote header", e)
                    false
                }
                _events.tryEmit(
                    if (written) {
                        OmniStyleOpEvent.RemoteHeaderApplied(item.fileName)
                    } else {
                        OmniStyleOpEvent.RemoteHeaderApplyFailed
                    }
                )
            } else {
                _events.tryEmit(OmniStyleOpEvent.RemoteHeaderApplyFailed)
            }
        }
    }

    fun saveRemoteHeader(context: Context, item: RemoteMediaItem) {
        val appContext = context.applicationContext
        scope.launch {
            val savedUri = HeaderRepository.downloadToPictures(
                context = appContext,
                url = item.fullUrl,
                fileName = item.fileName,
            )
            _events.tryEmit(
                if (savedUri != null) {
                    OmniStyleOpEvent.RemoteHeaderSaved
                } else {
                    OmniStyleOpEvent.RemoteHeaderSaveFailed
                }
            )
        }
    }
}
