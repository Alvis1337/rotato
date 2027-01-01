package com.chrisalvis.rotato.worker

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.chrisalvis.rotato.MainActivity
import com.chrisalvis.rotato.R
import com.chrisalvis.rotato.RotatoApp
import com.chrisalvis.rotato.data.BrainrotWallpaper
import com.chrisalvis.rotato.data.LocalList
import com.chrisalvis.rotato.data.LocalListsPreferences
import com.chrisalvis.rotato.data.RotatoPreferences
import com.chrisalvis.rotato.data.WallpaperHistoryItem
import com.chrisalvis.rotato.data.historyFromJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

class FavoriteWallpaperReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val (title, text) = saveCurrent(context)
                postConfirmation(context, title, text)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun postConfirmation(context: Context, title: String, text: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        val openIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(context, RotatoApp.CHANNEL_WALLPAPER_SET)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        nm.notify(NOTIF_ID_FAVORITED, notif)
    }

    companion object {
        const val FAVORITES_LIST_NAME = "Favorites"
        private const val NOTIF_ID_FAVORITED = 1003

        /** Saves the wallpaper on screen to Favorites; returns a (title, text) to show the person. */
        suspend fun saveCurrent(context: Context): Pair<String, String> {
            val prefs = RotatoPreferences(context)
            val listsPrefs = LocalListsPreferences(context)
            val history = historyFromJson(prefs.historyJson.first())
            val current = history.firstOrNull()
            val lastThumbUrl = prefs.lastWallpaperThumbUrl.first()
            val lastFullUrl = prefs.lastWallpaperFullUrl.first()
            val lastSource = prefs.lastWallpaperSource.first()
            val wallpaper = if (current != null) {
                wallpaperFromUrls(
                    thumbUrl = lastThumbUrl.ifBlank { current.thumbUrl },
                    fullUrl = lastFullUrl.ifBlank { current.fullUrl },
                    source = lastSource.ifBlank { current.source },
                    pageUrl = current.pageUrl,
                    tags = current.tags,
                    isNsfw = current.isNsfw,
                )
            } else {
                wallpaperFromUrls(
                    thumbUrl = lastThumbUrl,
                    fullUrl = lastFullUrl,
                    source = lastSource,
                )
            }

            return when {
                wallpaper == null -> "Nothing to save" to "Wallpaper details are unavailable"
                saveWallpaperToFavorites(listsPrefs, wallpaper) -> "Saved to Favorites!" to "Added to your Favorites collection"
                else -> "Already in Favorites" to "This wallpaper is already saved"
            }
        }

        suspend fun saveWallpaperToFavorites(
            listsPrefs: LocalListsPreferences,
            wallpaper: BrainrotWallpaper,
        ): Boolean {
            // Don't copy an image out of a locked collection into the (unlocked) Favorites list.
            val lockedIds = listsPrefs.lists.first().filter { it.isLocked }.mapTo(HashSet()) { it.id }
            if (lockedIds.isNotEmpty() && listsPrefs.allWallpapers.first().any {
                    it.listId in lockedIds && (it.sourceId == wallpaper.id || (wallpaper.fullUrl.isNotBlank() && it.fullUrl == wallpaper.fullUrl))
                }) return false
            val favorites = getOrCreateFavoritesList(listsPrefs)
            return listsPrefs.addWallpaper(favorites.id, wallpaper, explicit = true)
        }

        fun wallpaperFromHistory(item: WallpaperHistoryItem): BrainrotWallpaper? = wallpaperFromUrls(
            thumbUrl = item.thumbUrl,
            fullUrl = item.fullUrl,
            source = item.source,
            pageUrl = item.pageUrl,
            tags = item.tags,
            isNsfw = item.isNsfw,
        )

        fun wallpaperFromUrls(
            thumbUrl: String,
            fullUrl: String,
            source: String,
            pageUrl: String = "",
            tags: List<String> = emptyList(),
            isNsfw: Boolean = false,
        ): BrainrotWallpaper? {
            val resolvedFullUrl = fullUrl.ifBlank { thumbUrl }.trim()
            val resolvedThumbUrl = thumbUrl.ifBlank { resolvedFullUrl }.trim()
            val resolvedSource = source.ifBlank { "local" }
            val sourceId = favoriteSourceId(resolvedSource, resolvedFullUrl, resolvedThumbUrl)
            if (sourceId.isBlank() || resolvedFullUrl.isBlank()) return null
            return BrainrotWallpaper(
                id = sourceId,
                source = resolvedSource,
                thumbUrl = resolvedThumbUrl,
                sampleUrl = resolvedThumbUrl,
                fullUrl = resolvedFullUrl,
                resolution = "",
                pageUrl = pageUrl,
                tags = tags,
                isNsfw = isNsfw,
            )
        }

        private suspend fun getOrCreateFavoritesList(listsPrefs: LocalListsPreferences): LocalList {
            return listsPrefs.lists.first().firstOrNull { it.name.equals(FAVORITES_LIST_NAME, ignoreCase = true) }
                ?: listsPrefs.createList(FAVORITES_LIST_NAME)
                // Race condition: if createList returned null, another coroutine just created it
                ?: listsPrefs.lists.first().first { it.name.equals(FAVORITES_LIST_NAME, ignoreCase = true) }
        }

        private fun favoriteSourceId(source: String, fullUrl: String, thumbUrl: String): String {
            val key = fullUrl.ifBlank { thumbUrl }
            return if (source == "local" || source == "device") {
                File(key).nameWithoutExtension
            } else {
                key
            }
        }
    }
}
