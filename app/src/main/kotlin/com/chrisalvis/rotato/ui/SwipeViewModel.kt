package com.chrisalvis.rotato.ui

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chrisalvis.rotato.data.AppErrorLog
import com.chrisalvis.rotato.data.BrainrotWallpaper
import com.chrisalvis.rotato.data.ContentBlocklist
import com.chrisalvis.rotato.data.LearnedTaste
import com.chrisalvis.rotato.data.LocalListsPreferences
import com.chrisalvis.rotato.data.LocalSourcesPreferences
import com.chrisalvis.rotato.data.RotatoPreferences
import com.chrisalvis.rotato.data.TastePreferences
import com.chrisalvis.rotato.data.TasteStore
import com.chrisalvis.rotato.data.plugins.PluginEntitlement
import com.chrisalvis.rotato.data.plugins.PluginExecutor
import com.chrisalvis.rotato.data.plugins.PluginRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Why the Swipe screen has no card to show. */
enum class SwipeEmpty { LOADING, NO_SOURCES, NO_TAGGED_SOURCES, WIFI_ONLY, UNREACHABLE, RAN_OUT }

/**
 * The Swipe screen: one picture at a time, yes or no, and [TasteStore] works out which tags made
 * the difference. The sites only ever get their general search; which of the pictures they send is
 * shown next, and everything learned from the answer, is decided and kept on the phone.
 */
class SwipeViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = RotatoPreferences(app)
    private val tastePrefs = TastePreferences(app)
    private val learnedTaste = LearnedTaste(app)
    private val localSources = LocalSourcesPreferences(app)
    private val pluginRepository = PluginRepository(app)

    private val _cards = MutableStateFlow<List<BrainrotWallpaper>>(emptyList())
    /** The card on top, then the ones behind it. */
    val cards: StateFlow<List<BrainrotWallpaper>> = _cards.asStateFlow()

    private val _empty = MutableStateFlow(SwipeEmpty.LOADING)
    val empty: StateFlow<SwipeEmpty> = _empty.asStateFlow()

    private val _count = MutableStateFlow(0)
    val count: StateFlow<Int> = _count.asStateFlow()

    /** Tags the last swipe changed the app's mind about, and whether it was a yes. */
    data class Lesson(val liked: Boolean, val tags: List<String>)
    private val _lesson = MutableStateFlow<Lesson?>(null)
    val lesson: StateFlow<Lesson?> = _lesson.asStateFlow()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    /** The "Learn what I like" switch. Null until it's known. */
    val learning: StateFlow<Boolean?> = learnedTaste.forYouEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val nsfwBlurEnabled: StateFlow<Boolean> = prefs.nsfwBlurEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Posts the sites sent that could be shown. Main thread only, like everything below. */
    private val pool = LinkedHashMap<String, BrainrotWallpaper>()
    /** Seen elsewhere before: used only once the new ones run out. */
    private val seenBefore = LinkedHashMap<String, BrainrotWallpaper>()
    /** Everything put on a card since the screen opened. */
    private val dealt = HashSet<String>()
    private val past = ArrayDeque<BrainrotWallpaper>()
    private var sinceFetch = 0
    private var fetchJob: Job? = null
    private var generation = 0
    /** Answers are counted, and cards chosen, one at a time and in order. */
    private val turn = Mutex()

    private val BrainrotWallpaper.key get() = "$source:$id"

    init {
        viewModelScope.launch {
            _count.value = TasteStore.swipeCount(app)
            fetch()
        }
        // Mode or sources changed: what's been fetched may no longer be allowed.
        viewModelScope.launch {
            combine(prefs.nsfwMode, localSources.sources, prefs.strictNeverSources) { a, b, c -> Triple(a, b, c) }
                .distinctUntilChanged().drop(1).collect { restart() }
        }
        // A tag marked Never: drop cards with it before their pictures are asked for.
        viewModelScope.launch {
            combine(tastePrefs.sfwTagTiers, tastePrefs.nsfwTagTiers, prefs.globalBlacklist, prefs.blockedImageKeys) { a, b, c, d -> listOf(a, b, c, d) }
                .distinctUntilChanged().drop(1).collect {
                    val blocklist = ContentBlocklist.load(app, prefs.nsfwMode.first())
                    pool.values.removeAll { blocklist.blocks(it) }
                    seenBefore.values.removeAll { blocklist.blocks(it) }
                    past.removeAll { blocklist.blocks(it) }
                    _canUndo.value = past.isNotEmpty()
                    _cards.update { it.filterNot(blocklist::blocks) }
                    deal()
                }
        }
    }

    private fun restart() {
        generation++
        fetchJob?.cancel()
        pool.clear()
        seenBefore.clear()
        past.clear()
        _canUndo.value = false
        _cards.value = emptyList()
        _lesson.value = null
        fetch()
    }

    fun retry() = fetch()

    fun turnOnLearning() {
        viewModelScope.launch {
            learnedTaste.setForYouEnabled(true)
            // Pages that came in while it was off weren't counted.
            restart()
        }
    }

    /** [like] null is "not sure": the card goes, and nothing is learned from it. */
    fun answer(wp: BrainrotWallpaper, like: Boolean?) {
        if (_cards.value.firstOrNull()?.key != wp.key) return
        _cards.update { it.drop(1) }
        past.addLast(wp)
        while (past.size > MAX_UNDO) past.removeFirst()
        _canUndo.value = true
        sinceFetch++
        viewModelScope.launch {
            turn.withLock {
                val tags = if (like == null) emptyList() else TasteStore.swipe(getApplication(), wp, like).map { it.first }
                _lesson.value = if (like == null || tags.isEmpty()) null else Lesson(like, tags)
                _count.value = TasteStore.swipeCount(getApplication())
                prefs.addSeenWallpaperKeys(setOf(wp.key))
            }
            deal()
        }
    }

    fun undo() {
        val wp = past.removeLastOrNull() ?: return
        _canUndo.value = past.isNotEmpty()
        _lesson.value = null
        _cards.update { listOf(wp) + it }
        viewModelScope.launch {
            turn.withLock {
                TasteStore.unswipe(getApplication(), wp)
                _count.value = TasteStore.swipeCount(getApplication())
            }
        }
    }

    /** Fills up the cards behind the top one. */
    private suspend fun fillCards() = turn.withLock {
        while (_cards.value.size < CARDS) {
            val from = if (pool.isNotEmpty()) pool else seenBefore
            val dealing = generation
            val choices = from.values.toList()
            val next = TasteStore.nextSwipe(getApplication(), choices, (past.toList() + _cards.value).takeLast(3)) ?: break
            // It may have been blocked, or everything started over, while that was worked out.
            if (dealing != generation || from.remove(next.key) == null) continue
            if (dealt.add(next.key)) _cards.update { it + next }
        }
    }

    /** [fillCards], then fetches more to choose from when it's time. */
    private suspend fun deal() {
        fillCards()
        if (_cards.value.isEmpty() || sinceFetch >= (if (pool.size < LOW_POOL) 3 else FETCH_EVERY)) fetch()
    }

    private fun fetch() {
        if (fetchJob?.isActive == true) return
        sinceFetch = 0
        val started = generation
        _empty.value = SwipeEmpty.LOADING
        fetchJob = viewModelScope.launch {
            val why = fetchPages(started)
            if (started != generation) return@launch
            if (why != null) _empty.value = why
        }
    }

    /** One more page from every source, dealt from as each arrives. Returns why there'd be nothing to show. */
    private suspend fun fetchPages(started: Int): SwipeEmpty? {
        val app = getApplication<Application>()
        if (prefs.wifiOnlyDiscover.first()) {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val onWifi = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            if (!onWifi) return SwipeEmpty.WIFI_ONLY
        }
        val nsfw = prefs.nsfwMode.first()
        val blocklist = ContentBlocklist.load(app, nsfw)
        val filters = prefs.brainrotFilters.first().copy(videoOnly = false, serverExcludeTags = blocklist.tags.shuffled())
        val enabled = localSources.sources.first().filter { it.enabled }
        if (enabled.isEmpty()) return SwipeEmpty.NO_SOURCES
        val usable = enabled.mapNotNull { source ->
            val manifest = pluginRepository.getManifest(source.pluginId) ?: return@mapNotNull null
            val missingKey = manifest.requiresCredentials &&
                (source.apiKey.isBlank() || (manifest.needsApiUser && source.apiUser.isBlank()))
            val allowed = !missingKey && PluginEntitlement.isUnlocked(manifest) && blocklist.allowsSource(manifest) &&
                // Without tags there's nothing to learn from.
                PluginExecutor.carriesTags(manifest) &&
                PluginExecutor.canServe(manifest, nsfw && source.nsfwEnabled != false, source)
            if (allowed) source to manifest else null
        }
        if (usable.isEmpty()) return SwipeEmpty.NO_TAGGED_SOURCES

        val seen = prefs.seenWallpaperKeys.first()
        val judged = TasteStore.judged(app)
        val saved = LocalListsPreferences(app).allWallpapers.first().mapTo(HashSet()) { "${it.source}:${it.sourceId}" }
        var reached = 0
        val jobs = usable.map { (source, manifest) ->
            viewModelScope.launch {
                // The source's own general search, the same whoever is asking.
                val words = source.tags.split(Regex("\\s+")).filter { it.isNotBlank() }
                val query = (if (manifest.maxTagCount == Int.MAX_VALUE) words else words.take(manifest.maxTagCount)).joinToString(" ")
                val page = try {
                    withContext(Dispatchers.IO) {
                        PluginExecutor.fetchPage(manifest, source, query, emptyList(), nsfw && source.nsfwEnabled != false, filters, 100)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    AppErrorLog.log("Swipe", source.pluginId, e)
                    return@launch
                }
                if (started != generation) return@launch
                reached++
                // First, so how common each tag is is known before anything is chosen by it.
                TasteStore.sent(app, page)
                if (started != generation) return@launch
                // Loaded again: a tag may have been marked Never while the page was on its way.
                val blocked = ContentBlocklist.load(app, nsfw)
                if (started != generation) return@launch
                page.forEach { wp ->
                    if (wp.isVideo || wp.tags.isEmpty() || (!nsfw && wp.isNsfw) || blocked.blocks(wp)) return@forEach
                    if (wp.key in dealt || wp.key in judged || wp.key in saved) return@forEach
                    (if (wp.key in seen) seenBefore else pool)[wp.key] = wp
                }
                listOf(pool, seenBefore).forEach { m -> while (m.size > MAX_POOL) m.remove(m.keys.first()) }
                fillCards()
            }
        }
        try {
            jobs.forEach { it.join() }
        } catch (e: CancellationException) {
            jobs.forEach { it.cancel() }
            throw e
        }
        return if (reached == 0) SwipeEmpty.UNREACHABLE else SwipeEmpty.RAN_OUT
    }

    private companion object {
        /** The card on top and two behind it, so their pictures are loaded by the time they're up. */
        const val CARDS = 3
        const val MAX_UNDO = 20
        const val LOW_POOL = 40
        /** Swipes between pages: fresh pictures to choose from keep the good ones coming. */
        const val FETCH_EVERY = 10
        const val MAX_POOL = 500
    }
}
