package com.chrisalvis.rotato.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Keeps a [MalWatchingConfig] collection in step with MyAnimeList (the Watching list, or this
 * season's most popular shows): a show you start, or that joins the season's top, gets its art
 * gathered (through the same fill as every other collection, so Never tags and blocked images
 * apply), and a show you finish, drop or pause, or that falls out of the top, has its images
 * taken out.
 *
 * Images are tied to a show by its series tag, the tag they were searched with. An image that
 * also carries the tag of a show still being watched stays, and images saved into the collection
 * by hand that carry no show's tag are left alone.
 */
object MalWatchingSync {

    data class Outcome(val added: Int, val removed: Int, val newShows: List<String>, val finishedShows: List<String>) {
        fun message(name: String): String {
            val parts = buildList {
                if (newShows.isNotEmpty()) add("started ${names(newShows)}")
                if (finishedShows.isNotEmpty()) add("dropped ${names(finishedShows)}")
                if (added > 0) add("added $added image${if (added != 1) "s" else ""}")
                if (removed > 0) add("removed $removed")
            }
            return if (parts.isEmpty()) "\"$name\" is up to date"
            else "\"$name\": " + parts.joinToString(", ")
        }

        private fun names(titles: List<String>) =
            if (titles.size <= 2) titles.joinToString(" and ") else "${titles.take(2).joinToString(", ")} and ${titles.size - 2} more"
    }

    /** Background syncs wait this long between runs; a sync the user asks for always runs. */
    private const val BACKGROUND_INTERVAL_MS = 6 * 60 * 60 * 1000L

    private val lock = Mutex()

    /** Syncs every Watching collection whose last sync is older than [BACKGROUND_INTERVAL_MS]. */
    suspend fun syncDue(context: Context) {
        if (!MalPreferences(context).isLoggedIn.first()) return
        val now = System.currentTimeMillis()
        LocalListsPreferences(context).lists.first()
            .filter { it.malWatching != null && now - it.malWatching.lastSyncMs >= BACKGROUND_INTERVAL_MS }
            .forEach { list ->
                runCatching { sync(context, list.id) }
                    .onFailure { Log.w("MalWatchingSync", "Background sync failed for ${list.name}", it) }
            }
    }

    /** Syncs one Watching collection now. Throws if MAL can't be reached or the list is gone. */
    suspend fun sync(context: Context, listId: String): Outcome = lock.withLock {
        val lists = LocalListsPreferences(context)
        val malPrefs = MalPreferences(context)
        val list = lists.lists.first().firstOrNull { it.id == listId }
            ?: throw IllegalStateException("That collection no longer exists")
        val config = list.malWatching ?: throw IllegalStateException("\"${list.name}\" doesn't follow MyAnimeList")

        val repo = MalRepository(context)
        val watching = when (config.follow) {
            MalFollow.WATCHING -> repo.fetchWatching()
            MalFollow.SEASON -> repo.fetchSeason(config.topShows)
        }.getOrThrow()
        // Series tags are looked up once and remembered; a slow lookup falls back to the title.
        val queries = AnimeTagResolver.queriesFor(malPrefs, watching, waitMs = 10_000)
        val current: Map<String, String> = watching.mapNotNull { e ->
            // Shows already followed keep the tag their images were found with.
            val tag = config.shows[e.title] ?: queries[e.title]?.let(::normalizeTag)
            tag?.takeIf { it.isNotBlank() }?.let { e.title to it }
        }.toMap()

        // Finished shows: take out their images, unless one also belongs to a show still on.
        val finished = config.shows.filterKeys { it !in current }
        val currentTags = current.values.toSet()
        val finishedTags = finished.values.toSet()
        val entries = lists.wallpapersForList(listId).first()
        val toRemove = entries.filter { e ->
            val tags = e.tags.mapTo(HashSet()) { normalizeTag(it) }
            tags.any { it in finishedTags } && tags.none { it in currentTags }
        }
        if (toRemove.isNotEmpty()) {
            lists.removeWallpapers(toRemove.mapTo(HashSet()) { it.id })
            if (list.useAsRotation) removeFromPool(context, lists, toRemove)
        }

        // Top every current show up to perShow images.
        val remaining = entries - toRemove.toSet()
        val helper = FillHelper(context)
        var added = 0
        for ((title, tag) in current) {
            val have = remaining.count { e -> e.tags.any { normalizeTag(it) == tag } }
            val needed = config.perShow - have
            if (needed <= 0) continue
            added += runCatching { helper.fillCollection(list = list, tags = tag, count = needed) }
                .onFailure { Log.w("MalWatchingSync", "Fill failed for $title", it) }
                .getOrDefault(0)
        }

        // Broadcast slots of shows still airing, for episode days.
        val airing = watching.mapNotNull { e ->
            val tag = current[e.title] ?: return@mapNotNull null
            if (e.airingStatus != "currently_airing" || e.broadcastDay.isBlank() || e.broadcastTime.isBlank()) return@mapNotNull null
            tag to "${e.broadcastDay.lowercase()} ${e.broadcastTime}"
        }.toMap()
        lists.setMalWatching(listId, config.copy(shows = current, airing = airing, lastSyncMs = System.currentTimeMillis()))
        Outcome(
            added = added,
            removed = toRemove.size,
            newShows = current.keys.filter { it !in config.shows }.map { t -> watching.first { it.title == t }.displayTitle },
            finishedShows = finished.keys.toList(),
        )
    }

    /**
     * Deletes the rotation-pool copies of [removed], keeping any file another collection in
     * rotation still holds. New images reach the pool through the usual Library sync.
     */
    private suspend fun removeFromPool(context: Context, lists: LocalListsPreferences, removed: List<LocalWallpaperEntry>) =
        withContext(Dispatchers.IO) {
            val linkedIds = lists.lists.first().filter { it.useAsRotation }.mapTo(HashSet()) { it.id }
            val keep = lists.allWallpapers.first()
                .filter { it.listId in linkedIds }
                .flatMapTo(HashSet()) { poolKeys(it.source, it.sourceId) }
            val pool = File(context.filesDir, "rotato_images").listFiles()?.toList().orEmpty()
            removed.forEach { e ->
                val file = pool.findPoolFile(e.source, e.sourceId) ?: return@forEach
                if (file.nameWithoutExtension !in keep) file.delete()
            }
        }
}
