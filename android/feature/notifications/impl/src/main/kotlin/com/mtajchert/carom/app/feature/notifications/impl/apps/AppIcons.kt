package com.mtajchert.carom.app.feature.notifications.impl.apps

import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Launcher icons for the apps list, decoded off the main thread at the size they are shown, kept in a small LRU cache. */
internal object AppIcons {
    private const val MAX_BYTES = 4 * 1024 * 1024

    private val cache = object : LruCache<String, ImageBitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    private fun key(packageName: String, sizePx: Int) = "$packageName@$sizePx"

    fun cached(packageName: String, sizePx: Int): ImageBitmap? = cache.get(key(packageName, sizePx))

    /** The icon of [packageName] at [sizePx] square, or null when the package is not installed. */
    suspend fun load(
        packageManager: PackageManager,
        packageName: String,
        sizePx: Int,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): ImageBitmap? {
        cached(packageName, sizePx)?.let { return it }
        return withContext(dispatcher) {
            runCatching { packageManager.getApplicationIcon(packageName).toBitmap(sizePx, sizePx).asImageBitmap() }
                .getOrNull()
                ?.also { cache.put(key(packageName, sizePx), it) }
        }
    }

    internal fun clear() = cache.evictAll()
}
