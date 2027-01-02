package com.chrisalvis.rotato.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * The "Learn what I like" switch, and the ranking bonus for sharp images. What's been learned is
 * in [TasteStore], which never leaves the phone.
 */
class LearnedTaste(private val context: Context) {

    val forYouEnabled: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[FOR_YOU_KEY] ?: true }

    suspend fun setForYouEnabled(enabled: Boolean) {
        context.dataStore.edit { it[FOR_YOU_KEY] = enabled }
    }

    /**
     * Deletes the tag scores kept here before [TasteStore]. Nothing reads them any more, and the
     * settings file they're in goes into Android's cloud backup.
     */
    suspend fun dropOldScores() {
        val has = context.dataStore.data.catch { emit(emptyPreferences()) }.first().contains(OLD_SCORES_KEY)
        if (has) context.dataStore.edit { it.remove(OLD_SCORES_KEY) }
    }

    companion object {
        private val OLD_SCORES_KEY = stringPreferencesKey("learned_tag_weights")
        private val FOR_YOU_KEY = booleanPreferencesKey("discover_for_you")

        /** Bonus for images that will look good as a wallpaper here: high resolution, and filling both Fold screens when relevant. */
        fun sharpness(wp: BrainrotWallpaper, foldCanvas: WallpaperCanvas?): Float {
            val (w, h) = wp.resolution.lowercase().split('x', '×').mapNotNull { it.trim().toIntOrNull() }
                .let { if (it.size == 2) it[0] to it[1] else 0 to 0 }
            val longSide = maxOf(w, h)
            val resBonus = when {
                longSide >= 3840 -> 1.2f
                longSide >= 2560 -> 0.7f
                longSide >= 1920 -> 0.3f
                longSide in 1..999 -> -0.8f
                else -> 0f
            }
            return resBonus + if (foldCanvas != null && w > 0 && isFoldFriendly(w, h, foldCanvas)) 1.5f else 0f
        }
    }
}
