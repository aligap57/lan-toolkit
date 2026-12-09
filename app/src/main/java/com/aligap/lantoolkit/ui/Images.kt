package com.aligap.lantoolkit.ui

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.asImage
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.request.Options
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.video.VideoFrameDecoder
import okio.Path.Companion.toOkioPath
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** A file-manager thumbnail request: served from MediaStore's own thumbnail cache when the file is indexed, else ThumbnailUtils (EXIF thumb / sampled decode). */
data class LocalThumb(val path: String, val modified: Long, val size: Long, val video: Boolean) {
    /** Memory-cache key; the image viewer uses it as placeholder so the thumbnail shows instantly before the full image. */
    val cacheKey: String get() = thumbKey(path, modified)
}
fun thumbKey(path: String, modified: Long) = "thumb:$path:$modified"

object MediaIds {
    private val ids = ConcurrentHashMap<String, Long>()
    private val scanned = ConcurrentHashMap.newKeySet<String>()
    /** One MediaStore query per folder, cached; returns the media id for [path] or null. */
    fun idFor(ctx: Context, path: String, video: Boolean): Long? {
        val dir = path.substringBeforeLast('/')
        val key = (if (video) "v:" else "i:") + dir
        if (scanned.add(key)) runCatching {
            val uri = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            @Suppress("DEPRECATION") val data = MediaStore.MediaColumns.DATA
            ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID, data), "$data LIKE ? AND $data NOT LIKE ?", arrayOf("$dir/%", "$dir/%/%"), null)?.use { c ->
                while (c.moveToNext()) ids[(if (video) "v:" else "i:") + c.getString(1)] = c.getLong(0)
            }
        }
        return ids[(if (video) "v:" else "i:") + path]
    }
}

class LocalThumbFetcher(private val data: LocalThumb, private val options: Options, private val ctx: Context) : Fetcher {
    override suspend fun fetch(): FetchResult? {
        val px = 256
        val bmp: Bitmap? = (if (Build.VERSION.SDK_INT >= 29) runCatching {
            MediaIds.idFor(ctx, data.path, data.video)?.let { id ->
                val uri = ContentUris.withAppendedId(if (data.video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                ctx.contentResolver.loadThumbnail(uri, Size(px, px), null)
            }
        }.getOrNull() else null) ?: runCatching {
            val f = File(data.path)
            if (Build.VERSION.SDK_INT >= 29) { if (data.video) ThumbnailUtils.createVideoThumbnail(f, Size(px, px), null) else ThumbnailUtils.createImageThumbnail(f, Size(px, px), null) }
            else @Suppress("DEPRECATION") if (data.video) ThumbnailUtils.createVideoThumbnail(data.path, MediaStore.Video.Thumbnails.MINI_KIND)
            else ThumbnailUtils.extractThumbnail(android.graphics.BitmapFactory.decodeFile(data.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 }), px, px)
        }.getOrNull()
        bmp ?: return null
        return ImageFetchResult(bmp.asImage(), true, DataSource.DISK)
    }
    class Factory(private val ctx: Context) : Fetcher.Factory<LocalThumb> {
        override fun create(data: LocalThumb, options: Options, imageLoader: ImageLoader): Fetcher = LocalThumbFetcher(data, options, ctx)
    }
}

class LocalThumbKeyer : Keyer<LocalThumb> { override fun key(data: LocalThumb, options: Options): String = data.cacheKey }

object Images {
    fun loader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.25).build() }
        .diskCache { DiskCache.Builder().directory(File(context.cacheDir, "coil").toOkioPath()).maxSizeBytes(256L * 1024 * 1024).build() }
        .components {
            add(LocalThumbFetcher.Factory(context.applicationContext))
            add(LocalThumbKeyer())
            add(VideoFrameDecoder.Factory())
        }
        .allowHardware(true)
        .crossfade(false)
        .build()
}
