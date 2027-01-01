package com.chrisalvis.rotato.data

import com.chrisalvis.rotato.data.plugins.normalizeBooruQuery
import java.util.UUID

enum class ScreenRotationTarget(val label: String) {
    BOTH("Home & Lock"),
    HOME_ONLY("Home only"),
    LOCK_ONLY("Lock only"),
}

/**
 * Tag-based rules for smart/dynamic collections.
 *
 * A wallpaper matches when:
 *   - ALL tags in [requireAll] are present (AND), AND
 *   - AT LEAST ONE tag in [requireAny] is present if the list is non-empty (OR), AND
 *   - NONE of the tags in [excludeAny] are present (NOT)
 */
data class SmartRule(
    val requireAll: List<String> = emptyList(),
    val requireAny: List<String> = emptyList(),
    val excludeAny: List<String> = emptyList(),
) {
    fun matches(entry: LocalWallpaperEntry): Boolean {
        // Include source name as a virtual tag so rules can match by source (e.g. "wallhaven", "reddit")
        val entryTags = (entry.tags + listOf(entry.source)).map { it.lowercase() }.filter { it.isNotBlank() }
        if (requireAll.isNotEmpty() && !requireAll.all { req ->
            entryTags.any { it.contains(req.lowercase()) }
        }) return false
        if (requireAny.isNotEmpty() && !requireAny.any { req ->
            entryTags.any { it.contains(req.lowercase()) }
        }) return false
        if (excludeAny.isNotEmpty() && excludeAny.any { exc ->
            entryTags.any { it.contains(exc.lowercase()) }
        }) return false
        return true
    }

    val isEmpty: Boolean get() = requireAll.isEmpty() && requireAny.isEmpty() && excludeAny.isEmpty()
}

data class MalCollectionConfig(
    val animeTitle: String,
    val animeQuery: String = "",
    val characterTags: List<String> = emptyList(),
    val sourcePluginId: String? = null,
    val sourceInstanceId: String = "",
    val fillCount: Int = 25,
    val matchAny: Boolean = false,
    val autoAddToLibrary: Boolean = false,
    // null = follow global/source defaults, true = force ON, false = force OFF
    val nsfwOverride: Boolean? = null,
    val minResolution: MinResolution = MinResolution.ANY,
    val aspectRatio: AspectRatio = AspectRatio.ANY,
    val useMalFilter: Boolean = false,
) {
    val hasSourceOverride: Boolean get() = !sourcePluginId.isNullOrBlank()
    val resolvedAnimeQuery: String get() = animeQuery.ifBlank { normalizeBooruQuery(animeTitle) }

    /**
     * Tags to search with. Character tags already belong to their series, so with characters
     * picked only those are searched (any of them with [matchAny], all together otherwise);
     * adding the series tag too would also blow past sites' 2-tag limits.
     */
    val booruQuery: String get() {
        val chars = characterTags.map { normalizeBooruQuery(it) }.filter { it.isNotBlank() }
        return if (chars.isNotEmpty()) chars.joinToString(" ")
        else normalizeBooruQuery(resolvedAnimeQuery.ifBlank { animeTitle })
    }
}

/** Which MyAnimeList shows a following collection tracks. */
enum class MalFollow { WATCHING, SEASON }

/**
 * A collection that follows MyAnimeList: the Watching list ([MalFollow.WATCHING]) or this
 * season's [topShows] most popular new shows ([MalFollow.SEASON]). Shows get [perShow] images
 * when they join, and their images go when they leave. [shows] maps each MAL title it has filled
 * for to the series tag it searched, which is also how its images are found again. [airing]
 * maps the tags of shows still airing to their broadcast slot in Japan time ("saturday 01:30").
 */
data class MalWatchingConfig(
    val perShow: Int = 10,
    val shows: Map<String, String> = emptyMap(),
    val lastSyncMs: Long = 0L,
    val follow: MalFollow = MalFollow.WATCHING,
    val topShows: Int = 10,
    val airing: Map<String, String> = emptyMap(),
    /** On a show's episode day, rotation shows only that show's images from this collection. */
    val episodeDays: Boolean = true,
)

data class LocalList(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val createdAt: Long = System.currentTimeMillis(),
    /** When true, all wallpapers in this collection auto-download to the Library rotation pool. */
    val useAsRotation: Boolean = false,
    val rotationTarget: ScreenRotationTarget = ScreenRotationTarget.BOTH,
    /** When true, the collection is hidden unless unlocked with biometrics this session. */
    val isLocked: Boolean = false,
    val coverUrl: String = "",
    /** Non-null for smart/dynamic collections — wallpapers auto-populate when they match the rule. */
    val smartRule: SmartRule? = null,
    /** Non-null for MAL-backed collections that can be refreshed from a saved anime query config. */
    val malConfig: MalCollectionConfig? = null,
    /** If set, this collection only rotates every N minutes regardless of the global interval. */
    val rotationIntervalMinutes: Int? = null,
    /** Epoch ms when this collection last had a wallpaper set from it. Used for per-collection interval. */
    val lastRotationMs: Long = 0L,
    /** When true, NSFW blur is skipped for every wallpaper in this collection — a per-collection "don't ask again". */
    val blurExempt: Boolean = false,
    /** Non-null for the collection that follows the MAL Watching list. */
    val malWatching: MalWatchingConfig? = null,
) {
    val isMalWatching: Boolean get() = malWatching != null
    val isSmartCollection: Boolean get() = smartRule != null && !smartRule.isEmpty
    val isMalManaged: Boolean get() = malConfig?.animeTitle?.isNotBlank() == true
}

data class LocalWallpaperEntry(
    val id: String = UUID.randomUUID().toString(),
    val listId: String,
    val sourceId: String,
    val source: String,
    val thumbUrl: String,
    val sampleUrl: String = "",
    val fullUrl: String,
    val resolution: String,
    val pageUrl: String,
    val tags: List<String>,
    val addedAt: Long = System.currentTimeMillis(),
    val isVideo: Boolean = false,
    val isNsfw: Boolean = false,
    /** In a collection that follows MyAnimeList: the series tag of the show this was gathered for. */
    val followTag: String = "",
)
