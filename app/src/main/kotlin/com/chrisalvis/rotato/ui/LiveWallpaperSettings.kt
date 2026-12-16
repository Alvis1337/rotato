package com.chrisalvis.rotato.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.chrisalvis.rotato.live.LiveWallpaper

/**
 * Turns on Rotato's live wallpaper and its extras. Everything here is stored on the device by
 * [LiveWallpaper]; the toggles take effect on the home screen straight away.
 */
@Composable
internal fun LiveWallpaperSection() {
    val context = LocalContext.current
    var active by remember { mutableStateOf(LiveWallpaper.isActive(context)) }
    LifecycleResumeEffect(Unit) {
        active = LiveWallpaper.isActive(context)
        onPauseOrDispose { }
    }
    var crossfade by remember { mutableStateOf(LiveWallpaper.fadeMs(context) > 0) }
    var drift by remember { mutableStateOf(LiveWallpaper.drift(context)) }
    var parallax by remember { mutableStateOf(LiveWallpaper.parallax(context)) }
    var doubleTap by remember { mutableStateOf(LiveWallpaper.doubleTap(context)) }
    var followSun by remember { mutableStateOf(LiveWallpaper.followSun(context)) }
    var batteryAware by remember { mutableStateOf(LiveWallpaper.batteryAware(context)) }
    var depthClock by remember { mutableStateOf(LiveWallpaper.depthClock(context)) }
    var unlockEvery by remember { mutableStateOf(LiveWallpaper.unlockEvery(context)) }

    SettingsSection(title = "Live Wallpaper") {
        Text(
            if (active) "On. Wallpapers crossfade in, each screen is framed on its own, and videos from Discover can be set as wallpapers."
            else "Rotato can run as a live wallpaper: smooth crossfades, per-screen framing when you fold and unfold on any Android version, and video wallpapers.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val open = {
            try {
                context.startActivity(LiveWallpaper.pickerIntent(context))
            } catch (e: ActivityNotFoundException) {
                try {
                    context.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    Toast.makeText(context, "Pick Rotato under Wallpaper › Live wallpapers", Toast.LENGTH_LONG).show()
                } catch (_: ActivityNotFoundException) { }
            }
        }
        if (active) {
            OutlinedButton(onClick = open, modifier = Modifier.fillMaxWidth()) { Text("Preview live wallpaper") }
        } else {
            Button(onClick = open, modifier = Modifier.fillMaxWidth()) { Text("Use Rotato live wallpaper") }
        }
        SettingsToggleRow(
            title = "Crossfade",
            subtitle = "Blend into each new wallpaper instead of switching instantly",
            checked = crossfade,
            onCheckedChange = { crossfade = it; LiveWallpaper.setFadeMs(context, if (it) 900L else 0L) },
        )
        SettingsToggleRow(
            title = "Living stills",
            subtitle = "A very slow zoom and drift so still images never look frozen",
            checked = drift,
            onCheckedChange = { drift = it; LiveWallpaper.setDrift(context, it) },
        )
        SettingsToggleRow(
            title = "Tilt parallax",
            subtitle = "The image shifts a little as you tilt the phone, like a window. Uses the motion sensor only while the home screen is showing",
            checked = parallax,
            onCheckedChange = { parallax = it; LiveWallpaper.setParallax(context, it) },
        )
        SettingsToggleRow(
            title = "Double-tap for next",
            subtitle = "Double-tap an empty spot on the home screen to skip to the next wallpaper",
            checked = doubleTap,
            onCheckedChange = { doubleTap = it; LiveWallpaper.setDoubleTap(context, it) },
        )
        SettingsToggleRow(
            title = "Follow the sun",
            subtitle = "A warm golden-hour glow around sunrise and sunset, and a soft dim blue tint at night that's easier on the eyes",
            checked = followSun,
            onCheckedChange = { followSun = it; LiveWallpaper.setFollowSun(context, it) },
        )
        SettingsToggleRow(
            title = "Depth clock",
            subtitle = "A big clock on the home screen that sits behind the person or character in the picture. Hidden on the lock screen, which has its own clock",
            checked = depthClock,
            onCheckedChange = { depthClock = it; LiveWallpaper.setDepthClock(context, it) },
        )
        SettingsDropdown(
            label = "Change on unlock",
            description = "A new wallpaper every few times you unlock the phone, on top of the usual schedule. Needs the live wallpaper on",
            items = listOf(0, 1, 3, 5, 10),
            selectedLabel = unlockLabel(unlockEvery),
            itemLabel = ::unlockLabel,
            onSelect = { unlockEvery = it; LiveWallpaper.setUnlockEvery(context, it) },
        )
        SettingsToggleRow(
            title = "Save battery",
            subtitle = "In Battery Saver, or under ${LiveWallpaper.LOW_BATTERY_PERCENT}% and unplugged, videos hold a still frame and stills stop moving. Back to normal when you charge",
            checked = batteryAware,
            onCheckedChange = { batteryAware = it; LiveWallpaper.setBatteryAware(context, it) },
        )
    }
}

private fun unlockLabel(n: Int): String = when (n) {
    0 -> "Off"
    1 -> "Every unlock"
    else -> "Every $n unlocks"
}
