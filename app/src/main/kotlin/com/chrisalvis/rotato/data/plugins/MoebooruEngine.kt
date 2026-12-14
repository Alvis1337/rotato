package com.chrisalvis.rotato.data.plugins

import com.chrisalvis.rotato.data.BrainrotFilters
import com.chrisalvis.rotato.data.BrainrotWallpaper
import com.chrisalvis.rotato.data.LocalSource
import com.chrisalvis.rotato.data.MediaType
import com.chrisalvis.rotato.data.matches

/** Engine for Moebooru-compatible APIs (`/post.json?tags=...order:random`). */
object MoebooruEngine : PluginEngine() {
    override val protocol = Protocol.MOEBOORU

    override suspend fun fetch(
        manifest: PluginManifest,
        source: LocalSource,
        query: String,
        exclude: List<String>,
        nsfw: Boolean,
        filters: BrainrotFilters,
    ): BrainrotWallpaper? = onIO {
        if (!canServe(manifest, nsfw, source)) return@onIO null
        val base = baseUrl(manifest, source)
        val arr = withExcludeFallback<org.json.JSONArray>(manifest.id, filters, { it.length() == 0 }) { f ->
            getJsonArray("$base/post.json?tags=${buildTagQuery(query, nsfw, f, manifest).urlEncode()}&limit=20")
        } ?: return@onIO null
        val post = run {
            for (i in (0 until arr.length()).shuffled()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (exclude.contains(obj.optInt("id", 0).toString())) continue
                val w = obj.optInt("width"); val h = obj.optInt("height")
                if (!filters.matches(w, h, MediaType.isVideoUrl(obj.optString("file_url")))) continue
                if (obj.optString("file_url").isNotBlank()) return@run obj
            }
            null
        } ?: return@onIO null
        buildWallpaper(post, base, manifest, nsfw)
    }

    override suspend fun fetchPage(
        manifest: PluginManifest,
        source: LocalSource,
        query: String,
        exclude: List<String>,
        nsfw: Boolean,
        filters: BrainrotFilters,
        limit: Int,
    ): List<BrainrotWallpaper> = onIO {
        if (!canServe(manifest, nsfw, source)) return@onIO emptyList()
        val base = baseUrl(manifest, source)
        val arr = withExcludeFallback<org.json.JSONArray>(manifest.id, filters, { it.length() == 0 }) { f ->
            getJsonArray("$base/post.json?tags=${buildTagQuery(query, nsfw, f, manifest).urlEncode()}&limit=${limit.coerceAtMost(100)}")
        } ?: return@onIO emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optInt("id", 0).toString()
            if (exclude.contains(id)) return@mapNotNull null
            val w = obj.optInt("width"); val h = obj.optInt("height")
            if (!filters.matches(w, h, MediaType.isVideoUrl(obj.optString("file_url")))) return@mapNotNull null
            buildWallpaper(obj, base, manifest, nsfw)
        }
    }

    override fun lookupTags(manifest: PluginManifest, source: LocalSource, token: String): List<Pair<String, Int>> {
        val base = baseUrl(manifest, source)
        return getText("$base/tag.json?name_pattern=${token.urlEncode()}&order=count&limit=20")
            ?.let(::parseTagListing).orEmpty()
            .filter { (name, _) -> name.startsWith(token) }
    }

    override fun lookupPost(manifest: PluginManifest, source: LocalSource, id: String): PostLookup {
        val base = baseUrl(manifest, source)
        val (code, body) = getResponse("$base/post.json?tags=${"id:$id".urlEncode()}&limit=1") ?: return PostLookup.Unknown
        if (code !in 200..299) return PostLookup.Unknown
        val arr = runCatching { org.json.JSONArray(body.trim()) }.getOrNull() ?: return PostLookup.Unknown
        if (arr.length() == 0) return PostLookup.Gone
        val post = arr.optJSONObject(0) ?: return PostLookup.Unknown
        val rating = post.optString("rating")
        return buildWallpaper(post, base, manifest, nsfw = rating == "q" || rating == "e")
            ?.let { PostLookup.Found(it) } ?: PostLookup.Unknown
    }

    /**
     * Moebooru refuses a search of more than 6 tags, rating and order included ("You can only
     * search up to 6 tags at once"), which leaves 4 for searched tags and excludes. A manifest's
     * maxTagCount, when set, replaces those 4.
     */
    private const val DEFAULT_TAG_ROOM = 4

    private fun buildTagQuery(query: String, nsfw: Boolean, filters: BrainrotFilters = BrainrotFilters(), manifest: PluginManifest? = null): String = buildString {
        val normalized = normalizeUserQuery(query)
        val tokens = if (normalized.isNotBlank()) normalized.split(' ').filter { it.isNotBlank() } else emptyList()
        if (tokens.isNotEmpty()) {
            if (filters.matchAny && tokens.size > 1) {
                append(tokens.joinToString(" ") { "~$it" })
            } else {
                append(tokens.joinToString(" "))
            }
            append(' ')
        }
        val room = manifest?.maxTagCount?.takeIf { it != Int.MAX_VALUE } ?: DEFAULT_TAG_ROOM
        excludeTokens(filters.serverExcludeTags, tokens, room - tokens.size).forEach { append(it).append(' ') }
        append(if (nsfw) "-rating:s" else "rating:s")
        append(" order:random")
    }.trim()

    private fun buildWallpaper(obj: org.json.JSONObject, base: String, manifest: PluginManifest, nsfw: Boolean): BrainrotWallpaper? {
        val id = obj.optInt("id", 0).toString()
        val fullUrl = obj.optString("file_url").ifBlank { return null }
        val isVideo = MediaType.isVideoUrl(fullUrl)
        val sampleUrl = if (isVideo) fullUrl else obj.optString("sample_url").ifBlank { fullUrl }
        return BrainrotWallpaper(
            id = id,
            source = manifest.id.lowercase(),
            thumbUrl = obj.optString("preview_url").ifBlank { sampleUrl },
            sampleUrl = sampleUrl,
            fullUrl = fullUrl,
            resolution = "${obj.optInt("width")}x${obj.optInt("height")}",
            pageUrl = "$base/post/show/$id",
            tags = obj.optString("tags").split(' ').filter { it.isNotBlank() },
            isVideo = isVideo,
            isNsfw = nsfw
        )
    }
}
