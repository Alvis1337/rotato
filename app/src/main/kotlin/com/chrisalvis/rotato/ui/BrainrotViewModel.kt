package com.chrisalvis.rotato.ui

import android.app.Application
import android.app.WallpaperManager
import android.graphics.drawable.BitmapDrawable
import android.util.Log
import android.widget.Toast
import kotlin.math.roundToInt
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import com.chrisalvis.rotato.data.fitWallpaperBitmap
import com.chrisalvis.rotato.data.setWallpaperBitmap
import com.chrisalvis.rotato.data.wallpaperTargetSize
import com.chrisalvis.rotato.data.AppErrorLog
import com.chrisalvis.rotato.data.AspectRatio
import com.chrisalvis.rotato.data.BrainrotFilters
import com.chrisalvis.rotato.data.ContentBlocklist
import com.chrisalvis.rotato.data.BrainrotWallpaper
import com.chrisalvis.rotato.data.FeedRepository
import com.chrisalvis.rotato.data.LocalList
import com.chrisalvis.rotato.data.LocalListsPreferences
import com.chrisalvis.rotato.data.LocalSource
import com.chrisalvis.rotato.data.LocalSourcesPreferences
import com.chrisalvis.rotato.data.MalPreferences
import com.chrisalvis.rotato.data.MalRepository
import com.chrisalvis.rotato.data.MinResolution
import com.chrisalvis.rotato.data.RotatoPreferences
import com.chrisalvis.rotato.data.TagTier
import com.chrisalvis.rotato.data.TasteModel
import com.chrisalvis.rotato.data.TastePreferences
import com.chrisalvis.rotato.data.TasteStore
import com.chrisalvis.rotato.data.WallpaperHistoryItem
import com.chrisalvis.rotato.data.WallpaperTarget
import com.chrisalvis.rotato.data.normalizeTag
import com.chrisalvis.rotato.data.AnimeTagResolver
import com.chrisalvis.rotato.data.plugins.PluginEntitlement
import com.chrisalvis.rotato.data.plugins.PluginExecutor
import com.chrisalvis.rotato.data.plugins.PluginManifest
import com.chrisalvis.rotato.data.plugins.Protocol
import com.chrisalvis.rotato.data.plugins.PluginRepository
import com.chrisalvis.rotato.data.plugins.http
import com.chrisalvis.rotato.data.plugins.normalizeBooruQuery
import com.chrisalvis.rotato.data.historyFromJson
import com.chrisalvis.rotato.data.toJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.net.URLEncoder
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

data class SourceHealth(
    val sourceId: String,
    val sourceName: String,
    val lastSuccess: Long = 0L,
    val lastError: String? = null,
    val lastErrorAt: Long = 0L,
    val totalFetches: Int = 0,
    val successCount: Int = 0,
    val isTesting: Boolean = false,
) {
    /** The latest fetch failed, whatever worked before it. */
    val isFailing: Boolean get() = lastError != null && lastErrorAt >= lastSuccess
}

enum class NoResultsReason { WIFI_ONLY, SEARCH_EMPTY, EXHAUSTED, UNREACHABLE }

class BrainrotViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = RotatoPreferences(app)
    private val localLists = LocalListsPreferences(app)
    private val localSources = LocalSourcesPreferences(app)
    private val malPrefs = MalPreferences(app)
    private val tastePrefs = TastePreferences(app)
    private val learnedTaste = com.chrisalvis.rotato.data.LearnedTaste(app)
    private val foldCanvasForRanking: com.chrisalvis.rotato.data.WallpaperCanvas? =
        if (com.chrisalvis.rotato.data.isFoldable(app)) com.chrisalvis.rotato.data.wallpaperTargetSize(app) else null

    val forYouEnabled: StateFlow<Boolean> = learnedTaste.forYouEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setForYouEnabled(enabled: Boolean) {
        viewModelScope.launch {
            learnedTaste.setForYouEnabled(enabled)
            loadMore(reset = true)
        }
    }

    fun resetLearnedTaste() {
        viewModelScope.launch {
            TasteStore.reset(getApplication())
        }
    }

    private fun learn(wp: BrainrotWallpaper, like: Boolean) {
        viewModelScope.launch { TasteStore.react(getApplication(), wp, like) }
    }
    private val malRepo = MalRepository(app)
    private val feedRepo = FeedRepository(File(app.filesDir, "rotato_images").also { it.mkdirs() })
    private val pluginRepository = PluginRepository(app)

    /** Grid feed — single source of truth for displayed wallpapers */
    private val _gridItems = MutableStateFlow<List<BrainrotWallpaper>>(emptyList())
    val gridItems: StateFlow<List<BrainrotWallpaper>> = _gridItems.asStateFlow()

    /** Item currently open in fullscreen detail modal (null = no modal) */
    private val _selectedItem = MutableStateFlow<BrainrotWallpaper?>(null)
    val selectedItem: StateFlow<BrainrotWallpaper?> = _selectedItem.asStateFlow()

    private val _gridMode = MutableStateFlow(false)
    val gridMode: StateFlow<Boolean> = _gridMode.asStateFlow()

    init {
        viewModelScope.launch {
            _gridMode.value = prefs.discoverViewMode.first() == DiscoverViewMode.COMPACT.key
        }
    }

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _loadingMore = MutableStateFlow(false)
    val loadingMore: StateFlow<Boolean> = _loadingMore.asStateFlow()

    private val _endReached = MutableStateFlow(false)
    val endReached: StateFlow<Boolean> = _endReached.asStateFlow()

    private val _hasNewBatch = MutableStateFlow(false)
    val hasNewBatch: StateFlow<Boolean> = _hasNewBatch.asStateFlow()

    fun clearNewBatch() { _hasNewBatch.update { false } }

    private val _noResults = MutableStateFlow(false)
    val noResults: StateFlow<Boolean> = _noResults.asStateFlow()

    private val _noResultsReason = MutableStateFlow<NoResultsReason?>(null)
    val noResultsReason: StateFlow<NoResultsReason?> = _noResultsReason.asStateFlow()

    /**
     * Sources sitting out because strict Never filtering is on and they carry no tags. Shown in
     * Discover's empty and end-of-feed states; without it the feed just ran dry with no reason
     * unless a search was typed in.
     */
    private val _strictSkippedSources = MutableStateFlow<List<String>>(emptyList())
    val strictSkippedSources: StateFlow<List<String>> = _strictSkippedSources.asStateFlow()

    private val _noSources = MutableStateFlow(false)
    val noSources: StateFlow<Boolean> = _noSources.asStateFlow()

    val lists: StateFlow<List<LocalList>> = combine(
        localLists.lists,
        (app as com.chrisalvis.rotato.RotatoApp).unlockedListIds
    ) { all, unlocked ->
        all.filter { !it.isLocked || it.id in unlocked }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // Only collections the user can currently see count as "saved", so a locked collection's
    // contents don't show up as saved badges in Discover.
    val savedSourceIds: StateFlow<Set<String>> = combine(localLists.allWallpapers, lists) { entries, visible ->
        val visibleIds = visible.mapTo(HashSet()) { it.id }
        entries.filter { it.listId in visibleIds }.mapTo(HashSet()) { "${it.source}:${it.sourceId}" }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** True when this phone can show a different wallpaper on each Fold screen. */
    val canFoldPair: Boolean = com.chrisalvis.rotato.data.supportsFoldPairs(app)

    private val _foldPairOuter = MutableStateFlow<BrainrotWallpaper?>(null)
    /** Image picked for the outer screen while the user looks for an inner one. */
    val foldPairOuter: StateFlow<BrainrotWallpaper?> = _foldPairOuter.asStateFlow()
    private val _foldPairBusy = MutableStateFlow(false)
    val foldPairBusy: StateFlow<Boolean> = _foldPairBusy.asStateFlow()

    fun pickFoldOuter(wp: BrainrotWallpaper?) { _foldPairOuter.value = wp }

    /**
     * Downloads both images into the Library, saves them as a fold pair and sets it right away:
     * [outer] on the cover screen, [inner] on the big screen.
     */
    fun saveFoldPair(outer: BrainrotWallpaper, inner: BrainrotWallpaper) {
        if (_foldPairBusy.value) return
        viewModelScope.launch {
            _foldPairBusy.value = true
            val ctx = getApplication<Application>().applicationContext
            try {
                val dir = File(ctx.filesDir, "rotato_images")
                val files = listOf(outer, inner).map { wp ->
                    feedRepo.downloadWallpaper(wp.id, wp.fullUrl, wp.sampleUrl, source = wp.source)
                        ?.also { if (wp.isNsfw) prefs.setFileNsfw(it, true) }
                        ?.let { File(dir, it) }
                }
                val (outerFile, innerFile) = files
                if (outerFile == null || innerFile == null) {
                    Toast.makeText(ctx, "Couldn't download both images", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                prefs.saveFoldPair(com.chrisalvis.rotato.data.FoldPair(outerFile.absolutePath, innerFile.absolutePath))
                val err = withContext(Dispatchers.IO) { com.chrisalvis.rotato.data.applyWallpaperFile(ctx, outerFile) }
                _foldPairOuter.value = null
                Toast.makeText(ctx, err ?: "Fold pair set · saved to Library", Toast.LENGTH_SHORT).show()
            } finally {
                _foldPairBusy.value = false
            }
        }
    }

    /** "source:id" → the visible collections that already hold that image, for the list rail. */
    val savedListIds: StateFlow<Map<String, Set<String>>> = combine(localLists.allWallpapers, lists) { entries, visible ->
        val visibleIds = visible.mapTo(HashSet()) { it.id }
        entries.asSequence()
            .filter { it.listId in visibleIds }
            .groupBy({ "${it.source}:${it.sourceId}" }, { it.listId })
            .mapValues { it.value.toSet() }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Locked collections currently hidden from Discover's save menus. */
    val lockedHiddenCount: StateFlow<Int> = combine(
        localLists.lists,
        (app as com.chrisalvis.rotato.RotatoApp).unlockedListIds,
        app.nsfwHidden
    ) { all, unlocked, nsfwHidden ->
        // With the content filter on, locked collections aren't mentioned anywhere.
        if (nsfwHidden) 0 else all.count { it.isLocked && it.id !in unlocked }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Unlock every locked collection for this session (call after the user authenticates). */
    fun unlockLockedLists() {
        if (getApplication<com.chrisalvis.rotato.RotatoApp>().nsfwHidden.value) return
        viewModelScope.launch {
            val locked = localLists.lists.first().filter { it.isLocked }.mapTo(HashSet()) { it.id }
            getApplication<com.chrisalvis.rotato.RotatoApp>().unlockedListIds.update { it + locked }
        }
    }

    /**
     * Rail toggle: adds [wp] to [listId] without leaving the image (so it can go into several
     * collections), or takes it back out if it's already there.
     */
    fun toggleInList(listId: String, wp: BrainrotWallpaper) {
        val inList = listId in savedListIds.value["${wp.source}:${wp.id}"].orEmpty()
        if (!inList) {
            addToList(listId, wp, leaveGrid = false)
            return
        }
        viewModelScope.launch {
            val ids = localLists.allWallpapers.first()
                .filter { it.listId == listId && it.source == wp.source && it.sourceId == wp.id }
                .mapTo(HashSet()) { it.id }
            localLists.removeWallpapers(ids)
            val name = lists.value.find { it.id == listId }?.name ?: "list"
            Toast.makeText(getApplication<Application>(), "Removed from \"$name\"", Toast.LENGTH_SHORT).show()
        }
    }

    private val _selectedListId = MutableStateFlow<String?>(null)
    val selectedListId: StateFlow<String?> = _selectedListId.asStateFlow()

    val nsfwMode: StateFlow<Boolean> = prefs.nsfwMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val videoPreviewMode: StateFlow<com.chrisalvis.rotato.data.VideoPreviewMode> = prefs.settings
        .map { it.videoPreviewMode }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.chrisalvis.rotato.data.VideoPreviewMode.AUTOPLAY)

    val nsfwBlurEnabled: StateFlow<Boolean> = prefs.nsfwBlurEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val brainrotFilters: StateFlow<BrainrotFilters> = prefs.brainrotFilters
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BrainrotFilters())

    val sources: StateFlow<List<LocalSource>> = localSources.sources
        .map { configured -> configured.filter { it.enabled } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val allSources: StateFlow<List<LocalSource>> = localSources.sources
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val pinnedSearches: StateFlow<List<String>> = prefs.pinnedSearches
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val globalBlacklist: StateFlow<Set<String>> = prefs.globalBlacklist
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val interestAlignEnabled: StateFlow<Boolean> = prefs.interestAlignEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Whether "My tags" has anything to search for. Null until it's known. */
    val hasMyTags: StateFlow<Boolean?> =
        combine(tastePrefs.sfwTagTiers, tastePrefs.nsfwTagTiers, tastePrefs.interestProfiles, prefs.nsfwMode) { sfw, nsfw, profiles, nsfwOn ->
            val active = profiles.filter { it.isActive }
            if (active.isNotEmpty()) active.any { it.includeTags.isNotEmpty() }
            else (sfw.values + if (nsfwOn) nsfw.values else emptyList<TagTier>()).any { it == TagTier.LOVE || it == TagTier.LIKE }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val interestProfiles: StateFlow<List<com.chrisalvis.rotato.data.InterestProfile>> = tastePrefs.interestProfiles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setInterestAlignEnabled(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setInterestAlignEnabled(enabled)
            loadMore(reset = true)
        }
    }

    fun toggleDiscoverProfile(profileId: String) {
        viewModelScope.launch {
            tastePrefs.toggleProfile(profileId)
            if (prefs.interestAlignEnabled.first()) loadMore(reset = true)
        }
    }

    val discoverHintSeen: StateFlow<Boolean> = prefs.discoverHintSeen
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun dismissDiscoverHint() {
        viewModelScope.launch { prefs.setDiscoverHintSeen() }
    }

    val discoverBatchSize: StateFlow<Int> = prefs.discoverBatchSize
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 20)

    val handsFreeInterval: StateFlow<Int> = prefs.handsFreeInterval
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 5)

    private val _sourceHealth = MutableStateFlow<Map<String, SourceHealth>>(emptyMap())
    val sourceHealth: StateFlow<Map<String, SourceHealth>> = _sourceHealth.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _batchSelected = MutableStateFlow<Set<String>>(emptySet())
    val batchSelected: StateFlow<Set<String>> = _batchSelected.asStateFlow()
    val batchMode: StateFlow<Boolean> = _batchSelected
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _tagSuggestions = MutableStateFlow<List<String>>(emptyList())
    val tagSuggestions: StateFlow<List<String>> = _tagSuggestions.asStateFlow()

    private val _resetVersion = MutableStateFlow(0)
    val resetVersion: StateFlow<Int> = _resetVersion.asStateFlow()

    val danbooruEnabled: StateFlow<Boolean> = localSources.sources
        .map { sources -> sources.any { it.enabled && it.pluginId == "DANBOORU" } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Composite "source:id" dedup — session-long to prevent repeat items */
    private val displayedKeys = mutableSetOf<String>()
    /**
     * What was on screen before a pull to refresh, plus everything shown in earlier sessions:
     * kept out of the feed while there's anything else to show, and only used to top up a batch
     * that would otherwise come up short (a narrow search that has run out of new posts).
     */
    private var refreshAvoid: Set<String> = emptySet()
    private val persistentBlockedKeys = mutableSetOf<String>()

    /** Tracks how many consecutive fetches returned 0 new items while the grid has content. */
    private var consecutiveEmptyFetches = 0
    /** Loads in a row in which no source could be reached. */
    private var failedLoads = 0

    /** Page-level cache: keyed by "SOURCETYPE:query", populated in parallel at load time */
    private val pageCache = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<BrainrotWallpaper>>()

    /** Page fetches under way, by cache key, so a slow site is never asked the same thing twice at once. Main thread only. */
    private val inFlight = HashMap<String, Deferred<Boolean>>()
    /** Parent of the image prefetches, so a reset can drop them all. */
    private val prefetches = SupervisorJob(viewModelScope.coroutineContext[Job])
    private val prefetchSlots = Semaphore(PREFETCH_AT_ONCE)

    // Bumped on every reset. Network calls can't be interrupted, so a fetch started before a
    // reset (e.g. with NSFW still on) checks this before touching the caches or the grid.
    @Volatile private var feedGeneration = 0

    /**
     * Stable discover requests for the current session — computed once on first load or after reset
     * so MAL title shuffles and tier boost picks don't change between loadMore calls. Changing
     * queries between calls creates cache misses and causes the 5-second stall on every scroll.
     */
    private var currentDiscoverRequests: List<DiscoverRequest>? = null
    /** Blocked tags and the order they're offered to sites as excludes, reshuffled when the blocklist changes. */
    private var serverExcludeOrder: Pair<Set<String>, List<String>> = emptySet<String>() to emptyList()

    private val _downloadingIds = MutableStateFlow<Set<String>>(emptySet())
    val downloadingIds: StateFlow<Set<String>> = _downloadingIds.asStateFlow()

    private val undoStack = ArrayDeque<BrainrotWallpaper>(3)

    private val _skipEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val skipEvent: SharedFlow<Unit> = _skipEvent

    private val _blockEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val blockEvent: SharedFlow<Unit> = _blockEvent

    /** Per source: what the current feed or search got from it, or why it sat out. */
    data class SourceCoverage(val name: String, val found: Int, val skipped: String? = null, val asked: Boolean = false)
    private val _searchCoverage = MutableStateFlow<List<SourceCoverage>>(emptyList())
    val searchCoverage: StateFlow<List<SourceCoverage>> = _searchCoverage.asStateFlow()

    private var fetchJob: Job? = null

    /** Whether the phone has a connection at all. */
    private val online: StateFlow<Boolean> = kotlinx.coroutines.flow.callbackFlow {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        trySend(cm.activeNetwork != null)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) { trySend(true) }
            override fun onLost(network: android.net.Network) { trySend(false) }
        }
        cm.registerDefaultNetworkCallback(callback)
        awaitClose { cm.unregisterNetworkCallback(callback) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    private var tagSuggestionsJob: Job? = null

    init {
        viewModelScope.launch { init() }
        viewModelScope.launch {
            sources.collect { activeSources ->
                val activeIds = activeSources.map(::sourceKey).toSet()
                _sourceHealth.update { health -> health.filterKeys { it in activeIds } }
                if (_noSources.value && activeSources.isNotEmpty()) {
                    _noSources.update { false }
                    loadLists()
                    loadMore(reset = true)
                }
            }
        }
        // Linking (or unlinking) MAL must rebuild the feed: Discover keeps its queries stable for
        // the session, so without this it kept serving the pre-link general feed.
        viewModelScope.launch {
            malPrefs.animeList
                .map { it.isNotEmpty() }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (prefs.brainrotFilters.first().useMalFilter && !_noSources.value) loadMore(reset = true)
                }
        }
        // A tag marked Never (or an image blocked) anywhere, such as the Taste screen or the
        // Collections viewer: drop what's already in the feed with it, so scrolling down or
        // opening one never asks the site for a blocked image. Fetching already filters new pages.
        viewModelScope.launch {
            combine(tastePrefs.sfwTagTiers, tastePrefs.nsfwTagTiers, prefs.globalBlacklist, prefs.blockedUrls) { a, b, c, d -> listOf(a, b, c, d) }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    val blocklist = ContentBlocklist.load(getApplication<Application>().applicationContext, prefs.nsfwMode.first())
                    _gridItems.update { items -> items.filterNot(blocklist::blocks) }
                    _selectedItem.update { sel -> sel?.takeUnless(blocklist::blocks) }
                }
        }
        // Reads the saved likes, so pictures already liked show it whichever feed is on.
        viewModelScope.launch { TasteStore.tastes(getApplication(), isNsfw = false) }
        // Tags marked Love or Like while "My tags" is on join from the next batch, without losing
        // the place in the feed. Only the first tag, or losing the last, starts it over.
        viewModelScope.launch {
            combine(tastePrefs.sfwTagTiers, tastePrefs.nsfwTagTiers, tastePrefs.interestProfiles) { a, b, c -> Triple(a, b, c) }
                .distinctUntilChanged().drop(1)
                .collect { if (prefs.interestAlignEnabled.first()) currentDiscoverRequests = null }
        }
        viewModelScope.launch {
            hasMyTags.filterNotNull().distinctUntilChanged().drop(1).collect {
                if (prefs.interestAlignEnabled.first() && !_noSources.value) loadMore(reset = true)
            }
        }
        // Strict Never filtering turned on or off: the set of sources changes, so start over.
        viewModelScope.launch {
            prefs.strictNeverSources.distinctUntilChanged().drop(1).collect {
                if (!_noSources.value) loadMore(reset = true)
            }
        }
        // Content filter or NSFW mode flipped elsewhere (Settings): what's on screen and the
        // cached queries were built for the old mode, so start over.
        viewModelScope.launch {
            prefs.nsfwMode.distinctUntilChanged().drop(1).collect {
                if (!_noSources.value) loadMore(reset = true)
            }
        }
        // Back online after an empty "couldn't reach" feed: load it without being asked.
        viewModelScope.launch {
            online.collectLatest { on ->
                if (!on) return@collectLatest
                // A new connection can take a moment to work, so a few tries, further apart each time.
                repeat(3) { i ->
                    _noResultsReason.first { it == NoResultsReason.UNREACHABLE }
                    kotlinx.coroutines.delay(1_500L shl i)
                    if (_noResultsReason.value == NoResultsReason.UNREACHABLE) loadMore(reset = true)
                }
            }
        }
        // Sources turned on or off, or re-keyed, from the Sources screen.
        viewModelScope.launch {
            sources.map { list -> list.filter { it.enabled } }
                // Before the empty ones are dropped: turning the only source off and on again counts.
                .distinctUntilChanged()
                .filter { it.isNotEmpty() }
                .drop(1)
                .collect { if (!_noSources.value) loadMore(reset = true) }
        }
    }

    private suspend fun init() {
        persistentBlockedKeys.clear()
        persistentBlockedKeys.addAll(prefs.blockedImageKeys.first())
        displayedKeys.addAll(persistentBlockedKeys)
        // Seen before is a soft "not again": it was a hard one, so a narrow search could come up
        // empty, and a reset wiped it, which brought the same posts straight back.
        refreshAvoid = prefs.seenWallpaperKeys.first()
        migrateBlacklistToNeverTier()
        val localEnabled = sources.first()
        if (localEnabled.isEmpty()) {
            _noSources.update { true }
            _loading.update { false }
            return
        }
        loadLists()
        refreshMalCacheIfEnabled() // silently refresh MAL list; buildDiscoverRequests uses it internally
        loadMore(reset = false)
    }

    private suspend fun migrateBlacklistToNeverTier() {
        val blacklist = prefs.globalBlacklist.first()
        if (blacklist.isEmpty()) return
        blacklist.forEach { tag -> tastePrefs.setTagTier(tag.lowercase(), com.chrisalvis.rotato.data.TagTier.NEVER, isNsfw = false) }
        prefs.setGlobalBlacklist(emptySet())
    }

    /** Pull to refresh: starts over with a new shuffled batch, keeping what was just on screen out of it. */
    fun refresh() {
        loadMore(reset = true, avoid = _gridItems.value.mapTo(mutableSetOf()) { "${it.source}:${it.id}" })
    }

    /**
     * Loads the next batch of items into the grid.
     * [reset] = true clears the grid and caches (pull-to-refresh, filter change, etc.).
     *
     * Strategy:
     *  1. Compute queries once per source (stable — avoids MAL shuffle mismatch between steps).
     *  2. Pre-warm page caches for all enabled sources **in parallel** (one API call each).
     *  3. Drain from the in-memory caches — no network during drain.
     *  4. Batch-update the grid with all new items in a single state emission.
     */
    fun loadMore(reset: Boolean = false, avoid: Set<String> = emptySet()) {
        if (reset) {
            fetchJob?.cancel()
            fetchJob = null
            _gridItems.update { emptyList() }
            displayedKeys.clear()
            displayedKeys.addAll(persistentBlockedKeys)
            clearBatchSelection()
            // Keep the seen history: clearing it on every reset (NSFW, "Align with interests",
            // a filter, pull to refresh) put the same posts back at the top each time.
            feedGeneration++
            pageCache.clear()
            inFlight.clear()
            prefetches.cancelChildren()
            currentDiscoverRequests = null
            _endReached.update { false }
            _noResults.update { false }
            _noResultsReason.update { null }
            consecutiveEmptyFetches = 0
            failedLoads = 0
            _resetVersion.update { it + 1 }
        }
        if (_endReached.value) return
        if (fetchJob?.isActive == true) return

        val generation = feedGeneration
        fetchJob = viewModelScope.launch {
            if (reset) refreshAvoid = avoid + prefs.seenWallpaperKeys.first()
            // Respect "Wi-Fi only for Discover" setting
            val wifiOnly = prefs.wifiOnlyDiscover.first()
            if (wifiOnly) {
                val cm = getApplication<Application>().applicationContext
                    .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                if (!onWifi) {
                    // Keep what's already loaded on screen; just stop fetching more.
                    if (_gridItems.value.isEmpty()) {
                        _noResultsReason.update { NoResultsReason.WIFI_ONLY }
                        _noResults.update { true }
                    }
                    _loading.update { false }
                    _loadingMore.update { false }
                    return@launch
                }
            }

            val isInitial = _gridItems.value.isEmpty()
            if (isInitial) _loading.update { true } else _loadingMore.update { true }
            try {
            val ctx = getApplication<Application>().applicationContext
            val nsfw = prefs.nsfwMode.first()
            val filters = withMalAnimeOnly(prefs.brainrotFilters.first())
            // "My tags" searches the sites for the user's own tags. "For you" never does: it sends
            // general searches and picks from what comes back by what TasteStore has counted here.
            val alignInterests = prefs.interestAlignEnabled.first()
            val sfwTierMap = if (alignInterests) tastePrefs.sfwTagTiers.first() else emptyMap()
            // NSFW tier tags only apply when NSFW mode is on
            val nsfwTierMap = if (alignInterests && nsfw) tastePrefs.nsfwTagTiers.first() else emptyMap()
            val combinedTierMap = sfwTierMap + nsfwTierMap
            val activeProfiles = if (alignInterests) tastePrefs.interestProfiles.first().filter { it.isActive } else emptyList()
            val profileExcludes = activeProfiles.flatMap { it.excludeTags }.map(::normalizeTag).toSet()
            val profileIncludes = activeProfiles.flatMap { it.includeTags }.map(::normalizeTag).toSet()
            // When align is on but no profiles selected, fall back to tier-based boosting/deprioritizing
            val tierBoostTags = if (alignInterests && activeProfiles.isEmpty())
                combinedTierMap.filterValues { it == TagTier.LOVE || it == TagTier.LIKE }.keys.map(::normalizeTag).toSet()
            else emptySet()
            val tierDemoteTags = if (alignInterests && activeProfiles.isEmpty())
                combinedTierMap.filterValues { it == TagTier.DISLIKE }.keys.map(::normalizeTag).toSet()
            else emptySet()
            // The global blacklist, "Never" tags and blocked images always apply, whether or not
            // "My tags" is on; active profiles' excludes are added on top.
            val baseBlocklist = ContentBlocklist.load(ctx, nsfw)
            val blocklist = ContentBlocklist(baseBlocklist.tags + profileExcludes, baseBlocklist.urls, baseBlocklist.skipsUntaggedSources, baseBlocklist.keys)
            // Sites only take a few excludes, so which blocked tags they get is picked at random
            // and kept while the blocklist stays the same; anything not sent is filtered below.
            if (serverExcludeOrder.first != blocklist.tags) serverExcludeOrder = blocklist.tags to blocklist.tags.shuffled()
            val fetchFilters = filters.copy(serverExcludeTags = serverExcludeOrder.second)
            val explicitQuery = _searchQuery.value
            val batchSize = prefs.discoverBatchSize.first()
            val target = if (isInitial) batchSize * 2 else batchSize
            val learns = !alignInterests && explicitQuery.isBlank() && learnedTaste.forYouEnabled.first()

            // Reuse stable queries for the session — MAL title shuffles / tier tag picks must not
            // change between loadMore calls or every scroll triggers cache misses + fresh fetches.
            val sourcesWithQueries = currentDiscoverRequests
                ?: buildDiscoverRequests(nsfw, filters, explicitQuery, profileIncludes.ifEmpty { tierBoostTags }, trackCoverage = true).also { currentDiscoverRequests = it }

            // When a strict aspect-ratio filter is active most fetched items will be discarded
            // by the plugin-side matches() check. Fetch more candidates per call to compensate.
            val fetchLimit = if (filters.aspectRatio != AspectRatio.ANY || filters.minResolution != MinResolution.ANY) 200 else 100

            // Steps 1+2 repeat up to 3 rounds: if strict filters drain the caches before the
            // target is reached, clear and fetch again rather than stopping short.
            val newItems = mutableListOf<BrainrotWallpaper>()
            // Just-refreshed-away items that turned up again, held back for topping up.
            val held = LinkedHashMap<String, BrainrotWallpaper>()
            var totalSkipped = 0
            var round = 0
            var asked = 0
            var failed = 0
            while (newItems.size < target && round < 3) {
            // Step 1: fetch pages — every (source, query) pair runs in its own coroutine so
            // multiple MAL title queries for the same source don't block each other.
            val seenKeys = displayedKeys.toSet()
            val waiting = sourcesWithQueries.flatMap { request ->
                val sourceKey = request.source.pluginId.lowercase()
                val excludes = seenKeys
                    .filter { it.startsWith("$sourceKey:") }
                    .map { it.removePrefix("$sourceKey:") }
                request.queries.mapNotNull { q ->
                    // A page still held counts as an answer: that source isn't unreachable.
                    asked++
                    if (pageCache[cacheKey(request.source, q)]?.isNotEmpty() == true) null
                    else fetchInto(request, q, excludes, fetchFilters, fetchLimit, countCoverage = true)
                }
            }
            // One slow or dead site used to hold up every batch until it timed out. After a moment,
            // go on with what the others sent; a late page still lands in the cache for next time.
            withTimeoutOrNull(SLOW_SITE_MS) { waiting.joinAll() }
            var pending = -1
            while (true) {
                val now = waiting.count { it.isActive }
                if (now == 0) break
                if (now != pending) {
                    pending = now
                    val ready = pageCache.values.sumOf { page ->
                        page.count { "${it.source}:${it.id}" !in displayedKeys && (nsfw || !it.isNsfw) && !blocklist.blocks(it) }
                    }
                    if (ready >= target - newItems.size) break
                }
                delay(100)
            }
            if (generation != feedGeneration) return@launch
            failed += waiting.count { it.isCompleted && !it.isCancelled && !it.await() }

            // Step 2: drain from caches — purely in-memory, no network
            val tastes = if (learns) TasteStore.tastes(ctx, nsfw) else emptyMap()
            if (generation != feedGeneration) return@launch
            // "For you" first takes the posts that fit from everything held, then fills up at random.
            val room = target - newItems.size
            val held0 = if (tastes.isEmpty() || round > 0) emptyList() else pageCache.values.flatten()
            val picks = withContext(Dispatchers.Default) {
                val open = held0.distinctBy { "${it.source}:${it.id}" }.filter { wp ->
                    val key = "${wp.source}:${wp.id}"
                    key !in seenKeys && key !in refreshAvoid && (nsfw || !wp.isNsfw) && !blocklist.blocks(wp)
                }
                TasteModel.pick(open.map { wp -> wp.tags.map(::normalizeTag) }, room, tastes).map { open[it] }
            }
            if (generation != feedGeneration) return@launch
            picks.forEach { wp ->
                if (!displayedKeys.add("${wp.source}:${wp.id}")) return@forEach
                newItems += wp
            }
            var passedOver = 0
            while (newItems.size < target) {
                val wp = drainOne(sourcesWithQueries) ?: break  // null = all caches empty
                val key = "${wp.source}:${wp.id}"
                if (key in displayedKeys) { if (++totalSkipped >= 200) break; continue }
                // Blocked and NSFW posts don't count towards the skip limit: they're used up from
                // the cache either way, and with a long Never list most of a page can be blocked,
                // which used to stop the drain before the allowed posts further down were reached.
                if (blocklist.blocks(wp)) continue
                // With NSFW off nothing fetched as NSFW is ever shown, whatever cache it came from.
                if (!nsfw && wp.isNsfw) continue
                // Not counted towards the skip limit: a page that's mostly been seen before must
                // not stop the drain before the fresh posts further down it are reached.
                if (key in refreshAvoid) { held.putIfAbsent(key, wp); continue }
                // Most posts that fit the dislikes are passed over, up to a batch's worth.
                if (passedOver < target && TasteModel.passOver(wp.tags.map(::normalizeTag), tastes)) { passedOver++; continue }
                totalSkipped = 0
                displayedKeys.add(key)
                newItems += wp
            }
            // No source could be reached: asking them all again right away won't change that.
            if (asked > 0 && failed == asked) break
            // If still under target, clear caches so next round fetches fresh pages
            round++
            if (round < 3 && newItems.size < target) pageCache.clear()
            } // end round loop
            // Only so much matches (a narrow search): bring back what was on screen rather than come up short.
            for ((key, wp) in held) {
                if (newItems.size >= target) break
                if (!displayedKeys.add(key)) continue
                newItems += wp
            }

            Log.d("DiscoverFetch", "drain complete — ${newItems.size} new items, ${displayedKeys.size} total seen")
            val unreachable = asked > 0 && failed == asked
            if (newItems.isEmpty() && generation != feedGeneration) return@launch
            if (newItems.isEmpty()) {
                if (_gridItems.value.isEmpty()) {
                    _noResultsReason.update {
                        if (unreachable) NoResultsReason.UNREACHABLE
                        else if (_searchQuery.value.isNotBlank()) NoResultsReason.SEARCH_EMPTY
                        else NoResultsReason.EXHAUSTED
                    }
                    _noResults.update { true }
                    _endReached.update { true }
                    consecutiveEmptyFetches = 0
                } else if (unreachable) {
                    // Offline, or the sites are down: that isn't the end of the feed. Wait, then
                    // finish, and the screen asks again. Gives up only after several tries online.
                    failedLoads++
                    pageCache.clear()
                    if (online.value && failedLoads >= MAX_FAILED_LOADS) {
                        failedLoads = 0
                        _endReached.update { true }
                    } else if (!online.value) {
                        online.first { it }
                        failedLoads = 0
                    } else {
                        kotlinx.coroutines.delay((3_000L shl (failedLoads - 1).coerceAtMost(4)).coerceAtMost(30_000L))
                    }
                } else {
                    // Grid has content but this page was exhausted. Track consecutive empty
                    // pages — after 2 in a row, declare end of results so the spinner doesn't
                    // loop indefinitely when filters are too restrictive to yield new content.
                    consecutiveEmptyFetches++
                    if (consecutiveEmptyFetches >= 2) {
                        _endReached.update { true }
                        consecutiveEmptyFetches = 0
                    } else {
                        pageCache.clear()
                        _endReached.update { false }
                    }
                }
            } else {
                consecutiveEmptyFetches = 0
                failedLoads = 0
                val boostTags = profileIncludes.ifEmpty { tierBoostTags }
                val tastes = if (learns) TasteStore.tastes(ctx, nsfw) else emptyMap()
                val orderedItems = rankForFeed(newItems, boostTags, tierDemoteTags, tastes, favourSharp = learns || alignInterests)
                if (generation != feedGeneration) return@launch
                _gridItems.update { it + orderedItems.notIn(it) }  // single batch update → one recomposition
                _hasNewBatch.update { true }
                // The first tiles are on screen and load themselves.
                prefetchGridImages(ctx, if (isInitial) orderedItems.drop(ON_SCREEN_TILES) else orderedItems)
                if (tastes.values.any { it.pull > 0 }) topUp(sourcesWithQueries, fetchFilters, fetchLimit)
                viewModelScope.launch(Dispatchers.IO) {
                    prefs.addSeenWallpaperKeys(newItems.map { "${it.source}:${it.id}" }.toSet())
                }
            }
            } finally {
                if (isInitial) _loading.update { false } else _loadingMore.update { false }
            }
        }
    }

    /**
     * Fetches a page of [query] and adds it to the cache. Not tied to the batch that asked, which
     * may go on without it. False when the site couldn't be reached. Call on the main thread.
     */
    private fun fetchInto(
        request: DiscoverRequest,
        query: String,
        excludes: List<String>,
        filters: BrainrotFilters,
        limit: Int,
        countCoverage: Boolean,
    ): Deferred<Boolean> {
        val source = request.source
        val ck = cacheKey(source, query)
        inFlight[ck]?.takeIf { it.isActive }?.let { return it }
        val generation = feedGeneration
        val job = viewModelScope.async(start = CoroutineStart.LAZY) {
            val reached = java.util.concurrent.atomic.AtomicBoolean(true)
            val page = withContext(Dispatchers.IO) {
                fetchPageForSource(source, query, excludes, request.effectiveNsfw, filters, limit, onFailed = { reached.set(false) })
            }
            Log.d("DiscoverFetch", "${source.pluginId} → ${page.size} items after filter")
            if (generation != feedGeneration) return@async reached.get()
            if (page.isNotEmpty()) {
                val all = (pageCache[ck].orEmpty() + page.shuffled()).distinctBy { it.id }
                    .filter { "${it.source}:${it.id}" !in displayedKeys }
                pageCache[ck] = ArrayDeque(all.takeLast(MAX_HELD))
                // Counted on the side: the batch doesn't wait for it to be written down.
                if (query == request.general) viewModelScope.launch { TasteStore.sent(getApplication(), page) }
            }
            if (countCoverage) {
                val name = sourceLabel(source)
                _searchCoverage.update { list -> list.map { if (it.name == name && it.skipped == null) it.copy(found = it.found + page.size, asked = true) else it } }
            }
            reached.get()
        }
        inFlight[ck] = job
        // A reset empties the map, and a newer fetch may have taken this one's place.
        job.invokeOnCompletion { viewModelScope.launch { if (inFlight[ck] === job) inFlight.remove(ck) } }
        job.start()
        return job
    }

    /**
     * After a "For you" batch, fetches one more page of each site's general search, so the next
     * batch has more to pick from. The search is the same one everybody's feed sends: what the user
     * likes is never in it. Only post details come down; images load once a post is picked.
     */
    private fun topUp(requests: List<DiscoverRequest>, filters: BrainrotFilters, limit: Int) {
        val generation = feedGeneration
        viewModelScope.launch {
            requests.forEach { request ->
                val query = request.general ?: return@forEach
                val manifest = pluginRepository.getManifest(request.source.pluginId) ?: return@forEach
                // Nothing to pick by without tags, and Zerochan needs a request for every post.
                if (!PluginExecutor.carriesTags(manifest) || manifest.protocol == Protocol.ZEROCHAN) return@forEach
                if (generation != feedGeneration) return@launch
                fetchInto(request, query, emptyList(), filters, limit, countCoverage = false)
            }
        }
    }

    /**
     * Orders a batch so taste leads without fixing the order. Each item's taste score (loved or
     * disliked tags in "My tags", what's been learned in "For you") is standardised across the batch and drawn against
     * Gumbel noise, which samples the order in proportion to exp(score): a strong match is likely
     * near the top, never guaranteed. Before, "For you" scores (up to about 20) were sorted with
     * under 1 point of jitter, so the same favourites came out in the same order every time.
     */
    private fun rankForFeed(
        items: List<BrainrotWallpaper>,
        boostTags: Set<String>,
        demoteTags: Set<String>,
        tastes: Map<String, TasteModel.Taste>,
        favourSharp: Boolean,
    ): List<BrainrotWallpaper> {
        if (items.size < 2) return items
        val raw = items.map { wp ->
            val tags = wp.tags.map(::normalizeTag)
            var s = 0.0
            if (boostTags.isNotEmpty() && tags.any { it in boostTags }) s += 1.0
            if (demoteTags.isNotEmpty() && tags.any { it in demoteTags }) s -= 1.0
            s += TasteModel.score(tags, tastes)
            if (favourSharp) s += com.chrisalvis.rotato.data.LearnedTaste.sharpness(wp, foldCanvasForRanking)
            s
        }
        val mean = raw.average()
        val sd = kotlin.math.sqrt(raw.sumOf { (it - mean) * (it - mean) } / raw.size)
        if (sd < 1e-6) return items.shuffled()
        // Keys are drawn once per item, so the sort's comparisons stay consistent.
        return items.indices.map { i ->
            val u = kotlin.random.Random.nextDouble().coerceIn(1e-12, 1 - 1e-12)
            i to ((raw[i] - mean) / sd * TASTE_PULL - kotlin.math.ln(-kotlin.math.ln(u)))
        }.sortedByDescending { it.second }.map { items[it.first] }
    }

    /** MAL-driven feed (linked list, no manual search) → anime category only on general sources. */
    private suspend fun withMalAnimeOnly(filters: BrainrotFilters): BrainrotFilters {
        val malDriven = filters.useMalFilter &&
            _searchQuery.value.isBlank() &&
            malPrefs.animeList.first().isNotEmpty()
        return if (malDriven) filters.copy(animeOnly = true) else filters
    }

    private fun cacheKey(source: LocalSource, query: String) = "${source.pluginId}:${source.instanceId}:$query"

    private fun queriesFor(source: LocalSource, explicitQuery: String, malTitles: List<String>, myTags: Set<String> = emptySet()): List<String> = when {
        // Commas mean "any of": each part is its own search and the results are mixed together.
        // Spaces inside a part still mean "all of", as on the sites themselves.
        explicitQuery.isNotBlank() -> explicitQuery.split(',', '|').map { it.trim() }.filter { it.isNotBlank() }.distinct().ifEmpty { listOf(explicitQuery) }
        source.tags.isNotBlank() -> listOf(source.tags)
        // "My tags": the user asked for these, so nothing general is mixed in. MAL shows still
        // are when that filter is on.
        myTags.isNotEmpty() ->
            (myTags.toList().shuffled().take(5) + malTitles.shuffled().take(2).map { normalizeBooruQuery(it) }).distinct()
        // MAL titles drive preferred queries; "" fills the rest so the feed doesn't run dry
        // if the session's random MAL draw lands on niche titles with few booru images.
        malTitles.isNotEmpty() -> (malTitles.shuffled().take(5).map { normalizeBooruQuery(it) } + listOf("")).distinct()
        else -> listOf("")
    }

    private data class DiscoverRequest(
        val source: LocalSource,
        val queries: List<String>,
        val effectiveNsfw: Boolean,
        /** The one of [queries] that says nothing about the user's likes; null when they all do. */
        val general: String?,
    )

    private suspend fun buildDiscoverRequests(
        nsfw: Boolean,
        filters: BrainrotFilters,
        explicitQuery: String,
        myTags: Set<String> = emptySet(),
        trackCoverage: Boolean = false,
    ): List<DiscoverRequest> {
        // MAL shows are searched by the series tag sites use, worked out from their English,
        // romaji and Japanese names (MAL's own title, "Shingeki no Kyojin: The Final Season",
        // matched no tag). A sample is drawn per feed session; each source picks from it.
        val malTitles = if (explicitQuery.isBlank() && filters.useMalFilter) {
            val drawn = malPrefs.filteredEntries.first().shuffled().take(MAL_DRAW)
            if (drawn.isEmpty()) emptyList()
            else AnimeTagResolver.queriesFor(malPrefs, drawn).values.filter { it.isNotBlank() }.distinct()
        } else {
            emptyList()
        }
        val skipped = mutableListOf<Pair<String, String>>()
        val blocklist = ContentBlocklist.load(getApplication<Application>().applicationContext, nsfw)
        return sources.first()
            .mapNotNull { source ->
                val manifest: PluginManifest = pluginRepository.getManifest(source.pluginId) ?: return@mapNotNull null
                val label = sourceLabel(source)
                if (manifest.requiresCredentials &&
                    (source.apiKey.isBlank() || (manifest.needsApiUser && source.apiUser.isBlank()))
                ) {
                    skipped += label to "needs its API key"
                    return@mapNotNull null
                }
                // The global toggle is a ceiling: a per-source override can force a source to stay
                // SFW even in NSFW mode, but can never re-enable NSFW for a source once the global
                // toggle is off — otherwise a stale per-source override outlives the user turning
                // NSFW off globally, with no visible way to notice or undo it.
                val effectiveNsfw = nsfw && source.nsfwEnabled != false
                if (!PluginExecutor.canServe(manifest, effectiveNsfw, source)) {
                    skipped += label to if (effectiveNsfw) "SFW only" else "NSFW only"
                    return@mapNotNull null
                }
                // Strict Never filtering: posts from here carry no tags to check, so a blocked
                // one couldn't be caught before its image loads.
                if (!blocklist.allowsSource(manifest)) {
                    skipped += label to STRICT_SKIP_REASON
                    return@mapNotNull null
                }
                // Videos only: sites that never carry video sit out; boorus search their video tag
                // (last, so a free Danbooru account's single tag stays the user's own).
                if (filters.videoOnly && manifest.protocol !in VIDEO_PROTOCOLS) {
                    skipped += label to "has no videos"
                    return@mapNotNull null
                }
                // The site's tag limit applies to what was searched; the "video" tag added below
                // for videos-only mode used to push a two-tag search over it and drop the site.
                val searched = queriesFor(source, explicitQuery, malTitles, myTags).let { qs ->
                    // Over the limit, search the first tags the site allows rather than leaving it out.
                    if (manifest.maxTagCount == Int.MAX_VALUE) qs
                    else qs.map { q -> q.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.take(manifest.maxTagCount).joinToString(" ") }.distinct()
                }
                val queries = if (!filters.videoOnly || manifest.protocol == Protocol.REDDIT) searched
                    else searched.map { q -> if (manifest.protocol == Protocol.DANBOORU && q.isNotBlank()) q else "$q video".trim() }.distinct()
                if (queries.isEmpty()) return@mapNotNull null
                DiscoverRequest(
                    source = source,
                    queries = queries,
                    effectiveNsfw = effectiveNsfw,
                    // queriesFor puts the general search (or the source's own tags) last.
                    general = queries.last().takeIf { explicitQuery.isBlank() && myTags.isEmpty() },
                )
            }
            .also { requests ->
                _strictSkippedSources.value = skipped.filter { it.second == STRICT_SKIP_REASON }.map { it.first }.distinct()
                if (trackCoverage) _searchCoverage.update { _ ->
                    requests.map { SourceCoverage(sourceLabel(it.source), found = 0) } +
                        skipped.map { (name, why) -> SourceCoverage(name, found = 0, skipped = why) }
                }
            }
    }

    private companion object {
        /** How hard taste pulls a batch's order: one standard deviation above average ≈ e times as likely to lead. */
        const val TASTE_PULL = 1.0
        /** Posts kept per search for "For you" to pick from; the oldest go first. */
        const val MAX_HELD = 300
        /** How long a batch waits for every site before going on with the ones that answered. */
        const val SLOW_SITE_MS = 4_000L
        const val PREFETCH_AT_ONCE = 3
        const val ON_SCREEN_TILES = 8
        const val STRICT_SKIP_REASON = "can't be checked for Never tags"
        /** MAL shows drawn per feed session; each source searches up to 5 of them. */
        const val MAL_DRAW = 10
        /** Loads in a row, while online, that reach no source before the feed stops asking. */
        const val MAX_FAILED_LOADS = 6
        /** API families whose sites carry video posts. */
        val VIDEO_PROTOCOLS = setOf(Protocol.GELBOORU, Protocol.DANBOORU, Protocol.REDDIT)
    }

    private fun sourceKey(source: LocalSource): String =
        if (source.instanceId.isBlank()) source.pluginId else "${source.pluginId}:${source.instanceId}"

    private fun sourceLabel(source: LocalSource): String =
        if (source.pluginId == "REDDIT" && source.instanceId.isNotBlank()) {
            "r/${source.instanceId}"
        } else {
            source.pluginId.lowercase().replaceFirstChar { it.uppercase() }
        }

    private fun updateSourceHealth(source: LocalSource, transform: (SourceHealth) -> SourceHealth) {
        val sourceId = sourceKey(source)
        val sourceName = sourceLabel(source)
        _sourceHealth.update { health ->
            val current = health[sourceId] ?: SourceHealth(sourceId = sourceId, sourceName = sourceName)
            health + (sourceId to transform(current.copy(sourceName = sourceName)))
        }
    }

    private fun markSourceTesting(source: LocalSource, isTesting: Boolean) {
        updateSourceHealth(source) { it.copy(isTesting = isTesting) }
    }

    private fun recordSourceSuccess(source: LocalSource) {
        val now = System.currentTimeMillis()
        updateSourceHealth(source) {
            it.copy(
                lastSuccess = now,
                totalFetches = it.totalFetches + 1,
                successCount = it.successCount + 1,
                isTesting = false,
            )
        }
    }

    private fun recordSourceError(source: LocalSource, message: String) {
        AppErrorLog.log(source.pluginId, message)
        updateSourceHealth(source) {
            it.copy(
                lastError = message,
                lastErrorAt = System.currentTimeMillis(),
                totalFetches = it.totalFetches + 1,
                isTesting = false,
            )
        }
    }

    private suspend fun fetchPageForSource(
        source: LocalSource,
        query: String,
        exclude: List<String>,
        nsfw: Boolean,
        filters: BrainrotFilters,
        limit: Int,
        onFailed: () -> Unit = {},
    ): List<BrainrotWallpaper> {
        val manifest = pluginRepository.getManifest(source.pluginId)
        if (manifest == null) {
            recordSourceError(source, "No manifest registered")
            return emptyList()
        }
        if (!PluginEntitlement.isUnlocked(manifest)) return emptyList()
        return try {
            PluginExecutor.fetchPage(manifest, source, query, exclude, nsfw, filters, limit).also {
                recordSourceSuccess(source)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            recordSourceError(source, e.message ?: "Unknown error")
            Log.e("DiscoverFetch", "${source.pluginId} q=$query exception: ${e.message}", e)
            AppErrorLog.log("DiscoverFetch", "${source.pluginId} q=$query", e)
            onFailed()
            emptyList()
        }
    }

    private suspend fun fetchSingleForSource(
        source: LocalSource,
        query: String,
        exclude: List<String>,
        nsfw: Boolean,
        filters: BrainrotFilters,
    ): BrainrotWallpaper? {
        val manifest = pluginRepository.getManifest(source.pluginId)
        if (manifest == null) {
            recordSourceError(source, "No plugin registered")
            return null
        }
        if (!PluginEntitlement.isUnlocked(manifest)) return null
        return try {
            PluginExecutor.fetch(manifest, source, query, exclude, nsfw, filters).also {
                recordSourceSuccess(source)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            recordSourceError(source, e.message ?: "Unknown error")
            null
        }
    }

    /**
     * Pull one unseen item from the in-memory page caches (no network calls). Each pick comes from
     * a random (source, search) cache, so sites and tags are mixed through the feed instead of one
     * search's whole page arriving before the next one starts.
     */
    private fun drainOne(sourcesWithQueries: List<DiscoverRequest>): BrainrotWallpaper? {
        while (true) {
            val caches = sourcesWithQueries.flatMap { request ->
                request.queries.mapNotNull { q -> pageCache[cacheKey(request.source, q)]?.takeIf { it.isNotEmpty() } }
            }
            if (caches.isEmpty()) return null
            val cached = caches.random()
            val wp = cached.removeFirst()
            if ("${wp.source}:${wp.id}" !in displayedKeys) return wp
        }
    }

    private fun loadLists() {
        viewModelScope.launch {
            // Never a locked collection: saves would land somewhere the user can't see.
            val unlocked = (getApplication<Application>() as com.chrisalvis.rotato.RotatoApp).unlockedListIds.value
            val current = localLists.lists.first().filter { !it.isLocked || it.id in unlocked }
            if (_selectedListId.value == null && current.isNotEmpty()) {
                _selectedListId.update { current.first().id }
            }
        }
    }

    /** Opens the fullscreen detail modal for [wp], or closes it when null. */
    fun selectItem(wp: BrainrotWallpaper?) {
        _selectedItem.update { wp }
    }

    fun selectNext() {
        val current = _selectedItem.value ?: return
        val items = _gridItems.value
        val idx = items.indexOfFirst { it.id == current.id && it.source == current.source }
        if (idx + 1 < items.size) _selectedItem.update { items[idx + 1] }
    }

    fun selectPrev() {
        val current = _selectedItem.value ?: return
        val items = _gridItems.value
        val idx = items.indexOfFirst { it.id == current.id && it.source == current.source }
        if (idx > 0) _selectedItem.update { items[idx - 1] }
    }

    /** "source:id" of pictures that count as liked, saved ones included. */
    val likedKeys: StateFlow<Set<String>> = TasteStore.likedKeys

    /**
     * The Like button: counts the picture's tags for "For you" and asks which ones mattered.
     * Nothing is saved. Tapped again, the like is taken back.
     */
    fun toggleLike(wp: BrainrotWallpaper) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            if ("${wp.source}:${wp.id}" in likedKeys.value) {
                TasteStore.takeBack(app, wp, like = true)
                return@launch
            }
            if (TasteStore.learning(app)) {
                TasteStore.react(app, wp, like = true)
                TastePrompt.askAfter(liked = true, wp.tags, wp.isNsfw)
            } else {
                Toast.makeText(app, "Turn on \"Learn what I like\" in Filters to use likes", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** [closeViewer] false keeps the viewer open, which then lands on the next image. */
    fun skip(wp: BrainrotWallpaper, closeViewer: Boolean = true) {
        learn(wp, like = false)
        // Before the skip event, whose Undo message waits for the box to close.
        TastePrompt.askAfter(liked = false, wp.tags, wp.isNsfw)
        if (undoStack.size >= 3) undoStack.removeFirst()
        undoStack.addLast(wp)
        undoIndex["${wp.source}:${wp.id}"] = _gridItems.value.indexOfFirst { it.source == wp.source && it.id == wp.id }
        _skipEvent.tryEmit(Unit)
        removeFromGrid(wp)
        if (closeViewer) _selectedItem.update { null }
    }

    /** Block a URL permanently and remove the wallpaper from the current grid. */
    fun blockAndRemove(wp: BrainrotWallpaper) {
        // Used by Report, which opens an email: no question on top of that.
        blockImage(wp, askWhy = false)
        viewModelScope.launch { prefs.blockUrl(wp.fullUrl) }
        _selectedItem.update { null }
    }

    fun blockImage(wp: BrainrotWallpaper, askWhy: Boolean = true) {
        learn(wp, like = false)
        if (askWhy) TastePrompt.askAfter(liked = false, wp.tags, wp.isNsfw)
        val key = "${wp.source}:${wp.id}"
        persistentBlockedKeys.add(key)
        displayedKeys.add(key)
        // If this is the currently selected item, advance to the next one instead of closing overlay
        if (_selectedItem.value?.id == wp.id && _selectedItem.value?.source == wp.source) {
            val items = _gridItems.value
            val idx = items.indexOfFirst { it.id == wp.id && it.source == wp.source }
            val next = items.getOrNull(idx + 1) ?: items.getOrNull(idx - 1)
            removeFromGrid(wp)
            _selectedItem.update { next }
        } else {
            removeFromGrid(wp)
        }
        _blockEvent.tryEmit(Unit)
        viewModelScope.launch { prefs.addBlockedImageKey(key) }
    }

    // Where each skipped image sat, so undo puts it back in place (the viewer stays on it).
    private val undoIndex = HashMap<String, Int>()

    /** Puts the last skipped image back where it was; returns it. */
    fun undo(): BrainrotWallpaper? {
        val wp = undoStack.removeLastOrNull() ?: return null
        val key = "${wp.source}:${wp.id}"
        val at = undoIndex.remove(key) ?: 0
        // The key stays in displayedKeys so a later page can't add the same image a second time
        // (two grid items with one key crash the grid).
        _gridItems.update { items ->
            if (items.any { it.source == wp.source && it.id == wp.id }) items
            else items.toMutableList().apply { add(at.coerceIn(0, size), wp) }
        }
        viewModelScope.launch { TasteStore.takeBack(getApplication(), wp, like = false) }
        return wp
    }

    fun setWallpaperDirectly(wp: BrainrotWallpaper) {
        learn(wp, like = true)
        if (wp.isVideo) {
            setVideoWallpaper(wp)
            return
        }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val err = com.chrisalvis.rotato.data.applyWallpaperFromUrl(app, wp.fullUrl.ifBlank { wp.thumbUrl }, wp.isNsfw, historyItem(wp))
            Toast.makeText(app, err ?: "Wallpaper set!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun historyItem(wp: BrainrotWallpaper) = WallpaperHistoryItem(
        thumbUrl = wp.thumbUrl, sampleUrl = wp.sampleUrl, fullUrl = wp.fullUrl,
        source = wp.source, timestamp = System.currentTimeMillis(),
        tags = wp.tags, pageUrl = wp.pageUrl, isNsfw = wp.isNsfw,
    )

    /** Videos play through Rotato's live wallpaper, so they need it switched on first. */
    private fun setVideoWallpaper(wp: BrainrotWallpaper) {
        val app = getApplication<Application>()
        if (!com.chrisalvis.rotato.live.LiveWallpaper.isActive(app)) {
            Toast.makeText(app, "Turn on the Rotato live wallpaper (Settings › Rotation) to use videos", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(app, "Downloading video…", Toast.LENGTH_SHORT).show()
        viewModelScope.launch {
            val err = com.chrisalvis.rotato.data.applyVideoWallpaperFromUrl(app, wp.fullUrl.ifBlank { wp.sampleUrl }, wp.pageUrl, wp.isNsfw, historyItem(wp))
            Toast.makeText(app, err ?: "Video wallpaper set!", Toast.LENGTH_SHORT).show()
        }
    }

    /** [listNameHint] names a collection created a moment ago, before [lists] has caught up. */
    fun addToList(listId: String, wp: BrainrotWallpaper, leaveGrid: Boolean = true, listNameHint: String? = null, askWhy: Boolean = true) {
        // Adding it to a second collection, or saving one that was just liked, doesn't ask again.
        val firstSave = savedListIds.value["${wp.source}:${wp.id}"].isNullOrEmpty() && "${wp.source}:${wp.id}" !in likedKeys.value
        learn(wp, like = true)
        _selectedListId.update { listId }
        if (leaveGrid) removeFromGrid(wp)
        viewModelScope.launch {
            val ok = localLists.addWallpaper(listId, wp, explicit = true)
            val ctx = getApplication<Application>().applicationContext
            if (ok && askWhy && firstSave) TastePrompt.askAfter(liked = true, wp.tags, wp.isNsfw)
            // Saved videos download in the background (Wi-Fi only) so they're ready to rotate.
            if (ok && wp.isVideo) launch(Dispatchers.IO) { runCatching { com.chrisalvis.rotato.data.OfflinePack.keepVideo(ctx, wp) } }
            val list = lists.value.find { it.id == listId }
            val listName = list?.name ?: listNameHint ?: "list"
            if (ok) {
                // If this list drives rotation, download the file now so it appears immediately.
                if (list?.useAsRotation == true) {
                    val key = "${wp.source}:${wp.id}"
                    if (!_downloadingIds.value.contains(key)) {
                        _downloadingIds.update { it + key }
                        try {
                            // Same file name the collection entry resolves to (poolKey(source, sourceId)),
                            // so the pool, per-screen and stealth lookups find it and it isn't fetched twice.
                            val downloadedFile = feedRepo.downloadWallpaper(wp.id, wp.fullUrl, wp.sampleUrl, source = wp.source)
                            if (downloadedFile != null) {
                                if (wp.isNsfw) prefs.setFileNsfw(downloadedFile, true)
                                Toast.makeText(ctx, "Saved to \"$listName\" · added to rotation", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(ctx, "Saved to \"$listName\" (download failed)", Toast.LENGTH_SHORT).show()
                            }
                        } finally {
                            _downloadingIds.update { it - key }
                        }
                    } else {
                        Toast.makeText(ctx, "Saved to \"$listName\"", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(ctx, "Saved to \"$listName\"", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(ctx, "Already in \"$listName\"", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** These items minus any already in [existing] (or repeated), so grid keys stay unique. */
    private fun List<BrainrotWallpaper>.notIn(existing: List<BrainrotWallpaper>): List<BrainrotWallpaper> {
        val keys = existing.mapTo(HashSet()) { "${it.source}:${it.id}" }
        return filter { keys.add("${it.source}:${it.id}") }
    }

    private fun removeFromGrid(wp: BrainrotWallpaper) {
        _batchSelected.update { it - "${wp.source}:${wp.id}" }
        _gridItems.update { items ->
            items.filter { it.source != wp.source || it.id != wp.id }
        }
    }

    fun setSelectedList(listId: String) {
        _selectedListId.update { listId }
    }

    fun createList(name: String, onCreated: ((LocalList) -> Unit)? = null) {
        viewModelScope.launch {
            val list = localLists.createList(name) ?: return@launch
            _selectedListId.update { list.id }
            onCreated?.invoke(list)
        }
    }

    /** Selection is by source and id together: boorus reuse the same numeric ids. */
    fun toggleBatchSelect(wp: BrainrotWallpaper) {
        val id = "${wp.source}:${wp.id}"
        _batchSelected.update { selected ->
            if (id in selected) selected - id else selected + id
        }
    }

    fun clearBatchSelection() {
        _batchSelected.update { emptySet() }
    }

    fun saveBatchToList(listId: String) {
        val selectedIds = _batchSelected.value
        if (selectedIds.isEmpty()) return
        val batch = _gridItems.value.filter { "${it.source}:${it.id}" in selectedIds }
        batch.forEach { addToList(listId, it, askWhy = false) }
        // One question for the lot, with the tags they share most first.
        val tags = batch.flatMap { wp -> wp.tags.distinctBy(::normalizeTag) }
            .groupBy(::normalizeTag).values
            .sortedByDescending { it.size }
            .map { it.first() }
        TastePrompt.askAfter(liked = true, tags, batch.any { it.isNsfw }, several = batch.size > 1)
        clearBatchSelection()
    }

    fun retry() {
        loadMore(reset = true)
    }

    fun testSource(sourceId: String) {
        val source = sources.value.firstOrNull { sourceKey(it) == sourceId } ?: return
        viewModelScope.launch {
            markSourceTesting(source, true)
            try {
                val nsfw = prefs.nsfwMode.first()
                val filters = withMalAnimeOnly(prefs.brainrotFilters.first())
                val explicitQuery = _searchQuery.value
                val request = buildDiscoverRequests(nsfw, filters, explicitQuery)
                    .firstOrNull { sourceKey(it.source) == sourceId }
                if (request == null) {
                    recordSourceError(source, "Source is unavailable with the current settings")
                    return@launch
                }
                fetchSingleForSource(
                    source = request.source,
                    query = request.queries.firstOrNull().orEmpty(),
                    exclude = emptyList(),
                    nsfw = nsfw,
                    filters = filters,
                )
            } finally {
                markSourceTesting(source, false)
            }
        }
    }

    fun toggleGridMode() {
        _gridMode.update { !it }
    }

    /** Grid or compact grid; remembered between visits. A stored "feed" or "swipe" reads as Grid. */
    val viewMode: StateFlow<DiscoverViewMode> = prefs.discoverViewMode
        .map { DiscoverViewMode.of(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, DiscoverViewMode.GRID)

    fun setViewMode(mode: DiscoverViewMode) {
        _gridMode.value = mode == DiscoverViewMode.COMPACT
        viewModelScope.launch { prefs.setDiscoverViewMode(mode.key) }
    }

    fun setNsfwMode(enabled: Boolean) {
        viewModelScope.launch {
            // The nsfwMode collector resets the feed (only if the mode actually changed).
            prefs.setNsfwMode(enabled)
        }
    }

    fun setVideoOnly(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setDiscoverVideoOnly(enabled)
            loadMore(reset = true)
        }
    }

    fun setMinResolution(value: MinResolution) {
        viewModelScope.launch {
            prefs.setMinResolution(value)
            loadMore(reset = true)
        }
    }

    val isFoldable: Boolean = com.chrisalvis.rotato.data.isFoldable(app)

    /**
     * Data saver: on a metered connection Discover tiles load the source's small preview
     * instead of the larger sample.
     */
    val dataSaverActive: StateFlow<Boolean> = combine(prefs.discoverDataSaver, meteredFlow(app)) { on, metered -> on && metered }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private fun meteredFlow(context: Context) = kotlinx.coroutines.flow.callbackFlow {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        trySend(cm.isActiveNetworkMetered)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
                trySend(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            }
        }
        cm.registerDefaultNetworkCallback(callback)
        awaitClose { cm.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()

    /** One switch for "My Phone" ratio and resolution: images that fill every screen sharply. */
    fun setFoldFriendly(enabled: Boolean) {
        viewModelScope.launch {
            if (enabled) {
                applyPhoneShape()
                prefs.setMinResolution(MinResolution.MY_PHONE)
                prefs.setAspectRatio(AspectRatio.MY_PHONE)
            } else {
                prefs.setMinResolution(MinResolution.ANY)
                prefs.setAspectRatio(AspectRatio.ANY)
            }
            loadMore(reset = true)
        }
    }

    private suspend fun applyPhoneShape() {
        // Every screen the device has (both panels on a foldable), not just the current one.
        val app = getApplication<Application>()
        val screens = com.chrisalvis.rotato.data.knownDisplaySizes(app)
        val narrowest = screens.minBy { it.width.toFloat() / it.height }
        val widest = screens.maxBy { it.width.toFloat() / it.height }
        // Normalize to base-9 so Wallhaven gets a clean ratio (e.g. 9x20 for a Pixel)
        val normalizedH = (9.0 * narrowest.height / narrowest.width).roundToInt()
        prefs.setPhoneRatio(9, normalizedH)
        val widestAspect = widest.width.toFloat() / widest.height
        val narrowestAspect = narrowest.width.toFloat() / narrowest.height
        prefs.setPhoneMaxAspect(if (widestAspect > narrowestAspect * 1.05f) widestAspect else 0f)
        val canvas = com.chrisalvis.rotato.data.wallpaperTargetSize(app)
        prefs.setPhoneScreen(canvas.width, canvas.height)
    }

    fun setAspectRatio(value: AspectRatio) {
        viewModelScope.launch {
            if (value == AspectRatio.MY_PHONE) applyPhoneShape()
            prefs.setAspectRatio(value)
            loadMore(reset = true)
        }
    }

    fun setHandsFreeInterval(secs: Int) {
        viewModelScope.launch { prefs.setHandsFreeInterval(secs) }
    }

    /** Lets untagged sources back into Discover; the strict-mode collector above reloads the feed. */
    fun turnOffStrictNeverSources() {
        viewModelScope.launch { prefs.setStrictNeverSources(false) }
    }

    fun setWifiOnly(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setWifiOnlyDiscover(enabled)
            loadMore(reset = true)
        }
    }

    fun setUseMalFilter(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setUseMalFilter(enabled)
            loadMore(reset = true)
        }
    }

    /**
     * Silently fetches and caches the user's MAL list so buildDiscoverRequests can use
     * it for seeding content. Does NOT set the search query — the search bar stays blank.
     */
    private suspend fun refreshMalCacheIfEnabled() {
        if (!prefs.brainrotFilters.first().useMalFilter) return
        if (malPrefs.accessToken.first().isBlank()) return
        val entries = malRepo.fetchAnimeList().getOrNull() ?: return
        if (entries.isNotEmpty()) malPrefs.setAnimeEntries(entries)
    }

    fun setGlobalBlacklist(tags: Set<String>) {
        viewModelScope.launch {
            prefs.setGlobalBlacklist(tags)
            loadMore(reset = true)
        }
    }

    fun toggleSource(source: LocalSource) {
        viewModelScope.launch {
            localSources.update(source.pluginId, source.instanceId, enabled = !source.enabled)
            // The sources collector resets the feed; it ignores an empty set, so turning off the last one resets here.
            if (source.enabled && sources.value.none { sourceKey(it) != sourceKey(source) }) loadMore(reset = true)
        }
    }

    fun setSourceNsfw(sourceId: String, instanceId: String, nsfwEnabled: Boolean?) {
        viewModelScope.launch {
            // The sources collector resets the feed when an enabled source changes.
            localSources.updateSourceNsfw(sourceId, instanceId, nsfwEnabled)
        }
    }

    fun pinCurrentSearch() {
        val q = _searchQuery.value.trim()
        if (q.isBlank()) return
        viewModelScope.launch { prefs.addPinnedSearch(q) }
    }

    fun unpinSearch(query: String) {
        viewModelScope.launch { prefs.removePinnedSearch(query) }
    }

    fun forceLoadMore() {
        pageCache.clear()
        consecutiveEmptyFetches = 0
        _endReached.update { false }
        loadMore(reset = false)
    }

    fun fetchTagSuggestions(query: String) {
        val token = query.trimEnd().substringAfterLast(' ').trim()
        if (token.length < 2) {
            clearTagSuggestions()
            return
        }
        tagSuggestionsJob?.cancel()
        // Cancelling doesn't interrupt a blocking call, so a slow older answer checks it's still wanted.
        val seq = ++tagSuggestionSeq
        tagSuggestionsJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val encodedToken = URLEncoder.encode(token, Charsets.UTF_8.name())
                val url = "https://danbooru.donmai.us/tags.json?search[name_matches]=${encodedToken}*&search[order]=count&limit=8"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Rotato/1.0")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        _tagSuggestions.update { emptyList() }
                        return@use
                    }
                    val arr = JSONArray(resp.body?.string().orEmpty())
                    val tags = (0 until arr.length()).mapNotNull { index ->
                        arr.optJSONObject(index)?.optString("name")?.takeIf { it.isNotBlank() }
                    }
                    if (seq == tagSuggestionSeq) _tagSuggestions.update { tags }
                }
            } catch (_: Exception) {
                if (seq == tagSuggestionSeq) _tagSuggestions.update { emptyList() }
            }
        }
    }

    @Volatile private var tagSuggestionSeq = 0

    fun clearTagSuggestions() {
        tagSuggestionSeq++
        tagSuggestionsJob?.cancel()
        _tagSuggestions.update { emptyList() }
    }

    fun setSearchQuery(query: String) {
        if (query == _searchQuery.value) return
        _searchQuery.update { query }
        clearTagSuggestions()
        loadMore(reset = true)
    }

    fun searchByTag(tag: String) {
        val trimmed = tag.trim()
        if (trimmed.isBlank()) return
        val current = _searchQuery.value
        setSearchQuery(trimmed)
        if (current == trimmed) {
            loadMore(reset = true)
        }
    }

    fun addTagToSearch(tag: String) {
        val trimmed = tag.trim()
        if (trimmed.isBlank()) return
        val current = _searchQuery.value.trim()
        setSearchQuery(if (current.isBlank()) trimmed else "$current $trimmed")
    }

    fun addTagToTier(tag: String, tier: TagTier, isNsfw: Boolean) {
        viewModelScope.launch {
            tastePrefs.setTagTier(tag.trim().lowercase(), tier, isNsfw)
            if (tier == TagTier.NEVER) {
                loadMore(reset = true)
                com.chrisalvis.rotato.data.warnSavedWithNeverTag(getApplication<Application>(), tag)
            }
        }
    }

    fun downloadToRotation(wp: BrainrotWallpaper) {
        learn(wp, like = true)
        if (wp.isVideo) {
            Toast.makeText(getApplication(), "Videos can't be set as a wallpaper", Toast.LENGTH_SHORT).show()
            return
        }
        val key = "${wp.source}:${wp.id}"
        if (_downloadingIds.value.contains(key)) return
        TastePrompt.askAfter(liked = true, wp.tags, wp.isNsfw)
        viewModelScope.launch {
            _downloadingIds.update { it + key }
            try {
                val downloadedFile = feedRepo.downloadWallpaper(wp.id, wp.fullUrl, wp.sampleUrl, source = wp.source)
                val ctx = getApplication<Application>().applicationContext
                if (downloadedFile != null) {
                    if (wp.isNsfw) prefs.setFileNsfw(downloadedFile, true)
                    val rotationList = localLists.lists.first().firstOrNull { it.useAsRotation }
                    if (rotationList != null) localLists.addWallpaper(rotationList.id, wp, explicit = true)
                    val msg = if (rotationList != null) "Added to rotation · saved to \"${rotationList.name}\"" else "Added to rotation"
                    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(ctx, "Download failed", Toast.LENGTH_SHORT).show()
                }
            } finally {
                _downloadingIds.update { it - key }
            }
        }
    }

    fun saveToGallery(wp: BrainrotWallpaper) {
        if (!com.chrisalvis.rotato.data.LegacyStoragePermission.ensure(getApplication<Application>())) return
        learn(wp, like = true)
        val key = "gallery:${wp.source}:${wp.id}"
        if (_downloadingIds.value.contains(key)) return
        viewModelScope.launch {
            _downloadingIds.update { it + key }
            try {
                val ctx = getApplication<Application>().applicationContext
                val sourceId = wp.fullUrl.substringAfterLast('/').substringBeforeLast('.')
                val ok = feedRepo.saveToGallery(ctx, sourceId, wp.fullUrl, wp.sampleUrl)
                Toast.makeText(ctx, if (ok) "Saved to Pictures/Rotato" else "Save failed", Toast.LENGTH_SHORT).show()
            } finally {
                _downloadingIds.update { it - key }
            }
        }
    }

    /**
     * Warms the disk cache with the images of tiles further down, a few at a time and in the order
     * they'll be reached. A whole batch used to be queued at once, so the tiles actually on screen
     * waited behind dozens of downloads nobody could see yet.
     */
    private fun prefetchGridImages(ctx: android.content.Context, items: List<BrainrotWallpaper>) {
        viewModelScope.launch(prefetches) {
            items.forEach { wp ->
                if (wp.isVideo) return@forEach
                val url = (if (dataSaverActive.value) wp.dataSaverUrl else wp.gridUrl).takeIf { it.isNotBlank() } ?: return@forEach
                launch {
                    prefetchSlots.withPermit {
                        ctx.imageLoader.execute(
                            ImageRequest.Builder(ctx)
                                .data(url)
                                .diskCacheKey(url)
                                .memoryCachePolicy(coil.request.CachePolicy.DISABLED)
                                .size(512)
                                .build()
                        )
                    }
                }
            }
        }
    }
}
