package com.chrisalvis.rotato.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Collections and their wallpapers, stored in [CollectionsDatabase]. The API is unchanged from
 * when they lived in DataStore; that data is moved into the database once, on first use.
 */
class LocalListsPreferences(private val context: Context) {

    companion object {
        private val LISTS_KEY = stringPreferencesKey("local_lists_json")
        private val WALLPAPERS_KEY = stringPreferencesKey("local_list_wallpapers_json")
        private val migration = Mutex()
        @Volatile private var migrated = false
    }

    private val db = CollectionsDatabase.get(context)
    private val dao = db.dao()

    /** Moves collections out of DataStore the first time anything reads or writes them. */
    private suspend fun ensureMigrated() {
        if (migrated) return
        migration.withLock {
            if (migrated) return
            val prefs = context.dataStore.data.first()
            val listsJson = prefs[LISTS_KEY]
            val entriesJson = prefs[WALLPAPERS_KEY]
            if (listsJson != null || entriesJson != null) {
                val lists = parseLists(listsJson ?: "[]")
                val entries = parseWallpapers(entriesJson ?: "[]")
                db.withTransaction {
                    if (dao.collectionCount() == 0 && dao.entryCount() == 0) {
                        dao.upsertCollections(lists.mapIndexed { i, l -> l.toRow(i) })
                        dao.insertEntries(entries.map { it.toRow() })
                    }
                }
                context.dataStore.edit { it.remove(LISTS_KEY); it.remove(WALLPAPERS_KEY) }
            }
            migrated = true
        }
    }

    private fun <T> migratedFlow(source: () -> Flow<T>): Flow<T> = flow {
        ensureMigrated()
        source().collect { emit(it) }
    }

    val lists: Flow<List<LocalList>> = migratedFlow {
        dao.collectionsFlow().map { rows -> rows.mapNotNull { it.toList() } }
    }

    val allWallpapers: Flow<List<LocalWallpaperEntry>> = migratedFlow {
        dao.entriesFlow().map { rows -> rows.mapNotNull { it.toEntry() } }
    }

    fun wallpapersForList(listId: String): Flow<List<LocalWallpaperEntry>> =
        allWallpapers.map { all -> all.filter { it.listId == listId } }

    suspend fun createList(
        name: String,
        useAsRotation: Boolean = false,
        malConfig: MalCollectionConfig? = null,
    ): LocalList? {
        ensureMigrated()
        val trimmed = name.trim()
        if (trimmed.isBlank()) return null
        val list = LocalList(name = trimmed, useAsRotation = useAsRotation, malConfig = malConfig)
        // Callers rely on null for "name already taken"; returning the unsaved list made
        // them write entries under an id that doesn't exist.
        return db.withTransaction {
            val taken = dao.collections().mapNotNull { it.toList() }.any { it.name.equals(trimmed, ignoreCase = true) }
            if (taken) null else list.also { dao.upsertCollections(listOf(it.toRow(dao.maxPosition() + 1))) }
        }
    }

    suspend fun createListWithId(list: LocalList) {
        ensureMigrated()
        db.withTransaction {
            if (dao.collection(list.id) == null) dao.upsertCollections(listOf(list.toRow(dao.maxPosition() + 1)))
        }
    }

    suspend fun deleteList(id: String) {
        ensureMigrated()
        db.withTransaction {
            dao.deleteCollection(id)
            dao.deleteEntriesIn(id)
        }
    }

    /**
     * Moves a collection [delta] places earlier (negative) or later (positive) in the grid.
     * With [visibleIds], places are counted among those collections only, so it passes the
     * next one the user can see. Otherwise a hidden locked collection in between soaked up
     * the move and nothing seemed to happen.
     */
    suspend fun moveList(id: String, delta: Int, visibleIds: Set<String>? = null) {
        ensureMigrated()
        db.withTransaction {
            val rows = dao.collections().toMutableList()
            val from = rows.indexOfFirst { it.id == id }
            if (from == -1) return@withTransaction
            if (visibleIds == null) {
                val to = (from + delta).coerceIn(0, rows.lastIndex)
                if (to == from) return@withTransaction
                rows.add(to, rows.removeAt(from))
            } else {
                val shown = rows.filter { it.id == id || it.id in visibleIds }
                val at = shown.indexOfFirst { it.id == id }
                val target = (at + delta).coerceIn(0, shown.lastIndex)
                if (target == at) return@withTransaction
                val neighbourId = shown[target].id
                val moving = rows.removeAt(from)
                val neighbourAt = rows.indexOfFirst { it.id == neighbourId }
                rows.add(if (delta > 0) neighbourAt + 1 else neighbourAt, moving)
            }
            dao.upsertCollections(rows.mapIndexed { i, r -> r.copy(position = i) })
        }
    }

    /**
     * Moves entries to [targetListId] in one transaction. Entries already in the target (same
     * post or URL) are dropped instead of duplicated. Returns how many were moved.
     */
    suspend fun moveEntries(entryIds: Set<String>, targetListId: String): Int {
        ensureMigrated()
        if (entryIds.isEmpty()) return 0
        return db.withTransaction {
            val inTarget = dao.entriesIn(targetListId).mapNotNull { it.toEntry() }
            val ids = inTarget.mapTo(HashSet()) { it.postKey }
            val urls = inTarget.mapNotNullTo(HashSet()) { it.fullUrl.ifBlank { null } }
            val drop = mutableListOf<String>()
            var moved = 0
            // SQLite caps bound parameters per statement (999 before API 31); look up in chunks.
            val moving = entryIds.chunked(500).flatMap { dao.entriesById(it) }.mapNotNull { it.toEntry() }
            for (e in moving) {
                if (e.listId == targetListId) continue
                if (e.postKey in ids || (e.fullUrl.isNotBlank() && e.fullUrl in urls)) {
                    drop += e.id
                    continue
                }
                ids += e.postKey
                if (e.fullUrl.isNotBlank()) urls += e.fullUrl
                val m = e.copy(listId = targetListId)
                dao.moveEntry(m.id, targetListId, entryJson(m))
                moved++
            }
            drop.chunked(500).forEach { dao.deleteEntries(it) }
            moved
        }
    }

    /** Moves everything from [fromId] into [intoId] (skipping duplicates) and deletes [fromId]. */
    suspend fun mergeLists(fromId: String, intoId: String): Int {
        if (fromId == intoId) return 0
        ensureMigrated()
        val ids = dao.entriesIn(fromId).mapTo(HashSet()) { it.id }
        val moved = moveEntries(ids, intoId)
        deleteList(fromId)
        return moved
    }

    /** Returns true if the rename was applied, false if name is blank or already taken by another list. */
    suspend fun renameList(id: String, name: String): Boolean {
        ensureMigrated()
        val trimmed = name.trim()
        if (trimmed.isBlank()) return false
        return db.withTransaction {
            val lists = dao.collections().mapNotNull { it.toList() }
            if (lists.any { it.id != id && it.name.equals(trimmed, ignoreCase = true) }) return@withTransaction false
            updateList(id) { it.copy(name = trimmed) }
        }
    }

    /** Applies [change] to one collection. Returns false if it doesn't exist. */
    private suspend fun updateList(id: String, change: (LocalList) -> LocalList): Boolean {
        ensureMigrated()
        return db.withTransaction {
            val row = dao.collection(id) ?: return@withTransaction false
            val list = row.toList() ?: return@withTransaction false
            dao.upsertCollections(listOf(change(list).toRow(row.position)))
            true
        }
    }

    suspend fun setUseAsRotation(listId: String, enabled: Boolean) { updateList(listId) { it.copy(useAsRotation = enabled) } }

    suspend fun setBlurExempt(listId: String, exempt: Boolean) { updateList(listId) { it.copy(blurExempt = exempt) } }

    suspend fun setLocked(listId: String, locked: Boolean) { updateList(listId) { it.copy(isLocked = locked) } }

    suspend fun setCoverImage(listId: String, coverUrl: String) { updateList(listId) { it.copy(coverUrl = coverUrl) } }

    suspend fun setRotationTarget(listId: String, target: ScreenRotationTarget) { updateList(listId) { it.copy(rotationTarget = target) } }

    suspend fun setSmartRule(listId: String, rule: SmartRule?) { updateList(listId) { it.copy(smartRule = rule) } }

    suspend fun setRotationInterval(listId: String, minutes: Int?) { updateList(listId) { it.copy(rotationIntervalMinutes = minutes) } }

    suspend fun setLastRotationMs(listId: String, ms: Long) { updateList(listId) { it.copy(lastRotationMs = ms) } }

    suspend fun setMalConfig(listId: String, config: MalCollectionConfig?) { updateList(listId) { it.copy(malConfig = config) } }

    /** Changes what a collection follows from its current settings, so ones changed meanwhile survive. */
    suspend fun updateMalWatching(listId: String, change: (MalWatchingConfig) -> MalWatchingConfig) {
        updateList(listId) { l -> l.malWatching?.let { l.copy(malWatching = change(it)) } ?: l }
    }

    suspend fun setMalWatching(listId: String, config: MalWatchingConfig?) { updateList(listId) { it.copy(malWatching = config) } }

    /**
     * [explicit] marks a save the user made themselves; only that lets a Library-linked collection
     * bring back an image they deleted from the Library (automatic fills must not).
     */
    suspend fun addWallpaper(listId: String, wallpaper: BrainrotWallpaper, explicit: Boolean = false, followTag: String = ""): Boolean {
        ensureMigrated()
        // Cleared first (and even if it's already saved) so the Library sync never sees a stale block.
        if (explicit) RotatoPreferences(context).clearLibraryRemovedKeys(poolKeys(wallpaper.source, wallpaper.id))
        val added = db.withTransaction {
            // The collection may have been deleted meanwhile; saving into it would vanish silently.
            if (dao.collection(listId) == null) return@withTransaction false
            if (dao.countMatching(listId, wallpaper.source, wallpaper.id, wallpaper.fullUrl) > 0) return@withTransaction false
            val entry = LocalWallpaperEntry(
                listId = listId,
                sourceId = wallpaper.id,
                source = wallpaper.source,
                thumbUrl = wallpaper.thumbUrl,
                sampleUrl = wallpaper.sampleUrl,
                fullUrl = wallpaper.fullUrl,
                resolution = wallpaper.resolution,
                pageUrl = wallpaper.pageUrl,
                tags = wallpaper.tags,
                isVideo = wallpaper.isVideo,
                isNsfw = wallpaper.isNsfw,
                followTag = followTag,
            )
            dao.insertEntries(listOf(entry.toRow()))
            true
        }
        return added
    }

    suspend fun addLocalImage(listId: String, relativePath: String) {
        val uuid = relativePath.substringAfterLast("/").substringBeforeLast(".")
        addWallpaperEntries(listOf(LocalWallpaperEntry(
            listId = listId,
            sourceId = uuid,
            source = "device",
            thumbUrl = relativePath,
            fullUrl = relativePath,
            resolution = "",
            pageUrl = "",
            tags = emptyList()
        )))
    }

    suspend fun addWallpaperEntry(entry: LocalWallpaperEntry) = addWallpaperEntries(listOf(entry))

    /** Removes several entries in one write. */
    suspend fun removeWallpapers(entryIds: Set<String>) {
        if (entryIds.isEmpty()) return
        ensureMigrated()
        // SQLite caps bound parameters per statement; delete in chunks.
        db.withTransaction { entryIds.chunked(500).forEach { dao.deleteEntries(it) } }
    }

    /** Adds several entries in one write, skipping ones already in their collection. */
    suspend fun addWallpaperEntries(entries: List<LocalWallpaperEntry>) {
        if (entries.isEmpty()) return
        ensureMigrated()
        db.withTransaction {
            val existing = HashSet<Pair<String, String>>()
            entries.map { it.listId }.distinct().forEach { listId ->
                dao.entriesIn(listId).forEach { existing += it.listId to postKey(it.source, it.sourceId) }
            }
            val fresh = entries.filter { existing.add(it.listId to it.postKey) }
            if (fresh.isNotEmpty()) dao.insertEntries(fresh.map { it.toRow() })
        }
    }

    suspend fun removeWallpaper(entryId: String) = removeWallpapers(setOf(entryId))

    /** Rewrites entries in place (same id, collection and position), e.g. a refreshed link or new tags. */
    suspend fun updateEntries(entries: List<LocalWallpaperEntry>) {
        if (entries.isEmpty()) return
        ensureMigrated()
        db.withTransaction {
            entries.forEach { e -> dao.updateEntry(e.id, e.sourceId, e.source, e.fullUrl, entryJson(e)) }
        }
    }

    // --- rows ---

    private fun LocalList.toRow(position: Int) = CollectionRow(id = id, position = position, json = listJson(this))

    private fun CollectionRow.toList(): LocalList? = parseLists("[$json]").firstOrNull()

    private fun LocalWallpaperEntry.toRow() = EntryRow(
        id = id, listId = listId, sourceId = sourceId, source = source, fullUrl = fullUrl, json = entryJson(this),
    )

    private fun EntryRow.toEntry(): LocalWallpaperEntry? = parseWallpapers("[$json]").firstOrNull()

    private fun listJson(l: LocalList): String = JSONArray(serializeLists(listOf(l))).getJSONObject(0).toString()

    private fun entryJson(e: LocalWallpaperEntry): String = JSONArray(serializeWallpapers(listOf(e))).getJSONObject(0).toString()

    // --- serialization ---

    private fun parseLists(json: String): List<LocalList> = try {
        val arr = JSONArray(json)
        arr.mapObjectsSafely { o ->
            val smartRuleObj = o.optJSONObject("smartRule")
            val smartRule = if (smartRuleObj != null) SmartRule(
                requireAll = smartRuleObj.optJSONArray("requireAll")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                requireAny = smartRuleObj.optJSONArray("requireAny")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                excludeAny = smartRuleObj.optJSONArray("excludeAny")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
            ) else null
            val malConfigObj = o.optJSONObject("malConfig")
            val malConfig = if (malConfigObj != null) {
                MalCollectionConfig(
                    animeTitle = malConfigObj.optString("animeTitle", ""),
                    animeQuery = malConfigObj.optString("animeQuery", ""),
                    characterTags = malConfigObj.optJSONArray("characterTags")
                        ?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }
                        ?: emptyList(),
                    sourcePluginId = malConfigObj.optString("sourcePluginId").ifBlank { null },
                    sourceInstanceId = malConfigObj.optString("sourceInstanceId", ""),
                    fillCount = malConfigObj.optInt("fillCount", 25).coerceAtLeast(1),
                    matchAny = malConfigObj.optBoolean("matchAny", false),
                    autoAddToLibrary = malConfigObj.optBoolean("autoAddToLibrary", false),
                    nsfwOverride = malConfigObj.takeIf { it.has("nsfwOverride") }?.optBoolean("nsfwOverride"),
                    minResolution = runCatching {
                        MinResolution.valueOf(malConfigObj.optString("minResolution", MinResolution.ANY.name))
                    }.getOrDefault(MinResolution.ANY),
                    aspectRatio = runCatching {
                        AspectRatio.valueOf(malConfigObj.optString("aspectRatio", AspectRatio.ANY.name))
                    }.getOrDefault(AspectRatio.ANY),
                    useMalFilter = malConfigObj.optBoolean("useMalFilter", false),
                ).takeIf { it.animeTitle.isNotBlank() }
            } else null
            LocalList(
                id = o.getString("id"),
                name = o.getString("name"),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                useAsRotation = o.optBoolean("useAsRotation", false),
                rotationTarget = runCatching { ScreenRotationTarget.valueOf(o.optString("rotationTarget", "BOTH")) }.getOrDefault(ScreenRotationTarget.BOTH),
                isLocked = o.optBoolean("isLocked", false),
                coverUrl = o.optString("coverUrl", ""),
                smartRule = smartRule,
                malConfig = malConfig,
                rotationIntervalMinutes = o.takeIf { it.has("rotationIntervalMinutes") }?.optInt("rotationIntervalMinutes"),
                lastRotationMs = o.optLong("lastRotationMs", 0L),
                blurExempt = o.optBoolean("blurExempt", false),
                malWatching = parseMalWatching(o.optJSONObject("malWatching")),
            )
        }
    } catch (_: Exception) { emptyList() }

    private fun serializeLists(lists: List<LocalList>): String =
        JSONArray().also { arr ->
            lists.forEach { l ->
                arr.put(JSONObject().apply {
                    put("id", l.id)
                    put("name", l.name)
                    put("createdAt", l.createdAt)
                    put("useAsRotation", l.useAsRotation)
                    put("rotationTarget", l.rotationTarget.name)
                    put("isLocked", l.isLocked)
                    put("coverUrl", l.coverUrl)
                    put("blurExempt", l.blurExempt)
                    if (l.smartRule != null && !l.smartRule.isEmpty) {
                        put("smartRule", JSONObject().apply {
                            put("requireAll", JSONArray(l.smartRule.requireAll))
                            put("requireAny", JSONArray(l.smartRule.requireAny))
                            put("excludeAny", JSONArray(l.smartRule.excludeAny))
                        })
                    }
                    l.malWatching?.let { put("malWatching", malWatchingJson(it)) }
                    l.rotationIntervalMinutes?.let { put("rotationIntervalMinutes", it) }
                    if (l.lastRotationMs > 0L) put("lastRotationMs", l.lastRotationMs)
                    if (l.malConfig != null && l.malConfig.animeTitle.isNotBlank()) {
                        put("malConfig", JSONObject().apply {
                            put("animeTitle", l.malConfig.animeTitle)
                            put("animeQuery", l.malConfig.animeQuery)
                            put("characterTags", JSONArray(l.malConfig.characterTags))
                            put("sourcePluginId", l.malConfig.sourcePluginId ?: "")
                            put("sourceInstanceId", l.malConfig.sourceInstanceId)
                            put("fillCount", l.malConfig.fillCount)
                            put("matchAny", l.malConfig.matchAny)
                            put("autoAddToLibrary", l.malConfig.autoAddToLibrary)
                            l.malConfig.nsfwOverride?.let { put("nsfwOverride", it) }
                            put("minResolution", l.malConfig.minResolution.name)
                            put("aspectRatio", l.malConfig.aspectRatio.name)
                            put("useMalFilter", l.malConfig.useMalFilter)
                        })
                    }
                })
            }
        }.toString()

    private fun parseWallpapers(json: String): List<LocalWallpaperEntry> = try {
        val arr = JSONArray(json)
        arr.mapObjectsSafely { o ->
            val tagsArr = o.optJSONArray("tags")
            val listId = o.getString("listId")
            val sourceId = o.getString("sourceId")
            LocalWallpaperEntry(
                // Deterministic fallback so the same entry always gets the same ID
                // even for entries persisted before we started writing the "id" field.
                id = o.optString("id").ifBlank {
                    UUID.nameUUIDFromBytes("$listId:$sourceId".toByteArray()).toString()
                },
                listId = listId,
                sourceId = sourceId,
                source = o.optString("source", ""),
                thumbUrl = o.optString("thumbUrl", ""),
                sampleUrl = o.optString("sampleUrl", ""),
                fullUrl = o.optString("fullUrl", ""),
                resolution = o.optString("resolution", ""),
                pageUrl = o.optString("pageUrl", ""),
                tags = if (tagsArr != null) (0 until tagsArr.length()).map { tagsArr.getString(it) } else emptyList(),
                addedAt = o.optLong("addedAt", System.currentTimeMillis()),
                isVideo = o.optBoolean("isVideo", false),
                isNsfw = o.optBoolean("isNsfw", false),
                followTag = o.optString("followTag", ""),
            )
        }
    } catch (_: Exception) { emptyList() }

    private fun serializeWallpapers(entries: List<LocalWallpaperEntry>): String =
        JSONArray().also { arr ->
            entries.forEach { e ->
                arr.put(JSONObject().apply {
                    put("id", e.id)
                    put("listId", e.listId)
                    put("sourceId", e.sourceId)
                    put("source", e.source)
                    put("thumbUrl", e.thumbUrl)
                    put("sampleUrl", e.sampleUrl)
                    put("fullUrl", e.fullUrl)
                    put("resolution", e.resolution)
                    put("pageUrl", e.pageUrl)
                    put("tags", JSONArray(e.tags))
                    put("addedAt", e.addedAt)
                    put("isVideo", e.isVideo)
                    put("isNsfw", e.isNsfw)
                    if (e.followTag.isNotBlank()) put("followTag", e.followTag)
                })
            }
        }.toString()
}

/** Identifies a post. Sites reuse the same numeric ids, so an id alone can mean two pictures. */
fun postKey(source: String, sourceId: String): String = "${source.lowercase()}:$sourceId"

val LocalWallpaperEntry.postKey: String get() = postKey(source, sourceId)

internal fun malWatchingJson(c: MalWatchingConfig): JSONObject = JSONObject().apply {
    put("perShow", c.perShow)
    put("shows", JSONObject().also { o -> c.shows.forEach { (title, tag) -> o.put(title, tag) } })
    if (c.lastSyncMs > 0L) put("lastSyncMs", c.lastSyncMs)
    put("follow", c.follow.name)
    put("topShows", c.topShows)
    put("episodeDays", c.episodeDays)
    put("airing", JSONObject().also { o -> c.airing.forEach { (tag, slot) -> o.put(tag, slot) } })
}

internal fun parseMalWatching(o: JSONObject?): MalWatchingConfig? {
    if (o == null) return null
    fun strings(key: String): Map<String, String> {
        val obj = o.optJSONObject(key) ?: return emptyMap()
        return buildMap { obj.keys().forEach { k -> obj.optString(k).takeIf { it.isNotBlank() }?.let { put(k, it) } } }
    }
    return MalWatchingConfig(
        perShow = o.optInt("perShow", 10).coerceIn(1, 100),
        shows = strings("shows"),
        lastSyncMs = o.optLong("lastSyncMs", 0L),
        follow = runCatching { MalFollow.valueOf(o.optString("follow", MalFollow.WATCHING.name)) }.getOrDefault(MalFollow.WATCHING),
        topShows = o.optInt("topShows", 10).coerceIn(1, 50),
        airing = strings("airing"),
        episodeDays = o.optBoolean("episodeDays", true),
    )
}
