package com.chrisalvis.rotato.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Keeps what [TasteModel] has counted, on this phone only. It's in the no-backup folder, so neither
 * Android's cloud backup nor Rotato's own export carries it, and nothing read from here may be put
 * in a request to a site: sites get the same general searches whatever the user likes.
 */
object TasteStore {
    private const val FILE = "taste_counts.json"

    private val lock = Mutex()
    private var sfw = TasteModel()
    private var nsfw = TasteModel()
    private var loaded = false

    private val _likedKeys = MutableStateFlow<Set<String>>(emptySet())
    /** "source:id" of pictures counted as liked, including saved ones. Filled by the first use. */
    val likedKeys: StateFlow<Set<String>> = _likedKeys.asStateFlow()

    private val _changes = MutableStateFlow(0)
    /** Goes up whenever something was counted, so a screen showing what's been learned can read it again. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private fun refreshLiked() {
        _likedKeys.value = (sfw.likedKeys() + nsfw.likedKeys()).toSet()
    }

    private fun model(isNsfw: Boolean) = if (isNsfw) nsfw else sfw

    private fun tagsOf(tags: List<String>): Set<String> =
        tags.mapTo(LinkedHashSet(), ::normalizeTag).apply { remove("") }

    /** What stands out in the user's likes and dislikes, by normalized tag. */
    suspend fun tastes(context: Context, isNsfw: Boolean): Map<String, TasteModel.Taste> =
        use(context, save = false) { model(isNsfw).tastes() }

    suspend fun sent(context: Context, posts: List<BrainrotWallpaper>) {
        if (posts.isEmpty() || !learning(context)) return
        use(context) {
            posts.groupBy { it.isNsfw }.forEach { (isNsfw, some) -> model(isNsfw).sent(some.map { tagsOf(it.tags) }) }
        }
    }

    suspend fun react(context: Context, wp: BrainrotWallpaper, like: Boolean) {
        if (learning(context)) use(context) {
            model(wp.isNsfw).react("${wp.source}:${wp.id}", tagsOf(wp.tags), like)
            if (like) refreshLiked()
        }
    }

    /** Takes back what [react] counted. Works with learning off too. */
    suspend fun takeBack(context: Context, wp: BrainrotWallpaper, like: Boolean) = use(context) {
        model(wp.isNsfw).takeBack("${wp.source}:${wp.id}", tagsOf(wp.tags), like)
        if (like) refreshLiked()
    }

    suspend fun tell(context: Context, tags: List<String>, like: Boolean, isNsfw: Boolean) {
        if (learning(context)) use(context) { model(isNsfw).tell(tagsOf(tags), like) }
    }

    /** A yes or no on the Swipe screen. Returns the tags it changed its mind about most, with their new pull. */
    suspend fun swipe(context: Context, wp: BrainrotWallpaper, like: Boolean): List<Pair<String, Float>> =
        if (!learning(context)) emptyList() else use(context) {
            model(wp.isNsfw).swipe("${wp.source}:${wp.id}", tagsOf(wp.tags), like).also { if (like) refreshLiked() }
        }

    suspend fun unswipe(context: Context, wp: BrainrotWallpaper) = use(context) {
        model(wp.isNsfw).unswipe("${wp.source}:${wp.id}")
        refreshLiked()
    }

    /** "source:id" of pictures already swiped, liked or disliked. */
    suspend fun judged(context: Context): Set<String> = use(context, save = false) { sfw.judgedKeys() + nsfw.judgedKeys() }

    suspend fun swipeCount(context: Context): Int = use(context, save = false) { sfw.swipeCount + nsfw.swipeCount }

    /** Which of [pool] the Swipe screen shows next; null when it's empty. Chosen here, from what the sites already sent. */
    suspend fun nextSwipe(context: Context, pool: List<BrainrotWallpaper>, recent: List<BrainrotWallpaper>): BrainrotWallpaper? {
        if (pool.isEmpty()) return null
        return use(context, save = false) {
            // SFW and NSFW are learned apart, so each picture is judged among its own kind.
            val kind = pool.random().isNsfw
            val some = pool.filter { it.isNsfw == kind }
            some.getOrNull(model(kind).nextSwipe(some.map { tagsOf(it.tags) }, recent.map { tagsOf(it.tags) }))
        }
    }

    /** What's been learned, for the Taste screen. */
    suspend fun learned(context: Context, isNsfw: Boolean): List<TasteModel.Learned> =
        use(context, save = false) { model(isNsfw).learned() }

    /** Turns a tag up or down by hand. Works with learning off too. */
    suspend fun tune(context: Context, tag: String, by: Float, isNsfw: Boolean) = use(context) { model(isNsfw).tune(tag, by) }

    suspend fun forget(context: Context, tag: String, isNsfw: Boolean) = use(context) { model(isNsfw).forget(tag) }

    /** The "Learn what I like" switch: off, nothing new is counted. */
    suspend fun learning(context: Context): Boolean = LearnedTaste(context).forYouEnabled.first()

    suspend fun reset(context: Context) = use(context) {
        sfw.clear()
        nsfw.clear()
        refreshLiked()
    }

    private suspend fun <T> use(context: Context, save: Boolean = true, block: () -> T): T = withContext(Dispatchers.Default) {
        lock.withLock {
            val fresh = !loaded && load(context)
            val result = block()
            if (save || fresh) write(context)
            if (save) _changes.value++
            result
        }
    }

    /** True when there was nothing saved yet and the Library was counted as the first likes. */
    private suspend fun load(context: Context): Boolean {
        val file = File(context.noBackupFilesDir, FILE)
        val saved = withContext(Dispatchers.IO) {
            runCatching { if (file.isFile) JSONObject(file.readText()) else null }
                .onFailure { AppErrorLog.log("TasteStore", "Couldn't read taste", it) }.getOrNull()
        }
        if (saved != null) {
            saved.optJSONObject("sfw")?.let { sfw = TasteModel.fromJson(it) }
            saved.optJSONObject("nsfw")?.let { nsfw = TasteModel.fromJson(it) }
        } else {
            LocalListsPreferences(context).allWallpapers.first().sortedBy { it.addedAt }.forEach {
                model(it.isNsfw).react("${it.source}:${it.sourceId}", tagsOf(it.tags), like = true)
            }
        }
        loaded = true
        refreshLiked()
        return saved == null
    }

    private suspend fun write(context: Context) = withContext(Dispatchers.IO) {
        try {
            val file = File(context.noBackupFilesDir, FILE)
            val tmp = File(context.noBackupFilesDir, "$FILE.tmp")
            tmp.writeText(JSONObject().put("sfw", sfw.toJson()).put("nsfw", nsfw.toJson()).toString())
            if (!tmp.renameTo(file)) AppErrorLog.log("TasteStore", "Couldn't save taste")
        } catch (e: java.io.IOException) {
            AppErrorLog.log("TasteStore", "Couldn't save taste", e)
        }
    }
}
