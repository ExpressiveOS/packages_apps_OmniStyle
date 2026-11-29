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

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.LruCache
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.android.axion.compose.expressive.ExpressiveMorphLoadingIndicator
import com.android.axion.compose.expressive.rememberExpressiveReducedMotion
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface PreviewImageSource {
    val cacheKey: String

    data class PackageDrawable(
        val packageName: String,
        val resId: Int,
        val maxDimensionPx: Int = 1080,
    ) : PreviewImageSource {
        override val cacheKey: String = "res:$packageName:$resId:$maxDimensionPx"
    }

    data class RemoteUrl(
        val url: String,
        val maxDimensionPx: Int = 960,
    ) : PreviewImageSource {
        override val cacheKey: String = "url:$url:$maxDimensionPx"
    }
}

data class ImageDimensions(
    val width: Int,
    val height: Int,
) {
    val aspectRatio: Float
        get() = if (height > 0) width.toFloat() / height.toFloat() else 0.75f
}

private sealed interface PreviewDecodeState {
    data object Loading : PreviewDecodeState
    data class Ready(val bitmap: ImageBitmap) : PreviewDecodeState
    data object Error : PreviewDecodeState
}

object AsyncPreviewCache {
    private const val MAX_MEMORY_CACHE_BYTES = 24 * 1024 * 1024
    private const val MAX_DISK_CACHE_BYTES = 50L * 1024L * 1024L

    // 24 MiB in-memory decoded preview cache, trimmed on memory pressure/backgrounding
    private val memoryCache = object : LruCache<String, Bitmap>(MAX_MEMORY_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    private val dimensionsCache = object : LruCache<String, ImageDimensions>(256) {}
    private val inFlightDownloads = ConcurrentHashMap<String, CompletableDeferred<File?>>()
    private val trimCallbacksRegistered = AtomicBoolean(false)
    private val diskTrimLock = Any()

    private fun ensureTrimCallbacksRegistered(context: Context) {
        if (!trimCallbacksRegistered.compareAndSet(false, true)) return
        context.applicationContext.registerComponentCallbacks(
            object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                @Deprecated("Deprecated in ComponentCallbacks")
                override fun onLowMemory() {
                    evictMemoryCache()
                }

                override fun onTrimMemory(level: Int) {
                    when {
                        level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> evictMemoryCache()
                        level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                            synchronized(memoryCache) {
                                memoryCache.trimToSize(memoryCache.maxSize() / 2)
                            }
                        }
                    }
                }
            }
        )
    }

    fun evictMemoryCache() {
        synchronized(memoryCache) {
            memoryCache.evictAll()
        }
    }

    fun getCached(key: String): ImageBitmap? = synchronized(memoryCache) {
        memoryCache.get(key)?.takeIf { !it.isRecycled }?.asImageBitmap()
    }

    fun getCachedDimensions(key: String): ImageDimensions? = synchronized(dimensionsCache) {
        dimensionsCache.get(key)
    }

    suspend fun loadDimensions(context: Context, source: PreviewImageSource): ImageDimensions? {
        ensureTrimCallbacksRegistered(context)
        getCachedDimensions(source.cacheKey)?.let { return it }

        return withContext(Dispatchers.IO) {
            getCachedDimensions(source.cacheKey)?.let { return@withContext it }

            val dims = when (source) {
                is PreviewImageSource.PackageDrawable -> decodePackageDimensions(
                    context = context,
                    packageName = source.packageName,
                    resId = source.resId,
                )

                is PreviewImageSource.RemoteUrl -> decodeRemoteDimensions(
                    context = context,
                    url = source.url,
                )
            }

            if (dims != null && dims.width > 0 && dims.height > 0) {
                synchronized(dimensionsCache) {
                    dimensionsCache.put(source.cacheKey, dims)
                }
                dims
            } else {
                null
            }
        }
    }

    suspend fun load(context: Context, source: PreviewImageSource): ImageBitmap? {
        ensureTrimCallbacksRegistered(context)
        getCached(source.cacheKey)?.let { return it }

        return withContext(Dispatchers.IO) {
            synchronized(memoryCache) {
                memoryCache.get(source.cacheKey)?.takeIf { !it.isRecycled }
            }?.let { return@withContext it.asImageBitmap() }

            val decoded: Bitmap? = when (source) {
                is PreviewImageSource.PackageDrawable -> decodePackageDrawable(
                    context = context,
                    packageName = source.packageName,
                    resId = source.resId,
                    maxDimensionPx = source.maxDimensionPx,
                    cacheKey = source.cacheKey,
                )

                is PreviewImageSource.RemoteUrl -> decodeRemoteUrl(
                    context = context,
                    url = source.url,
                    maxDimensionPx = source.maxDimensionPx,
                    cacheKey = source.cacheKey,
                )
            }

            if (decoded != null) {
                synchronized(memoryCache) {
                    memoryCache.put(source.cacheKey, decoded)
                }
                decoded.asImageBitmap()
            } else {
                null
            }
        }
    }

    private fun decodePackageDimensions(
        context: Context,
        packageName: String,
        resId: Int,
    ): ImageDimensions? {
        if (resId == 0) return null
        return HeaderRepository.runCatchingCancellable {
            val res = if (packageName == context.packageName) {
                context.resources
            } else {
                context.packageManager.getResourcesForApplication(packageName)
            }
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeResource(res, resId, boundsOpts)
            if (boundsOpts.outWidth > 0 && boundsOpts.outHeight > 0) {
                ImageDimensions(boundsOpts.outWidth, boundsOpts.outHeight)
            } else {
                val drawable = res.getDrawable(resId, null) ?: return@runCatchingCancellable null
                val w = drawable.intrinsicWidth
                val h = drawable.intrinsicHeight
                if (w > 0 && h > 0) ImageDimensions(w, h) else null
            }
        }.getOrNull()
    }

    private suspend fun ensureRemoteCached(context: Context, url: String): File? {
        val cacheFile = remoteThumbCacheFile(context, url)
        if (!inFlightDownloads.containsKey(url) && cacheFile.exists() && cacheFile.length() > 0L) {
            cacheFile.setLastModified(System.currentTimeMillis())
            return cacheFile
        }

        val created = CompletableDeferred<File?>()
        val existing = inFlightDownloads.putIfAbsent(url, created)
        if (existing != null) {
            return existing.await()
        }

        var result: File? = null
        try {
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                cacheFile.setLastModified(System.currentTimeMillis())
                result = cacheFile
            } else if (HeaderRepository.downloadFile(url, cacheFile)) {
                val boundsOpts = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeFile(cacheFile.absolutePath, boundsOpts)
                if (boundsOpts.outWidth > 0 && boundsOpts.outHeight > 0) {
                    cacheFile.setLastModified(System.currentTimeMillis())
                    trimDiskCacheIfNeeded(cacheFile.parentFile, keepFile = cacheFile)
                    result = cacheFile
                } else {
                    cacheFile.delete()
                }
            }
        } catch (ce: CancellationException) {
            created.complete(null)
            inFlightDownloads.remove(url, created)
            throw ce
        } catch (_: Throwable) {
            result = null
        } finally {
            created.complete(result)
            inFlightDownloads.remove(url, created)
        }
        return result
    }

    private fun trimDiskCacheIfNeeded(thumbDir: File?, keepFile: File) {
        if (thumbDir == null) return
        synchronized(diskTrimLock) {
            val files = thumbDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }
                ?: return
            var totalBytes = files.sumOf { it.length() }
            if (totalBytes <= MAX_DISK_CACHE_BYTES) return
            val sorted = files.sortedBy { it.lastModified() }
            for (candidate in sorted) {
                if (totalBytes <= MAX_DISK_CACHE_BYTES) break
                if (candidate.absolutePath == keepFile.absolutePath) continue
                val size = candidate.length()
                if (candidate.delete()) {
                    totalBytes -= size
                }
            }
        }
    }

    private suspend fun decodeRemoteDimensions(
        context: Context,
        url: String,
    ): ImageDimensions? {
        return HeaderRepository.runCatchingCancellable {
            val cacheFile = ensureRemoteCached(context, url) ?: return@runCatchingCancellable null
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(cacheFile.absolutePath, boundsOpts)
            if (boundsOpts.outWidth > 0 && boundsOpts.outHeight > 0) {
                ImageDimensions(boundsOpts.outWidth, boundsOpts.outHeight)
            } else {
                null
            }
        }.getOrNull()
    }

    private fun remoteThumbCacheFile(context: Context, url: String): File {
        val thumbDir = File(context.cacheDir, "remote_thumbs").apply { mkdirs() }
        return File(thumbDir, "thumb_${HeaderRepository.sha256Hex(url)}.img")
    }

    private fun decodePackageDrawable(
        context: Context,
        packageName: String,
        resId: Int,
        maxDimensionPx: Int,
        cacheKey: String,
    ): Bitmap? {
        if (resId == 0) return null
        return HeaderRepository.runCatchingCancellable {
            val res = if (packageName == context.packageName) {
                context.resources
            } else {
                context.packageManager.getResourcesForApplication(packageName)
            }

            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeResource(res, resId, boundsOpts)
            if (boundsOpts.outWidth > 0 && boundsOpts.outHeight > 0) {
                synchronized(dimensionsCache) {
                    dimensionsCache.put(
                        cacheKey,
                        ImageDimensions(boundsOpts.outWidth, boundsOpts.outHeight),
                    )
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = computeInSampleSize(
                        boundsOpts.outWidth,
                        boundsOpts.outHeight,
                        maxDimensionPx,
                    )
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeResource(res, resId, decodeOpts)?.let {
                    return@runCatchingCancellable it
                }
            }

            val drawable = res.getDrawable(resId, null) ?: return@runCatchingCancellable null
            val rawW = drawable.intrinsicWidth.coerceAtLeast(256)
            val rawH = drawable.intrinsicHeight.coerceAtLeast(128)
            synchronized(dimensionsCache) {
                dimensionsCache.put(cacheKey, ImageDimensions(rawW, rawH))
            }
            val scale = (maxDimensionPx.toFloat() / maxOf(rawW, rawH).toFloat()).coerceAtMost(1f)
            val targetW = (rawW * scale).toInt().coerceAtLeast(1)
            val targetH = (rawH * scale).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, targetW, targetH)
            drawable.draw(canvas)
            bitmap
        }.getOrNull()
    }

    private suspend fun decodeRemoteUrl(
        context: Context,
        url: String,
        maxDimensionPx: Int,
        cacheKey: String,
    ): Bitmap? {
        return HeaderRepository.runCatchingCancellable {
            val cacheFile = ensureRemoteCached(context, url) ?: return@runCatchingCancellable null
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(cacheFile.absolutePath, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
                return@runCatchingCancellable null
            }
            synchronized(dimensionsCache) {
                dimensionsCache.put(
                    cacheKey,
                    ImageDimensions(boundsOpts.outWidth, boundsOpts.outHeight),
                )
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(
                    boundsOpts.outWidth,
                    boundsOpts.outHeight,
                    maxDimensionPx,
                )
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(cacheFile.absolutePath, decodeOpts)
        }.getOrNull()
    }

    private fun computeInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        val largest = maxOf(width, height)
        while (largest / (sample * 2) >= maxDim) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AsyncPreviewImage(
    source: PreviewImageSource,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val context = LocalContext.current
    val reducedMotion = rememberExpressiveReducedMotion()

    val decodeState by produceState<PreviewDecodeState>(
        initialValue = AsyncPreviewCache.getCached(source.cacheKey)
            ?.let { PreviewDecodeState.Ready(it) }
            ?: PreviewDecodeState.Loading,
        key1 = source.cacheKey,
    ) {
        if (value is PreviewDecodeState.Ready) return@produceState
        val loaded = AsyncPreviewCache.load(context, source)
        value = if (loaded != null) {
            PreviewDecodeState.Ready(loaded)
        } else {
            PreviewDecodeState.Error
        }
    }

    Crossfade(
        targetState = decodeState,
        animationSpec = if (reducedMotion) {
            snap()
        } else {
            MaterialTheme.motionScheme.fastEffectsSpec()
        },
        modifier = modifier,
        label = "AsyncPreviewCrossfade",
    ) { state ->
        when (state) {
            is PreviewDecodeState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    ExpressiveMorphLoadingIndicator(
                        size = 38.dp,
                        contained = true,
                    )
                }
            }

            is PreviewDecodeState.Ready -> {
                Image(
                    bitmap = state.bitmap,
                    contentDescription = contentDescription,
                    contentScale = contentScale,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            is PreviewDecodeState.Error -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BrokenImage,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
