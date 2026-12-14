package com.chrisalvis.rotato.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chrisalvis.rotato.data.ViewerPreferences
import com.chrisalvis.rotato.data.ViewerSettings
import kotlin.math.abs

internal enum class ViewerSwipe { Up, Down, Sideways }

/**
 * Which way a one-finger drag on a full-screen viewer is going, once it has moved [slop] on either
 * axis (null until then). The pager claims a drag as soon as it moves [slop] sideways, and this runs
 * first on the same touch event, so whatever it says wins.
 *
 * A thumb swiping up moves in an arc, so up wins unless the drag is flatter than about 30 degrees.
 * Before, any sideways drift past the slop (while up still needed twice that) became a page swipe.
 * Down closes the viewer, so it keeps needing a clearly vertical drag; the arc in between pages.
 */
internal fun classifyViewerSwipe(dx: Float, dy: Float, slop: Float): ViewerSwipe? {
    val ax = abs(dx)
    val ay = abs(dy)
    if (ax < slop && ay < slop) return null
    return when {
        dy < 0f && ay >= ax * UP_BIAS -> ViewerSwipe.Up
        dy > 0f && ay > ax -> ViewerSwipe.Down
        else -> ViewerSwipe.Sideways
    }
}

/** tan(30°): an upward drag steeper than this opens the details. */
private const val UP_BIAS = 0.58f

@Composable
internal fun rememberViewerPreferences(): ViewerPreferences {
    val context = LocalContext.current.applicationContext
    return remember(context) { ViewerPreferences(context) }
}

@Composable
internal fun ViewerPreferences.collectSettings(): State<ViewerSettings> =
    settings.collectAsStateWithLifecycle(initialValue = ViewerSettings())
