package com.chrisalvis.rotato.data

import android.app.WallpaperManager
import android.content.Context
import android.graphics.drawable.BitmapDrawable
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import com.chrisalvis.rotato.live.LiveWallpaper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

/**
 * What Coil should load for a stored image URL: collection and Library images saved on the
 * device are kept as paths relative to filesDir ("list_images/…", "rotato_images/…") or absolute.
 */
fun imageSourceFor(context: Context, url: String): Any = when {
    url.startsWith("list_images/") || url.startsWith("rotato_images/") -> File(context.filesDir, url)
    url.startsWith("/") -> File(url)
    url.startsWith("file://") -> File(url.removePrefix("file://"))
    else -> url
}

/**
 * Sets the image at [url] (remote or on the device) as the wallpaper with the user's target, fit
 * and effects, and records it in history. Used by Discover's and Collections' Set buttons.
 * [recordAsCurrent] puts it on the "applied" list that Back walks.
 * Returns null on success or a short message to show.
 */
suspend fun applyWallpaperFromUrl(
    context: Context,
    url: String,
    isNsfw: Boolean,
    history: WallpaperHistoryItem,
    recordAsCurrent: Boolean = true,
): String? = withContext(Dispatchers.IO) {
    val prefs = RotatoPreferences(context)
    val target = wallpaperTargetSize(context)
    val request = ImageRequest.Builder(context)
        .data(imageSourceFor(context, url))
        .allowHardware(false)
        // Decode near wallpaper resolution instead of the original, which can be huge.
        .size(target.width, target.height)
        .scale(Scale.FILL)
        .build()
    val bitmap = ((context.imageLoader.execute(request) as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap
        ?: return@withContext "Couldn't load the image"
    try {
        val settings = prefs.settings.first()
        val homeOnly = isNsfw && prefs.nsfwHomeOnly.first()
        val effectiveTarget = if (homeOnly) WallpaperTarget.HOME_ONLY else settings.wallpaperTarget
        val flags = when (effectiveTarget) {
            WallpaperTarget.HOME_ONLY -> WallpaperManager.FLAG_SYSTEM
            WallpaperTarget.LOCK_ONLY -> WallpaperManager.FLAG_LOCK
            WallpaperTarget.BOTH -> WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
        }
        // The source bitmap belongs to Coil's memory cache, so only the copy is recycled.
        val screenBitmap = fitWallpaperBitmap(bitmap, settings.wallpaperFit, target)
        try {
            setWallpaperBitmap(context, WallpaperManager.getInstance(context), screenBitmap, flags, settings.wallpaperFit, settings.wallpaperEffects, nsfw = isNsfw, hideOnLock = homeOnly)
        } finally {
            screenBitmap.recycle()
        }
        if (recordAsCurrent) rememberApplied(context, prefs, bitmap, imageSourceFor(context, url) as? File, isNsfw)
        prefs.recordWallpaperShown(history)
        null
    } catch (e: Exception) {
        "Couldn't set the wallpaper"
    }
}

/**
 * Puts an image set from a link on the "applied" list, so Back returns to it, and the widget,
 * the watch and "put back what was there before the music" see it instead of whatever rotation
 * set last. An image from a site has no file of its own here, so a copy is kept until the list
 * moves on.
 */
private suspend fun rememberApplied(context: Context, prefs: RotatoPreferences, bitmap: android.graphics.Bitmap, local: File?, isNsfw: Boolean) {
    val dir = File(context.filesDir, "applied")
    try {
        val file = local?.takeIf { it.isFile } ?: File(dir.apply { mkdirs() }, "applied_${System.currentTimeMillis()}.jpg").also { f ->
            f.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
        }
        if (isNsfw) prefs.setFileNsfw(file.name, true)
        prefs.pushAppliedWallpaper(file.absolutePath)
        val kept = prefs.appliedWallpaperPaths.first().toSet()
        val settled = System.currentTimeMillis() - 60_000L
        dir.listFiles { f -> f.absolutePath !in kept && f.lastModified() < settled }?.forEach {
            it.delete()
            prefs.setFileNsfw(it.name, false)
        }
    } catch (e: java.io.IOException) {
        // The wallpaper is set either way; only Back misses out on it.
        AppErrorLog.log("WallpaperSetter", "Couldn't keep a copy of the applied image", e)
    }
}

/**
 * Plays a video as the wallpaper through Rotato's live wallpaper (which has to be on).
 * Returns null on success or a short message to show.
 */
suspend fun applyVideoWallpaperFromUrl(
    context: Context,
    url: String,
    referer: String,
    isNsfw: Boolean,
    history: WallpaperHistoryItem,
): String? = withContext(Dispatchers.IO) {
    if (!LiveWallpaper.isActive(context)) return@withContext "Turn on the Rotato live wallpaper (Settings › Rotation) to use videos"
    // Imgur's .gifv links are web pages; the same name with .mp4 is the video itself.
    val videoUrl = if (url.substringBefore('?').endsWith(".gifv", ignoreCase = true)) {
        url.substringBefore('?').dropLast(5) + ".mp4"
    } else url
    val dir = File(context.filesDir, "live").apply { mkdirs() }
    val local = imageSourceFor(context, videoUrl) as? File
    val ext = videoUrl.substringBefore('?').substringAfterLast('.', "mp4").lowercase().takeIf { it.length in 2..4 } ?: "mp4"
    val file = File(dir, "video_${System.currentTimeMillis()}.$ext")
    val ok = try {
        if (local != null) {
            local.copyTo(file, overwrite = true)
            true
        } else {
            val req = Request.Builder().url(videoUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
                .apply { if (referer.isNotBlank()) header("Referer", referer) }
                .build()
            FeedRepository.httpClient.newCall(req).execute().use { resp ->
                val body = resp.body
                // A site that blocks hotlinking often answers with a web page instead of the
                // video; playing that would leave the wallpaper black.
                val type = body?.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
                if (!resp.isSuccessful || body == null || type.startsWith("text/") || type.startsWith("image/")) false
                else { file.outputStream().use { body.byteStream().copyTo(it) }; file.length() > 0 }
            }
        }
    } catch (e: Exception) {
        false
    }
    if (!ok) {
        file.delete()
        return@withContext "Couldn't download the video"
    }
    // Keep just this video; older ones are no longer on screen.
    dir.listFiles { f -> f.name.startsWith("video_") && f != file }?.forEach { it.delete() }
    val prefs = RotatoPreferences(context)
    LiveWallpaper.showVideo(context, file, nsfw = isNsfw, hideOnLock = isNsfw && prefs.nsfwHomeOnly.first())
    val applied = local ?: file
    if (isNsfw) prefs.setFileNsfw(applied.name, true)
    prefs.pushAppliedWallpaper(applied.absolutePath)
    prefs.recordWallpaperShown(history)
    null
}
