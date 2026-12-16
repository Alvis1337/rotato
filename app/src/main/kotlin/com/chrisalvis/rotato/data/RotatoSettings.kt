package com.chrisalvis.rotato.data

enum class WallpaperTarget(val label: String) {
    HOME_ONLY("Home screen only"),
    LOCK_ONLY("Lock screen only"),
    BOTH("Home & lock screen")
}

enum class WallpaperFit(val label: String) {
    SMART("Smart fill (crop around the subject)"),
    FILL("Fill (centre crop)"),
    FIT("Fit (letterbox)"),
    BLUR_FIT("Fit on a blurred copy (no black bars)"),
    STRETCH("Stretch"),
}

enum class VideoPreviewMode(val label: String, val description: String) {
    AUTOPLAY("Autoplay previews", "Video posts play muted while scrolling, like a reel"),
    STATIC("Static thumbnail", "Video posts show a still frame with a play icon until tapped"),
    OFF("Off", "Never load video previews in grids — saves data/battery"),
}

data class RotatoSettings(
    val isEnabled: Boolean = false,
    val intervalMinutes: Int = 60,
    val shuffleMode: Boolean = true,
    val currentIndex: Int = 0,
    val wallpaperTarget: WallpaperTarget = WallpaperTarget.BOTH,
    val wallpaperFit: WallpaperFit = WallpaperFit.SMART,
    val videoPreviewMode: VideoPreviewMode = VideoPreviewMode.AUTOPLAY,
    val wallpaperEffects: WallpaperEffects = WallpaperEffects(),
)

/**
 * Effects baked into the home screen wallpaper so icons and widgets stay readable over busy art.
 * [blur] is 0 (off), 1 (soft) or 2 (strong); [dimPercent] darkens by 0 to 60 percent. The lock
 * screen keeps the untouched image unless [onLockScreen] is set.
 */
data class WallpaperEffects(
    val blur: Int = 0,
    val dimPercent: Int = 0,
    val onLockScreen: Boolean = false,
) {
    val isNone: Boolean get() = blur <= 0 && dimPercent <= 0
}

enum class RotationInterval(val minutes: Int, val label: String) {
    FIFTEEN(15, "15 min"),
    THIRTY(30, "30 min"),
    ONE_HOUR(60, "1 hour"),
    TWO_HOURS(120, "2 hours"),
    FOUR_HOURS(240, "4 hours"),
    EIGHT_HOURS(480, "8 hours"),
    TWELVE_HOURS(720, "12 hours"),
    ONE_DAY(1440, "Daily")
}

data class AutoPauseSettings(
    val nightEnabled: Boolean = false,
    val nightStartHour: Int = 22,
    val nightEndHour: Int = 7,
    val chargingEnabled: Boolean = false,
    val rotateScreenOn: Boolean = true,
) {
    fun isInNightWindow(hour: Int): Boolean {
        if (!nightEnabled || nightStartHour == nightEndHour) return false
        return if (nightStartHour > nightEndHour) {
            hour >= nightStartHour || hour < nightEndHour
        } else {
            hour >= nightStartHour && hour < nightEndHour
        }
    }
}
