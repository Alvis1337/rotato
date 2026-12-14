package com.chrisalvis.rotato.data

import android.content.Context
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.ConcurrentHashMap

/**
 * One spelling for tag comparisons. Boorus write "hatsune_miku" while Zerochan and Wallhaven
 * write "Hatsune Miku"; without this a tag blocked from one source slipped through from another.
 */
fun normalizeTag(tag: String): String = tag.trim().lowercase().replace(' ', '_')

fun BrainrotWallpaper.hasAnyTag(normalizedTags: Set<String>): Boolean =
    normalizedTags.isNotEmpty() && tags.any { normalizeTag(it) in normalizedTags }

/** Tags and URLs that must never be added: the global blacklist, "Never" tiers and blocked images. */
class ContentBlocklist(
    val tags: Set<String>,
    val urls: Set<String>,
    /** Strict mode is on and something is blocked: sources without tags sit out. */
    val skipsUntaggedSources: Boolean = false,
) {
    /** False for a source whose posts can't be checked against Never tags while strict mode is on. */
    fun allowsSource(manifest: com.chrisalvis.rotato.data.plugins.PluginManifest): Boolean =
        !skipsUntaggedSources || com.chrisalvis.rotato.data.plugins.PluginExecutor.carriesTags(manifest)

    /**
     * True when [wp] must not be shown. A blocked post's image URLs are also handed to
     * [BlockedImageGate], so if one is ever passed to an image loader anyway the request is
     * refused on the phone instead of going out to the site.
     */
    fun blocks(wp: BrainrotWallpaper): Boolean {
        val matched = if (tags.isEmpty()) emptyList() else wp.tags.map(::normalizeTag).filter { it in tags }
        val byUrl = urls.isNotEmpty() && (wp.fullUrl in urls || wp.thumbUrl in urls)
        if (matched.isEmpty() && !byUrl) return false
        BlockedImageGate.record(wp, matched)
        return true
    }

    companion object {
        /**
         * The blocklist in force. "Never" in either tier always applies: a tag marked Never in the
         * NSFW tier can turn up on posts rated safe too, and with NSFW off those were let through.
         * [nsfw] is kept for callers; it no longer narrows the list.
         */
        @Suppress("UNUSED_PARAMETER")
        suspend fun load(context: Context, nsfw: Boolean): ContentBlocklist {
            val prefs = RotatoPreferences(context)
            val taste = TastePreferences(context)
            val tiers = taste.sfwTagTiers.first().entries + taste.nsfwTagTiers.first().entries
            val never = tiers.filter { it.value == TagTier.NEVER }.map { it.key }
            val tags = (prefs.globalBlacklist.first() + never).mapTo(HashSet(), ::normalizeTag)
            val urls = prefs.blockedUrls.first()
            // Saved images stay the user's call: the gate never refuses one, even with a Never tag.
            val saved = LocalListsPreferences(context).allWallpapers.first()
                .flatMapTo(HashSet()) { listOf(it.thumbUrl, it.sampleUrl, it.fullUrl) }
            BlockedImageGate.update(tags, urls, saved)
            val strict = prefs.strictNeverSources.first() && tags.isNotEmpty()
            return ContentBlocklist(tags, urls, strict)
        }
    }
}

/**
 * Last line of defence for "never load a blocked image": every post a [ContentBlocklist] turned
 * away has its image URLs remembered here (for this run of the app), and [interceptor], on the
 * image loader's and the download client's HTTP stacks, answers a request for one of them on the
 * phone without contacting the site. A URL is only refused while the tag that blocked it is still
 * blocked, so taking a tag off Never lets its images load again.
 */
object BlockedImageGate {
    /** Prefix for a reason that is a blocked image URL rather than a tag. */
    private const val BY_URL = "\u0000"

    @Volatile private var activeTags: Set<String> = emptySet()
    @Volatile private var activeUrls: Set<String> = emptySet()
    /** Images saved in the Library, which load whatever their tags. */
    @Volatile private var savedUrls: Set<String> = emptySet()
    /** Image URL → why its post was blocked: tags, or [BY_URL] + the blocked image's URL. */
    private val seen = ConcurrentHashMap<String, Set<String>>()

    fun update(tags: Set<String>, urls: Set<String>, saved: Set<String>) {
        activeTags = tags
        activeUrls = urls
        savedUrls = saved.mapTo(HashSet(), ::canonical)
    }

    fun record(wp: BrainrotWallpaper, matchedTags: List<String>) {
        val reasons = matchedTags.toSet() +
            listOf(wp.fullUrl, wp.thumbUrl).filter { it.isNotBlank() && it in activeUrls }.map { BY_URL + it }
        // Bounded: a long session of heavily blocked pages mustn't grow this without limit.
        if (seen.size > 20_000) seen.clear()
        listOf(wp.thumbUrl, wp.sampleUrl, wp.fullUrl).forEach { url ->
            if (url.isNotBlank()) seen.merge(canonical(url), reasons) { a, b -> a + b }
        }
    }

    /** OkHttp re-encodes URLs, so both sides are compared in its spelling. */
    private fun canonical(url: String): String = url.toHttpUrlOrNull()?.toString() ?: url

    fun refuses(url: String): Boolean {
        if (url in activeUrls) return true
        val key = canonical(url)
        if (key in savedUrls) return false
        val reasons = seen[key] ?: return false
        val tags = activeTags
        val urls = activeUrls
        return reasons.any { if (it.startsWith(BY_URL)) it.substring(BY_URL.length) in urls else it in tags }
    }

    val interceptor = Interceptor { chain ->
        val req = chain.request()
        if (refuses(req.url.toString())) {
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(403)
                .message("Blocked by a Never tag")
                .body(ByteArray(0).toResponseBody(null))
                .build()
        } else {
            chain.proceed(req)
        }
    }
}

/**
 * Heads-up after [tag] is set to Never: saved images carrying it stay in the Library and keep
 * rotating (that's the user's call), so say how many there are.
 */
suspend fun warnSavedWithNeverTag(context: Context, tag: String) {
    val key = normalizeTag(tag)
    if (key.isBlank()) return
    val count = LocalListsPreferences(context).allWallpapers.first()
        .distinctBy { it.fullUrl.ifBlank { "${it.source}:${it.sourceId}" } }
        .count { entry -> entry.tags.any { normalizeTag(it) == key } }
    if (count == 0) return
    val label = tag.trim().replace('_', ' ')
    val text = if (count == 1) "1 saved image in your Library is tagged \"$label\". It stays there and in rotation."
        else "$count saved images in your Library are tagged \"$label\". They stay there and in rotation."
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        android.widget.Toast.makeText(context.applicationContext, text, android.widget.Toast.LENGTH_LONG).show()
    }
}
