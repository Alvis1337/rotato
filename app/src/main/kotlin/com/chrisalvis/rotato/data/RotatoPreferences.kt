package com.chrisalvis.rotato.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "rotato_prefs")

class RotatoPreferences(private val context: Context) {

    companion object {
        val IS_ENABLED = booleanPreferencesKey("is_enabled")
        val INTERVAL_MINUTES = intPreferencesKey("interval_minutes")
        val SHUFFLE_MODE = booleanPreferencesKey("shuffle_mode")
        val CURRENT_INDEX = intPreferencesKey("current_index")
        val LAST_ROTATION_MS = longPreferencesKey("last_rotation_ms")
        val WALLPAPER_TARGET = stringPreferencesKey("wallpaper_target")
        val HISTORY_JSON = stringPreferencesKey("wallpaper_history_json")
        const val HISTORY_CAP = 200
        val SETUP_DONE = booleanPreferencesKey("setup_done")
        val NSFW_MODE = booleanPreferencesKey("nsfw_mode")
        val NSFW_HIDDEN = booleanPreferencesKey("nsfw_features_hidden")
        val MATCH_TIME_OF_DAY = booleanPreferencesKey("match_time_of_day")
        val ENHANCE_LOW_RES = booleanPreferencesKey("enhance_low_res")
        val MIN_RESOLUTION = stringPreferencesKey("min_resolution")
        val ASPECT_RATIO = stringPreferencesKey("aspect_ratio")
        val PHONE_WIDTH_PARTS = intPreferencesKey("phone_width_parts")
        val PHONE_HEIGHT_PARTS = intPreferencesKey("phone_height_parts")
        val PHONE_MAX_ASPECT = floatPreferencesKey("phone_max_aspect")
        val PHONE_SCREEN_WIDTH = intPreferencesKey("phone_screen_width")
        val PHONE_SCREEN_HEIGHT = intPreferencesKey("phone_screen_height")
        val USE_MAL_FILTER = booleanPreferencesKey("use_mal_filter")
        val HANDS_FREE_INTERVAL = intPreferencesKey("hands_free_interval")
        val GLOBAL_BLACKLIST = stringPreferencesKey("global_blacklist_tags")
        val BLOCKED_URLS = stringPreferencesKey("blocked_urls")
        val BLOCKED_IMAGE_KEYS = stringPreferencesKey("blocked_image_keys_json")
        val DISCOVER_BATCH_SIZE = intPreferencesKey("discover_batch_size")
        val AUTO_PAUSE_NIGHT = booleanPreferencesKey("auto_pause_night")
        val AUTO_PAUSE_START = intPreferencesKey("auto_pause_start_hour")
        val AUTO_PAUSE_END = intPreferencesKey("auto_pause_end_hour")
        val AUTO_PAUSE_CHARGING = booleanPreferencesKey("auto_pause_charging")
        val ROTATE_SCREEN_ON = booleanPreferencesKey("rotate_screen_on")
        val CHARGING_TRIGGER_ENABLED = booleanPreferencesKey("charging_trigger_enabled")
        val AUTO_FAVORITE_ENABLED = booleanPreferencesKey("auto_favorite_enabled")
        val AUTO_FAVORITE_MINUTES = intPreferencesKey("auto_favorite_minutes")
        val LAST_WALLPAPER_THUMB_URL = stringPreferencesKey("last_wallpaper_thumb_url")
        val LAST_WALLPAPER_FULL_URL = stringPreferencesKey("last_wallpaper_full_url")
        val LAST_WALLPAPER_SOURCE = stringPreferencesKey("last_wallpaper_source")
        val LAST_WALLPAPER_SET_MS = longPreferencesKey("last_wallpaper_set_ms")
        val LAST_SKIP_REASON = stringPreferencesKey("last_skip_reason")
        val TOTAL_ROTATIONS = longPreferencesKey("total_rotations")
        val ROTATION_ERRORS = stringPreferencesKey("rotation_errors_json")
        val PINNED_SEARCHES = stringPreferencesKey("pinned_searches_json")
        val WIDGET_COLLECTION_ID = stringPreferencesKey("widget_collection_id")
        val SEEN_WALLPAPER_KEYS = stringPreferencesKey("seen_wallpaper_keys_json")
        val DISCOVER_HINT_SEEN = booleanPreferencesKey("discover_hint_seen")
        val GOOGLE_DRIVE_BACKUP_ENABLED = booleanPreferencesKey("google_drive_backup_enabled")
        val WALLPAPER_FIT = stringPreferencesKey("wallpaper_fit")
        val WALLPAPER_RATINGS = stringPreferencesKey("wallpaper_ratings")
        val IGNORED_UPDATE_VERSION = intPreferencesKey("ignored_update_version")
        val COLLECTION_SORT_ORDER = stringPreferencesKey("collection_sort_order")
        val WIFI_ONLY_DISCOVER = booleanPreferencesKey("wifi_only_discover")
        val STRICT_NEVER_SOURCES = booleanPreferencesKey("strict_never_sources")
        val PLUGIN_SYSTEM_INTRO_SHOWN = booleanPreferencesKey("plugin_system_intro_shown")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val AUTO_REFILL_ENABLED = booleanPreferencesKey("auto_refill_enabled")
        val AUTO_REFILL_MIN_COUNT = intPreferencesKey("auto_refill_min_count")
        val INTEREST_ALIGN_ENABLED = booleanPreferencesKey("interest_align_enabled")
        val VIDEO_PREVIEW_MODE = stringPreferencesKey("video_preview_mode")
        val NSFW_FILES = stringPreferencesKey("nsfw_files_json")
        val NSFW_BLUR_ENABLED = booleanPreferencesKey("nsfw_blur_enabled")
        val NSFW_HOME_ONLY = booleanPreferencesKey("nsfw_home_only")
        val STEALTH_COLLECTION_ID = stringPreferencesKey("stealth_collection_id")
        val STEALTH_ACTIVE = booleanPreferencesKey("stealth_active")
        val STEALTH_PREV_NSFW_MODE = booleanPreferencesKey("stealth_prev_nsfw_mode")
        val EFFECT_BLUR = intPreferencesKey("effect_home_blur")
        val EFFECT_DIM = intPreferencesKey("effect_home_dim")
        val EFFECT_ON_LOCK = booleanPreferencesKey("effect_on_lock")
        val ROTATE_ON_UNFOLD = booleanPreferencesKey("rotate_on_unfold")
        val DISCOVER_DATA_SAVER = booleanPreferencesKey("discover_data_saver")
        val DISCOVER_VIDEO_ONLY = booleanPreferencesKey("discover_video_only")
        val FOLD_PAIRS = stringPreferencesKey("fold_pairs_json")
        val APPLIED_WALLPAPER_PATHS = stringPreferencesKey("applied_wallpaper_paths_json")
        val UP_NEXT_PATHS = stringPreferencesKey("up_next_paths_json")
        val BROKEN_ENTRY_IDS = stringPreferencesKey("broken_entry_ids_json")
        val LIBRARY_REMOVED_KEYS = stringPreferencesKey("library_removed_keys_json")
        val SMART_EXCLUDED_IDS = stringPreferencesKey("smart_excluded_ids_json")
        val DISCOVER_VIEW_MODE = stringPreferencesKey("discover_view_mode")
    }

    val settings: Flow<RotatoSettings> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
        RotatoSettings(
            isEnabled = prefs[IS_ENABLED] ?: false,
            intervalMinutes = prefs[INTERVAL_MINUTES] ?: 60,
            shuffleMode = prefs[SHUFFLE_MODE] ?: true,
            currentIndex = prefs[CURRENT_INDEX] ?: 0,
            wallpaperTarget = prefs[WALLPAPER_TARGET]?.let {
                runCatching { WallpaperTarget.valueOf(it) }.getOrNull()
            } ?: WallpaperTarget.BOTH,
            wallpaperFit = prefs[WALLPAPER_FIT]?.let {
                runCatching { WallpaperFit.valueOf(it) }.getOrNull()
            } ?: WallpaperFit.SMART,
            videoPreviewMode = prefs[VIDEO_PREVIEW_MODE]?.let {
                runCatching { VideoPreviewMode.valueOf(it) }.getOrNull()
            } ?: VideoPreviewMode.AUTOPLAY,
            wallpaperEffects = WallpaperEffects(
                blur = (prefs[EFFECT_BLUR] ?: 0).coerceIn(0, 2),
                dimPercent = (prefs[EFFECT_DIM] ?: 0).coerceIn(0, 60),
                onLockScreen = prefs[EFFECT_ON_LOCK] ?: false,
            ),
        )
    }

    suspend fun setWallpaperEffects(effects: WallpaperEffects) {
        context.dataStore.edit {
            it[EFFECT_BLUR] = effects.blur.coerceIn(0, 2)
            it[EFFECT_DIM] = effects.dimPercent.coerceIn(0, 60)
            it[EFFECT_ON_LOCK] = effects.onLockScreen
        }
    }

    val foldPairs: Flow<List<FoldPair>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { parseFoldPairs(it[FOLD_PAIRS]) }

    private fun parseFoldPairs(json: String?): List<FoldPair> = runCatching {
        JSONArray(json ?: "[]").mapObjectsSafely { FoldPair(it.getString("outer"), it.getString("inner")) }
    }.getOrDefault(emptyList())

    /** Saves [pair], replacing any pair either image was already part of. */
    suspend fun saveFoldPair(pair: FoldPair) {
        context.dataStore.edit { prefs ->
            val pairs = parseFoldPairs(prefs[FOLD_PAIRS]).filterNot { it.contains(pair.outerPath) || it.contains(pair.innerPath) } + pair
            prefs[FOLD_PAIRS] = serializeFoldPairs(pairs)
        }
    }

    suspend fun removeFoldPairsContaining(paths: Set<String>) {
        context.dataStore.edit { prefs ->
            val pairs = parseFoldPairs(prefs[FOLD_PAIRS]).filterNot { p -> paths.any { p.contains(it) } }
            prefs[FOLD_PAIRS] = serializeFoldPairs(pairs)
        }
    }

    private fun serializeFoldPairs(pairs: List<FoldPair>): String = JSONArray().also { arr ->
        pairs.forEach { arr.put(JSONObject().put("outer", it.outerPath).put("inner", it.innerPath)) }
    }.toString()

    private fun parsePaths(json: String?): MutableList<String> = runCatching {
        val arr = JSONArray(json ?: "[]")
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.toMutableList()
    }.getOrDefault(mutableListOf())

    /** True when there is an earlier applied wallpaper to go back to. */
    val hasPreviousWallpaper: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { parsePaths(it[APPLIED_WALLPAPER_PATHS]).size >= 2 }

    /** Paths of the last applied wallpapers, oldest first; the last one is showing now. */
    val appliedWallpaperPaths: Flow<List<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { parsePaths(it[APPLIED_WALLPAPER_PATHS]).toList() }

    /** Records [path] as the wallpaper now showing, keeping the last 20. */
    suspend fun pushAppliedWallpaper(path: String) {
        context.dataStore.edit { prefs ->
            val paths = parsePaths(prefs[APPLIED_WALLPAPER_PATHS])
            if (paths.lastOrNull() != path) paths.add(path)
            prefs[APPLIED_WALLPAPER_PATHS] = JSONArray(paths.takeLast(20)).toString()
        }
    }

    /**
     * Drops the current wallpaper from the applied list and returns the one before it, skipping
     * files that have since been deleted. Returns null when there is nothing to go back to.
     */
    suspend fun popPreviousWallpaper(exists: (String) -> Boolean): String? {
        var previous: String? = null
        context.dataStore.edit { prefs ->
            val paths = parsePaths(prefs[APPLIED_WALLPAPER_PATHS])
            if (paths.isNotEmpty()) paths.removeAt(paths.lastIndex)
            while (paths.isNotEmpty() && !exists(paths.last())) paths.removeAt(paths.lastIndex)
            previous = paths.lastOrNull()
            prefs[APPLIED_WALLPAPER_PATHS] = JSONArray(paths).toString()
        }
        return previous
    }

    /**
     * Pool file names (without extension) the user deleted from the Library, so collections
     * linked to the Library don't download them straight back. Cleared when re-added on purpose.
     */
    val libraryRemovedKeys: Flow<Set<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { parsePaths(it[LIBRARY_REMOVED_KEYS]).toSet() }

    suspend fun addLibraryRemovedKeys(keys: Collection<String>) {
        if (keys.isEmpty()) return
        // Newest last; the oldest fall off so the set can't grow forever.
        context.dataStore.edit { it[LIBRARY_REMOVED_KEYS] = JSONArray((parsePaths(it[LIBRARY_REMOVED_KEYS]) + keys).distinct().takeLast(20_000)).toString() }
    }

    suspend fun clearLibraryRemovedKeys(keys: Collection<String>) {
        if (keys.isEmpty()) return
        context.dataStore.edit { prefs ->
            val current = parsePaths(prefs[LIBRARY_REMOVED_KEYS])
            if (current.removeAll(keys.toSet())) prefs[LIBRARY_REMOVED_KEYS] = JSONArray(current).toString()
        }
    }

    /** Per smart collection id, the source ids the user removed from it; its rule won't re-add them. */
    val smartExcludedIds: Flow<Map<String, Set<String>>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { parseSmartExcluded(it[SMART_EXCLUDED_IDS]) }

    suspend fun addSmartExcludedIds(listId: String, sourceIds: Collection<String>) {
        if (sourceIds.isEmpty()) return
        context.dataStore.edit { prefs ->
            val all = parseSmartExcluded(prefs[SMART_EXCLUDED_IDS]).toMutableMap()
            all[listId] = all[listId].orEmpty() + sourceIds
            prefs[SMART_EXCLUDED_IDS] = JSONObject().apply {
                all.forEach { (id, ids) -> put(id, JSONArray(ids.toList())) }
            }.toString()
        }
    }

    /** Forgets a smart collection's removals, once the collection itself is deleted. */
    suspend fun clearSmartExcludedIds(listId: String) {
        context.dataStore.edit { prefs ->
            val all = parseSmartExcluded(prefs[SMART_EXCLUDED_IDS])
            if (listId !in all) return@edit
            prefs[SMART_EXCLUDED_IDS] = JSONObject().apply {
                (all - listId).forEach { (id, ids) -> put(id, JSONArray(ids.toList())) }
            }.toString()
        }
    }

    private fun parseSmartExcluded(json: String?): Map<String, Set<String>> = runCatching {
        val obj = JSONObject(json ?: "{}")
        obj.keys().asSequence().associateWith { id -> parsePaths(obj.optJSONArray(id)?.toString()).toSet() }
    }.getOrDefault(emptyMap())

    /** Collection entries the last doctor check found gone from their site, so cards can flag them. */
    val brokenEntryIds: Flow<Set<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { parsePaths(it[BROKEN_ENTRY_IDS]).toSet() }

    suspend fun setBrokenEntryIds(ids: Collection<String>) {
        context.dataStore.edit { it[BROKEN_ENTRY_IDS] = JSONArray(ids.distinct()).toString() }
    }

    /** Wallpapers the user lined up to show next, in order, ahead of the normal rotation. */
    val upNext: Flow<List<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { parsePaths(it[UP_NEXT_PATHS]) }

    suspend fun setUpNext(paths: List<String>) {
        context.dataStore.edit { it[UP_NEXT_PATHS] = JSONArray(paths.distinct().take(50)).toString() }
    }

    /** Adds [path] to the front of the queue ([first]) or its end. */
    suspend fun queueUpNext(path: String, first: Boolean = false) {
        context.dataStore.edit { prefs ->
            val paths = parsePaths(prefs[UP_NEXT_PATHS]).filter { it != path }.toMutableList()
            if (first) paths.add(0, path) else paths.add(path)
            // Full queue: the newest addition always gets in; the item at the other end makes room.
            prefs[UP_NEXT_PATHS] = JSONArray(if (first) paths.take(50) else paths.takeLast(50)).toString()
        }
    }

    /**
     * Takes the first queued wallpaper that still exists and is [eligible] now. Missing ones are
     * dropped; ones that exist but aren't eligible yet stay in the queue.
     */
    suspend fun popUpNext(exists: (String) -> Boolean, eligible: (String) -> Boolean = { true }): String? {
        var next: String? = null
        context.dataStore.edit { prefs ->
            val paths = parsePaths(prefs[UP_NEXT_PATHS]).filter(exists).toMutableList()
            val index = paths.indexOfFirst(eligible)
            if (index >= 0) next = paths.removeAt(index)
            prefs[UP_NEXT_PATHS] = JSONArray(paths).toString()
        }
        return next
    }

    /** Discover's layout: "grid", "swipe" or "feed". */
    val discoverViewMode: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[DISCOVER_VIEW_MODE] ?: "grid" }

    suspend fun setDiscoverViewMode(mode: String) {
        context.dataStore.edit { it[DISCOVER_VIEW_MODE] = mode }
    }

    val lastRotationMs: Flow<Long> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[LAST_ROTATION_MS] ?: 0L }

    val historyJson: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[HISTORY_JSON] ?: "[]" }

    val wallpaperRatings: Flow<Map<String, Int>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val json = prefs[WALLPAPER_RATINGS] ?: return@map emptyMap()
            try {
                val obj = JSONObject(json)
                buildMap {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        put(key, obj.optInt(key, 0).coerceIn(0, 5))
                    }
                }.filterValues { it in 1..5 }
            } catch (_: Exception) {
                emptyMap()
            }
        }

    val widgetCollectionId: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[WIDGET_COLLECTION_ID] ?: "" }

    /**
     * Filenames (in the rotation pool dir, e.g. "12345.jpg") known to be NSFW. Rotation-pool files
     * are plain files on disk with no other metadata, so this is the only way WallpaperWorker can
     * later recognize an NSFW file once it's orphaned from its originating LocalWallpaperEntry.
     */
    val nsfwFileNames: Flow<Set<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            try {
                val arr = JSONArray(prefs[NSFW_FILES] ?: "[]")
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }

    val nsfwBlurEnabled: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        // Blur stays on as a safety net while NSFW features are hidden.
        .map { (it[NSFW_BLUR_ENABLED] ?: true) || it[NSFW_HIDDEN] == true }

    val nsfwHomeOnly: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[NSFW_HOME_ONLY] ?: false }

    val stealthCollectionId: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[STEALTH_COLLECTION_ID] ?: "" }

    val stealthActive: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[STEALTH_ACTIVE] ?: false }

    suspend fun setEnabled(enabled: Boolean) {
        context.dataStore.edit { it[IS_ENABLED] = enabled }
    }

    suspend fun setIntervalMinutes(minutes: Int) {
        context.dataStore.edit { it[INTERVAL_MINUTES] = minutes }
    }

    suspend fun setShuffleMode(shuffle: Boolean) {
        context.dataStore.edit { it[SHUFFLE_MODE] = shuffle }
    }

    suspend fun setCurrentIndex(index: Int) {
        context.dataStore.edit { it[CURRENT_INDEX] = index }
    }

    /**
     * Which of [size] pictures comes next in the in-order pool called [pool] ("schedule",
     * "episode", "stealth"). These keep their own place: sharing the main queue's made every
     * switch between them jump both to somewhere else.
     */
    suspend fun nextInOrder(pool: String, size: Int): Int {
        if (size <= 0) return 0
        var index = 0
        context.dataStore.edit { prefs ->
            val key = intPreferencesKey("order_index_$pool")
            index = (prefs[key] ?: 0).mod(size)
            prefs[key] = (index + 1) % size
        }
        return index
    }

    suspend fun setWallpaperTarget(target: WallpaperTarget) {
        context.dataStore.edit { it[WALLPAPER_TARGET] = target.name }
    }

    suspend fun setWallpaperFit(fit: WallpaperFit) {
        context.dataStore.edit { it[WALLPAPER_FIT] = fit.name }
    }

    suspend fun setVideoPreviewMode(mode: VideoPreviewMode) {
        context.dataStore.edit { it[VIDEO_PREVIEW_MODE] = mode.name }
    }

    suspend fun recordRotationAndIncrement() {
        context.dataStore.edit { prefs ->
            prefs[LAST_ROTATION_MS] = System.currentTimeMillis()
            prefs[TOTAL_ROTATIONS] = (prefs[TOTAL_ROTATIONS] ?: 0L) + 1L
        }
    }

    suspend fun setHistoryJson(json: String) {
        context.dataStore.edit { it[HISTORY_JSON] = json }
    }

    /**
     * Records a wallpaper that was just set: prepends it to history (read and written inside one
     * edit, so concurrent rotations can't overwrite each other) and makes it the "current"
     * wallpaper that auto-favorite and the notification's Save act on.
     */
    suspend fun recordWallpaperShown(item: WallpaperHistoryItem) {
        context.dataStore.edit { prefs ->
            val history = historyFromJson(prefs[HISTORY_JSON] ?: "[]")
            prefs[HISTORY_JSON] = (listOf(item) + history).take(HISTORY_CAP).toJson()
            prefs[LAST_WALLPAPER_THUMB_URL] = item.thumbUrl
            prefs[LAST_WALLPAPER_FULL_URL] = item.fullUrl
            prefs[LAST_WALLPAPER_SOURCE] = item.source
            prefs[LAST_WALLPAPER_SET_MS] = item.timestamp
        }
    }

    suspend fun setWallpaperRating(filename: String, rating: Int) {
        if (filename.isBlank()) return
        context.dataStore.edit { prefs ->
            val obj = try {
                JSONObject(prefs[WALLPAPER_RATINGS] ?: "{}")
            } catch (_: Exception) {
                JSONObject()
            }
            if (rating == 0) {
                obj.remove(filename)
            } else {
                obj.put(filename, rating.coerceIn(1, 5))
            }
            prefs[WALLPAPER_RATINGS] = obj.toString()
        }
    }

    suspend fun setWidgetCollectionId(id: String) {
        context.dataStore.edit { it[WIDGET_COLLECTION_ID] = id }
    }

    suspend fun setFileNsfw(fileName: String, isNsfw: Boolean) {
        if (fileName.isBlank()) return
        context.dataStore.edit { prefs ->
            val current = try {
                val arr = JSONArray(prefs[NSFW_FILES] ?: "[]")
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.toMutableSet()
            } catch (_: Exception) {
                mutableSetOf()
            }
            if (isNsfw) current.add(fileName) else current.remove(fileName)
            prefs[NSFW_FILES] = JSONArray(current.toList()).toString()
        }
    }

    suspend fun setNsfwBlurEnabled(enabled: Boolean) {
        context.dataStore.edit { it[NSFW_BLUR_ENABLED] = enabled }
    }

    suspend fun setNsfwHomeOnly(enabled: Boolean) {
        context.dataStore.edit { it[NSFW_HOME_ONLY] = enabled }
    }

    suspend fun setStealthCollectionId(id: String) {
        context.dataStore.edit { prefs ->
            prefs[STEALTH_COLLECTION_ID] = id
            // No collection left to hide behind: stealth goes off and NSFW mode is put back.
            if (id.isBlank() && prefs[STEALTH_ACTIVE] == true) {
                prefs[NSFW_MODE] = prefs[STEALTH_PREV_NSFW_MODE] ?: prefs[NSFW_MODE] ?: false
                prefs[STEALTH_ACTIVE] = false
            }
        }
    }

    /**
     * Activating stealth remembers the current global NSFW mode so it can be restored on
     * deactivation, then forces NSFW mode off. Deactivating restores whatever it was before.
     */
    suspend fun setStealthActive(active: Boolean) {
        context.dataStore.edit { prefs ->
            // Already in that state: don't re-save or restore a stale NSFW mode.
            if ((prefs[STEALTH_ACTIVE] ?: false) == active) return@edit
            if (active) {
                prefs[STEALTH_PREV_NSFW_MODE] = prefs[NSFW_MODE] ?: false
                prefs[NSFW_MODE] = false
            } else {
                prefs[NSFW_MODE] = prefs[STEALTH_PREV_NSFW_MODE] ?: prefs[NSFW_MODE] ?: false
            }
            prefs[STEALTH_ACTIVE] = active
        }
    }

    /** User-selected theme mode: SYSTEM (default), LIGHT, DARK, or AMOLED. */
    val themeMode: Flow<com.chrisalvis.rotato.ui.theme.ThemeMode> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { com.chrisalvis.rotato.ui.theme.ThemeMode.fromName(it[THEME_MODE]) }

    suspend fun setThemeMode(mode: com.chrisalvis.rotato.ui.theme.ThemeMode) {
        context.dataStore.edit { it[THEME_MODE] = mode.name }
    }

    /** Whether to derive the Material You palette from the device wallpaper (Android 12+). */
    val dynamicColor: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[DYNAMIC_COLOR] ?: true }

    suspend fun setDynamicColor(enabled: Boolean) {
        context.dataStore.edit { it[DYNAMIC_COLOR] = enabled }
    }

    /** The NSFW mode the user picked, ignoring the content filter (for settings and backups). */
    val nsfwModeSetting: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[NSFW_MODE] ?: false }

    /** Effective NSFW mode: always off while the content filter hides NSFW features. */
    val nsfwMode: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { (it[NSFW_MODE] ?: false) && it[NSFW_HIDDEN] != true }

    /**
     * Content filter: hides every NSFW feature (NSFW toggles, locked collections, NSFW images)
     * until it's turned off again in Settings. NSFW mode and the lock setup are kept as they were.
     */
    val nsfwHidden: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[NSFW_HIDDEN] ?: false }

    suspend fun setNsfwHidden(hidden: Boolean) {
        context.dataStore.edit { it[NSFW_HIDDEN] = hidden }
    }

    suspend fun setNsfwMode(enabled: Boolean) {
        context.dataStore.edit { it[NSFW_MODE] = enabled }
    }

    val interestAlignEnabled: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[INTEREST_ALIGN_ENABLED] ?: false }

    suspend fun setInterestAlignEnabled(enabled: Boolean) {
        context.dataStore.edit { it[INTEREST_ALIGN_ENABLED] = enabled }
    }

    val brainrotFilters: Flow<BrainrotFilters> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            BrainrotFilters(
                minResolution = prefs[MIN_RESOLUTION]?.let {
                    runCatching { MinResolution.valueOf(it) }.getOrNull()
                } ?: MinResolution.ANY,
                aspectRatio = prefs[ASPECT_RATIO]?.let {
                    runCatching { AspectRatio.valueOf(it) }.getOrNull()
                } ?: AspectRatio.ANY,
                phoneWidthParts = prefs[PHONE_WIDTH_PARTS] ?: 0,
                phoneHeightParts = prefs[PHONE_HEIGHT_PARTS] ?: 0,
                phoneMaxAspect = prefs[PHONE_MAX_ASPECT] ?: 0f,
                phoneScreenWidth = prefs[PHONE_SCREEN_WIDTH] ?: 0,
                phoneScreenHeight = prefs[PHONE_SCREEN_HEIGHT] ?: 0,
                useMalFilter = prefs[USE_MAL_FILTER] ?: true,
                videoOnly = prefs[DISCOVER_VIDEO_ONLY] ?: false,
            )
        }

    suspend fun setMinResolution(value: MinResolution) {
        context.dataStore.edit { it[MIN_RESOLUTION] = value.name }
    }

    suspend fun setAspectRatio(value: AspectRatio) {
        context.dataStore.edit { it[ASPECT_RATIO] = value.name }
    }

    suspend fun setPhoneRatio(widthParts: Int, heightParts: Int) {
        context.dataStore.edit {
            it[PHONE_WIDTH_PARTS] = widthParts
            it[PHONE_HEIGHT_PARTS] = heightParts
        }
    }

    /** Widest screen's width/height on a foldable; 0 when every screen shares one ratio. */
    suspend fun setPhoneMaxAspect(aspect: Float) {
        context.dataStore.edit { it[PHONE_MAX_ASPECT] = aspect }
    }

    suspend fun setPhoneScreen(width: Int, height: Int) {
        context.dataStore.edit {
            it[PHONE_SCREEN_WIDTH] = width
            it[PHONE_SCREEN_HEIGHT] = height
        }
    }

    suspend fun setUseMalFilter(enabled: Boolean) {
        context.dataStore.edit { it[USE_MAL_FILTER] = enabled }
    }

    /** Comma-separated list of globally blacklisted tags. */
    val globalBlacklist: Flow<Set<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val raw = prefs[GLOBAL_BLACKLIST] ?: ""
            if (raw.isBlank()) emptySet() else raw.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
        }

    suspend fun setGlobalBlacklist(tags: Set<String>) {
        context.dataStore.edit { it[GLOBAL_BLACKLIST] = tags.joinToString(",") }
    }

    val blockedUrls: Flow<Set<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val raw = prefs[BLOCKED_URLS] ?: ""
            if (raw.isBlank()) emptySet() else raw.split("\n").filter { it.isNotBlank() }.toSet()
        }

    suspend fun blockUrl(url: String) {
        if (url.isBlank()) return
        context.dataStore.edit { prefs ->
            val existing = prefs[BLOCKED_URLS] ?: ""
            val set = if (existing.isBlank()) mutableSetOf() else existing.split("\n").filter { it.isNotBlank() }.toMutableSet()
            set.add(url)
            prefs[BLOCKED_URLS] = set.joinToString("\n")
        }
    }

    val blockedImageKeys: Flow<Set<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val json = prefs[BLOCKED_IMAGE_KEYS] ?: return@map emptySet()
            try {
                val arr = JSONArray(json)
                (0 until arr.length()).map { arr.getString(it) }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }

    suspend fun addBlockedImageKey(key: String) {
        if (key.isBlank()) return
        context.dataStore.edit { prefs ->
            val existing = try {
                val arr = JSONArray(prefs[BLOCKED_IMAGE_KEYS] ?: "[]")
                (0 until arr.length()).map { arr.getString(it) }.toMutableSet()
            } catch (_: Exception) {
                mutableSetOf()
            }
            existing.add(key)
            val arr = JSONArray().apply { existing.forEach { put(it) } }
            prefs[BLOCKED_IMAGE_KEYS] = arr.toString()
        }
    }

    /** Number of items to fetch per scroll-load on the Discover screen. Default 20. */
    val discoverBatchSize: Flow<Int> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[DISCOVER_BATCH_SIZE] ?: 20 }

    val seenWallpaperKeys: Flow<Set<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val json = prefs[SEEN_WALLPAPER_KEYS] ?: return@map emptySet()
            try {
                val arr = JSONArray(json)
                (0 until arr.length()).map { arr.getString(it) }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }

    suspend fun setDiscoverBatchSize(size: Int) {
        context.dataStore.edit { it[DISCOVER_BATCH_SIZE] = size }
    }

    suspend fun addSeenWallpaperKeys(keys: Set<String>) {
        if (keys.isEmpty()) return
        context.dataStore.edit { prefs ->
            val existing = try {
                val arr = JSONArray(prefs[SEEN_WALLPAPER_KEYS] ?: "[]")
                (0 until arr.length()).map { arr.getString(it) }.toMutableSet()
            } catch (_: Exception) {
                mutableSetOf()
            }
            existing.addAll(keys)
            val capped = if (existing.size > 2000) existing.toList().takeLast(2000).toSet() else existing
            val arr = JSONArray().apply { capped.forEach { put(it) } }
            prefs[SEEN_WALLPAPER_KEYS] = arr.toString()
        }
    }

    suspend fun clearSeenWallpaperKeys() {
        context.dataStore.edit { it.remove(SEEN_WALLPAPER_KEYS) }
    }

    // null = DataStore hasn't emitted yet (initialValue in collectAsStateWithLifecycle)
    // After first emission this is always true/false, never null:
    //   - true  if SETUP_DONE=true, OR if other prefs exist (dirty install over old version)
    //   - false if fresh install with empty DataStore
    val setupDone: Flow<Boolean?> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs -> prefs[SETUP_DONE] ?: prefs.asMap().isNotEmpty() }

    suspend fun setSetupDone(done: Boolean = true) {
        context.dataStore.edit { it[SETUP_DONE] = done }
    }

    val discoverHintSeen: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[DISCOVER_HINT_SEEN] ?: false }

    suspend fun setDiscoverHintSeen() {
        context.dataStore.edit { it[DISCOVER_HINT_SEEN] = true }
    }

    val handsFreeInterval: Flow<Int> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[HANDS_FREE_INTERVAL] ?: 5 }

    suspend fun setHandsFreeInterval(secs: Int) {
        context.dataStore.edit { it[HANDS_FREE_INTERVAL] = secs }
    }

    val autoPauseSettings: Flow<AutoPauseSettings> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            AutoPauseSettings(
                nightEnabled = prefs[AUTO_PAUSE_NIGHT] ?: false,
                nightStartHour = prefs[AUTO_PAUSE_START] ?: 22,
                nightEndHour = prefs[AUTO_PAUSE_END] ?: 7,
                chargingEnabled = prefs[AUTO_PAUSE_CHARGING] ?: false,
                rotateScreenOn = prefs[ROTATE_SCREEN_ON] ?: true,
            )
        }

    suspend fun setAutoPauseNight(enabled: Boolean) {
        context.dataStore.edit { it[AUTO_PAUSE_NIGHT] = enabled }
    }

    suspend fun setAutoPauseNightHours(start: Int, end: Int) {
        context.dataStore.edit {
            it[AUTO_PAUSE_START] = start
            it[AUTO_PAUSE_END] = end
        }
    }

    suspend fun setAutoPauseCharging(enabled: Boolean) {
        context.dataStore.edit { it[AUTO_PAUSE_CHARGING] = enabled }
    }

    val rotateOnUnfold: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[ROTATE_ON_UNFOLD] ?: false }

    suspend fun setRotateOnUnfold(enabled: Boolean) {
        context.dataStore.edit { it[ROTATE_ON_UNFOLD] = enabled }
    }

    /** Discover uses small preview images instead of samples while on a metered connection. */
    val discoverDataSaver: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[DISCOVER_DATA_SAVER] ?: false }

    suspend fun setDiscoverVideoOnly(enabled: Boolean) {
        context.dataStore.edit { it[DISCOVER_VIDEO_ONLY] = enabled }
    }

    suspend fun setDiscoverDataSaver(enabled: Boolean) {
        context.dataStore.edit { it[DISCOVER_DATA_SAVER] = enabled }
    }

    suspend fun setRotateScreenOn(enabled: Boolean) {
        context.dataStore.edit { it[ROTATE_SCREEN_ON] = enabled }
    }

    /** Shuffle prefers darker images at night (or in dark mode) and brighter ones by day. */
    val matchTimeOfDay: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[MATCH_TIME_OF_DAY] ?: false }

    suspend fun setMatchTimeOfDay(enabled: Boolean) {
        context.dataStore.edit { it[MATCH_TIME_OF_DAY] = enabled }
    }

    /** Images smaller than the screen are upscaled in steps and sharpened instead of stretched once. */
    val enhanceLowRes: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[ENHANCE_LOW_RES] ?: true }

    suspend fun setEnhanceLowRes(enabled: Boolean) {
        context.dataStore.edit { it[ENHANCE_LOW_RES] = enabled }
    }

    val chargingTriggerEnabled: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[CHARGING_TRIGGER_ENABLED] ?: false }

    suspend fun setChargingTriggerEnabled(enabled: Boolean) {
        context.dataStore.edit { it[CHARGING_TRIGGER_ENABLED] = enabled }
    }

    val autoFavoriteEnabled: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[AUTO_FAVORITE_ENABLED] ?: false }

    suspend fun setAutoFavoriteEnabled(enabled: Boolean) {
        context.dataStore.edit { it[AUTO_FAVORITE_ENABLED] = enabled }
    }

    val autoFavoriteMinutes: Flow<Int> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[AUTO_FAVORITE_MINUTES] ?: 120 }

    suspend fun setAutoFavoriteMinutes(minutes: Int) {
        context.dataStore.edit { it[AUTO_FAVORITE_MINUTES] = minutes }
    }

    val lastWallpaperThumbUrl: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[LAST_WALLPAPER_THUMB_URL] ?: "" }

    val lastWallpaperFullUrl: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[LAST_WALLPAPER_FULL_URL] ?: "" }

    val lastWallpaperSource: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[LAST_WALLPAPER_SOURCE] ?: "" }

    val lastWallpaperSetMs: Flow<Long> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[LAST_WALLPAPER_SET_MS] ?: 0L }

    val lastSkipReason: Flow<String?> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs -> prefs[LAST_SKIP_REASON] }

    suspend fun setLastWallpaperState(
        thumbUrl: String,
        fullUrl: String,
        source: String,
        setMs: Long,
    ) {
        context.dataStore.edit {
            it[LAST_WALLPAPER_THUMB_URL] = thumbUrl
            it[LAST_WALLPAPER_FULL_URL] = fullUrl
            it[LAST_WALLPAPER_SOURCE] = source
            it[LAST_WALLPAPER_SET_MS] = setMs
        }
    }

    suspend fun setLastSkipReason(reason: String?) {
        context.dataStore.edit { prefs ->
            if (reason == null) prefs.remove(LAST_SKIP_REASON)
            else prefs[LAST_SKIP_REASON] = reason
        }
    }

    val totalRotations: Flow<Long> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[TOTAL_ROTATIONS] ?: 0L }

    val rotationErrors: Flow<List<RotationError>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { rotationErrorsFromJson(it[ROTATION_ERRORS] ?: "[]") }

    suspend fun addRotationError(error: RotationError) {
        context.dataStore.edit { prefs ->
            val current = rotationErrorsFromJson(prefs[ROTATION_ERRORS] ?: "[]").toMutableList()
            current.add(0, error)
            prefs[ROTATION_ERRORS] = current.take(10).toErrorJson()
        }
    }

    suspend fun clearRotationErrors() {
        context.dataStore.edit { it[ROTATION_ERRORS] = "[]" }
    }

    val pinnedSearches: Flow<List<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            try {
                val arr = JSONArray(prefs[PINNED_SEARCHES] ?: "[]")
                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
            } catch (_: Exception) { emptyList() }
        }

    suspend fun addPinnedSearch(query: String) {
        if (query.isBlank()) return
        context.dataStore.edit { prefs ->
            val current = try {
                val arr = JSONArray(prefs[PINNED_SEARCHES] ?: "[]")
                (0 until arr.length()).map { arr.optString(it) }.toMutableList()
            } catch (_: Exception) { mutableListOf() }
            if (query !in current) {
                current.add(0, query)
                prefs[PINNED_SEARCHES] = JSONArray(current.take(12)).toString()
            }
        }
    }

    suspend fun removePinnedSearch(query: String) {
        context.dataStore.edit { prefs ->
            val current = try {
                val arr = JSONArray(prefs[PINNED_SEARCHES] ?: "[]")
                (0 until arr.length()).map { arr.optString(it) }.toMutableList()
            } catch (_: Exception) { mutableListOf() }
            current.remove(query)
            prefs[PINNED_SEARCHES] = JSONArray(current).toString()
        }
    }

    val googleDriveBackupEnabled: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[GOOGLE_DRIVE_BACKUP_ENABLED] ?: true }

    suspend fun setGoogleDriveBackupEnabled(enabled: Boolean) {
        context.dataStore.edit { it[GOOGLE_DRIVE_BACKUP_ENABLED] = enabled }
        // Mirror to SharedPreferences so RotatoBackupAgent can read it synchronously
        context.getSharedPreferences("rotato_backup_cfg", Context.MODE_PRIVATE)
            .edit().putBoolean("google_drive_backup_enabled", enabled).apply()
    }

    val ignoredUpdateVersion: Flow<Int> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[IGNORED_UPDATE_VERSION] ?: 0 }

    suspend fun setIgnoredUpdateVersion(versionCode: Int) {
        context.dataStore.edit { it[IGNORED_UPDATE_VERSION] = versionCode }
    }

    val collectionSortOrder: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[COLLECTION_SORT_ORDER] ?: "DATE_ADDED" }

    suspend fun setCollectionSortOrder(order: String) {
        context.dataStore.edit { it[COLLECTION_SORT_ORDER] = order }
    }

    val wifiOnlyDiscover: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[WIFI_ONLY_DISCOVER] ?: false }

    suspend fun setWifiOnlyDiscover(enabled: Boolean) {
        context.dataStore.edit { it[WIFI_ONLY_DISCOVER] = enabled }
    }

    /**
     * Strict Never filtering: while any tag is blocked, sources whose posts carry no tags to
     * check (Wallhaven search, Reddit, photo sites) are left out, so nothing blocked can load
     * from them. On by default.
     */
    val strictNeverSources: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[STRICT_NEVER_SOURCES] ?: true }

    suspend fun setStrictNeverSources(enabled: Boolean) {
        context.dataStore.edit { it[STRICT_NEVER_SOURCES] = enabled }
    }

    /** True once the user has dismissed the plugin-system migration notice. */
    val pluginSystemIntroShown: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[PLUGIN_SYSTEM_INTRO_SHOWN] ?: false }

    suspend fun dismissPluginSystemIntro() {
        context.dataStore.edit { it[PLUGIN_SYSTEM_INTRO_SHOWN] = true }
    }

    val autoRefillEnabled: Flow<Boolean> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[AUTO_REFILL_ENABLED] ?: false }

    suspend fun setAutoRefillEnabled(enabled: Boolean) {
        context.dataStore.edit { it[AUTO_REFILL_ENABLED] = enabled }
    }

    /** Minimum image count before auto-refill triggers. Default 10. */
    val autoRefillMinCount: Flow<Int> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[AUTO_REFILL_MIN_COUNT] ?: 10 }

    suspend fun setAutoRefillMinCount(count: Int) {
        context.dataStore.edit { it[AUTO_REFILL_MIN_COUNT] = count.coerceAtLeast(1) }
    }
}
