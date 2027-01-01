package com.chrisalvis.rotato.ui

import android.app.Application
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.chrisalvis.rotato.R
import com.chrisalvis.rotato.RotatoApp
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.chrisalvis.rotato.data.AspectRatio
import com.chrisalvis.rotato.data.BrainrotFilters
import com.chrisalvis.rotato.data.BrowseWallpaper
import com.chrisalvis.rotato.data.FeedRepository
import com.chrisalvis.rotato.data.LocalList
import com.chrisalvis.rotato.data.LocalListsPreferences
import com.chrisalvis.rotato.data.MalCollectionConfig
import com.chrisalvis.rotato.data.MalPreferences
import com.chrisalvis.rotato.data.LocalSource
import com.chrisalvis.rotato.data.LocalSourcesPreferences
import com.chrisalvis.rotato.data.LocalWallpaperEntry
import com.chrisalvis.rotato.data.MinResolution
import com.chrisalvis.rotato.data.RotatoPreferences
import com.chrisalvis.rotato.data.SmartRule
import com.chrisalvis.rotato.data.ScheduleEntry
import com.chrisalvis.rotato.data.SchedulePreferences
import com.chrisalvis.rotato.data.dataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import com.chrisalvis.rotato.data.sanitizeFilename
import com.chrisalvis.rotato.data.poolKey
import com.chrisalvis.rotato.data.poolKeys
import com.chrisalvis.rotato.data.postKey
import com.chrisalvis.rotato.data.findPoolFile
import com.chrisalvis.rotato.data.historyFromJson
import com.chrisalvis.rotato.data.withBackupSettings
import com.chrisalvis.rotato.data.plugins.PluginExecutor
import com.chrisalvis.rotato.data.plugins.PluginRepository
import com.chrisalvis.rotato.data.plugins.normalizeBooruQuery
import com.chrisalvis.rotato.worker.ScheduleReceiver
import java.io.File
import java.net.URLEncoder
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

enum class WallpaperSortOrder { DATE_ADDED, SOURCE, RESOLUTION }

class BrowseViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application
    private val localLists = LocalListsPreferences(application)
    private val prefs = RotatoPreferences(application)
    private val imageDir = File(application.filesDir, "rotato_images").also { it.mkdirs() }
    private val feedRepo = FeedRepository(imageDir)
    private val pluginRepo = PluginRepository(application)
    private val localSources = LocalSourcesPreferences(application)
    private val malPrefs = MalPreferences(application)
    private lateinit var processLifecycleObserver: DefaultLifecycleObserver

    val videoPreviewMode: StateFlow<com.chrisalvis.rotato.data.VideoPreviewMode> = prefs.settings
        .map { it.videoPreviewMode }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.chrisalvis.rotato.data.VideoPreviewMode.AUTOPLAY)

    val nsfwBlurEnabled: StateFlow<Boolean> = prefs.nsfwBlurEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    // All lists including locked ones (source of truth)
    private val _allLists: StateFlow<List<LocalList>> = localLists.lists
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // IDs of locked lists unlocked for this session (shared app-level, cleared when app is backgrounded)
    private val _unlockedListIds = getApplication<com.chrisalvis.rotato.RotatoApp>().unlockedListIds
    val unlockedListIds: StateFlow<Set<String>> = _unlockedListIds.asStateFlow()

    // Lists visible to the user: unlocked + not locked
    val lists: StateFlow<List<LocalList>> = combine(_allLists, _unlockedListIds) { all, unlocked ->
        all.filter { !it.isLocked || unlocked.contains(it.id) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val nsfwHidden = getApplication<com.chrisalvis.rotato.RotatoApp>().nsfwHidden

    // Count of locked collections hidden from the grid (never mentioned with the content filter on)
    val lockedHiddenCount: StateFlow<Int> = combine(_allLists, _unlockedListIds, nsfwHidden) { all, unlocked, hidden ->
        if (hidden) 0 else all.count { it.isLocked && !unlocked.contains(it.id) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    // Counts match what the grid shows: NSFW images don't count while the content filter is on.
    val listCounts: StateFlow<Map<String, Int>> = combine(localLists.allWallpapers, nsfwHidden) { all, hidden ->
            (if (hidden) all.filter { !it.isNsfw } else all).groupBy { it.listId }.mapValues { (_, v) -> v.size }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Wallpapers per collection that the last Collection doctor check found gone from their site. */
    val brokenCounts: StateFlow<Map<String, Int>> = combine(localLists.allWallpapers, prefs.brokenEntryIds) { all, broken ->
            if (broken.isEmpty()) emptyMap()
            else all.filter { it.id in broken }.groupBy { it.listId }.mapValues { (_, v) -> v.size }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val allKnownTags: StateFlow<List<String>> = combine(
        localLists.allWallpapers,
        prefs.historyJson.map { historyFromJson(it) },
    ) { saved, history ->
        (saved.flatMap { it.tags } + history.flatMap { it.tags })
            .map { it.lowercase() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeSources: StateFlow<List<LocalSource>> = localSources.sources
        .map { it.filter { src -> src.enabled } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val malAnimeEntries = malPrefs.animeEntries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val malLoggedIn: StateFlow<Boolean> = malPrefs.isLoggedIn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _malRefreshing = MutableStateFlow(false)
    val malRefreshing: StateFlow<Boolean> = _malRefreshing.asStateFlow()

    /**
     * Lists saved before English titles and posters were fetched have neither; refresh once so
     * the anime picker can show them. [force] refreshes regardless (pull the latest list).
     */
    fun refreshMalListIfStale(force: Boolean = false) {
        if (_malRefreshing.value) return
        viewModelScope.launch {
            if (!malPrefs.isLoggedIn.first()) return@launch
            val entries = malPrefs.animeEntries.first()
            if (!force && entries.isNotEmpty() && entries.any { it.hasDetails }) return@launch
            _malRefreshing.update { true }
            try {
                com.chrisalvis.rotato.data.MalRepository(app).fetchAnimeList().getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { malPrefs.setAnimeEntries(it) }
            } finally {
                _malRefreshing.update { false }
            }
        }
    }

    /**
     * A handful of images for [tags] from the enabled sources, for previewing a collection
     * before it's made. Same NSFW rules and blocklist as filling.
     */
    suspend fun previewImages(tags: String, matchAny: Boolean, limit: Int = 9): List<com.chrisalvis.rotato.data.BrainrotWallpaper> {
        if (tags.isBlank()) return emptyList()
        val manifests = pluginRepo.installedManifests.first()
        val globalNsfw = prefs.nsfwMode.first()
        val blocklist = com.chrisalvis.rotato.data.ContentBlocklist.load(app, globalNsfw)
        val filters = BrainrotFilters(matchAny = matchAny, serverExcludeTags = blocklist.tags.shuffled())
        val sources = localSources.sources.first().filter { it.enabled }.mapNotNull { src ->
            val manifest = manifests.find { it.id.equals(src.pluginId, ignoreCase = true) } ?: return@mapNotNull null
            val nsfw = globalNsfw && src.nsfwEnabled != false
            if (!PluginExecutor.canServe(manifest, nsfw, src) || !blocklist.allowsSource(manifest)) null else Triple(src, manifest, nsfw)
        }
        val results = kotlinx.coroutines.coroutineScope {
            sources.map { (src, manifest, nsfw) ->
                async(Dispatchers.IO) {
                    runCatching { PluginExecutor.fetchPage(manifest, src, tags.trim(), emptyList(), nsfw, filters, limit) }
                        .getOrDefault(emptyList())
                        .filter { !it.isVideo && !blocklist.blocks(it) && (globalNsfw || !it.isNsfw) }
                }
            }.awaitAll()
        }
        // Interleave sources so one site doesn't fill the whole preview.
        val out = mutableListOf<com.chrisalvis.rotato.data.BrainrotWallpaper>()
        var i = 0
        while (out.size < limit && results.any { i < it.size }) {
            results.forEach { r -> if (i < r.size && out.size < limit) out += r[i] }
            i++
        }
        return out
    }

    /** One-tap start: a collection for each of [entries], using each show's series tag. */
    fun createCollectionsForShows(entries: List<com.chrisalvis.rotato.data.MalAnimeEntry>, autoAddToLibrary: Boolean) {
        viewModelScope.launch {
            val existing = _allLists.value.map { it.name.lowercase() }.toSet()
            entries.filter { it.displayTitle.lowercase() !in existing }.forEach { entry ->
                // English, romaji and Japanese names are all tried; the cleaned romaji title otherwise.
                val tag = com.chrisalvis.rotato.data.AnimeTagResolver.queriesFor(malPrefs, listOf(entry), waitMs = 10_000)[entry.title]
                    // Not resolved yet: save no query, so each fill looks the tag up again.
                    ?.takeIf { it != com.chrisalvis.rotato.data.AnimeTagResolver.fallbackQuery(entry) }
                createMalCollection(
                    name = entry.displayTitle,
                    animeTitle = entry.title,
                    characterTags = emptyList(),
                    pluginId = null,
                    instanceId = null,
                    fillCount = 25,
                    matchAny = false,
                    autoAddToLibrary = autoAddToLibrary,
                    nsfwOverride = null,
                    minResolution = MinResolution.ANY,
                    aspectRatio = AspectRatio.ANY,
                    useMalFilter = false,
                    animeQuery = tag,
                )
            }
        }
    }

    // ── Set as wallpaper and fold pairs, same as Discover's viewer ──────────────────────────

    private fun historyItem(wp: BrowseWallpaper) = com.chrisalvis.rotato.data.WallpaperHistoryItem(
        thumbUrl = wp.thumbUrl, sampleUrl = wp.sampleUrl, fullUrl = wp.fullUrl,
        source = wp.source, timestamp = System.currentTimeMillis(),
        tags = wp.tags, pageUrl = wp.pageUrl, isNsfw = wp.isNsfw,
    )

    fun setAsWallpaper(wp: BrowseWallpaper) {
        viewModelScope.launch {
            if (wp.isVideo && !com.chrisalvis.rotato.live.LiveWallpaper.isActive(app)) {
                _fetchFillResult.emit("Turn on the Rotato live wallpaper (Settings › Rotation) to use videos")
                return@launch
            }
            if (wp.isVideo) _fetchFillResult.emit("Downloading video…")
            val err = if (wp.isVideo) {
                com.chrisalvis.rotato.data.applyVideoWallpaperFromUrl(app, wp.fullUrl.ifBlank { wp.sampleUrl }, wp.pageUrl, wp.isNsfw, historyItem(wp))
            } else {
                com.chrisalvis.rotato.data.applyWallpaperFromUrl(app, wp.fullUrl.ifBlank { wp.sampleUrl.ifBlank { wp.thumbUrl } }, wp.isNsfw, historyItem(wp))
            }
            _fetchFillResult.emit(err ?: if (wp.isVideo) "Video wallpaper set!" else "Wallpaper set!")
        }
    }

    /** Love/Never a tag from the Collections viewer, the same as from Discover. */
    fun setTagTier(tag: String, tier: com.chrisalvis.rotato.data.TagTier, isNsfw: Boolean) {
        viewModelScope.launch {
            com.chrisalvis.rotato.data.TastePreferences(app).setTagTier(tag.trim().lowercase(), tier, isNsfw)
            _fetchFillResult.emit(
                if (tier == com.chrisalvis.rotato.data.TagTier.NEVER) "Discover won't show \"${tag.replace('_', ' ')}\" anymore"
                else "Discover will show more \"${tag.replace('_', ' ')}\""
            )
            if (tier == com.chrisalvis.rotato.data.TagTier.NEVER) com.chrisalvis.rotato.data.warnSavedWithNeverTag(app, tag)
        }
    }

    /** True when this phone can show a different wallpaper on each Fold screen. */
    val canFoldPair: Boolean = com.chrisalvis.rotato.data.supportsFoldPairs(application)

    private val _foldPairOuter = MutableStateFlow<BrowseWallpaper?>(null)
    /** Image picked for the cover screen while the user looks for an inside one. */
    val foldPairOuter: StateFlow<BrowseWallpaper?> = _foldPairOuter.asStateFlow()
    private val _foldPairBusy = MutableStateFlow(false)
    val foldPairBusy: StateFlow<Boolean> = _foldPairBusy.asStateFlow()

    fun pickFoldOuter(wp: BrowseWallpaper?) { _foldPairOuter.value = wp }

    /** Saves [outer] (cover screen) and [inner] (inside) as a fold pair in the Library and sets it. */
    fun saveFoldPair(outer: BrowseWallpaper, inner: BrowseWallpaper) {
        if (_foldPairBusy.value) return
        viewModelScope.launch {
            _foldPairBusy.value = true
            try {
                val dir = File(app.filesDir, "rotato_images").apply { mkdirs() }
                val repo = com.chrisalvis.rotato.data.FeedRepository(dir)
                val files = listOf(outer, inner).map { wp ->
                    (com.chrisalvis.rotato.data.imageSourceFor(app, wp.fullUrl) as? File)?.takeIf { it.exists() }
                        ?: repo.downloadWallpaper(wp.sourceId, wp.fullUrl, wp.sampleUrl, source = wp.source)
                            ?.also { if (wp.isNsfw) prefs.setFileNsfw(it, true) }
                            ?.let { File(dir, it) }
                }
                val (outerFile, innerFile) = files
                if (outerFile == null || innerFile == null) {
                    _fetchFillResult.emit("Couldn't download both images")
                    return@launch
                }
                prefs.saveFoldPair(com.chrisalvis.rotato.data.FoldPair(outerFile.absolutePath, innerFile.absolutePath))
                val err = withContext(Dispatchers.IO) { com.chrisalvis.rotato.data.applyWallpaperFile(app, outerFile) }
                _foldPairOuter.value = null
                _fetchFillResult.emit(err ?: "Fold pair set · saved to Library")
            } finally {
                _foldPairBusy.value = false
            }
        }
    }

    val managedMalCollectionCount: StateFlow<Int> = _allLists
        .map { lists -> lists.count { it.isMalManaged } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val scheduleEntries: StateFlow<List<ScheduleEntry>> = SchedulePreferences(application).entries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _fetchFillLoading = MutableStateFlow(false)
    val fetchFillLoading: StateFlow<Boolean> = _fetchFillLoading.asStateFlow()

    private val _fetchFillResult = MutableSharedFlow<String>()
    val fetchFillResult: SharedFlow<String> = _fetchFillResult.asSharedFlow()

    /** [message] is the one that announces this fill; only that message may offer Undo. */
    data class LastFillState(val listId: String, val listName: String, val entryIds: Set<String>, val message: String)
    private val _lastFillState = MutableStateFlow<LastFillState?>(null)
    val lastFillState: StateFlow<LastFillState?> = _lastFillState.asStateFlow()

    private val _tagSuggestions = MutableStateFlow<List<String>>(emptyList())
    val tagSuggestions: StateFlow<List<String>> = _tagSuggestions.asStateFlow()
    private var tagSuggestionsJob: Job? = null

    fun fetchTagSuggestions(query: String) {
        val token = query.trimEnd().substringAfterLast(' ').trim()
        if (token.length < 2) {
            clearTagSuggestions()
            return
        }
        tagSuggestionsJob?.cancel()
        tagSuggestionsJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val encodedToken = URLEncoder.encode(token, Charsets.UTF_8.name())
                val url = "https://danbooru.donmai.us/tags.json?search[name_matches]=${encodedToken}*&search[order]=count&limit=8"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Rotato/1.0")
                    .build()
                healthClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) { _tagSuggestions.update { emptyList() }; return@use }
                    val arr = JSONArray(resp.body?.string().orEmpty())
                    val tags = (0 until arr.length()).mapNotNull { i ->
                        arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }
                    }
                    _tagSuggestions.update { tags }
                }
            } catch (_: Exception) {
                _tagSuggestions.update { emptyList() }
            }
        }
    }

    fun clearTagSuggestions() {
        tagSuggestionsJob?.cancel()
        _tagSuggestions.update { emptyList() }
    }

    /**
     * Four recent images per collection without a chosen cover, shown as a 2×2 mosaic on its
     * card. NSFW images are left out since cards are always visible.
     */
    val listMosaics: StateFlow<Map<String, List<String>>> = combine(_allLists, localLists.allWallpapers) { lists, all ->
        val wallpapersByList = all.groupBy { it.listId }
        val poolFiles = poolFilesByStem(app.filesDir)
        lists.filter { it.coverUrl.isBlank() }.associate { list ->
            list.id to wallpapersByList[list.id].orEmpty()
                .filter { !it.isNsfw && !it.isVideo }
                .sortedByDescending { it.addedAt }
                .take(4)
                .map { e -> resolveEntryUrl(e.thumbUrl.ifBlank { e.fullUrl }, app.filesDir, e.source, e.sourceId, poolFiles) }
                .filter { it.isNotBlank() }
        }.filterValues { it.size == 4 }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val listCovers: StateFlow<Map<String, String?>> = combine(
        _allLists, localLists.allWallpapers, prefs.nsfwBlurEnabled, prefs.nsfwHidden,
    ) { lists, all, blurNsfw, hideNsfw ->
        val wallpapersByList = all.groupBy { it.listId }
        val poolFiles = poolFilesByStem(app.filesDir)
        lists.associate { list ->
            val explicitCover = list.coverUrl
                .takeIf { it.isNotBlank() }
                ?.let { resolveEntryUrl(it, app.filesDir, "", "", poolFiles) }
                ?.takeIf { it.isNotBlank() }
            // Covers aren't blurred, so an NSFW image only becomes one where it'd show clear anyway.
            val fallbackCover = wallpapersByList[list.id]
                ?.filterNot { it.isNsfw && (hideNsfw || (blurNsfw && !list.blurExempt)) }
                ?.maxByOrNull { it.addedAt }
                ?.let { entry ->
                    val rawUrl = entry.thumbUrl.ifBlank { entry.fullUrl }
                    resolveEntryUrl(rawUrl, app.filesDir, entry.source, entry.sourceId, poolFiles)
                }
                ?.takeIf { it.isNotBlank() }
            list.id to (explicitCover ?: fallbackCover)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    // Store selected list by ID so it auto-clears when a list becomes hidden (locked)
    private val _selectedListId = MutableStateFlow<String?>(null)
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()
    private val _collectionSearch = MutableStateFlow("")
    val collectionSearch: StateFlow<String> = _collectionSearch.asStateFlow()
    private val _sortOrder = MutableStateFlow(WallpaperSortOrder.DATE_ADDED)
    val sortOrder: StateFlow<WallpaperSortOrder> = _sortOrder.asStateFlow()

    init {
        viewModelScope.launch {
            val saved = prefs.collectionSortOrder.first()
            _sortOrder.update { runCatching { WallpaperSortOrder.valueOf(saved) }.getOrDefault(WallpaperSortOrder.DATE_ADDED) }
        }
    }
    private val _duplicateWarning = MutableSharedFlow<String>()
    val duplicateWarning: SharedFlow<String> = _duplicateWarning.asSharedFlow()
    private val _exportCompletion = MutableSharedFlow<Int>()
    val exportCompletion: SharedFlow<Int> = _exportCompletion.asSharedFlow()
    private val _exportProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val exportProgress: StateFlow<Pair<Int, Int>?> = _exportProgress.asStateFlow()
    private val _restoreProgress = MutableStateFlow<String?>(null)
    val restoreProgress: StateFlow<String?> = _restoreProgress.asStateFlow()
    private val _downloadAllProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val downloadAllProgress: StateFlow<Pair<Int, Int>?> = _downloadAllProgress.asStateFlow()

    fun setSearchQuery(q: String) { _searchQuery.update { q } }
    fun setCollectionSearch(q: String) { _collectionSearch.update { q } }
    fun setSortOrder(order: WallpaperSortOrder) {
        _sortOrder.update { order }
        viewModelScope.launch { prefs.setCollectionSortOrder(order.name) }
    }

    val selectedList: StateFlow<LocalList?> = combine(lists, _selectedListId) { visible, id ->
        visible.find { it.id == id }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val visibleWallpaperEntries: StateFlow<List<LocalWallpaperEntry>> =
        combine(localLists.allWallpapers, _selectedListId, lists, _collectionSearch, _sortOrder) { all, id, visible, query, sortOrder ->
            if (id == null || visible.none { it.id == id }) return@combine emptyList()
            val listEntries = all.filter { it.listId == id }
            val matched = if (query.isBlank()) listEntries else listEntries.filter { entry ->
                entry.tags.any { it.contains(query, ignoreCase = true) } ||
                entry.source.contains(query, ignoreCase = true)
            }
            matched.sortedFor(sortOrder)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val wallpapers: StateFlow<List<BrowseWallpaper>> = combine(visibleWallpaperEntries, nsfwHidden) { entries, hidden ->
            if (hidden) entries.filter { !it.isNsfw } else entries
        }
        .map { entries ->
            // One directory listing for the whole collection, not one per image.
            val poolFiles = poolFilesByStem(app.filesDir)
            entries.map { it.toBrowseWallpaper(app.filesDir, poolFiles) }
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _inRotation = MutableStateFlow<Set<String>>(emptySet())
    val inRotation: StateFlow<Set<String>> = _inRotation.asStateFlow()

    private val _downloading = MutableStateFlow<Set<String>>(emptySet())
    val downloading: StateFlow<Set<String>> = _downloading.asStateFlow()

    private val _selectionMode = MutableStateFlow(false)
    val selectionMode: StateFlow<Boolean> = _selectionMode.asStateFlow()

    private val _selected = MutableStateFlow<Set<String>>(emptySet())
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()

    private val _showCreateDialog = MutableStateFlow(false)
    val showCreateDialog: StateFlow<Boolean> = _showCreateDialog.asStateFlow()

    private val _brokenEntryIds = MutableStateFlow<Set<String>>(emptySet())
    val brokenEntryIds: StateFlow<Set<String>> = _brokenEntryIds.asStateFlow()

    private val _isCheckingLinks = MutableStateFlow(false)
    val isCheckingLinks: StateFlow<Boolean> = _isCheckingLinks.asStateFlow()

    private val healthClient: OkHttpClient = com.chrisalvis.rotato.data.SharedHttp.withTimeouts(8, 8)

    private var linkCheckJob: Job? = null

    init {
        _inRotation.update {
            imageDir.listFiles()?.map { it.nameWithoutExtension }?.toSet() ?: emptySet()
        }
        // Session unlock is cleared by RotatoApp after the app has been in the background for a
        // few minutes; rotation workers don't depend on it.
        processLifecycleObserver = object : DefaultLifecycleObserver {}
        ProcessLifecycleOwner.get().lifecycle.addObserver(processLifecycleObserver)

        // React to new wallpapers in manual collections and auto-populate smart collections.
        // We only watch non-smart entries so adding to smart collections doesn't re-trigger.
        // Use Eagerly so the observer stays hot even when no UI subscribers are active.
        viewModelScope.launch {
            combine(localLists.allWallpapers, localLists.lists, prefs.smartExcludedIds) { allEntries, lists, excluded ->
                Triple(allEntries, lists, excluded)
            }.collect { (allEntries, lists, excluded) ->
                val smartLists = lists.filter { it.isSmartCollection }
                if (smartLists.isEmpty()) return@collect
                for (smartList in smartLists) {
                    val rule = smartList.smartRule ?: continue
                    val toAdd = smartCandidates(smartList, rule, allEntries, lists, excluded[smartList.id].orEmpty())
                    // One write per smart collection; adding entry by entry re-fired this observer
                    // for every single image.
                    if (toAdd.isNotEmpty()) localLists.addWallpaperEntries(toAdd)
                }
            }
        }
    }

    /**
     * Entries a smart collection should pick up. Images from locked collections only flow into a
     * smart collection that is itself locked, so a rule can't surface them in an unlocked one.
     * [excludedSourceIds] are images the user removed from this smart collection.
     */
    private fun smartCandidates(
        smartList: LocalList,
        rule: SmartRule,
        allEntries: List<LocalWallpaperEntry>,
        lists: List<LocalList>,
        excludedSourceIds: Set<String>,
        limit: Int = Int.MAX_VALUE,
    ): List<LocalWallpaperEntry> {
        val excludedListIds = lists.filter { it.isSmartCollection || (it.isLocked && !smartList.isLocked) }
            .mapTo(HashSet()) { it.id }
        val seen = allEntries.filter { it.listId == smartList.id }.mapTo(HashSet()) { it.postKey }
        return allEntries.asSequence()
            .filter { it.listId !in excludedListIds && rule.matches(it) &&
                // Older removals were recorded by bare id.
                it.postKey !in excludedSourceIds && it.sourceId !in excludedSourceIds && seen.add(it.postKey) }
            .take(limit)
            .map { it.copy(id = UUID.randomUUID().toString(), listId = smartList.id) }
            .toList()
    }

    fun selectList(list: LocalList) {
        _selectedListId.update { list.id }
        _searchQuery.update { "" }
        _collectionSearch.update { "" }
        exitSelectionMode()
        _brokenEntryIds.update { emptySet() }
        checkLinksForCurrentList()
        // Silently refresh smart collection on open so new matches are caught
        // even if the observer missed additions while Browse was off-screen.
        if (list.isSmartCollection) {
            viewModelScope.launch { populateSmartCollection(list.id, list.smartRule!!) }
        }
    }

    fun clearSelection() {
        _selectedListId.update { null }
        _collectionSearch.update { "" }
        exitSelectionMode()
    }

    fun showCreateDialog() { _showCreateDialog.update { true } }
    fun dismissCreateDialog() { _showCreateDialog.update { false } }

    fun createList(name: String, smartRule: SmartRule? = null) {
        if (name.isBlank()) return
        viewModelScope.launch {
            val list = localLists.createList(name) ?: return@launch
            if (smartRule != null && !smartRule.isEmpty) {
                localLists.setSmartRule(list.id, smartRule)
                populateSmartCollection(list.id, smartRule)
            }
            _showCreateDialog.update { false }
            _selectedListId.update { list.id }
        }
    }

    fun createMalCollection(
        name: String,
        animeTitle: String,
        characterTags: List<String>,
        pluginId: String?,
        instanceId: String?,
        fillCount: Int,
        matchAny: Boolean,
        autoAddToLibrary: Boolean,
        nsfwOverride: Boolean?,
        minResolution: MinResolution,
        aspectRatio: AspectRatio,
        useMalFilter: Boolean,
        animeQuery: String? = null,
    ) {
        val trimmedName = name.trim()
        val trimmedAnimeTitle = animeTitle.trim()
        if (trimmedName.isBlank() || trimmedAnimeTitle.isBlank()) return
        viewModelScope.launch {
            val config = MalCollectionConfig(
                animeTitle = trimmedAnimeTitle,
                animeQuery = animeQuery?.let(::normalizeBooruQuery)?.ifBlank { null } ?: normalizeBooruQuery(trimmedAnimeTitle),
                characterTags = characterTags.map { it.trim() }.filter { it.isNotBlank() },
                sourcePluginId = pluginId?.takeIf { it.isNotBlank() },
                sourceInstanceId = instanceId?.takeIf { it.isNotBlank() } ?: "",
                fillCount = fillCount.coerceAtLeast(1),
                matchAny = matchAny,
                autoAddToLibrary = autoAddToLibrary,
                nsfwOverride = nsfwOverride,
                minResolution = minResolution,
                aspectRatio = aspectRatio,
                useMalFilter = useMalFilter,
            )
            val list = localLists.createList(
                name = trimmedName,
                useAsRotation = autoAddToLibrary,
                malConfig = config,
            )
            if (list == null) {
                _fetchFillResult.emit("Collection name already taken")
                return@launch
            }
            _selectedListId.update { list.id }
            val added = try {
                refreshManagedMalCollectionInternal(list.copy(malConfig = config, useAsRotation = autoAddToLibrary))
            } catch (e: Exception) {
                Log.e("BrowseViewModel", "createMalCollection fill failed", e)
                0
            }
            _fetchFillResult.emit(
                if (added > 0) {
                    "Created \"${list.name}\" from MAL and added $added image${if (added != 1) "s" else ""}"
                } else {
                    "Created \"${list.name}\" from MAL"
                }
            )
        }
    }

    fun updateMalCollection(
        list: LocalList,
        name: String,
        animeTitle: String,
        characterTags: List<String>,
        pluginId: String?,
        instanceId: String?,
        fillCount: Int,
        matchAny: Boolean,
        autoAddToLibrary: Boolean,
        nsfwOverride: Boolean?,
        minResolution: MinResolution,
        aspectRatio: AspectRatio,
        useMalFilter: Boolean,
        animeQuery: String? = null,
    ) {
        val trimmedName = name.trim()
        val trimmedAnimeTitle = animeTitle.trim()
        if (trimmedName.isBlank() || trimmedAnimeTitle.isBlank()) return
        viewModelScope.launch {
            if (!trimmedName.equals(list.name, ignoreCase = false)) {
                val renamed = localLists.renameList(list.id, trimmedName)
                if (!renamed) {
                    _fetchFillResult.emit("Collection name already taken")
                    return@launch
                }
            }
            val config = MalCollectionConfig(
                animeTitle = trimmedAnimeTitle,
                animeQuery = animeQuery?.let(::normalizeBooruQuery)?.ifBlank { null } ?: normalizeBooruQuery(trimmedAnimeTitle),
                characterTags = characterTags.map { it.trim() }.filter { it.isNotBlank() },
                sourcePluginId = pluginId?.takeIf { it.isNotBlank() },
                sourceInstanceId = instanceId?.takeIf { it.isNotBlank() } ?: "",
                fillCount = fillCount.coerceAtLeast(1),
                matchAny = matchAny,
                autoAddToLibrary = autoAddToLibrary,
                nsfwOverride = nsfwOverride,
                minResolution = minResolution,
                aspectRatio = aspectRatio,
                useMalFilter = useMalFilter,
            )
            val wasLinked = localLists.lists.first().firstOrNull { it.id == list.id }?.useAsRotation == true
            if (wasLinked && !autoAddToLibrary) {
                ScheduleReceiver.unlinkFromRotation(app, list.id, localLists)
                refreshInRotation()
            } else {
                localLists.setUseAsRotation(list.id, autoAddToLibrary)
            }
            localLists.setMalConfig(list.id, config)
            val updatedList = localLists.lists.first().firstOrNull { it.id == list.id }
                ?: list.copy(name = trimmedName, useAsRotation = autoAddToLibrary, malConfig = config)
            val added = try {
                refreshManagedMalCollectionInternal(updatedList)
            } catch (e: Exception) {
                Log.e("BrowseViewModel", "updateMalCollection fill failed", e)
                0
            }
            _fetchFillResult.emit(
                if (added > 0) {
                    "Updated MAL settings for \"${trimmedName}\" and added $added image${if (added != 1) "s" else ""}"
                } else {
                    "Updated MAL settings for \"${trimmedName}\""
                }
            )
        }
    }

    private suspend fun populateSmartCollection(listId: String, rule: SmartRule, limit: Int = Int.MAX_VALUE): Int {
        val lists = localLists.lists.first()
        val smartList = lists.firstOrNull { it.id == listId } ?: return 0
        val excluded = prefs.smartExcludedIds.first()[listId].orEmpty()
        val toAdd = smartCandidates(smartList, rule, localLists.allWallpapers.first(), lists, excluded, limit)
        localLists.addWallpaperEntries(toAdd)
        return toAdd.size
    }

    fun editSmartRule(list: LocalList, rule: SmartRule?) {
        viewModelScope.launch {
            localLists.setSmartRule(list.id, rule)
            if (rule != null && !rule.isEmpty) {
                populateSmartCollection(list.id, rule)
            }
        }
    }

    fun autofillSmartCollection(list: LocalList, limit: Int = 25) {
        val rule = list.smartRule ?: return
        Log.d("SmartCollection", "autofill triggered: listId=${list.id} rule=$rule limit=$limit")
        viewModelScope.launch {
            val added = populateSmartCollection(list.id, rule, limit)
            val ctx = app.applicationContext
            withContext(Dispatchers.Main) {
                Toast.makeText(ctx, if (added > 0) "Autofill added $added image${if (added != 1) "s" else ""}" else "No new matches found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun buildManagedMalQuery(config: MalCollectionConfig): String =
        com.chrisalvis.rotato.data.AnimeTagResolver.managedQuery(malPrefs, config)

    private suspend fun fillCollectionFromSources(
        list: LocalList,
        tags: String,
        count: Int,
        pluginId: String? = null,
        instanceId: String? = null,
        matchAny: Boolean = false,
        nsfwOverride: Boolean? = null,
        minResolution: MinResolution = MinResolution.ANY,
        aspectRatio: AspectRatio = AspectRatio.ANY,
        useMalFilter: Boolean = false,
    ): Int {
        val manifests = pluginRepo.installedManifests.first()
        val allSources = localSources.sources.first()
        val globalNsfw = prefs.nsfwMode.first()
        // Fill respects the same blacklist, "Never" tags and blocked images as Discover.
        val blocklist = com.chrisalvis.rotato.data.ContentBlocklist.load(app, globalNsfw)
        val candidates = allSources.filter { src ->
            if (!src.enabled) return@filter false
            if (pluginId != null && src.pluginId != pluginId) return@filter false
            if (instanceId != null && src.instanceId != instanceId) return@filter false
            val manifest = manifests.find { it.id.equals(src.pluginId, ignoreCase = true) } ?: return@filter false
            // globalNsfw is a ceiling: a per-source or per-collection override can force SFW even
            // when NSFW mode is on, but can never re-enable NSFW once the global toggle is off.
            val effectiveNsfwForSource = globalNsfw && src.nsfwEnabled != false && nsfwOverride != false
            PluginExecutor.canServe(manifest, effectiveNsfwForSource, src) && blocklist.allowsSource(manifest)
        }
        if (candidates.isEmpty()) {
            throw IllegalStateException("No compatible active sources found. Enable sources in Settings → Sources.")
        }
        val filters = BrainrotFilters(
            minResolution = minResolution,
            aspectRatio = aspectRatio,
            useMalFilter = useMalFilter,
            matchAny = matchAny,
        )
        Log.d("BrowseViewModel", "fillCollectionFromSources: tags=\"$tags\" count=$count candidates=${candidates.size} nsfwOverride=$nsfwOverride globalNsfw=$globalNsfw")
        val fetchFilters = filters.copy(serverExcludeTags = blocklist.tags.shuffled())
        var added = 0
        val shuffledCandidates = candidates.shuffled()
        var round = 0
        val maxRounds = 15
        while (added < count && round < maxRounds) {
            var addedThisRound = 0
            for (src in shuffledCandidates) {
                if (added >= count) break
                val manifest = manifests.find { it.id.equals(src.pluginId, ignoreCase = true) } ?: continue
                val remaining = count - added
                val effectiveNsfw = globalNsfw && src.nsfwEnabled != false && nsfwOverride != false
                Log.d("BrowseViewModel", "fillCollectionFromSources: round=$round src=${src.pluginId} effectiveNsfw=$effectiveNsfw remaining=$remaining")
                val wallpapers = try {
                    PluginExecutor.fetchPage(manifest, src, tags.trim(), emptyList(), effectiveNsfw, fetchFilters, remaining + 5)
                } catch (e: Exception) {
                    Log.e("BrowseViewModel", "fetchFill error for ${src.pluginId}", e)
                    emptyList()
                }
                Log.d("BrowseViewModel", "fillCollectionFromSources: src=${src.pluginId} returned ${wallpapers.size}")
                for (wp in wallpapers) {
                    if (added >= count) break
                    if (blocklist.blocks(wp)) continue
                    val ok = localLists.addWallpaper(list.id, wp)
                    if (ok) { added++; addedThisRound++ }
                }
            }
            Log.d("BrowseViewModel", "fillCollectionFromSources: round=$round addedThisRound=$addedThisRound total=$added/$count")
            if (addedThisRound == 0) break
            round++
        }
        return added
    }

    private suspend fun refreshManagedMalCollectionInternal(list: LocalList): Int {
        val config = list.malConfig ?: return 0
        val malTitles = malPrefs.animeEntries.first().map { it.title }.toSet()
        if (malTitles.isNotEmpty() && config.animeTitle !in malTitles) return 0
        return fillCollectionFromSources(
            list = list,
            tags = buildManagedMalQuery(config),
            count = config.fillCount,
            pluginId = config.sourcePluginId,
            instanceId = config.sourceInstanceId.takeIf { it.isNotBlank() },
            matchAny = config.matchAny,
            nsfwOverride = config.nsfwOverride,
            minResolution = config.minResolution,
            aspectRatio = config.aspectRatio,
            useMalFilter = config.useMalFilter,
        )
    }

    /**
     * Makes (or opens, if there is one) the collection that follows MyAnimeList: the Watching
     * list, or this season's most popular shows.
     */
    fun createWatchingCollection(
        follow: com.chrisalvis.rotato.data.MalFollow = com.chrisalvis.rotato.data.MalFollow.WATCHING,
        perShow: Int = if (follow == com.chrisalvis.rotato.data.MalFollow.SEASON) 6 else 10,
        addToRotation: Boolean = true,
    ) {
        viewModelScope.launch {
            _allLists.value.firstOrNull { it.malWatching?.follow == follow }?.let { existing ->
                _selectedListId.update { existing.id }
                syncWatchingCollection(existing)
                return@launch
            }
            val base = if (follow == com.chrisalvis.rotato.data.MalFollow.SEASON) "This season" else "Watching"
            val names = _allLists.value.mapTo(HashSet()) { it.name.lowercase() }
            val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }
                .first { it.lowercase() !in names }
            val list = localLists.createList(name = name, useAsRotation = addToRotation)
            if (list == null) {
                _fetchFillResult.emit("Couldn't create \"$base\"")
                return@launch
            }
            localLists.setMalWatching(
                list.id,
                com.chrisalvis.rotato.data.MalWatchingConfig(perShow = perShow.coerceIn(1, 100), follow = follow),
            )
            _selectedListId.update { list.id }
            syncWatchingCollection(list)
        }
    }

    fun setEpisodeDays(list: LocalList, on: Boolean) {
        viewModelScope.launch {
            localLists.updateMalWatching(list.id) { it.copy(episodeDays = on) }
            _fetchFillResult.emit(
                if (on) "On a show's episode day, \"${list.name}\" shows only that show"
                else "Episode days off for \"${list.name}\""
            )
        }
    }

    private suspend fun syncWatchingCollection(list: LocalList) {
        _fetchFillLoading.update { true }
        try {
            val outcome = com.chrisalvis.rotato.data.MalWatchingSync.sync(app, list.id)
            _fetchFillResult.emit(outcome.message(list.name))
        } catch (e: Exception) {
            Log.e("BrowseViewModel", "Watching sync failed", e)
            _fetchFillResult.emit("Couldn't sync with MyAnimeList: ${e.message ?: "unknown error"}")
        } finally {
            _fetchFillLoading.update { false }
        }
    }

    fun refreshManagedMalCollection(list: LocalList) {
        if (list.isMalWatching) {
            viewModelScope.launch { syncWatchingCollection(list) }
            return
        }
        if (!list.isMalManaged) return
        viewModelScope.launch {
            _fetchFillLoading.update { true }
            try {
                val added = refreshManagedMalCollectionInternal(list)
                _fetchFillResult.emit(
                    if (added > 0) {
                        "MAL refresh added $added image${if (added != 1) "s" else ""} to \"${list.name}\""
                    } else {
                        "No new MAL matches found for \"${list.name}\""
                    }
                )
            } catch (e: Exception) {
                Log.e("BrowseViewModel", "refreshManagedMalCollection failed", e)
                _fetchFillResult.emit("Error: ${e.message ?: "Unknown error"}")
            } finally {
                _fetchFillLoading.update { false }
            }
        }
    }

    fun syncManagedMalCollections() {
        viewModelScope.launch {
            _fetchFillLoading.update { true }
            try {
                val malTitles = malPrefs.animeEntries.first().map { it.title }.toSet()
                val managed = _allLists.value.filter { it.isMalManaged }
                if (managed.isEmpty()) {
                    _fetchFillResult.emit("No MAL-managed collections yet")
                    return@launch
                }
                var totalAdded = 0
                var refreshed = 0
                var skipped = 0
                managed.forEach { list ->
                    val config = list.malConfig ?: return@forEach
                    if (malTitles.isNotEmpty() && config.animeTitle !in malTitles) {
                        skipped++
                        return@forEach
                    }
                    try {
                        totalAdded += refreshManagedMalCollectionInternal(list)
                        refreshed++
                    } catch (e: Exception) {
                        Log.e("BrowseViewModel", "syncManagedMalCollections: skipping ${list.name}", e)
                        skipped++
                    }
                }
                val message = when {
                    refreshed == 0 && skipped > 0 -> "No managed MAL collections matched your current MAL list"
                    skipped > 0 -> "Synced $refreshed MAL collection${if (refreshed != 1) "s" else ""}, added $totalAdded image${if (totalAdded != 1) "s" else ""}, skipped $skipped"
                    else -> "Synced $refreshed MAL collection${if (refreshed != 1) "s" else ""}, added $totalAdded image${if (totalAdded != 1) "s" else ""}"
                }
                _fetchFillResult.emit(message)
            } catch (e: Exception) {
                Log.e("BrowseViewModel", "syncManagedMalCollections failed", e)
                _fetchFillResult.emit("Error: ${e.message ?: "Unknown error"}")
            } finally {
                _fetchFillLoading.update { false }
            }
        }
    }

    fun fetchFill(
        list: LocalList,
        tags: String,
        count: Int,
        pluginId: String? = null,
        instanceId: String? = null,
        matchAny: Boolean = false,
        nsfwOverride: Boolean? = null,
        minResolution: MinResolution = MinResolution.ANY,
        aspectRatio: AspectRatio = AspectRatio.ANY,
        useMalFilter: Boolean = false,
    ) {
        viewModelScope.launch {
            _fetchFillLoading.update { true }
            postFillProgressNotification(list.name)
            try {
                val before = localLists.allWallpapers.first()
                    .filter { it.listId == list.id }.map { it.id }.toSet()
                val added = fillCollectionFromSources(
                    list = list,
                    tags = tags,
                    count = count,
                    pluginId = pluginId,
                    instanceId = instanceId,
                    matchAny = matchAny,
                    nsfwOverride = nsfwOverride,
                    minResolution = minResolution,
                    aspectRatio = aspectRatio,
                    useMalFilter = useMalFilter,
                )
                cancelFillNotification()
                val after = localLists.allWallpapers.first()
                    .filter { it.listId == list.id }.map { it.id }.toSet()
                val newIds = after - before
                val message = when {
                    added == 0 -> "No new images found — try different tags or sources"
                    added < count -> "Added $added of $count — pool exhausted"
                    else -> "Added $added image${if (added != 1) "s" else ""} to \"${list.name}\""
                }
                _lastFillState.update { if (newIds.isNotEmpty()) LastFillState(list.id, list.name, newIds, message) else null }
                _fetchFillResult.emit(message)
            } catch (e: Exception) {
                cancelFillNotification()
                Log.e("BrowseViewModel", "fetchFill failed", e)
                _fetchFillResult.emit("Error: ${e.message ?: "Unknown error"}")
            } finally {
                _fetchFillLoading.update { false }
            }
        }
    }

    fun undoLastFill() {
        val state = _lastFillState.value ?: return
        _lastFillState.update { null }
        viewModelScope.launch {
            state.entryIds.forEach { localLists.removeWallpaper(it) }
            _fetchFillResult.emit("Removed ${state.entryIds.size} image${if (state.entryIds.size != 1) "s" else ""} from \"${state.listName}\"")
        }
    }

    private fun postFillProgressNotification(listName: String) {
        val nm = app.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        val notif = NotificationCompat.Builder(app, RotatoApp.CHANNEL_FILL)
            .setContentTitle("Filling \"$listName\"")
            .setContentText("Fetching images from sources…")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        nm.notify(FILL_NOTIF_ID, notif)
    }

    private fun cancelFillNotification() {
        app.getSystemService(NotificationManager::class.java).cancel(FILL_NOTIF_ID)
    }

    companion object {
        private const val FILL_NOTIF_ID = 2001
    }

    fun deleteList(list: LocalList) {
        viewModelScope.launch {
            if (_selectedListId.value == list.id) clearSelection()
            val all = localLists.allWallpapers.first()
            val removed = all.filter { it.listId == list.id }
            // Its images leave the rotation with it, or they'd keep cycling with no collection to
            // turn off.
            if (_allLists.value.any { it.id == list.id && it.useAsRotation }) {
                ScheduleReceiver.unlinkFromRotation(app, list.id, localLists)
            }
            localLists.deleteList(list.id)
            refreshInRotation()
            if (list.isSmartCollection) prefs.clearSmartExcludedIds(list.id)
            if (prefs.stealthCollectionId.first() == list.id) prefs.setStealthCollectionId("")
            val remaining = all.filter { it.listId != list.id }
            deleteOwnedDeviceFiles(removed, remaining)
            // Smart-collection copies elsewhere can still point into this folder.
            val dir = File(app.filesDir, "list_images/${list.id}")
            val dirPrefix = dir.canonicalPath + File.separator
            if (remaining.none { resolveShareFile(it.fullUrl)?.canonicalPath?.startsWith(dirPrefix) == true }) {
                withContext(Dispatchers.IO) { dir.deleteRecursively() }
            }
        }
    }

    fun renameList(id: String, name: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            val ok = localLists.renameList(id, name)
            if (!ok) {
                Toast.makeText(app.applicationContext, "Name already taken", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Permanently lock a collection. No auth required — just hides it. */
    fun toggleBlurExempt(list: LocalList) {
        viewModelScope.launch { localLists.setBlurExempt(list.id, !list.blurExempt) }
    }

    fun lockCollection(listId: String) {
        viewModelScope.launch {
            localLists.setLocked(listId, true)
            _unlockedListIds.update { it - listId }
            // Auto-clear selection if the locked list was selected
            if (_selectedListId.value == listId) clearSelection()
        }
    }

    /** Permanently remove the lock from a collection. Call only after biometric succeeds. */
    fun unlockCollection(listId: String) {
        viewModelScope.launch {
            localLists.setLocked(listId, false)
            _unlockedListIds.update { it + listId }
            applyPendingSchedules(setOf(listId))
        }
    }

    /** Re-hide a session-unlocked collection without removing its permanent lock. */
    fun relockForSession(listId: String) {
        _unlockedListIds.update { it - listId }
    }

    /** Grant session-level access to all locked collections without removing their lock. */
    fun grantSessionAccess() {
        if (nsfwHidden.value) return
        val locked = _allLists.value.filter { it.isLocked }.map { it.id }.toSet()
        _unlockedListIds.update { it + locked }
        viewModelScope.launch { applyPendingSchedules(locked) }
    }

    /** Hide every session-unlocked collection again. RotatoApp also does this after a while in the background. */
    fun lockAll() {
        _unlockedListIds.update { emptySet() }
    }

    /**
     * For each list in [listIds], immediately apply any schedule entry that is currently active.
     * An entry is considered active if it has a pending locked event (lastLockedMs > 0) OR if the
     * current time falls within its scheduled window (today is a scheduled day and the clock is at
     * or past the entry's start time). The latter handles the case where the retry window already
     * expired but the user is still within the intended schedule window (e.g., unlocking at 8pm
     * for a 6pm schedule that gave up retrying at 7pm).
     */
    private suspend fun applyPendingSchedules(listIds: Set<String>) {
        if (listIds.isEmpty()) return
        withContext(Dispatchers.IO) {
            val schedPrefs = SchedulePreferences(app)
            val allEntries = schedPrefs.entries.first()
            val listPrefs = LocalListsPreferences(app)
            Log.d("BrowseViewModel", "applyPendingSchedules: listIds=$listIds allEntries=${allEntries.size}")
            listIds.forEach { listId ->
                val matching = allEntries.filter {
                    it.enabled && listId in it.listIds && isInScheduleWindow(it)
                }
                Log.d("BrowseViewModel", "  listId=$listId matching=${matching.size}")
                matching.forEach { entry ->
                    Log.d("BrowseViewModel", "  applying entry ${entry.id}")
                    try {
                        val result = ScheduleReceiver.applyEntry(app, entry, allEntries, schedPrefs, listPrefs)
                        Log.d("BrowseViewModel", "  applied entry ${entry.id}: $result")
                    } catch (e: Exception) {
                        Log.e("BrowseViewModel", "applyEntry failed for ${entry.id}", e)
                        runCatching { schedPrefs.recordTrigger(entry.id, "error: ${e.javaClass.simpleName}") }
                    }
                }
            }
        }
    }

    /** Returns true if [entry] is currently within its scheduled window — today is one of its
     *  scheduled days and the current time is at or past its start time. */
    private fun isInScheduleWindow(entry: ScheduleEntry): Boolean {
        val now = java.util.Calendar.getInstance()
        if (now.get(java.util.Calendar.DAY_OF_WEEK) !in entry.days) return false
        if (!entry.inDateRange(now)) return false
        val nowMins = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE)
        return nowMins >= entry.startHour * 60 + entry.startMinute
    }

    fun removeWallpaper(entryId: String) {
        viewModelScope.launch { removeEntries(setOf(entryId)) }
    }

    /** Remembers entries leaving smart collections, or the rule would put them right back. */
    private suspend fun rememberSmartRemovals(entryIds: Set<String>, all: List<LocalWallpaperEntry>? = null) {
        val entriesNow = all ?: localLists.allWallpapers.first()
        val smartIds = _allLists.value.filter { it.isSmartCollection }.mapTo(HashSet()) { it.id }
        entriesNow.filter { it.id in entryIds && it.listId in smartIds }
            .groupBy { it.listId }
            .forEach { (listId, entries) -> prefs.addSmartExcludedIds(listId, entries.map { it.postKey }) }
    }

    private suspend fun removeEntries(entryIds: Set<String>) {
        val all = localLists.allWallpapers.first()
        rememberSmartRemovals(entryIds, all)
        localLists.removeWallpapers(entryIds)
        deleteOwnedDeviceFiles(all.filter { it.id in entryIds }, remaining = all.filter { it.id !in entryIds })
    }

    /**
     * Deletes the files behind removed device-photo entries, but only files a collection owns
     * (under list_images/) that no remaining entry still uses, plus their rotation-pool copies.
     * Entries made by "Save library as collection" point straight at rotation-pool files; those
     * used to be deleted here, wiping photos out of the Library.
     */
    private suspend fun deleteOwnedDeviceFiles(
        removed: List<com.chrisalvis.rotato.data.LocalWallpaperEntry>,
        remaining: List<com.chrisalvis.rotato.data.LocalWallpaperEntry>,
    ) = withContext(Dispatchers.IO) {
        val ownedRoot = File(app.filesDir, "list_images").canonicalPath + File.separator
        val stillUsedFiles = remaining.mapNotNullTo(HashSet()) { resolveShareFile(it.fullUrl)?.canonicalPath }
        val stillUsedIds = remaining.mapTo(HashSet()) { it.sourceId }
        val poolByStem = imageDir.listFiles().orEmpty().associateBy { it.nameWithoutExtension }
        removed.filter { it.source == "device" }.forEach { entry ->
            val file = resolveShareFile(entry.fullUrl)?.canonicalFile ?: return@forEach
            if (!file.path.startsWith(ownedRoot)) return@forEach
            if (file.path !in stillUsedFiles) file.delete()
            if (entry.sourceId !in stillUsedIds) {
                val key = sanitize(entry.sourceId)
                poolByStem[key]?.delete()
                _inRotation.update { it - key }
            }
        }
    }

    fun enterSelectionMode(wallpaper: BrowseWallpaper) {
        _selectionMode.update { true }
        _selected.update { setOf(wallpaper.entryId) }
    }

    fun enterSelectionMode() {
        _selectionMode.update { true }
    }

    fun dragSelect(wallpaper: BrowseWallpaper) {
        if (!_selectionMode.value) _selectionMode.update { true }
        _selected.update { it + wallpaper.entryId }
    }

    fun selectAll() {
        _selectionMode.update { true }
        _selected.update { wallpapers.value.map { it.entryId }.toSet() }
    }

    fun toggleSelection(wallpaper: BrowseWallpaper) {
        if (!_selectionMode.value) return
        _selected.update {
            if (it.contains(wallpaper.entryId)) it - wallpaper.entryId else it + wallpaper.entryId
        }
    }

    fun exitSelectionMode() {
        _selectionMode.update { false }
        _selected.update { emptySet() }
    }

    fun downloadSelected() {
        val allSelected = wallpapers.value.filter { _selected.value.contains(it.entryId) }
        val toDownload = allSelected.filter { it.source != "device" }
        val deviceCount = allSelected.size - toDownload.size
        // Keep the selection when asking for storage access so the user can just tap save again.
        if (toDownload.isNotEmpty() && !com.chrisalvis.rotato.data.LegacyStoragePermission.ensure(app)) return
        exitSelectionMode()
        val ctx = app.applicationContext
        viewModelScope.launch {
            var saved = 0; var failed = 0
            toDownload.forEach { wp ->
                if (_downloading.value.contains(wp.sourceId)) return@forEach
                _downloading.update { it + wp.sourceId }
                val ok = feedRepo.saveToGallery(ctx, wp.sourceId, wp.fullUrl, wp.sampleUrl.ifBlank { wp.thumbUrl })
                if (ok) saved++ else failed++
                _downloading.update { it - wp.sourceId }
            }
            val msg = when {
                failed == 0 && deviceCount == 0 -> "Saved $saved photo${if (saved != 1) "s" else ""} to Pictures/Rotato"
                failed == 0 && deviceCount > 0  -> "Saved $saved to Pictures/Rotato ($deviceCount device photo${if (deviceCount != 1) "s" else ""} already on device)"
                saved == 0  -> "Failed to save $failed photo${if (failed != 1) "s" else ""}"
                else        -> "Saved $saved, failed $failed"
            }
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun removeSelected() {
        val ids = wallpapers.value.filter { _selected.value.contains(it.entryId) }.map { it.entryId }.toSet()
        exitSelectionMode()
        viewModelScope.launch { removeEntries(ids) }
    }

    fun saveWallpaper(wallpaper: BrowseWallpaper) {
        if (wallpaper.source == "device") {
            Toast.makeText(app.applicationContext, "Already on device", Toast.LENGTH_SHORT).show()
            return
        }
        val ctx = app.applicationContext
        if (!com.chrisalvis.rotato.data.LegacyStoragePermission.ensure(ctx)) return
        viewModelScope.launch {
            if (_downloading.value.contains(wallpaper.sourceId)) return@launch
            _downloading.update { it + wallpaper.sourceId }
            var ok = false
            try {
                ok = feedRepo.saveToGallery(ctx, wallpaper.sourceId, wallpaper.fullUrl, wallpaper.sampleUrl.ifBlank { wallpaper.thumbUrl })
            } finally {
                _downloading.update { it - wallpaper.sourceId }
            }
            val msg = if (ok) "Saved to Pictures/Rotato" else "Failed to save"
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun setCoverImage(wallpaper: LocalWallpaperEntry) {
        val currentListId = _selectedListId.value ?: return
        viewModelScope.launch {
            localLists.setCoverImage(currentListId, wallpaper.thumbUrl.ifBlank { wallpaper.fullUrl })
        }
    }

    fun wallpaperEntry(entryId: String): LocalWallpaperEntry? = visibleWallpaperEntries.value.find { it.id == entryId }

    fun shareWallpapers(context: Context, wallpapers: List<LocalWallpaperEntry>) {
        if (wallpapers.isEmpty()) return
        // Post pages rather than raw image links, and never local file paths.
        val text = wallpapers.mapNotNull { e ->
            e.pageUrl.takeIf { it.startsWith("http") } ?: e.fullUrl.takeIf { it.startsWith("http") }
        }.joinToString("\n")
        val intent = if (wallpapers.size == 1 && wallpapers.first().source == "device") {
            val entry = wallpapers.first()
            val shareFile = resolveShareFile(entry.fullUrl)
            val contentUri = shareFile
                ?.takeIf { it.exists() }
                ?.let {
                    runCatching {
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
                    }.getOrNull()
                }
            if (contentUri != null) {
                Intent(Intent.ACTION_SEND).apply {
                    type = "image/*"
                    putExtra(Intent.EXTRA_STREAM, contentUri)
                    putExtra(Intent.EXTRA_TEXT, text)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
        }
        val chooser = Intent.createChooser(intent, "Share wallpaper")
        if (context !is android.app.Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }

    /**
     * Shares [list] as a small file another Rotato can import from Collections (the import
     * button). It holds the collection's name and its images' links and tags only: no settings,
     * sources, or keys. Images added from the device aren't included (they have no link).
     */
    fun shareCollection(context: Context, list: LocalList) {
        viewModelScope.launch(Dispatchers.IO) {
            val entries = localLists.allWallpapers.first().filter { it.listId == list.id && it.source != "device" }
            if (entries.isEmpty()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Nothing to share: this collection has no linked images", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val json = JSONObject().apply {
                put("version", 4)
                put("kind", "rotato-collection")
                put("collections", JSONArray().put(JSONObject().put("id", list.id).put("name", list.name)))
                put("collectionWallpapers", JSONArray().also { arr ->
                    entries.forEach { e ->
                        arr.put(JSONObject().apply {
                            put("listId", list.id)
                            put("sourceId", e.sourceId)
                            put("source", e.source)
                            put("thumbUrl", e.thumbUrl)
                            put("sampleUrl", e.sampleUrl)
                            put("fullUrl", e.fullUrl)
                            put("resolution", e.resolution)
                            put("pageUrl", e.pageUrl)
                            put("tags", JSONArray(e.tags))
                            put("isVideo", e.isVideo)
                            put("isNsfw", e.isNsfw)
                        })
                    }
                })
            }
            val dir = File(context.cacheDir, "shared").apply { mkdirs() }
            val safeName = list.name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifBlank { "collection" }
            val file = File(dir, "$safeName.rotato.json")
            file.writeText(json.toString())
            val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "${list.name} (Rotato collection)")
                putExtra(Intent.EXTRA_TEXT, "${list.name}: ${entries.size} wallpapers. Open Rotato › Collections › Import to add it.")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            withContext(Dispatchers.Main) {
                val chooser = Intent.createChooser(send, "Share \"${list.name}\"")
                if (context !is android.app.Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            }
        }
    }

    fun restoreFromBackup(context: Context, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                _restoreProgress.update { "Reading backup..." }
                val json = context.contentResolver.openInputStream(uri)
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    ?: throw IllegalArgumentException("Unable to read backup")
                val root = JSONObject(json)
                val collections = root.optJSONArray("collections") ?: root.optJSONArray("lists") ?: JSONArray()
                val wallpapers = root.optJSONArray("collectionWallpapers") ?: root.optJSONArray("wallpapers") ?: JSONArray()

                _restoreProgress.update { "Restoring collections..." }
                val existingByName = localLists.lists.first()
                    .associateBy { it.name.trim().lowercase() }
                    .toMutableMap()
                val listIdMap = mutableMapOf<String, String>()
                var restoredCollections = 0

                for (i in 0 until collections.length()) {
                    val item = collections.optJSONObject(i) ?: continue
                    val name = item.optString("name").trim()
                    if (name.isBlank()) continue
                    val oldId = item.optString("id").ifBlank { name }
                    val malConfigObj = item.optJSONObject("malConfig")
                    val malConfig = malConfigObj?.let { obj ->
                        MalCollectionConfig(
                            animeTitle = obj.optString("animeTitle", ""),
                            animeQuery = obj.optString("animeQuery", ""),
                            characterTags = obj.optJSONArray("characterTags")
                                ?.let { arr -> (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() } }
                                ?: emptyList(),
                            sourcePluginId = obj.optString("sourcePluginId").ifBlank { null },
                            sourceInstanceId = obj.optString("sourceInstanceId", ""),
                            fillCount = obj.optInt("fillCount", 25).coerceAtLeast(1),
                            matchAny = obj.optBoolean("matchAny", false),
                            autoAddToLibrary = obj.optBoolean("autoAddToLibrary", false),
                            nsfwOverride = obj.takeIf { it.has("nsfwOverride") }?.optBoolean("nsfwOverride"),
                            minResolution = runCatching {
                                MinResolution.valueOf(obj.optString("minResolution", MinResolution.ANY.name))
                            }.getOrDefault(MinResolution.ANY),
                            aspectRatio = runCatching {
                                AspectRatio.valueOf(obj.optString("aspectRatio", AspectRatio.ANY.name))
                            }.getOrDefault(AspectRatio.ANY),
                            useMalFilter = obj.optBoolean("useMalFilter", false),
                        ).takeIf { it.animeTitle.isNotBlank() }
                    }
                    val existing = existingByName[name.lowercase()]
                    val target = existing ?: localLists.createList(
                        name = name,
                        useAsRotation = item.optBoolean("useAsRotation", false),
                        malConfig = malConfig,
                    )?.also { created ->
                        restoredCollections++
                        existingByName[name.lowercase()] = created
                        if (item.optBoolean("isLocked", false)) {
                            localLists.setLocked(created.id, true)
                        }
                        // Settings older backups don't carry keep their defaults.
                        val restored = created.withBackupSettings(item)
                        if (restored.rotationTarget != created.rotationTarget) localLists.setRotationTarget(created.id, restored.rotationTarget)
                        if (restored.coverUrl != created.coverUrl) localLists.setCoverImage(created.id, restored.coverUrl)
                        if (restored.blurExempt) localLists.setBlurExempt(created.id, true)
                        if (restored.rotationIntervalMinutes != null) localLists.setRotationInterval(created.id, restored.rotationIntervalMinutes)
                        if (restored.smartRule != null) localLists.setSmartRule(created.id, restored.smartRule)
                        restored.malWatching?.let { localLists.setMalWatching(created.id, it) }
                    } ?: existingByName[name.lowercase()] ?: continue
                    listIdMap[oldId] = target.id
                }

                _restoreProgress.update { "Restoring images..." }
                val existingEntryIds = localLists.allWallpapers.first().mapTo(mutableSetOf()) { it.id }
                var restoredImages = 0
                for (i in 0 until wallpapers.length()) {
                    val item = wallpapers.optJSONObject(i) ?: continue
                    val mappedListId = listIdMap[item.optString("listId")] ?: continue
                    var entryId = item.optString("id").ifBlank { UUID.randomUUID().toString() }
                    while (!existingEntryIds.add(entryId)) {
                        entryId = UUID.randomUUID().toString()
                    }
                    val tagsArray = item.optJSONArray("tags")
                    val tags = if (tagsArray != null) {
                        (0 until tagsArray.length()).mapNotNull { index -> tagsArray.optString(index).takeIf { it.isNotBlank() } }
                    } else {
                        emptyList()
                    }
                    localLists.addWallpaperEntry(
                        LocalWallpaperEntry(
                            id = entryId,
                            listId = mappedListId,
                            sourceId = item.optString("sourceId"),
                            source = item.optString("source"),
                            thumbUrl = item.optString("thumbUrl"),
                            sampleUrl = item.optString("sampleUrl", ""),
                            fullUrl = item.optString("fullUrl"),
                            resolution = item.optString("resolution"),
                            pageUrl = item.optString("pageUrl"),
                            tags = tags,
                            addedAt = item.optLong("addedAt", System.currentTimeMillis()),
                            isVideo = item.optBoolean("isVideo", false),
                            isNsfw = item.optBoolean("isNsfw", false),
                            followTag = item.optString("followTag", ""),
                        )
                    )
                    restoredImages++
                }

                val message = "Restored $restoredCollections collections, $restoredImages images"
                _restoreProgress.update { message }
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e("BrowseViewModel", "Failed to restore backup", e)
                val message = "Restore failed"
                _restoreProgress.update { message }
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            } finally {
                delay(2000)
                _restoreProgress.update { null }
            }
        }
    }

    fun isInRotation(wallpaper: BrowseWallpaper) =
        poolKeys(wallpaper.source, wallpaper.sourceId).any { it in _inRotation.value }

    fun toggleRotation(wallpaper: BrowseWallpaper) {
        if (wallpaper.isVideo) {
            Toast.makeText(app.applicationContext, "Videos can't be set as a wallpaper", Toast.LENGTH_SHORT).show()
            return
        }
        val key = poolKey(wallpaper.source, wallpaper.sourceId)
        if (_downloading.value.contains(wallpaper.sourceId)) return
        val presentKeys = poolKeys(wallpaper.source, wallpaper.sourceId).filter { it in _inRotation.value }
        if (presentKeys.isNotEmpty()) {
            _inRotation.update { it - presentKeys.toSet() }
            viewModelScope.launch(Dispatchers.IO) {
                // Remembered so a Library-linked collection doesn't download it straight back.
                prefs.addLibraryRemovedKeys(presentKeys)
                imageDir.listFiles()?.filter { it.nameWithoutExtension in presentKeys }?.forEach { it.delete() }
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _downloading.update { it + wallpaper.sourceId }
            prefs.clearLibraryRemovedKeys(poolKeys(wallpaper.source, wallpaper.sourceId))
            try {
                val ok = if (wallpaper.source == "device") {
                    copyLocalToRotation(wallpaper.fullUrl, key)
                } else {
                    val fileName = feedRepo.downloadWallpaper(wallpaper.sourceId, wallpaper.fullUrl, wallpaper.sampleUrl.ifBlank { wallpaper.thumbUrl }, source = wallpaper.source)
                    if (fileName != null && wallpaper.isNsfw) prefs.setFileNsfw(fileName, true)
                    fileName != null
                }
                if (ok) _inRotation.update { it + key }
            } finally {
                _downloading.update { it - wallpaper.sourceId }
            }
        }
    }

    fun downloadAllToRotation(listId: String) {
        if (_downloadAllProgress.value != null) return
        val ctx = app.applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            val pending = localLists.wallpapersForList(listId).first()
                .filterNot { e -> e.isVideo || poolKeys(e.source, e.sourceId).any { it in _inRotation.value } }
            if (pending.isEmpty()) {
                withContext(Dispatchers.Main) { Toast.makeText(ctx, "Downloaded 0 images to rotation", Toast.LENGTH_SHORT).show() }
                return@launch
            }
            // Asked for explicitly, so earlier Library deletes of these no longer apply.
            prefs.clearLibraryRemovedKeys(pending.flatMap { poolKeys(it.source, it.sourceId) })

            var downloaded = 0
            val poolFiles = poolFilesByStem(app.filesDir)
            _downloadAllProgress.update { 0 to pending.size }
            try {
                pending.forEachIndexed { index, entry ->
                    if (_downloading.value.contains(entry.sourceId)) {
                        _downloadAllProgress.update { (index + 1) to pending.size }
                        return@forEachIndexed
                    }
                    val key = poolKey(entry.source, entry.sourceId)
                    val wallpaper = entry.toBrowseWallpaper(app.filesDir, poolFiles)
                    _downloading.update { it + entry.sourceId }
                    val ok = try {
                        if (entry.source == "device") {
                            copyLocalToRotation(wallpaper.fullUrl, key)
                        } else {
                            val fileName = feedRepo.downloadWallpaper(
                                sourceId = entry.sourceId,
                                fullUrl = wallpaper.fullUrl.ifBlank { wallpaper.sampleUrl.ifBlank { wallpaper.thumbUrl } },
                                fallbackUrl = wallpaper.sampleUrl.ifBlank { wallpaper.thumbUrl },
                                source = entry.source,
                            )
                            if (fileName != null && entry.isNsfw) prefs.setFileNsfw(fileName, true)
                            fileName != null
                        }
                    } finally {
                        _downloading.update { it - entry.sourceId }
                    }
                    if (ok) {
                        _inRotation.update { it + key }
                        downloaded++
                    }
                    _downloadAllProgress.update { (index + 1) to pending.size }
                }
            } finally {
                _downloadAllProgress.update { null }
            }

            withContext(Dispatchers.Main) { Toast.makeText(ctx, "Downloaded $downloaded images to rotation", Toast.LENGTH_SHORT).show() }
        }
    }

    fun addAllToRotation() {
        val listId = _selectedListId.value ?: return
        downloadAllToRotation(listId)
    }

    fun refreshInRotation() {
        _inRotation.update {
            imageDir.listFiles()?.map { it.nameWithoutExtension }?.toSet() ?: emptySet()
        }
    }

    fun checkLinksForCurrentList() {
        val listId = _selectedListId.value ?: return
        linkCheckJob?.cancel()
        linkCheckJob = viewModelScope.launch(Dispatchers.IO) {
            _isCheckingLinks.update { true }
            _brokenEntryIds.update { emptySet() }
            // Read entries directly from the repo for this listId — avoids race condition
            // where wallpapers StateFlow might still hold the previous list's entries
            val rawEntries = localLists.wallpapersForList(listId).first()
            if (rawEntries.isEmpty()) {
                _isCheckingLinks.update { false }
                return@launch
            }
            val broken = mutableSetOf<String>()
            val poolFiles = poolFilesByStem(app.filesDir)
            val semaphore = Semaphore(4) // max 4 parallel HTTP requests to avoid rate limiting
            coroutineScope {
                rawEntries.map { entry ->
                    async {
                        // Check fullUrl first — that's the actual image. thumbUrl is often a CDN
                        // preview that can 404 even when the full image is alive (e.g. Gelbooru thumbnails).
                        // Fall back to thumbUrl only when fullUrl is blank.
                        val urlToCheck = resolveEntryUrl(
                            entry.fullUrl.ifBlank { entry.thumbUrl },
                            app.filesDir,
                            entry.source,
                            entry.sourceId,
                            poolFiles,
                        )
                        // For local file:// URIs, just check existence — no HTTP needed
                        if (urlToCheck.startsWith("file:")) {
                            val exists = try { java.io.File(java.net.URI(urlToCheck)).exists() } catch (_: Exception) { false }
                            if (!exists) synchronized(broken) { broken.add(entry.id) }
                            return@async
                        }
                        val isBroken = semaphore.withPermit { isUrlBroken(urlToCheck) }
                        if (isBroken) synchronized(broken) { broken.add(entry.id) }
                    }
                }.awaitAll()
            }
            // Only update state if we're still viewing this same list (guard against race on list switch)
            if (_selectedListId.value == listId) {
                _brokenEntryIds.update { broken }
            }
            _isCheckingLinks.update { false }
        }
    }

    private fun isUrlBroken(url: String): Boolean {
        return try {
            val headResp = healthClient.newCall(Request.Builder().url(url).head().build()).execute()
            headResp.close()
            when {
                headResp.isSuccessful -> false
                headResp.code == 405 -> {
                    // Server doesn't support HEAD — try a minimal Range GET
                    val getResp = healthClient.newCall(
                        Request.Builder().url(url).header("Range", "bytes=0-0").build()
                    ).execute()
                    getResp.body?.close()
                    !getResp.isSuccessful && getResp.code != 416 // 416 = range invalid but image exists
                }
                headResp.code == 429 || headResp.code == 503 -> false // rate limited, not broken
                headResp.code == 401 || headResp.code == 403 -> false // auth required — resource exists, not gone
                else -> true
            }
        } catch (_: java.net.SocketTimeoutException) { false } // timeout = network issue, not a dead link
        catch (_: java.io.IOException) { false }           // connection error = assume alive
        catch (_: Exception) { false }                     // any other transport error = assume alive
    }

    fun removeBrokenEntries() {
        val ids = _brokenEntryIds.value.toSet()
        _brokenEntryIds.update { emptySet() }
        viewModelScope.launch(Dispatchers.IO) {
            removeEntries(ids)
        }
    }

    fun importFromRotation(listName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val list = localLists.createList(listName) ?: return@launch
            // Only finished pictures and videos; skips half-downloaded .part files and the like.
            val files = com.chrisalvis.rotato.data.ImageRepository(app).getMedia()
            val nsfwNames = prefs.nsfwFileNames.first()
            // One write for the whole Library instead of re-parsing the store per image.
            localLists.addWallpaperEntries(files.map { file ->
                    com.chrisalvis.rotato.data.LocalWallpaperEntry(
                        listId = list.id,
                        sourceId = file.nameWithoutExtension,
                        source = "device",
                        thumbUrl = file.toURI().toString(),
                        fullUrl = file.toURI().toString(),
                        resolution = "",
                        pageUrl = "",
                        tags = emptyList(),
                        isVideo = com.chrisalvis.rotato.live.LiveWallpaper.isVideoFile(file),
                        isNsfw = file.name in nsfwNames,
                    )
            })
            withContext(Dispatchers.Main) {
                Toast.makeText(app, "Saved ${files.size} images to \"$listName\"", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun addLocalImages(listId: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val list = localLists.lists.first().find { it.id == listId } ?: return@launch
            val listImagesDir = File(app.filesDir, "list_images/$listId").also { it.mkdirs() }
            var added = 0
            uris.forEach { uri ->
                try {
                    val mimeType = app.contentResolver.getType(uri) ?: "image/jpeg"
                    val ext = when {
                        mimeType.contains("png")  -> "png"
                        mimeType.contains("webp") -> "webp"
                        mimeType.contains("gif")  -> "gif"
                        else -> "jpg"
                    }
                    val uuid = UUID.randomUUID().toString()
                    val destFile = File(listImagesDir, "$uuid.$ext")
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        destFile.outputStream().use { output -> input.copyTo(output) }
                    } ?: return@forEach
                    if (!destFile.exists() || destFile.length() == 0L) {
                        destFile.delete(); return@forEach
                    }
                    val relativePath = "list_images/$listId/$uuid.$ext"
                    localLists.addLocalImage(listId, relativePath)
                    if (list.useAsRotation) {
                        val key = sanitize(uuid)
                        val rotationDest = File(imageDir, "$key.$ext")
                        destFile.copyTo(rotationDest, overwrite = true)
                        _inRotation.update { it + key }
                    }
                    added++
                } catch (e: Exception) {
                    Log.e("BrowseViewModel", "Failed to import image $uri", e)
                }
            }
            val count = added
            withContext(Dispatchers.Main) {
                if (count > 0)
                    Toast.makeText(app, "Added $count image${if (count != 1) "s" else ""} to ${list.name}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun resolveShareFile(fullUrl: String): File? {
        val uri = Uri.parse(fullUrl)
        return when {
            uri.scheme == "file" -> uri.path?.let(::File)
            fullUrl.startsWith("list_images/") || fullUrl.startsWith("rotato_images/") -> File(app.filesDir, fullUrl)
            File(fullUrl).exists() -> File(fullUrl)
            else -> uri.path?.let(::File)?.takeIf { it.exists() }
        }
    }

    /** Copies a device image (fullUrl = file:// URI string) to the rotation pool. */
    private fun copyLocalToRotation(fullUrl: String, key: String): Boolean {
        return try {
            val src = File(Uri.parse(fullUrl).path ?: return false)
            if (!src.exists()) return false
            val ext = src.extension.ifBlank { "jpg" }
            src.copyTo(File(imageDir, "$key.$ext"), overwrite = true)
            true
        } catch (e: Exception) {
            Log.e("BrowseViewModel", "copyLocalToRotation failed: $fullUrl", e)
            false
        }
    }

    fun moveSelectedToList(targetListId: String) {
        val currentListId = selectedList.value?.id ?: return
        if (targetListId == currentListId) { exitSelectionMode(); return }
        val selectedIds = _selected.value
        viewModelScope.launch {
            // One write; images already in the target are dropped from here instead of duplicated.
            rememberSmartRemovals(selectedIds)
            val moved = localLists.moveEntries(selectedIds, targetListId)
            if (moved < selectedIds.size) _duplicateWarning.emit("Some were already in that collection")
            exitSelectionMode()
        }
    }

    fun moveEntryToList(entryId: String, targetListId: String) {
        viewModelScope.launch {
            rememberSmartRemovals(setOf(entryId))
            val moved = localLists.moveEntries(setOf(entryId), targetListId)
            val name = _allLists.value.find { it.id == targetListId }?.name ?: "collection"
            Toast.makeText(app, if (moved > 0) "Moved to \"$name\"" else "Already in \"$name\"", Toast.LENGTH_SHORT).show()
        }
    }

    fun moveList(list: LocalList, delta: Int) {
        // Count places among the collections on screen; hidden locked ones stay put.
        val visible = lists.value.mapTo(HashSet()) { it.id }
        viewModelScope.launch { localLists.moveList(list.id, delta, visible) }
    }

    fun mergeLists(from: LocalList, into: LocalList) {
        viewModelScope.launch {
            val moved = localLists.mergeLists(from.id, into.id)
            if (_selectedListId.value == from.id) _selectedListId.update { into.id }
            Toast.makeText(app, "Merged $moved image${if (moved == 1) "" else "s"} into \"${into.name}\"", Toast.LENGTH_SHORT).show()
        }
    }

    fun exportCollectionToGallery() {
        val listId = _selectedListId.value ?: return
        if (_exportProgress.value != null) return
        val ctx = app.applicationContext
        if (!com.chrisalvis.rotato.data.LegacyStoragePermission.ensure(ctx)) return
        viewModelScope.launch(Dispatchers.IO) {
            val items = localLists.wallpapersForList(listId).first()
            if (items.isEmpty()) {
                _exportCompletion.emit(0)
                return@launch
            }
            var exported = 0
            _exportProgress.update { 0 to items.size }
            val poolFiles = poolFilesByStem(app.filesDir)
            try {
                items.forEachIndexed { index, entry ->
                    val wallpaper = entry.toBrowseWallpaper(app.filesDir, poolFiles)
                    val ok = if (wallpaper.fullUrl.startsWith("file:") || wallpaper.fullUrl.startsWith("/")) {
                        saveLocalFileToGallery(ctx, File(Uri.parse(wallpaper.fullUrl).path ?: wallpaper.fullUrl))
                    } else {
                        _downloading.update { it + wallpaper.sourceId }
                        val saved = feedRepo.saveToGallery(ctx, wallpaper.sourceId, wallpaper.fullUrl, wallpaper.sampleUrl.ifBlank { wallpaper.thumbUrl })
                        _downloading.update { it - wallpaper.sourceId }
                        saved
                    }
                    if (ok) exported++
                    _exportProgress.update { (index + 1) to items.size }
                }
            } finally {
                _exportProgress.update { null }
            }
            _exportCompletion.emit(exported)
        }
    }

    fun toggleCollectionRotation(list: LocalList) {
        viewModelScope.launch(Dispatchers.IO) {
            // Read the flag fresh: the row may hold a stale copy after a quick double tap.
            val linked = localLists.lists.first().firstOrNull { it.id == list.id }?.useAsRotation ?: list.useAsRotation
            if (linked) {
                // Unlinking takes the collection's images back out of the pool too; only
                // clearing the flag left them all rotating.
                ScheduleReceiver.unlinkFromRotation(app, list.id, localLists)
                refreshInRotation()
            } else {
                // Linking a collection to the Library is an explicit add of everything in it.
                prefs.clearLibraryRemovedKeys(
                    localLists.wallpapersForList(list.id).first().flatMap { poolKeys(it.source, it.sourceId) }
                )
                localLists.setUseAsRotation(list.id, true)
            }
        }
    }

    fun setRotationTarget(list: LocalList, target: com.chrisalvis.rotato.data.ScreenRotationTarget) {
        viewModelScope.launch {
            localLists.setRotationTarget(list.id, target)
        }
    }

    fun setRotationInterval(list: LocalList, minutes: Int?) {
        viewModelScope.launch {
            localLists.setRotationInterval(list.id, minutes)
        }
    }

    private fun saveLocalFileToGallery(ctx: android.content.Context, file: File): Boolean {
        if (!file.exists()) return false
        val ext = file.extension.lowercase()
        val mimeType = when (ext) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/jpeg"
        }
        return try {
            val bytes = file.readBytes()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
                    put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Rotato")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Rotato")
                dir.mkdirs()
                val out = File(dir, file.name)
                out.writeBytes(bytes)
                com.chrisalvis.rotato.data.LegacyStoragePermission.scan(ctx, out, mimeType)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sanitize(s: String) = s.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)

    override fun onCleared() {
        super.onCleared()
        ProcessLifecycleOwner.get().lifecycle.removeObserver(processLifecycleObserver)
    }
}

private fun List<LocalWallpaperEntry>.sortedFor(sortOrder: WallpaperSortOrder): List<LocalWallpaperEntry> =
    when (sortOrder) {
        WallpaperSortOrder.DATE_ADDED -> sortedByDescending { it.addedAt }
        WallpaperSortOrder.SOURCE -> sortedWith(compareBy<LocalWallpaperEntry>({ it.source.lowercase() }, { -it.addedAt }))
        WallpaperSortOrder.RESOLUTION -> sortedWith(compareByDescending<LocalWallpaperEntry> { it.resolutionArea() }.thenByDescending { it.addedAt })
    }

private fun LocalWallpaperEntry.resolutionArea(): Long {
    val parts = resolution.lowercase().split("x")
    if (parts.size != 2) return -1
    val width = parts[0].toLongOrNull() ?: return -1
    val height = parts[1].toLongOrNull() ?: return -1
    return width * height
}

private fun poolFilesByStem(filesDir: File): Map<String, File> =
    File(filesDir, "rotato_images").listFiles().orEmpty().associateBy { it.nameWithoutExtension }

private fun LocalWallpaperEntry.toBrowseWallpaper(
    filesDir: File,
    poolFiles: Map<String, File> = poolFilesByStem(filesDir),
) = BrowseWallpaper(
    sourceId = sourceId,
    entryId = id,
    fullUrl = resolveEntryUrl(fullUrl, filesDir, source, sourceId, poolFiles),
    sampleUrl = sampleUrl,
    thumbUrl = resolveEntryUrl(thumbUrl.ifBlank { fullUrl }, filesDir, source, sourceId, poolFiles),
    animeTitle = tags.take(3).joinToString(", "),
    source = source,
    tags = tags,
    resolution = resolution,
    isVideo = isVideo,
    isNsfw = isNsfw,
    pageUrl = pageUrl,
)

/**
 * Resolves a stored URL to the best available local-or-remote URI:
 * 1. `list_images/…` relative paths → absolute file:// URI
 * 2. Already a file:// URI → pass through
 * 3. If a local downloaded copy exists in rotato_images/ for this sourceId → use it
 * 4. Otherwise return the remote URL as-is (may be dead)
 */
private fun resolveEntryUrl(
    url: String,
    filesDir: File,
    source: String,
    sourceId: String,
    poolFiles: Map<String, File>,
): String {
    if (url.startsWith("list_images/")) return File(filesDir, url).toURI().toString()
    if (url.startsWith("file:")) return url
    if (sourceId.isNotBlank()) {
        val localFile = poolKeys(source, sourceId).firstNotNullOfOrNull { poolFiles[it] }
        if (localFile != null) return localFile.toURI().toString()
    }
    return url
}
