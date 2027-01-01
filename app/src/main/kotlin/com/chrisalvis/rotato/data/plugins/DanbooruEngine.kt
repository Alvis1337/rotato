package com.chrisalvis.rotato.data.plugins

import com.chrisalvis.rotato.data.BrainrotFilters
import com.chrisalvis.rotato.data.BrainrotWallpaper
import com.chrisalvis.rotato.data.LocalSource
import com.chrisalvis.rotato.data.MediaType
import com.chrisalvis.rotato.data.matches
import okhttp3.Request
import org.json.JSONArray

/** Engine for Danbooru-compatible APIs (Basic auth, `/posts.json?random=true`). */
object DanbooruEngine : PluginEngine() {
    override val protocol = Protocol.DANBOORU
    // Ugoira (zip of frames) has no standalone video container we can play — still unsupported.
    private val unsupportedExts = listOf(".zip")
    private val accountLevelCache = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private const val GOLD_LEVEL = 30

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
        val auth = authHeader(source)
        val isPremium = auth != null && accountLevel(source, auth, base) >= GOLD_LEVEL
        val tagQuery = buildTagQuery(query, nsfw, isPremium, exclude, filters)
        val url = "$base/posts.json?tags=${tagQuery.urlEncode()}&limit=20&random=true"
        val req = Request.Builder().url(url).header("User-Agent", BROWSER_UA)
            .apply { if (auth != null) addHeader("Authorization", auth) }.build()
        val arr = runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@onIO null
                JSONArray(resp.body?.string() ?: return@onIO null)
            }
        }.getOrNull() ?: return@onIO null

        val post = run {
            for (i in (0 until arr.length()).shuffled()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optInt("id", 0).toString()
                if (exclude.contains(id)) continue
                val w = obj.optInt("image_width"); val h = obj.optInt("image_height")
                if (!filters.matches(w, h, isVideoPost(obj))) continue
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
        val auth = authHeader(source)
        val isPremium = auth != null && accountLevel(source, auth, base) >= GOLD_LEVEL
        val tagQuery = buildTagQuery(query, nsfw, isPremium, exclude, filters)
        val url = "$base/posts.json?tags=${tagQuery.urlEncode()}&limit=$limit&random=true"
        val req = Request.Builder().url(url).header("User-Agent", BROWSER_UA)
            .apply { if (auth != null) addHeader("Authorization", auth) }.build()
        val arr = runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@onIO emptyList()
                JSONArray(resp.body?.string() ?: return@onIO emptyList())
            }
        }.getOrNull() ?: return@onIO emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optInt("id", 0).toString()
            if (exclude.contains(id)) return@mapNotNull null
            val w = obj.optInt("image_width"); val h = obj.optInt("image_height")
            if (!filters.matches(w, h, isVideoPost(obj))) return@mapNotNull null
            if (obj.optString("file_url").isBlank() && obj.optString("large_file_url").isBlank()) return@mapNotNull null
            buildWallpaper(obj, base, manifest, nsfw)
        }
    }

    private fun isVideoPost(obj: org.json.JSONObject): Boolean =
        obj.optString("file_ext") in setOf("mp4", "webm") || MediaType.isVideoUrl(obj.optString("file_url"))

    override fun lookupTags(manifest: PluginManifest, source: LocalSource, token: String): List<Pair<String, Int>> {
        val base = baseUrl(manifest, source)
        // Aliases count: "jessie" finds Danbooru's musashi_(pokemon) through jessie_(pokemon).
        val url = "$base/tags.json?search[name_or_alias_matches]=${"$token*".urlEncode()}" +
            "&search[hide_empty]=true&search[order]=count&limit=10"
        val auth = authHeader(source)
        return if (auth != null) getText(url, "Authorization" to auth)?.let(::parseTagListing).orEmpty()
        else getText(url)?.let(::parseTagListing).orEmpty()
    }

    override fun lookupPost(manifest: PluginManifest, source: LocalSource, id: String): PostLookup {
        val base = baseUrl(manifest, source)
        val auth = authHeader(source)
        val url = "$base/posts/${id.urlEncode()}.json"
        val (code, body) = (if (auth != null) getResponse(url, "Authorization" to auth) else getResponse(url))
            ?: return PostLookup.Unknown
        if (code == 404) return PostLookup.Gone
        if (code !in 200..299) return PostLookup.Unknown
        val post = runCatching { org.json.JSONObject(body) }.getOrNull() ?: return PostLookup.Unknown
        val rating = post.optString("rating")
        // Restricted posts come back without a file link for this account; that isn't "gone".
        return buildWallpaper(post, base, manifest, nsfw = rating == "q" || rating == "e")
            ?.takeIf { it.fullUrl.isNotBlank() }?.let { PostLookup.Found(it) } ?: PostLookup.Unknown
    }

    private fun authHeader(source: LocalSource): String? =
        if (source.apiKey.isNotBlank() && source.apiUser.isNotBlank())
            "Basic ${android.util.Base64.encodeToString(
                "${source.apiUser}:${source.apiKey}".toByteArray(), android.util.Base64.NO_WRAP)}"
        else null

    private fun accountLevel(source: LocalSource, auth: String, base: String): Int {
        val cacheKey = "${source.apiUser}:${source.apiKey}@$base"
        accountLevelCache[cacheKey]?.let { return it }
        // Only a successful answer is cached: a timeout or 5xx used to pin a Gold account to
        // level 0 (one tag, no excludes) until the app restarted.
        val level = runCatching {
            val req = Request.Builder()
                .url("$base/profile.json")
                .header("User-Agent", BROWSER_UA)
                .addHeader("Authorization", auth)
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                org.json.JSONObject(resp.body?.string() ?: return@runCatching null).optInt("level", 0)
            }
        }.getOrNull() ?: return 0
        accountLevelCache[cacheKey] = level
        return level
    }

    private fun buildTagQuery(query: String, nsfw: Boolean, isPremium: Boolean, exclude: List<String>, filters: BrainrotFilters = BrainrotFilters()): String {
        val normalized = normalizeUserQuery(query)
        return buildString {
            // Positive tags first, so a free account's one tag is what was searched for, not an exclude.
            val tokens = if (normalized.isNotBlank()) normalized.split(' ').filter { it.isNotBlank() }.sortedBy { it.startsWith("-") } else emptyList()
            val maxTokens = if (isPremium) tokens.size else 1
            if (maxTokens > 0 && tokens.isNotEmpty()) {
                val effective = tokens.take(maxTokens)
                if (filters.matchAny && effective.size > 1) {
                    // Danbooru OR syntax: prefix each tag with ~
                    append(effective.joinToString(" ") { "~$it" })
                } else {
                    append(effective.joinToString(" "))
                }
                append(' ')
            }
            append(if (nsfw) "-rating:g" else "rating:g")
            if (isPremium && exclude.isNotEmpty()) {
                exclude.take(3).forEach { id -> append(" -id:$id") }
            }
        }.trim()
    }

    private fun buildWallpaper(post: org.json.JSONObject, base: String, manifest: PluginManifest, nsfw: Boolean): BrainrotWallpaper? {
        val largeUrl = post.optString("large_file_url")
        val fullUrl = post.optString("file_url").ifBlank { largeUrl }
        if (unsupportedExts.any { fullUrl.endsWith(it, ignoreCase = true) }) return null
        val isVideo = MediaType.isVideoUrl(fullUrl)
        val sampleUrl = if (isVideo) fullUrl else largeUrl.ifBlank { post.optString("file_url") }
        val id = post.optInt("id", 0).toString()
        return BrainrotWallpaper(
            id = id,
            source = manifest.id.lowercase(),
            thumbUrl = post.optString("preview_file_url").ifBlank { sampleUrl },
            sampleUrl = sampleUrl,
            fullUrl = fullUrl,
            resolution = "${post.optInt("image_width")}x${post.optInt("image_height")}",
            pageUrl = "$base/posts/$id",
            tags = (post.optString("tag_string_general") + " " +
                    post.optString("tag_string_character") + " " +
                    post.optString("tag_string_copyright") + " " +
                    // Artist and meta tags too, or a Never on one of them has nothing to match.
                    post.optString("tag_string_artist") + " " +
                    post.optString("tag_string_meta"))
                .split(' ').filter { it.isNotBlank() }
                .map { android.text.Html.fromHtml(it, android.text.Html.FROM_HTML_MODE_LEGACY).toString() },
            isVideo = isVideo,
            isNsfw = nsfw
        )
    }
}
