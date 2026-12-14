package com.chrisalvis.rotato.data

import kotlin.math.abs

enum class MinResolution(val label: String, val width: Int, val height: Int) {
    ANY("Any", 0, 0),
    HD("HD (1280×720)", 1280, 720),
    FHD("FHD (1920×1080)", 1920, 1080),
    QHD("QHD (2560×1440)", 2560, 1440),
    UHD("4K (3840×2160)", 3840, 2160),
    MY_PHONE("My Phone", -1, -1),
}

enum class AspectRatio(
    val label: String,
    val wallhavenKey: String,
    val widthParts: Int,
    val heightParts: Int,
) {
    ANY("Any", "", 0, 0),
    ULTRAWIDE("Ultrawide (21:9)", "21x9", 21, 9),
    WIDE("Wide (16:9)", "16x9", 16, 9),
    WIDE_10("Wide (16:10)", "16x10", 16, 10),
    STANDARD("Standard (4:3)", "4x3", 4, 3),
    PORTRAIT("Portrait (9:16)", "9x16", 9, 16),
    MY_PHONE("My Phone", "", -1, -1),
}

data class BrainrotFilters(
    val minResolution: MinResolution = MinResolution.ANY,
    val aspectRatio: AspectRatio = AspectRatio.ANY,
    val phoneWidthParts: Int = 0,
    val phoneHeightParts: Int = 0,
    /**
     * Foldables: width/height of the widest screen (the inner panel). When set, "My Phone"
     * accepts anything from the narrowest screen's ratio up to this one, since such an image
     * fills both screens. 0 on single-screen phones.
     */
    val phoneMaxAspect: Float = 0f,
    val phoneScreenWidth: Int = 0,
    val phoneScreenHeight: Int = 0,
    val useMalFilter: Boolean = true,
    /**
     * Set at fetch time when the MAL filter is driving Discover (linked list, no manual search):
     * general-purpose sources such as Wallhaven then search their anime category only, so the
     * "" filler query doesn't mix in sports, celebrity or car photos.
     */
    val animeOnly: Boolean = false,
    /** If true, space-separated tags are OR'd (any match) instead of AND'd (all must match). */
    val matchAny: Boolean = false,
    /** Discover's "Videos only": everything that isn't a video is left out. */
    val videoOnly: Boolean = false,
    /**
     * Set at fetch time, never saved: blocked tags (blacklist, "Never" tiers) in the order to try
     * sending them to the site as `-tag` excludes. Sites that take excludes send as many as their
     * tag limit leaves room for; the rest are still filtered out on the phone. Without this a long
     * Never list meant pages came back mostly blocked and Discover ran dry.
     */
    val serverExcludeTags: List<String> = emptyList(),
) {
    /**
     * Smallest image that still looks sharp on the wallpaper canvas ("My Phone" resolution):
     * 10% under the canvas, since that little upscaling isn't visible.
     */
    val phoneMinWidth: Int get() = (phoneScreenWidth * 0.9f).toInt()
    val phoneMinHeight: Int get() = (phoneScreenHeight * 0.9f).toInt()

    /** Both "My Phone" filters on: images shaped and sized to fill every screen. */
    val isFoldFriendly: Boolean
        get() = aspectRatio == AspectRatio.MY_PHONE && minResolution == MinResolution.MY_PHONE
}

/**
 * Returns true if a post's dimensions satisfy the resolution and ratio filters. These are
 * wallpaper-fit filters, so they apply to images only: almost no video is uploaded at wallpaper
 * size or shape (a Fold's "My Phone" bar is about 2000x2100 and near-square, while video is
 * mostly 16:9 at 1080p), and applying them used to hide every video from Discover.
 */
fun BrainrotFilters.matches(width: Int, height: Int, isVideo: Boolean = false): Boolean {
    if (videoOnly && !isVideo) return false
    if (isVideo) return true
    if (width <= 0 || height <= 0) return true // unknown dimensions — let it through
    when (minResolution) {
        MinResolution.ANY -> Unit
        MinResolution.MY_PHONE -> {
            if (phoneScreenWidth > 0 && phoneScreenHeight > 0) {
                if (width < phoneMinWidth || height < phoneMinHeight) return false
            }
        }
        else -> if (width < minResolution.width || height < minResolution.height) return false
    }
    when (aspectRatio) {
        AspectRatio.ANY -> Unit
        AspectRatio.MY_PHONE -> {
            if (phoneWidthParts > 0 && phoneHeightParts > 0) {
                val expected = phoneWidthParts.toDouble() / phoneHeightParts
                val actual = width.toDouble() / height
                if (phoneMaxAspect > expected) {
                    if (actual < expected * 0.95 || actual > phoneMaxAspect * 1.05) return false
                } else if (abs(actual - expected) / expected > 0.05) return false
            }
        }
        else -> {
            val expected = aspectRatio.widthParts.toDouble() / aspectRatio.heightParts
            val actual = width.toDouble() / height
            if (abs(actual - expected) / expected > 0.05) return false
        }
    }
    return true
}
