package com.chrisalvis.rotato.data

import android.app.WallpaperManager
import com.chrisalvis.rotato.live.LiveWallpaper
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.ExifInterface
import android.media.FaceDetector
import android.os.Build
import android.util.Log
import android.util.DisplayMetrics
import android.util.Size
import android.view.Display
import java.lang.reflect.InvocationTargetException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt

private val UNSAFE_FILENAME_CHARS = Regex("[^a-zA-Z0-9._-]")

fun sanitizeFilename(s: String): String = s.replace(UNSAFE_FILENAME_CHARS, "_").take(80)

/**
 * File name (without extension) for an image downloaded into the rotation pool. Booru post ids
 * are plain numbers, so Gelbooru #12345 and Danbooru #12345 used to share "12345.jpg" and one
 * overwrote (or was mistaken for) the other; ids are now prefixed with their source. Device
 * images keep their plain id.
 */
fun poolKey(source: String, sourceId: String): String =
    if (source.isBlank() || source == "device") sanitizeFilename(sourceId)
    else sanitizeFilename("${source.lowercase()}_$sourceId")

/** Names an entry's pool file may have: the source-prefixed one, then the older unprefixed one. */
fun poolKeys(source: String, sourceId: String): List<String> =
    listOf(poolKey(source, sourceId), sanitizeFilename(sourceId)).distinct()

/** The pool file for an entry, preferring the source-prefixed name over the older one. */
fun Iterable<java.io.File>.findPoolFile(source: String, sourceId: String): java.io.File? {
    val byStem = associateBy { it.nameWithoutExtension }
    return poolKeys(source, sourceId).firstNotNullOfOrNull { byStem[it] }
}

/**
 * Names of the pool files saved entries use directly as their picture: Library photos added to a
 * collection (or shown by rotation, then favourited) point at the Library's own file, so it's the
 * only copy and cleaning up the pool
 * must never delete it. (Pictures with their own "list_images/" file only have a copy there.)
 */
fun Iterable<LocalWallpaperEntry>.poolFilesInUse(): Set<String> = asSequence()
    .filter { it.fullUrl.isNotBlank() && !it.fullUrl.startsWith("http") && !it.fullUrl.startsWith("list_images/") }
    .mapNotNull { e -> android.net.Uri.decode(e.fullUrl).substringAfterLast('/').ifBlank { null } }
    .toHashSet()

private const val DISPLAY_PREFS = "rotato_display_sizes"
private const val KEY_SIZES = "sizes"
private const val MAX_KNOWN_SIZES = 4

/**
 * Real size of the built-in display in its current state, normalised to portrait
 * (short side first) so a rotation in landscape doesn't produce a sideways crop.
 * On foldables this is whichever panel (outer or inner) is currently active.
 */
fun currentDisplaySize(context: Context): Size {
    val dm = context.getSystemService(DisplayManager::class.java)
    val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
    val metrics = DisplayMetrics()
    if (display != null) {
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
    }
    var w = metrics.widthPixels
    var h = metrics.heightPixels
    if (w <= 0 || h <= 0) {
        val fallback = context.resources.displayMetrics
        w = fallback.widthPixels
        h = fallback.heightPixels
    }
    return Size(minOf(w, h), maxOf(w, h))
}

/**
 * Remembers the current display size so that foldables (outer + inner panel) build up the
 * set of screens a wallpaper has to cover. Cheap; safe to call on every config change.
 */
fun recordDisplaySize(context: Context): Size {
    val size = currentDisplaySize(context)
    val sp = context.applicationContext.getSharedPreferences(DISPLAY_PREFS, Context.MODE_PRIVATE)
    val known = parseSizes(sp.getString(KEY_SIZES, null))
    if (known.firstOrNull() != size) {
        val updated = (listOf(size) + known.filter { it != size }).take(MAX_KNOWN_SIZES)
        sp.edit().putString(KEY_SIZES, updated.joinToString(";") { "${it.width}x${it.height}" }).apply()
    }
    return size
}

private fun parseSizes(raw: String?): List<Size> = raw.orEmpty().split(';').mapNotNull { token ->
    val parts = token.split('x')
    val w = parts.getOrNull(0)?.toIntOrNull()
    val h = parts.getOrNull(1)?.toIntOrNull()
    if (w != null && h != null && w > 0 && h > 0) Size(w, h) else null
}

/** Screens a rotated wallpaper has to cover, each in portrait (short side first). */
fun knownDisplaySizes(context: Context): List<Size> {
    val current = recordDisplaySize(context)
    val sp = context.applicationContext.getSharedPreferences(DISPLAY_PREFS, Context.MODE_PRIVATE)
    val known = (parseSizes(sp.getString(KEY_SIZES, null)) + current).distinct()
    // A foldable that has only ever been seen folded doesn't know its inner panel yet. Assume a
    // near-square one so the first wallpapers aren't sized for the narrow outer screen only;
    // the real size replaces this as soon as the app runs unfolded.
    val looksFoldedOnly = known.all { it.width.toFloat() / it.height < 0.7f }
    if (looksFoldedOnly && isFoldable(context)) {
        val h = known.maxOf { it.height }
        return known + Size((h * ASSUMED_INNER_ASPECT).roundToInt(), h)
    }
    return known
}

private const val ASSUMED_INNER_ASPECT = 0.95f

fun isFoldable(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE)

/**
 * Canvas a wallpaper is rendered onto: [width] x [height] covers every known screen, and
 * [narrowestWidth] is the width (at [height]) of the narrowest one, which Fit mode letterboxes
 * into so the whole picture stays visible on every screen.
 */
data class WallpaperCanvas(val width: Int, val height: Int, val narrowestWidth: Int, val screens: List<Size>)

/**
 * Pixel size the wallpaper bitmap should be rendered at.
 *
 * A single-screen phone gets its own portrait resolution. A foldable gets a canvas wide
 * enough for the near-square inner panel and tall enough for the outer panel, so each
 * screen's crop is a full-bleed image instead of a narrow outer-screen crop stretched across
 * the unfolded display.
 */
fun wallpaperTargetSize(context: Context): WallpaperCanvas {
    val screens = knownDisplaySizes(context)
    val height = screens.maxOf { it.height }
    val maxAspect = screens.maxOf { it.width.toFloat() / it.height }
    val minAspect = screens.minOf { it.width.toFloat() / it.height }
    val width = ceil(height * maxAspect).toInt()
    val narrowest = ceil(height * minAspect).toInt().coerceAtMost(width)
    return WallpaperCanvas(width, height, narrowest, screens)
}

/**
 * True when a [width]x[height] image covers the whole [canvas] (every screen of a foldable)
 * with at most ~10% upscaling, so it looks sharp folded and unfolded. Same bar as the
 * "My Phone" resolution filter.
 */
fun isFoldFriendly(width: Int, height: Int, canvas: WallpaperCanvas): Boolean =
    width > 0 && height > 0 && width >= canvas.width * 0.9f && height >= canvas.height * 0.9f

fun fitWallpaperBitmap(src: Bitmap, fit: WallpaperFit, canvas: WallpaperCanvas): Bitmap =
    fitWallpaperBitmap(src, fit, canvas.width, canvas.height, canvas.narrowestWidth)

/**
 * Scales [src] onto a [targetW]x[targetH] canvas according to [fit]. Fit mode sizes the image
 * to [fitW] (the narrowest screen) so it isn't cut off there. Always returns a new bitmap
 * (never [src] itself), so the caller can safely recycle [src] afterwards.
 */
fun fitWallpaperBitmap(src: Bitmap, fit: WallpaperFit, targetW: Int, targetH: Int, fitW: Int = targetW, focusOverride: PointF? = null): Bitmap {
    val out = when (fit) {
        WallpaperFit.STRETCH -> Bitmap.createScaledBitmap(src, targetW, targetH, true)
        WallpaperFit.FIT, WallpaperFit.BLUR_FIT -> {
            val scale = minOf(fitW.toFloat() / src.width, targetH.toFloat() / src.height)
            val scaledW = (src.width * scale).roundToInt().coerceIn(1, targetW)
            val scaledH = (src.height * scale).roundToInt().coerceIn(1, targetH)
            var scaled = scaleSmooth(src, scaledW, scaledH)
            val amount = sharpenAmountFor(scale)
            if (amount > 0f && scaled !== src) scaled = sharpen(scaled, amount)
            val result = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(result)
            if (fit == WallpaperFit.BLUR_FIT) {
                // The bars become a blurred, slightly darkened fill-crop of the same picture.
                val fillScale = maxOf(targetW.toFloat() / src.width, targetH.toFloat() / src.height)
                val cropW = (targetW / fillScale).roundToInt().coerceIn(1, src.width)
                val cropH = (targetH / fillScale).roundToInt().coerceIn(1, src.height)
                val crop = Bitmap.createBitmap(src, (src.width - cropW) / 2, (src.height - cropH) / 2, cropW, cropH)
                val blurred = blurredThumbnail(crop, (maxOf(cropW, cropH) / 48).coerceAtLeast(4))
                if (crop !== src) crop.recycle()
                canvas.drawBitmap(blurred, null, Rect(0, 0, targetW, targetH), Paint(Paint.FILTER_BITMAP_FLAG))
                blurred.recycle()
                canvas.drawColor(Color.argb(70, 0, 0, 0))
            }
            canvas.drawBitmap(scaled, (targetW - scaledW) / 2f, (targetH - scaledH) / 2f, null)
            if (scaled !== src) scaled.recycle()
            result
        }
        WallpaperFit.FILL, WallpaperFit.SMART -> {
            val scale = maxOf(targetW.toFloat() / src.width, targetH.toFloat() / src.height)
            val scaledW = (src.width * scale).roundToInt().coerceAtLeast(targetW)
            val scaledH = (src.height * scale).roundToInt().coerceAtLeast(targetH)
            val focus = focusOverride ?: if (fit == WallpaperFit.SMART) findFocusPoint(src) else PointF(0.5f, 0.5f)
            val scaled = scaleSmooth(src, scaledW, scaledH)
            val srcX = (focus.x * scaledW - targetW / 2f).roundToInt().coerceIn(0, scaledW - targetW)
            val srcY = (focus.y * scaledH - targetH / 2f).roundToInt().coerceIn(0, scaledH - targetH)
            val cropped = Bitmap.createBitmap(scaled, srcX, srcY, targetW, targetH)
            if (scaled !== src && scaled !== cropped) scaled.recycle()
            // Sharpen only what's kept, after cropping, so the cost scales with the screen.
            val amount = sharpenAmountFor(scale)
            if (amount > 0f && cropped !== src) sharpen(cropped, amount) else cropped
        }
    }
    // createScaledBitmap/createBitmap hand back the source when no change is needed
    // (e.g. a wallpaper already at screen resolution); copy so recycling src stays safe.
    return if (out === src) src.copy(src.config ?: Bitmap.Config.ARGB_8888, false) else out
}

/**
 * [fitWallpaperBitmap] around a focus point the user chose for this image ([FocusPoints]), when
 * there is one. Returns the canvas and where that point landed on it, for [setWallpaperBitmap]'s
 * per-screen crops; the point is null when there's no saved focus (smart crop decides as usual).
 */
fun fitWithFocus(src: Bitmap, fit: WallpaperFit, canvas: WallpaperCanvas, focus: PointF?): Pair<Bitmap, PointF?> {
    // Only fits that fill the canvas have spare picture to move around; the others stay centred,
    // or each screen's crop would cut into an image that was meant to show whole.
    if (focus == null || (fit != WallpaperFit.FILL && fit != WallpaperFit.SMART)) return fitWallpaperBitmap(src, fit, canvas) to null
    val bmp = fitWallpaperBitmap(src, fit, canvas.width, canvas.height, canvas.narrowestWidth, focus)
    return bmp to focusOnCanvas(src.width, src.height, fit, canvas.width, canvas.height, canvas.narrowestWidth, focus)
}

/** Where [focus] (fractions of a [srcW]x[srcH] image) ends up on the canvas [fitWallpaperBitmap] makes. */
internal fun focusOnCanvas(srcW: Int, srcH: Int, fit: WallpaperFit, targetW: Int, targetH: Int, fitW: Int, focus: PointF): PointF =
    when (fit) {
        WallpaperFit.STRETCH -> PointF(focus.x, focus.y)
        WallpaperFit.FIT, WallpaperFit.BLUR_FIT -> {
            val scale = minOf(fitW.toFloat() / srcW, targetH.toFloat() / srcH)
            val scaledW = (srcW * scale).roundToInt().coerceIn(1, targetW)
            val scaledH = (srcH * scale).roundToInt().coerceIn(1, targetH)
            PointF(
                ((targetW - scaledW) / 2f + focus.x * scaledW) / targetW,
                ((targetH - scaledH) / 2f + focus.y * scaledH) / targetH,
            )
        }
        WallpaperFit.FILL, WallpaperFit.SMART -> {
            val scale = maxOf(targetW.toFloat() / srcW, targetH.toFloat() / srcH)
            val scaledW = (srcW * scale).roundToInt().coerceAtLeast(targetW)
            val scaledH = (srcH * scale).roundToInt().coerceAtLeast(targetH)
            val srcX = (focus.x * scaledW - targetW / 2f).roundToInt().coerceIn(0, scaledW - targetW)
            val srcY = (focus.y * scaledH - targetH / 2f).roundToInt().coerceIn(0, scaledH - targetH)
            PointF(
                ((focus.x * scaledW - srcX) / targetW).coerceIn(0f, 1f),
                ((focus.y * scaledH - srcY) / targetH).coerceIn(0f, 1f),
            )
        }
    }

/**
 * Sets [bitmap] (rendered with [wallpaperTargetSize]) as the wallpaper for [which].
 *
 * On Android 15+ with multi-crop support, each known screen (folded and unfolded, portrait and
 * landscape) gets an explicit crop (centred, or around the subject for [WallpaperFit.SMART]), so the system shows exactly that framing instead of
 * applying its own scaling/parallax to the shared canvas. Older versions fall back to setBitmap.
 */
fun setWallpaperBitmap(
    context: Context,
    wm: WallpaperManager,
    bitmap: Bitmap,
    which: Int,
    fit: WallpaperFit = WallpaperFit.FILL,
    effects: WallpaperEffects = WallpaperEffects(),
    crops: Map<Point, Rect>? = null,
    /** A focus point the user chose, on [bitmap]; used instead of smart crop's guess. */
    focus: PointF? = null,
    /** The picture is NSFW, for what else shows the current wallpaper (the watch). */
    nsfw: Boolean = false,
    /** On the live wallpaper, hide this picture while the phone is locked. */
    hideOnLock: Boolean = false,
) {
    if (which and WallpaperManager.FLAG_SYSTEM != 0 && LiveWallpaper.isActive(context)) {
        // Rotato's live wallpaper is on: hand it the image so it can crossfade and reframe it.
        val home = if (effects.isNone) bitmap else applyWallpaperEffects(bitmap, effects)
        // Without crops the live wallpaper frames the subject itself, which is right only for
        // smart crop: the other fits are centred, as on the system wallpaper.
        val liveFocus = focus ?: if (fit == WallpaperFit.SMART) null else PointF(0.5f, 0.5f)
        val liveCrops = crops ?: liveFocus?.let { screenCrops(bitmap.width, bitmap.height, knownDisplaySizes(context), it) }
        try {
            LiveWallpaper.showBitmap(context, home, liveCrops, nsfw, hideOnLock)
        } finally {
            if (home !== bitmap) home.recycle()
        }
        // A lock screen with its own static wallpaper still gets one; otherwise it shows the live one.
        val lockFlag = which and WallpaperManager.FLAG_LOCK
        val separateLock = lockFlag != 0 && runCatching { wm.getWallpaperId(WallpaperManager.FLAG_LOCK) > 0 }.getOrDefault(false)
        if (separateLock) setWallpaperBitmap(context, wm, bitmap, lockFlag, fit, effects, crops, focus)
        return
    }
    val focusPoint = when {
        crops == null && focus != null -> focus
        crops == null && fit == WallpaperFit.SMART && Build.VERSION.SDK_INT >= 35 -> findFocusPoint(bitmap)
        else -> PointF(0.5f, 0.5f)
    }
    if (effects.isNone) {
        applyWallpaper(context, wm, bitmap, which, focusPoint, crops)
        return
    }
    val styled = applyWallpaperEffects(bitmap, effects)
    try {
        val homeFlag = which and WallpaperManager.FLAG_SYSTEM
        val lockFlag = which and WallpaperManager.FLAG_LOCK
        if (effects.onLockScreen || lockFlag == 0 || homeFlag == 0) {
            // Lock-only targets get effects only when asked to.
            val image = if (homeFlag == 0 && !effects.onLockScreen) bitmap else styled
            applyWallpaper(context, wm, image, which, focusPoint, crops)
        } else {
            applyWallpaper(context, wm, styled, homeFlag, focusPoint, crops)
            applyWallpaper(context, wm, bitmap, lockFlag, focusPoint, crops)
        }
    } finally {
        styled.recycle()
    }
}

private fun applyWallpaper(
    context: Context,
    wm: WallpaperManager,
    bitmap: Bitmap,
    which: Int,
    focus: PointF,
    customCrops: Map<Point, Rect>? = null,
) {
    if (Build.VERSION.SDK_INT >= 35) {
        val crops = customCrops ?: screenCrops(bitmap.width, bitmap.height, knownDisplaySizes(context), focus)
        if (setBitmapWithCrops(wm, bitmap, crops, which)) return
    }
    wm.setBitmap(bitmap, null, true, which)
}

/**
 * Fold pairs need per-screen crops (Android 15+ multi-crop) on a foldable: one bitmap holds both
 * images side by side and each screen is pointed at its own half.
 */
fun supportsFoldPairs(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < 35 || !isFoldable(context)) return false
    return try {
        WallpaperManager::class.java.getMethod("isMultiCropEnabled").invoke(null) as? Boolean == true
    } catch (e: ReflectiveOperationException) {
        false
    } catch (e: RuntimeException) {
        false
    }
}

/** A composed fold-pair wallpaper and the crop that sends each screen to its own image. */
class FoldPairWallpaper(val bitmap: Bitmap, val crops: Map<Point, Rect>)

/**
 * Lays [outer] (for the narrow cover screen) and [inner] (for the unfolded screen) side by side
 * on one bitmap, each fitted to its screen's shape with [fit], and maps every screen size and
 * orientation to its half. The caller owns (and recycles) the returned bitmap; [outer] and
 * [inner] are left untouched.
 */
fun composeFoldPair(context: Context, outer: Bitmap, inner: Bitmap, fit: WallpaperFit): FoldPairWallpaper {
    val screens = knownDisplaySizes(context)
    val outerScreen = screens.minBy { it.width.toFloat() / it.height }
    val innerScreen = screens.maxBy { it.width.toFloat() / it.height }
    val height = maxOf(outerScreen.height, innerScreen.height)
    val outerW = ceil(height * outerScreen.width.toFloat() / outerScreen.height).toInt()
    val innerW = ceil(height * innerScreen.width.toFloat() / innerScreen.height).toInt()

    val composite = Bitmap.createBitmap(outerW + innerW, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(composite)
    val outerFitted = fitWallpaperBitmap(outer, fit, outerW, height)
    canvas.drawBitmap(outerFitted, 0f, 0f, null)
    outerFitted.recycle()
    val innerFitted = fitWallpaperBitmap(inner, fit, innerW, height)
    canvas.drawBitmap(innerFitted, outerW.toFloat(), 0f, null)
    innerFitted.recycle()

    val outerRegion = Rect(0, 0, outerW, height)
    val innerRegion = Rect(outerW, 0, outerW + innerW, height)
    val narrowest = outerScreen.width.toFloat() / outerScreen.height
    val widest = innerScreen.width.toFloat() / innerScreen.height
    val crops = LinkedHashMap<Point, Rect>()
    screens.forEach { s ->
        val aspect = s.width.toFloat() / s.height
        // Whichever panel this screen size is closer to in shape.
        val region = if (abs(aspect - narrowest) <= abs(aspect - widest)) outerRegion else innerRegion
        crops[Point(s.width, s.height)] = regionCrop(region, aspect)
        crops[Point(s.height, s.width)] = regionCrop(region, 1f / aspect)
    }
    return FoldPairWallpaper(composite, crops)
}

private fun regionCrop(region: Rect, aspect: Float): Rect =
    focusedCrop(region.width(), region.height(), aspect, PointF(0.5f, 0.5f)).apply { offset(region.left, region.top) }

/** Returns a new bitmap with [effects] (blur, then dim) applied to [src]. */
fun applyWallpaperEffects(src: Bitmap, effects: WallpaperEffects): Bitmap {
    val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    if (effects.blur > 0) {
        val blurred = blurredThumbnail(src, if (effects.blur >= 2) 24 else 10)
        canvas.drawBitmap(blurred, null, Rect(0, 0, out.width, out.height), Paint(Paint.FILTER_BITMAP_FLAG))
        blurred.recycle()
    } else {
        canvas.drawBitmap(src, 0f, 0f, null)
    }
    if (effects.dimPercent > 0) {
        canvas.drawColor(Color.argb(effects.dimPercent.coerceIn(0, 100) * 255 / 100, 0, 0, 0))
    }
    return out
}

/**
 * Cheap large-radius blur: shrink by [factor], box-blur the small copy three times (which
 * approximates a Gaussian), and let the caller scale it back up with filtering.
 */
internal fun blurredThumbnail(src: Bitmap, factor: Int): Bitmap {
    val w = (src.width / factor).coerceAtLeast(2)
    val h = (src.height / factor).coerceAtLeast(2)
    val small = Bitmap.createScaledBitmap(src, w, h, true)
    val px = IntArray(w * h)
    small.getPixels(px, 0, w, 0, 0, w, h)
    if (small !== src) small.recycle()
    val tmp = IntArray(px.size)
    repeat(3) {
        boxBlurPass(px, tmp, w, h, radius = 2, horizontal = true)
        boxBlurPass(tmp, px, w, h, radius = 2, horizontal = false)
    }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
}

private fun boxBlurPass(input: IntArray, output: IntArray, w: Int, h: Int, radius: Int, horizontal: Boolean) {
    val lines = if (horizontal) h else w
    val length = if (horizontal) w else h
    val window = radius * 2 + 1
    for (line in 0 until lines) {
        fun at(i: Int): Int {
            val c = i.coerceIn(0, length - 1)
            return if (horizontal) input[line * w + c] else input[c * w + line]
        }
        var r = 0
        var g = 0
        var b = 0
        for (i in -radius..radius) {
            val c = at(i)
            r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
        }
        for (i in 0 until length) {
            val idx = if (horizontal) line * w + i else i * w + line
            output[idx] = (0xFF shl 24) or ((r / window) shl 16) or ((g / window) shl 8) or (b / window)
            val add = at(i + radius + 1)
            val remove = at(i - radius)
            r += ((add shr 16) and 0xFF) - ((remove shr 16) and 0xFF)
            g += ((add shr 8) and 0xFF) - ((remove shr 8) and 0xFF)
            b += (add and 0xFF) - (remove and 0xFF)
        }
    }
}

private fun screenCrops(bitmapW: Int, bitmapH: Int, screens: List<Size>, focus: PointF): Map<Point, Rect> {
    val crops = LinkedHashMap<Point, Rect>()
    screens.forEach { s ->
        crops[Point(s.width, s.height)] = focusedCrop(bitmapW, bitmapH, s.width.toFloat() / s.height, focus)
        crops[Point(s.height, s.width)] = focusedCrop(bitmapW, bitmapH, s.height.toFloat() / s.width, focus)
    }
    return crops
}

/** Largest [aspect] crop of the bitmap, as close to centred on [focus] as the edges allow. */
internal fun focusedCrop(bitmapW: Int, bitmapH: Int, aspect: Float, focus: PointF): Rect {
    return if (bitmapW.toFloat() / bitmapH > aspect) {
        val w = (bitmapH * aspect).roundToInt().coerceIn(1, bitmapW)
        val left = (focus.x * bitmapW - w / 2f).roundToInt().coerceIn(0, bitmapW - w)
        Rect(left, 0, left + w, bitmapH)
    } else {
        val h = (bitmapW / aspect).roundToInt().coerceIn(1, bitmapH)
        val top = (focus.y * bitmapH - h / 2f).roundToInt().coerceIn(0, bitmapH - h)
        Rect(0, top, bitmapW, top + h)
    }
}

/**
 * Estimates where the subject of [bitmap] is, as fractions of its width and height.
 *
 * Photos with detectable faces centre on the faces. Everything else (most anime art, where
 * the platform face detector finds nothing) uses a saliency map from a small thumbnail: busy,
 * saturated detail scores high and flat backgrounds (sky, gradients, solid fills) score low,
 * with a mild pull towards the middle so a noisy border doesn't drag the crop off the subject.
 * Returns the centre when the image gives no clear signal.
 */
private const val FACE_HEADROOM = 0.08f
private const val SUBJECT_HEADROOM = 0.04f

/**
 * Upscale smarter: set from the "Enhance low-res images" setting. When on, images that have to
 * grow are enlarged in 2x steps and lightly sharpened instead of one big bilinear stretch.
 */
@Volatile var enhanceLowResImages: Boolean = true

/** Scales [src] to [w]x[h], stepping up 2x at a time when enlarging a lot (keeps edges cleaner). */
private fun scaleSmooth(src: Bitmap, w: Int, h: Int): Bitmap {
    if (!enhanceLowResImages || (w <= src.width * 1.05f && h <= src.height * 1.05f)) {
        return Bitmap.createScaledBitmap(src, w, h, true)
    }
    var cur = src
    while (cur.width * 2 < w && cur.height * 2 < h) {
        val next = Bitmap.createScaledBitmap(cur, cur.width * 2, cur.height * 2, true)
        if (cur !== src) cur.recycle()
        cur = next
    }
    val out = Bitmap.createScaledBitmap(cur, w, h, true)
    if (cur !== src && cur !== out) cur.recycle()
    return out
}

/**
 * Unsharp mask on [bmp] (returns a new bitmap; [bmp] is recycled). [amount] ~0.3–0.8: how much
 * edge contrast to add back after enlarging.
 */
private fun sharpen(bmp: Bitmap, amount: Float): Bitmap {
    val w = bmp.width
    val h = bmp.height
    if (w < 3 || h < 3) return bmp
    val px = IntArray(w * h)
    bmp.getPixels(px, 0, w, 0, 0, w, h)
    val out = IntArray(px.size)
    for (y in 0 until h) {
        val y0 = if (y == 0) 0 else y - 1
        val y1 = if (y == h - 1) h - 1 else y + 1
        for (x in 0 until w) {
            val x0 = if (x == 0) 0 else x - 1
            val x1 = if (x == w - 1) w - 1 else x + 1
            val c = px[y * w + x]
            // Cross-shaped blur: cheap and enough to find the edges.
            val n1 = px[y0 * w + x]; val n2 = px[y1 * w + x]; val n3 = px[y * w + x0]; val n4 = px[y * w + x1]
            var rgb = c and -0x1000000
            var shift = 16
            while (shift >= 0) {
                val v = (c shr shift) and 0xFF
                val blur = (v * 4 + ((n1 shr shift) and 0xFF) + ((n2 shr shift) and 0xFF) + ((n3 shr shift) and 0xFF) + ((n4 shr shift) and 0xFF)) / 8f
                rgb = rgb or ((v + (v - blur) * amount * 2f).roundToInt().coerceIn(0, 255) shl shift)
                shift -= 8
            }
            out[y * w + x] = rgb
        }
    }
    val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    result.setPixels(out, 0, w, 0, 0, w, h)
    bmp.recycle()
    return result
}

/** How much to sharpen after enlarging by [scale]: nothing near 1x, more for bigger jumps. */
private fun sharpenAmountFor(scale: Float): Float =
    if (!enhanceLowResImages || scale < 1.15f) 0f else ((scale - 1f) * 0.5f).coerceIn(0.2f, 0.7f)

fun findFocusPoint(bitmap: Bitmap): PointF {
    if (bitmap.width < 8 || bitmap.height < 8) return PointF(0.5f, 0.5f)
    return try {
        // Aim a little below the subject so it sits in the upper-middle of the crop: the natural
        // place for a face, and clear of the lock screen clock that sits over the top of it.
        val face = detectFaceCentre(bitmap)?.let { PointF(it.x, (it.y + FACE_HEADROOM).coerceAtMost(1f)) }
        val subject = if (face == null) subjectCentre(bitmap) else null
        val point = face ?: subject
            ?: saliencyCentre(bitmap).let { PointF(it.x, (it.y + SUBJECT_HEADROOM).coerceAtMost(1f)) }
        if (com.chrisalvis.rotato.BuildConfig.DEBUG) {
            val how = if (face != null) "face" else if (subject != null) "subject" else "saliency"
            android.util.Log.d("SmartCrop", "${bitmap.width}x${bitmap.height} focus=$how (%.2f, %.2f)".format(point.x, point.y))
        }
        point
    } catch (e: RuntimeException) {
        PointF(0.5f, 0.5f)
    }
}

/**
 * Where the main subject's head probably is, from ML Kit subject segmentation: the foreground
 * mask's horizontal centre, a third of the way down its bounding box. Unlike the face detector
 * it finds illustrated characters, animals and objects. Null when there's no clear subject, on
 * the main thread (the result has to be awaited), or when Play services can't run it.
 */
/**
 * The main subject of [bitmap] cut out on a transparent background (ML Kit subject
 * segmentation), at most [maxSide] pixels on its long side, for drawing over a depth clock.
 * Null when there's no clear subject or the model isn't available. Never on the main thread.
 */
fun subjectCutout(bitmap: Bitmap, maxSide: Int = 1280): Bitmap? {
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return null
    if (bitmap.width < 8 || bitmap.height < 8) return null
    val scale = maxSide.toFloat() / maxOf(bitmap.width, bitmap.height)
    val small = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1), true) else bitmap
    val segmenter = com.google.mlkit.vision.segmentation.subject.SubjectSegmentation.getClient(
        com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions.Builder()
            .enableForegroundBitmap()
            .build()
    )
    var task: com.google.android.gms.tasks.Task<*>? = null
    return try {
        val pending = segmenter.process(com.google.mlkit.vision.common.InputImage.fromBitmap(small, 0))
        task = pending
        val result = com.google.android.gms.tasks.Tasks.await(pending, 6, java.util.concurrent.TimeUnit.SECONDS)
        result.foregroundBitmap
    } catch (e: Exception) {
        null
    } finally {
        segmenter.close()
        if (small !== bitmap && task?.isComplete != false) small.recycle()
    }
}

private fun subjectCentre(bitmap: Bitmap): PointF? {
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return null
    val scale = 512f / maxOf(bitmap.width, bitmap.height)
    val small = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1), true) else bitmap
    val segmenter = com.google.mlkit.vision.segmentation.subject.SubjectSegmentation.getClient(
        com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions.Builder()
            .enableForegroundConfidenceMask()
            .build()
    )
    var task: com.google.android.gms.tasks.Task<*>? = null
    return try {
        val pending = segmenter.process(com.google.mlkit.vision.common.InputImage.fromBitmap(small, 0))
        task = pending
        val result = com.google.android.gms.tasks.Tasks.await(pending, 4, java.util.concurrent.TimeUnit.SECONDS)
        val mask = result.foregroundConfidenceMask ?: return null
        val w = small.width
        val h = small.height
        var minX = w; var maxX = -1; var minY = h; var maxY = -1
        var sumX = 0f; var weight = 0f
        mask.rewind()
        for (y in 0 until h) for (x in 0 until w) {
            val c = mask.get()
            if (c < 0.5f) continue
            sumX += x * c; weight += c
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
        }
        // Too small to be a subject, or the "subject" is the whole picture: let saliency decide.
        val area = weight / (w * h)
        if (maxX < 0 || area < 0.02f || area > 0.9f) return null
        PointF((sumX / weight / w).coerceIn(0f, 1f), ((minY + (maxY - minY) / 3f) / h).coerceIn(0f, 1f))
    } catch (e: Exception) {
        null
    } finally {
        segmenter.close()
        // After a timeout ML Kit may still be reading the bitmap; leave it to the GC then.
        if (small !== bitmap && task?.isComplete != false) small.recycle()
    }
}

private fun detectFaceCentre(bitmap: Bitmap): PointF? {
    val scale = 320f / maxOf(bitmap.width, bitmap.height)
    // FaceDetector needs an RGB_565 bitmap with an even width.
    val w = ((bitmap.width * scale).roundToInt().coerceAtLeast(2)) and 1.inv()
    val h = (bitmap.height * scale).roundToInt().coerceAtLeast(2)
    val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
    val rgb565 = small.copy(Bitmap.Config.RGB_565, false)
    if (small !== bitmap && small !== rgb565) small.recycle()
    try {
        val faces = arrayOfNulls<FaceDetector.Face>(4)
        val found = FaceDetector(w, h, faces.size).findFaces(rgb565, faces)
        var sumX = 0f
        var sumY = 0f
        var weight = 0f
        val mid = PointF()
        for (i in 0 until found) {
            val face = faces[i] ?: continue
            if (face.confidence() < 0.4f) continue
            face.getMidPoint(mid)
            // Weight by eye distance so the largest (closest) face dominates.
            val wt = face.eyesDistance()
            sumX += mid.x * wt
            sumY += mid.y * wt
            weight += wt
        }
        if (weight <= 0f) return null
        return PointF((sumX / weight / w).coerceIn(0f, 1f), (sumY / weight / h).coerceIn(0f, 1f))
    } finally {
        rgb565.recycle()
    }
}

private fun saliencyCentre(bitmap: Bitmap): PointF {
    val scale = 64f / maxOf(bitmap.width, bitmap.height)
    val w = (bitmap.width * scale).roundToInt().coerceAtLeast(4)
    val h = (bitmap.height * scale).roundToInt().coerceAtLeast(4)
    val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
    val px = IntArray(w * h)
    small.getPixels(px, 0, w, 0, 0, w, h)
    if (small !== bitmap) small.recycle()

    val luma = FloatArray(px.size)
    val sat = FloatArray(px.size)
    val hsv = FloatArray(3)
    for (i in px.indices) {
        val c = px[i]
        luma[i] = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
        Color.colorToHSV(c, hsv)
        sat[i] = hsv[1] * hsv[2]
    }
    val meanLuma = luma.average().toFloat()

    var sumX = 0.0
    var sumY = 0.0
    var total = 0.0
    var peak = 0.0
    for (y in 1 until h - 1) {
        for (x in 1 until w - 1) {
            val i = y * w + x
            val gradient = abs(luma[i + 1] - luma[i - 1]) + abs(luma[i + w] - luma[i - w])
            // Contrast against the image's overall tone picks out a subject on a plain backdrop.
            val contrast = abs(luma[i] - meanLuma) / 255f
            val dx = (x + 0.5f) / w - 0.5f
            val dy = (y + 0.5f) / h - 0.5f
            val centreBias = exp(-(dx * dx + dy * dy) / 0.18f)
            val energy = (gradient / 255f + 0.5f * contrast) * (0.4f + sat[i]) * centreBias
            val e = (energy * energy).toDouble()
            sumX += (x + 0.5) * e
            sumY += (y + 0.5) * e
            total += e
            if (e > peak) peak = e
        }
    }
    if (total <= 0.0 || peak <= 0.0) return PointF(0.5f, 0.5f)
    val fx = (sumX / total / w).toFloat()
    val fy = (sumY / total / h).toFloat()
    // The centre bias compresses the weighted mean towards the middle; stretch it back out.
    return PointF((0.5f + (fx - 0.5f) * 1.5f).coerceIn(0f, 1f), (0.5f + (fy - 0.5f) * 1.5f).coerceIn(0f, 1f))
}

/**
 * WallpaperManager.setBitmapWithCrops (API 35) via reflection: it is gated behind the platform's
 * multi-crop flag, so it is only used when the device reports that flag enabled. Returns false
 * when unavailable so the caller falls back to plain setBitmap.
 */
private fun setBitmapWithCrops(wm: WallpaperManager, bitmap: Bitmap, crops: Map<Point, Rect>, which: Int): Boolean {
    return try {
        val enabled = WallpaperManager::class.java.getMethod("isMultiCropEnabled").invoke(null) as? Boolean
        if (enabled != true) return false
        WallpaperManager::class.java
            .getMethod("setBitmapWithCrops", Bitmap::class.java, Map::class.java, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(wm, bitmap, crops, true, which)
        true
    } catch (e: InvocationTargetException) {
        Log.w("ImageUtils", "setBitmapWithCrops failed, falling back to setBitmap", e.targetException)
        false
    } catch (e: ReflectiveOperationException) {
        false
    } catch (e: RuntimeException) {
        false
    }
}

fun loadScaledBitmap(context: Context, path: String): Bitmap? {
    val target = wallpaperTargetSize(context)
    val boundsOnly = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, boundsOnly)
    val rotation = exifRotationDegrees(path)
    // Compare against the image's displayed orientation, not its stored one.
    val swap = rotation == 90 || rotation == 270
    var sampleSize = 1
    var w = if (swap) boundsOnly.outHeight else boundsOnly.outWidth
    var h = if (swap) boundsOnly.outWidth else boundsOnly.outHeight
    while (w / 2 >= target.width && h / 2 >= target.height) {
        w /= 2; h /= 2; sampleSize *= 2
    }
    val decoded = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sampleSize })
        ?: return null
    if (rotation == 0) return decoded
    val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
    val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    if (rotated !== decoded) decoded.recycle()
    return rotated
}

/** Camera photos are often stored sideways with an EXIF hint; BitmapFactory ignores it. */
private fun exifRotationDegrees(path: String): Int = try {
    rotationOf(ExifInterface(path))
} catch (e: Exception) {
    0
}

internal fun exifRotationDegrees(stream: java.io.InputStream): Int = try {
    rotationOf(ExifInterface(stream))
} catch (e: Exception) {
    0
}

private fun rotationOf(exif: ExifInterface): Int =
    when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }
