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
class ContentBlocklist(val tags: Set<String>, val urls: Set<String>) {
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
            BlockedImageGate.update(tags, urls)
            return ContentBlocklist(tags, urls)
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
    /** Image URL → why its post was blocked: tags, or [BY_URL] + the blocked image's URL. */
    private val seen = ConcurrentHashMap<String, Set<String>>()

    fun update(tags: Set<String>, urls: Set<String>) {
        activeTags = tags
        activeUrls = urls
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
        val reasons = seen[canonical(url)] ?: return false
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
