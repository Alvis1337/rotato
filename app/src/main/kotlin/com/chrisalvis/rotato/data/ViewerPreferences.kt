package com.chrisalvis.rotato.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/** How the full-screen image viewers behave, and how Discover's slideshow / one-handed mode is set up. */
data class ViewerSettings(
    /** Controls hidden with a tap stay hidden while swiping to the next image. */
    val keepChromeHidden: Boolean = true,
    /** Slideshow auto-advance in seconds; 0 means no timer (one-handed browsing only). */
    val slideshowIntervalSecs: Int = 5,
    /** Which side the slideshow's thumb controls sit on. */
    val controlsOnLeft: Boolean = false,
    /** In slideshow, a tap near the left or right edge goes back or forward. */
    val tapEdgesToTurn: Boolean = true,
    /** Extra buttons in the slideshow's thumb controls: [ACTION_SAVE], [ACTION_SKIP], [ACTION_SET]. */
    val slideshowActions: Set<String> = setOf(ACTION_SAVE, ACTION_SKIP),
) {
    companion object {
        const val ACTION_SAVE = "save"
        const val ACTION_SKIP = "skip"
        const val ACTION_SET = "set"
        val INTERVAL_OPTIONS = listOf(0, 3, 5, 10, 30)
    }
}

class ViewerPreferences(private val context: Context) {
    val settings: Flow<ViewerSettings> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { read(it) }

    suspend fun update(transform: (ViewerSettings) -> ViewerSettings) {
        context.dataStore.edit { prefs ->
            val next = transform(read(prefs))
            prefs[KEEP_CHROME_HIDDEN] = next.keepChromeHidden
            prefs[SLIDESHOW_INTERVAL] = next.slideshowIntervalSecs
            prefs[CONTROLS_ON_LEFT] = next.controlsOnLeft
            prefs[TAP_EDGES] = next.tapEdgesToTurn
            prefs[SLIDESHOW_ACTIONS] = next.slideshowActions
        }
    }

    private fun read(prefs: Preferences): ViewerSettings {
        val d = ViewerSettings()
        return ViewerSettings(
            keepChromeHidden = prefs[KEEP_CHROME_HIDDEN] ?: d.keepChromeHidden,
            slideshowIntervalSecs = prefs[SLIDESHOW_INTERVAL] ?: d.slideshowIntervalSecs,
            controlsOnLeft = prefs[CONTROLS_ON_LEFT] ?: d.controlsOnLeft,
            tapEdgesToTurn = prefs[TAP_EDGES] ?: d.tapEdgesToTurn,
            slideshowActions = prefs[SLIDESHOW_ACTIONS] ?: d.slideshowActions,
        )
    }

    private companion object {
        val KEEP_CHROME_HIDDEN = booleanPreferencesKey("viewer_keep_chrome_hidden")
        val SLIDESHOW_INTERVAL = intPreferencesKey("viewer_slideshow_interval_secs")
        val CONTROLS_ON_LEFT = booleanPreferencesKey("viewer_slideshow_controls_left")
        val TAP_EDGES = booleanPreferencesKey("viewer_slideshow_tap_edges")
        val SLIDESHOW_ACTIONS = stringSetPreferencesKey("viewer_slideshow_actions")
    }
}
