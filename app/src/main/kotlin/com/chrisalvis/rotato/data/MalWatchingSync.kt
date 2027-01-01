package com.chrisalvis.rotato.data

import android.content.Context
import android.util.Log
import com.chrisalvis.rotato.worker.ScheduleReceiver
import kotlinx.coroutines.CancellationException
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
 * Images are tied to a show by its series tag: the one they were gathered for, which is kept with
 * them because not every site lists it on the post, or else one among their own tags. An image that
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
                runCatching { sync(context, list.id, download = true) }
                    .onFailure { Log.w("MalWatchingSync", "Background sync failed for ${list.name}", it) }
            }
    }

    private fun LocalWallpaperEntry.isFrom(showTag: String) =
        followTag == showTag || tags.any { normalizeTag(it) == showTag }

    /**
     * Syncs one Watching collection now. Throws if MAL can't be reached or the list is gone.
     * [download] also gets new images into the rotation pool; while the app is open its Library
     * sync does that.
     */
    suspend fun sync(context: Context, listId: String, download: Boolean = false): Outcome = lock.withLock {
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
        val resolved = malPrefs.seriesTags.first()
        val before = lists.wallpapersForList(listId).first()
        val current: Map<String, String> = watching.mapNotNull { e ->
            val found = resolved[e.title]?.takeIf { it.isNotBlank() }?.let(::normalizeTag)
            // Shows already followed keep the tag their images were found with. One that never
            // found any was usually saved with its plain title because the lookup had failed.
            val saved = config.shows[e.title]?.takeIf { s -> found == null || found == s || before.any { it.isFrom(s) } }
            val tag = saved ?: found ?: queries[e.title]?.let(::normalizeTag)
            tag?.takeIf { it.isNotBlank() }?.let { e.title to it }
        }.toMap()

        // Top every current show up to perShow images. This comes before finished shows are taken
        // out, so a season changing over never leaves the collection (and rotation) empty.
        val helper = FillHelper(context)
        var added = 0
        for ((title, tag) in current) {
            val needed = config.perShow - before.count { it.isFrom(tag) }
            if (needed <= 0) continue
            added += runCatching { helper.fillCollection(list = list, tags = tag, count = needed, followTag = tag) }
                .onFailure { if (it is CancellationException) throw it; Log.w("MalWatchingSync", "Fill failed for $title", it) }
                .getOrDefault(0)
        }
        if (download && list.useAsRotation && added > 0) {
            runCatching { ScheduleReceiver.downloadForRotation(context, setOf(listId)) }
                .onFailure { if (it is CancellationException) throw it; Log.w("MalWatchingSync", "Download failed", it) }
        }

        // Finished shows: take out their images, unless one also belongs to a show still on.
        var finished = config.shows.filterKeys { it !in current }
        val currentTags = current.values.toSet()
        val finishedTags = finished.values.toSet()
        fun LocalWallpaperEntry.showTags() = tags.mapTo(HashSet()) { normalizeTag(it) }.apply { if (followTag.isNotBlank()) add(followTag) }
        val now = lists.wallpapersForList(listId).first()
        var toRemove = now.filter { e ->
            val tags = e.showTags()
            tags.any { it in finishedTags } && tags.none { it in currentTags }
        }
        // Nothing to take their place (no connection, or nothing new followed): keep the old
        // images until there is, and try again next time.
        val left = now - toRemove.toSet()
        val leavesNothing = left.isEmpty() ||
            (download && list.useAsRotation && countInPool(context, left) == 0 && countInPool(context, toRemove) > 0)
        if (toRemove.isNotEmpty() && leavesNothing) {
            toRemove = emptyList()
            finished = emptyMap()
        }
        if (toRemove.isNotEmpty()) {
            lists.removeWallpapers(toRemove.mapTo(HashSet()) { it.id })
            if (list.useAsRotation) removeFromPool(context, lists, toRemove)
        }
        // A postponed show stays on the list, so the next sync still knows to take it out.
        val kept = config.shows.filterKeys { it !in current && it !in finished }

        // Broadcast slots of shows still airing, for episode days.
        val airing = watching.mapNotNull { e ->
            val tag = current[e.title] ?: return@mapNotNull null
            if (e.airingStatus != "currently_airing" || e.broadcastDay.isBlank() || e.broadcastTime.isBlank()) return@mapNotNull null
            tag to "${e.broadcastDay.lowercase()} ${e.broadcastTime}"
        }.toMap()
        lists.updateMalWatching(listId) { it.copy(shows = kept + current, airing = airing, lastSyncMs = System.currentTimeMillis()) }
        Outcome(
            added = added,
            removed = toRemove.size,
            newShows = current.keys.filter { it !in config.shows }.map { t -> watching.first { it.title == t }.displayTitle },
            finishedShows = finished.keys.toList(),
        )
    }

    private suspend fun countInPool(context: Context, entries: List<LocalWallpaperEntry>): Int = withContext(Dispatchers.IO) {
        val pool = File(context.filesDir, "rotato_images").listFiles()?.toList().orEmpty()
        entries.count { pool.findPoolFile(it.source, it.sourceId) != null }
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
            val inUse = lists.allWallpapers.first().poolFilesInUse()
            val pool = File(context.filesDir, "rotato_images").listFiles()?.toList().orEmpty()
            removed.forEach { e ->
                val file = pool.findPoolFile(e.source, e.sourceId) ?: return@forEach
                if (file.nameWithoutExtension !in keep && file.name !in inUse) file.delete()
            }
        }
}
