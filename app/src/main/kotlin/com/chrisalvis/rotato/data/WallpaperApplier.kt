package com.chrisalvis.rotato.data

import android.app.WallpaperManager
import android.content.Context
import com.chrisalvis.rotato.live.LiveWallpaper
import kotlinx.coroutines.flow.first
import java.io.File

/**
 * Sets [file] as the wallpaper with the user's target, fit and effects, the same way a rotation
 * does. When [recordAsCurrent] is set it is pushed onto the "applied" list that Back walks.
 * Returns null on success, or a short error message.
 */
suspend fun applyWallpaperFile(context: Context, file: File, recordAsCurrent: Boolean = true): String? {
    val prefs = RotatoPreferences(context)
    val nsfwHomeOnly = prefs.nsfwHomeOnly.first()
    if (LiveWallpaper.isVideoFile(file)) {
        val isNsfw = showsNsfw(prefs, file, paired = false)
        playVideoFile(context, file, isNsfw, hideOnLock = isNsfw && nsfwHomeOnly)?.let { return it }
        if (recordAsCurrent) prefs.pushAppliedWallpaper(file.absolutePath)
        recordShown(context, prefs, file)
        return null
    }
    val settings = prefs.settings.first()
    val pair = foldPairWallpaperFor(context, file, settings.wallpaperFit)
    val isNsfw = showsNsfw(prefs, file, paired = pair != null)
    val isNsfwHomeOnly = isNsfw && nsfwHomeOnly
    val target = if (isNsfwHomeOnly) WallpaperTarget.HOME_ONLY else settings.wallpaperTarget
    val flags = when (target) {
        WallpaperTarget.HOME_ONLY -> WallpaperManager.FLAG_SYSTEM
        WallpaperTarget.LOCK_ONLY -> WallpaperManager.FLAG_LOCK
        WallpaperTarget.BOTH -> WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
    }
    val (screenBitmap, focus) = if (pair != null) {
        pair.bitmap to null
    } else {
        val bitmap = loadScaledBitmap(context, file.absolutePath) ?: return "Could not load image"
        fitWithFocus(bitmap, settings.wallpaperFit, wallpaperTargetSize(context), FocusPoints.get(context, file))
            .also { bitmap.recycle() }
    }
    try {
        setWallpaperBitmap(
            context, WallpaperManager.getInstance(context), screenBitmap, flags,
            settings.wallpaperFit, settings.wallpaperEffects, crops = pair?.crops, focus = focus,
            nsfw = isNsfw, hideOnLock = isNsfwHomeOnly,
        )
    } finally {
        screenBitmap.recycle()
    }
    if (recordAsCurrent) prefs.pushAppliedWallpaper(file.absolutePath)
    recordShown(context, prefs, file)
    return null
}

/**
 * Plays a video from the Library through Rotato's live wallpaper, which has to be on. A copy
 * plays, so removing it from the Library doesn't blank the screen. Null on success.
 */
internal fun playVideoFile(context: Context, file: File, nsfw: Boolean, hideOnLock: Boolean): String? {
    if (!LiveWallpaper.isActive(context)) return "Turn on the Rotato live wallpaper (Settings › Rotation) to use videos"
    if (!file.exists()) return "Video is missing"
    val dir = File(context.filesDir, "live").apply { mkdirs() }
    if (file.parentFile == dir) {
        // Already the live wallpaper's own copy (going Back to a video set straight from a site).
        LiveWallpaper.showVideo(context, file, nsfw, hideOnLock)
        return null
    }
    val copy = File(dir, "video_${System.currentTimeMillis()}.${file.extension.lowercase()}")
    try {
        file.copyTo(copy, overwrite = true)
    } catch (e: Exception) {
        copy.delete()
        return "Couldn't play the video"
    }
    dir.listFiles { f -> f.name.startsWith("video_") && f != copy }?.forEach { it.delete() }
    LiveWallpaper.showVideo(context, copy, nsfw, hideOnLock)
    return null
}

private suspend fun recordShown(context: Context, prefs: RotatoPreferences, file: File) {
    val entry = LocalListsPreferences(context).allWallpapers.first()
        .let { all -> all.firstOrNull { poolKey(it.source, it.sourceId) == file.nameWithoutExtension } ?: all.firstOrNull { sanitizeFilename(it.sourceId) == file.nameWithoutExtension } }
    prefs.recordWallpaperShown(
        WallpaperHistoryItem(
            thumbUrl = entry?.thumbUrl ?: file.absolutePath,
            sampleUrl = entry?.sampleUrl ?: "",
            fullUrl = entry?.fullUrl ?: file.absolutePath,
            source = entry?.source ?: "local",
            timestamp = System.currentTimeMillis(),
            tags = entry?.tags ?: emptyList(),
            pageUrl = entry?.pageUrl ?: "",
            isNsfw = entry?.isNsfw == true || file.name in prefs.nsfwFileNames.first(),
        )
    )
}

/** Goes back to the wallpaper shown before the current one. Returns an error message or null. */
suspend fun applyPreviousWallpaper(context: Context): String? {
    val path = RotatoPreferences(context).popPreviousWallpaper { File(it).exists() }
        ?: return "No earlier wallpaper to go back to"
    return applyWallpaperFile(context, File(path), recordAsCurrent = false)
}
