package com.chrisalvis.rotato.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NavigateBefore
import androidx.compose.material.icons.automirrored.filled.NavigateNext
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.chrisalvis.rotato.data.ViewerSettings

// Slideshow / one-handed mode for Discover's viewer: the usual top and bottom bars step aside and a
// small cluster of buttons sits in the bottom corner under the thumb. It can auto-advance on a timer,
// or (timer off) just be a one-handed way to browse. Everything about it is set from its tune button.

private val SlideGlass = Color.Black.copy(alpha = 0.45f)

/**
 * The thumb cluster: the chosen extra actions stacked along the edge, and under them back,
 * play/pause (with the time to the next image as a ring) and forward. Prev/next stay in reading
 * order whichever side the cluster sits on.
 */
@Composable
internal fun SlideshowControls(
    settings: ViewerSettings,
    playing: Boolean,
    /** Time to the next image, 0 to 1; read only while drawing. */
    progress: () -> Float,
    saved: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onTogglePlay: () -> Unit,
    onSave: () -> Unit,
    onSkip: () -> Unit,
    liked: Boolean,
    /** Null for a picture with no tags to learn from. */
    onLike: (() -> Unit)?,
    onSet: () -> Unit,
    onSettings: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val timed = settings.slideshowIntervalSecs > 0
    val edge = if (settings.controlsOnLeft) Alignment.Start else Alignment.End
    Column(
        horizontalAlignment = edge,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 20.dp),
    ) {
        SlideButton(Icons.Default.Close, "Exit slideshow", onExit, size = 40.dp)
        SlideButton(Icons.Default.Tune, "Slideshow settings", onSettings, size = 40.dp)
        if (ViewerSettings.ACTION_SET in settings.slideshowActions) {
            SlideButton(Icons.Outlined.Wallpaper, "Set as wallpaper", onSet)
        }
        if (ViewerSettings.ACTION_SAVE in settings.slideshowActions) {
            SlideButton(if (saved) Icons.Default.Bookmark else Icons.Default.BookmarkBorder, if (saved) "Saved" else "Save", onSave)
        }
        if (ViewerSettings.ACTION_SKIP in settings.slideshowActions) {
            if (onLike != null) SlideButton(Icons.Default.ThumbUp, if (liked) "Liked" else "Like", onLike, active = liked)
            SlideButton(Icons.Default.ThumbDown, "Not for me", onSkip)
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SlideButton(Icons.AutoMirrored.Filled.NavigateBefore, "Previous", onPrev)
            if (timed) {
                Box(contentAlignment = Alignment.Center) {
                    SlideButton(
                        if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        if (playing) "Pause" else "Play",
                        onTogglePlay,
                        size = 64.dp,
                    )
                    if (playing) {
                        CircularProgressIndicator(
                            progress = progress,
                            strokeWidth = 3.dp,
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = Color.Transparent,
                            modifier = Modifier.size(64.dp),
                        )
                    }
                }
            }
            SlideButton(Icons.AutoMirrored.Filled.NavigateNext, "Next", onNext, size = if (timed) 52.dp else 64.dp)
        }
    }
}

@Composable
private fun SlideButton(icon: ImageVector, label: String, onClick: () -> Unit, size: Dp = 52.dp, active: Boolean = false) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (active) MaterialTheme.colorScheme.primary else SlideGlass)
            .clickable(onClickLabel = label, onClick = onClick),
    ) {
        Icon(icon, contentDescription = label, tint = if (active) MaterialTheme.colorScheme.onPrimary else Color.White, modifier = Modifier.size(size * 0.46f))
    }
}

/** Everything configurable about the slideshow, plus the viewer-wide "keep controls hidden" switch. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SlideshowSettingsSheet(
    settings: ViewerSettings,
    onChange: ((ViewerSettings) -> ViewerSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            verticalArrangement = Arrangement.spacedBy(20.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
        ) {
            Text("Slideshow", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

            SettingGroup("Next image every") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ViewerSettings.INTERVAL_OPTIONS.forEach { secs ->
                        FilterChip(
                            selected = settings.slideshowIntervalSecs == secs,
                            onClick = { onChange { it.copy(slideshowIntervalSecs = secs) } },
                            label = { Text(if (secs == 0) "Off (swipe yourself)" else "${secs}s") },
                        )
                    }
                }
            }

            SettingGroup("Controls on the") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = settings.controlsOnLeft,
                        onClick = { onChange { it.copy(controlsOnLeft = true) } },
                        label = { Text("Left") },
                    )
                    FilterChip(
                        selected = !settings.controlsOnLeft,
                        onClick = { onChange { it.copy(controlsOnLeft = false) } },
                        label = { Text("Right") },
                    )
                }
            }

            SettingGroup("Buttons") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        ViewerSettings.ACTION_SAVE to "Save",
                        ViewerSettings.ACTION_SKIP to "Like and Not for me",
                        ViewerSettings.ACTION_SET to "Set wallpaper",
                    ).forEach { (key, label) ->
                        val on = key in settings.slideshowActions
                        FilterChip(
                            selected = on,
                            onClick = {
                                onChange { s -> s.copy(slideshowActions = if (on) s.slideshowActions - key else s.slideshowActions + key) }
                            },
                            label = { Text(label) },
                        )
                    }
                }
            }

            SwitchRow(
                title = "Tap the edges to turn",
                subtitle = "A tap near the left or right edge of a picture goes back or forward",
                checked = settings.tapEdgesToTurn,
                onCheckedChange = { v -> onChange { it.copy(tapEdgesToTurn = v) } },
            )
            SwitchRow(
                title = "Keep controls hidden while swiping",
                subtitle = "In every viewer: once you tap them away, they stay away on the next image",
                checked = settings.keepChromeHidden,
                onCheckedChange = { v -> onChange { it.copy(keepChromeHidden = v) } },
            )
        }
    }
}

@Composable
private fun SettingGroup(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium)
        content()
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
