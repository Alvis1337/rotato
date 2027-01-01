package com.chrisalvis.rotato.data.plugins

import com.chrisalvis.rotato.data.BrainrotFilters
import com.chrisalvis.rotato.data.BrainrotWallpaper
import com.chrisalvis.rotato.data.LocalSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Routes fetch calls to the correct [PluginEngine] based on [PluginManifest.protocol].
 */
object PluginExecutor {

    private val engines: Map<Protocol, PluginEngine> = mapOf(
        Protocol.GELBOORU to GelbooruEngine,
        Protocol.DANBOORU to DanbooruEngine,
        Protocol.MOEBOORU to MoebooruEngine,
        Protocol.WALLHAVEN to WallhavenEngine,
        Protocol.REDDIT to RedditEngine,
        Protocol.ZEROCHAN to ZerochanEngine,
        Protocol.BING to BingEngine,
        Protocol.WIKIMEDIA to WikimediaEngine,
        Protocol.UNSPLASH to UnsplashEngine,
    )

    fun engineFor(manifest: PluginManifest): PluginEngine? = engines[manifest.protocol]

    /** Throws [SourceUnavailableException] when nothing came back because the site didn't answer. */
    suspend fun fetch(
        manifest: PluginManifest,
        source: LocalSource,
        query: String,
        exclude: List<String>,
        nsfw: Boolean,
        filters: BrainrotFilters,
    ): BrainrotWallpaper? {
        val engine = engineFor(manifest) ?: return null
        val q = manifest.translateQuery(query)
        // Every searched tag was one this site doesn't have: nothing to show, not everything.
        if (q.isBlank() && query.isNotBlank()) return null
        val f = translateExcludes(manifest, filters)
        reportingTrouble<BrainrotWallpaper?>({ it == null }) { engine.fetch(manifest, source, q, exclude, nsfw, f) }?.let { return it }
        val resolved = resolveQuery(engine, manifest, source, q) ?: return null
        return reportingTrouble<BrainrotWallpaper?>({ it == null }) { engine.fetch(manifest, source, resolved, exclude, nsfw, f) }
    }

    /** Throws [SourceUnavailableException] when nothing came back because the site didn't answer. */
    suspend fun fetchPage(
        manifest: PluginManifest,
        source: LocalSource,
        query: String,
        exclude: List<String>,
        nsfw: Boolean,
        filters: BrainrotFilters,
        limit: Int = 100,
    ): List<BrainrotWallpaper> {
        val engine = engineFor(manifest) ?: return emptyList()
        val q = manifest.translateQuery(query)
        if (q.isBlank() && query.isNotBlank()) return emptyList()
        val f = translateExcludes(manifest, filters)
        val page = reportingTrouble<List<BrainrotWallpaper>>({ it.isEmpty() }) { engine.fetchPage(manifest, source, q, exclude, nsfw, f, limit) }
        if (page.isNotEmpty()) return page
        val resolved = resolveQuery(engine, manifest, source, q) ?: return page
        return reportingTrouble<List<BrainrotWallpaper>>({ it.isEmpty() }) { engine.fetchPage(manifest, source, resolved, exclude, nsfw, f, limit) }
    }

    /** Blocked tags in this site's spelling; ones the site doesn't have are left to the phone. */
    private fun translateExcludes(manifest: PluginManifest, filters: BrainrotFilters): BrainrotFilters {
        if (filters.serverExcludeTags.isEmpty() || manifest.tagAliases.isEmpty()) return filters
        return filters.copy(serverExcludeTags = filters.serverExcludeTags.mapNotNull { tag ->
            val alias = manifest.tagAliases[tag.lowercase()] ?: return@mapNotNull tag
            alias.ifBlank { null }
        })
    }

    /** Site tag chosen for a searched word, per site; "" when the site had nothing better. */
    private val resolvedTags = ConcurrentHashMap<String, String>()

    /**
     * [query] with each plain word swapped for the tag the site actually uses ("jessie" →
     * "jessie_(pokemon)"), or null when nothing changes. Only runs after a search came back
     * empty, and each word is looked up once per site.
     */
    private suspend fun resolveQuery(engine: PluginEngine, manifest: PluginManifest, source: LocalSource, query: String): String? {
        if (query.isBlank()) return null
        val tokens = normalizeUserQuery(query).split(' ').filter { it.isNotBlank() }
        var changed = false
        val out = withContext(Dispatchers.IO) {
            tokens.map { token ->
                // Excludes, ORs, wildcards, metatags and already-qualified tags are left as typed.
                if (token.length < 2 || token[0] == '-' || token[0] == '~' || token.any { it == '*' || it == ':' || it == '(' }) {
                    return@map token
                }
                val key = "${manifest.id}|${source.baseUrl}|$token"
                val tag = resolvedTags[key] ?: run {
                    val trouble = FetchTrouble()
                    val found = withContext(FetchTrouble.current.asContextElement(trouble)) {
                        runCatching { engine.lookupTags(manifest, source, token) }.getOrDefault(emptyList())
                    }
                    // A lookup that never got an answer says nothing about the word; ask again next time.
                    (pickTag(token, found) ?: "").also { if (trouble.reason == null) resolvedTags[key] = it }
                }
                if (tag.isNotBlank() && tag != token) { changed = true; tag } else token
            }
        }
        return if (changed) out.joinToString(" ") else null
    }

    /**
     * The word itself or a qualified version of it ("jessie_(pokemon)") when the site has one,
     * the busiest; otherwise the site's busiest match (an alias target on Danbooru).
     */
    private fun pickTag(token: String, candidates: List<Pair<String, Int>>): String? {
        val used = candidates.filter { it.second > 0 }
        return (used.filter { (n, _) -> n == token || n.startsWith("${token}_(") }.maxByOrNull { it.second }
            ?: used.maxByOrNull { it.second })?.first
    }

    /**
     * Sources whose search results don't carry the post's tags (Wallhaven returns none, Reddit
     * only the subreddit, photo sites a caption), so a Never tag can't be checked on them.
     */
    private val UNTAGGED_PROTOCOLS = setOf(Protocol.WALLHAVEN, Protocol.REDDIT, Protocol.BING, Protocol.WIKIMEDIA, Protocol.UNSPLASH)

    fun carriesTags(manifest: PluginManifest): Boolean = manifest.protocol !in UNTAGGED_PROTOCOLS

    fun canServe(manifest: PluginManifest, nsfw: Boolean, source: LocalSource): Boolean =
        engineFor(manifest)?.canServe(manifest, nsfw, source) ?: false
}
