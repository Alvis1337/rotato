package com.chrisalvis.rotato.data.plugins

import com.chrisalvis.rotato.data.BrainrotFilters
import com.chrisalvis.rotato.data.BrainrotWallpaper
import com.chrisalvis.rotato.data.LocalSource
import com.chrisalvis.rotato.data.MediaType
import com.chrisalvis.rotato.data.matches
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Engine for Gelbooru-compatible booru APIs.
 *
 * Supports three API variants via [PluginManifest.extras]:
 *
 * `response` extra ("object" | "array"):
 * - "object" (default): response is `{"@attributes": {"count": N}, "post": [...]}` — Gelbooru
 * - "array": response is a bare JSON array — Rule34, Safebooru
 *
 * `count` extra ("json" | "xml" | "random"):
 * - "json" (default): read `@attributes.count` from a pid=0 prefetch, then pick random page
 * - "xml": separate XML endpoint returns count (Rule34)
 * - "random": pick a random pid in [0, extras["countMax"]?.toInt() ?: 200] — Safebooru
 *
 * `imageUrl` extra ("file_url" | "safebooru"):
 * - "file_url" (default): use `file_url` field directly
 * - "safebooru": construct `{base}/images/{directory}/{image}` — Safebooru
 *
 * `ratingTag` extra ("general" | "safe"):
 * - "general" (default): SFW→`rating:general`, NSFW→`rating:explicit`
 * - "safe": SFW→`rating:safe`, NSFW→`rating:explicit`
 *
 * `pageUrlTemplate` extra (optional): overrides post page URL, uses `{base}` and `{id}` placeholders.
 * If absent, defaults to `{base}/index.php?page=post&s=view&id={id}`.
 */
object GelbooruEngine : PluginEngine() {
    override val protocol = Protocol.GELBOORU

    override suspend fun fetch(
        manifest: PluginManifest,
        source: LocalSource,
        query: String,
        exclude: List<String>,
        nsfw: Boolean,
        filters: BrainrotFilters,
    ): BrainrotWallpaper? = onIO {
        if (!canServe(manifest, nsfw, source)) return@onIO null
        val limit = 20
        val base = baseUrl(manifest, source)
        val apiBase = "$base/index.php?page=dapi&s=post&q=index&json=1"
        val extras = manifest.extras
        val authSuffix = buildAuthSuffix(source)
        val arr = withExcludeFallback<org.json.JSONArray>(manifest.id, filters, { it.length() == 0 }) { f ->
            val tagQuery = buildTagQuery(query, nsfw, extras, f, manifest.maxTagCount)
            val url = "$apiBase&limit=$limit&tags=${tagQuery.urlEncode()}$authSuffix"
            loadPage(url, base, tagQuery, authSuffix, limit, extras)
        } ?: return@onIO null

        val post = pickFiltered(arr, filters, exclude) { obj ->
            postId(obj) to (obj.optInt("width") to obj.optInt("height"))
        } ?: return@onIO null
        buildWallpaper(post, base, manifest, extras, nsfw)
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
        val apiBase = "$base/index.php?page=dapi&s=post&q=index&json=1"
        val extras = manifest.extras
        val authSuffix = buildAuthSuffix(source)
        // Gelbooru-style sites return at most 100 per page; asking for 200 made the random page
        // maths skip the second half of the results.
        val pageSize = limit.coerceAtMost(100)
        val arr = withExcludeFallback<org.json.JSONArray>(manifest.id, filters, { it.length() == 0 }) { f ->
            val tagQuery = buildTagQuery(query, nsfw, extras, f, manifest.maxTagCount)
            val url = "$apiBase&limit=$pageSize&tags=${tagQuery.urlEncode()}$authSuffix"
            loadPage(url, base, tagQuery, authSuffix, pageSize, extras)
        } ?: return@onIO emptyList()

        (0 until arr.length()).mapNotNull { i ->
            val post = arr.optJSONObject(i) ?: return@mapNotNull null
            if (exclude.contains(postId(post))) return@mapNotNull null
            val w = post.optInt("width"); val h = post.optInt("height")
            val video = MediaType.isVideoUrl(post.optString("file_url").ifBlank { post.optString("image") })
            if (!filters.matches(w, h, video)) return@mapNotNull null
            buildWallpaper(post, base, manifest, extras, nsfw)
        }
    }

    /**
     * Most blocked tags sent as `-tag` excludes on sites with no tag limit of their own (Rule34,
     * Safebooru), so a long blocklist doesn't make every search slow. Sites with a limit
     * (Gelbooru's maxTagCount) get whatever room the searched tags leave.
     */
    private const val MAX_SERVER_EXCLUDES = 6

    private fun buildTagQuery(query: String, nsfw: Boolean, extras: Map<String, String>, filters: BrainrotFilters = BrainrotFilters(), maxTagCount: Int = Int.MAX_VALUE): String {
        val normalized = normalizeUserQuery(query)
        val tokens = if (normalized.isNotBlank()) normalized.split(' ').filter { it.isNotBlank() } else emptyList()
        val ratingTag = extras["ratingTag"] ?: "general"
        val safeTag = if (nsfw) "-rating:$ratingTag"
                      else "rating:$ratingTag"
        return buildString {
            if (tokens.isNotEmpty()) {
                if (filters.matchAny && tokens.size > 1) {
                    // Gelbooru uses OR with `( tag1 ~ tag2 )` syntax
                    append("( ${tokens.joinToString(" ~ ")} )")
                } else {
                    append(tokens.joinToString(" "))
                }
                append(' ')
            }
            val room = if (maxTagCount == Int.MAX_VALUE) MAX_SERVER_EXCLUDES
                       else (maxTagCount - tokens.size).coerceAtMost(MAX_SERVER_EXCLUDES)
            excludeTokens(filters.serverExcludeTags, tokens, room).forEach { append(it).append(' ') }
            append(safeTag)
        }.trim()
    }

    override fun lookupTags(manifest: PluginManifest, source: LocalSource, token: String): List<Pair<String, Int>> {
        val base = baseUrl(manifest, source)
        val url = "$base/index.php?page=dapi&s=tag&q=index&json=1&limit=10&orderby=count&order=DESC" +
            "&name_pattern=${"$token%".urlEncode()}${buildAuthSuffix(source)}"
        return getText(url)?.let(::parseTagListing).orEmpty()
    }

    override fun lookupPost(manifest: PluginManifest, source: LocalSource, id: String): PostLookup {
        val base = baseUrl(manifest, source)
        val extras = manifest.extras
        // No rating tag: the post is wanted whatever it's rated.
        val url = "$base/index.php?page=dapi&s=post&q=index&json=1&limit=1&tags=${"id:$id".urlEncode()}${buildAuthSuffix(source)}"
        val (code, body) = getResponse(url) ?: return PostLookup.Unknown
        if (code !in 200..299) return PostLookup.Unknown
        val text = body.trim()
        // Gelbooru answers {"@attributes":{"count":0}}; Rule34-style sites an empty body or [].
        val arr = when {
            text.isEmpty() || text == "[]" -> return PostLookup.Gone
            text.startsWith("[") -> runCatching { JSONArray(text) }.getOrNull()
            text.startsWith("{") -> runCatching { JSONObject(text) }.getOrNull()?.let { it.optJSONArray("post") ?: JSONArray() }
            else -> null
        } ?: return PostLookup.Unknown
        val post = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.firstOrNull { postId(it) == id }
            ?: return if (arr.length() == 0) PostLookup.Gone else PostLookup.Unknown
        val rating = post.optString("rating").lowercase()
        val wp = buildWallpaper(post, base, manifest, extras, nsfw = rating.isNotBlank() && !rating.startsWith("g") && !rating.startsWith("s"))
        return wp?.let { PostLookup.Found(it) } ?: PostLookup.Unknown
    }

    private fun buildAuthSuffix(source: LocalSource): String {
        // Also fixes credentials saved before pasting the site's "&api_key=…&user_id=…" was understood.
        val (key, user) = com.chrisalvis.rotato.data.normalizeCredentials(source.apiKey, source.apiUser)
        return if (key.isNotBlank() && user.isNotBlank()) "&api_key=${key.urlEncode()}&user_id=${user.urlEncode()}" else ""
    }

    /**
     * Loads a random page of results. The page-0 response used to read the post count is reused
     * when page 0 is picked instead of being fetched twice. When a site gives no count the page is
     * a guess; one past the end of the results works its way back towards page 0, so tag searches with few posts still return something.
     */
    private fun loadPage(
        url: String,
        host: String,
        tagQuery: String,
        authSuffix: String,
        limit: Int,
        extras: Map<String, String>,
    ): JSONArray? {
        val format = extras["response"] ?: "object"
        val strategy = extras["count"] ?: "json"
        var page0: JSONObject? = null
        val pid = if (strategy == "json") {
            page0 = getJson("$url&pid=0")
            val count = page0?.optJSONObject("@attributes")?.optInt("count", 0) ?: 0
            if (count > 0) (0..((count - 1) / limit).coerceIn(0, 100)).random() else guessPid(page0?.optJSONArray("post"), limit)
        } else {
            resolvePid(url, host, tagQuery, authSuffix, limit, extras)
        }
        val arr = if (pid == 0 && page0 != null && format == "object") page0.optJSONArray("post")
        else loadArray(url, pid, format)
        if (pid == 0 || (arr != null && arr.length() > 0) || FetchTrouble.current.get()?.lastFailed == true) return arr
        // Past the end: look nearer the front a few times before settling for page 0. Going straight
        // there gave a tag with few pages its newest posts on nearly every load.
        var upTo = pid / 2
        repeat(3) {
            if (upTo <= 0) return@repeat
            val p = (1..upTo).random()
            loadArray(url, p, format)?.takeIf { it.length() > 0 }?.let { return it }
            if (FetchTrouble.current.get()?.lastFailed == true) return null
            upTo = p / 2
        }
        return loadArray(url, 0, format)
    }

    /** Determines the pid to fetch based on the `count` strategy in extras. */
    private fun resolvePid(
        apiBaseWithTags: String,
        host: String,
        tagQuery: String,
        authSuffix: String,
        limit: Int,
        extras: Map<String, String>,
    ): Int = when (extras["count"] ?: "json") {
        // "random" sites were listed as having no count, but their XML answer carries one too; the
        // guess is only for when it doesn't come.
        "xml", "random" -> {
            val maxPage = extras["countMax"]?.toIntOrNull() ?: 100
            val countUrl = "$host/index.php?page=dapi&s=post&q=index&limit=1&tags=${tagQuery.urlEncode()}$authSuffix"
            val count = runCatching {
                val req = Request.Builder().url(countUrl).header("User-Agent", BROWSER_UA).build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    val body = resp.body?.string().orEmpty()
                    Regex("count=\"(\\d+)\"").find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()
                }
            }.getOrNull()
            // No count (a refused or changed count endpoint) used to mean page 0, the newest posts,
            // on every load: the same feed each time. Guess a page instead; past the end falls back.
            when {
                count == null -> (0..GUESS_PAGES).random()
                count <= 0 -> 0 // nothing matches
                else -> (0..((count - 1) / limit).coerceIn(0, maxPage)).random()
            }
        }
        else -> { // "json"
            val page0Json = getJson("$apiBaseWithTags&pid=0") ?: return 0
            val count = page0Json.optJSONObject("@attributes")?.optInt("count", 0) ?: 0
            if (count > 0) (0..((count - 1) / limit).coerceIn(0, 100)).random() else guessPid(page0Json.optJSONArray("post"), limit)
        }
    }

    /**
     * A page to try when the site gave no post count. Only a full first page hints at more pages;
     * a short one is everything there is. A guess past the end falls back to page 0 in [loadPage].
     */
    private fun guessPid(page0: JSONArray?, limit: Int): Int =
        if (page0 != null && page0.length() >= limit) (0..GUESS_PAGES).random() else 0

    private const val GUESS_PAGES = 20

    /** Fetches the post array at the given pid. Returns null on failure. */
    private fun loadArray(apiUrl: String, pid: Int, responseFormat: String): JSONArray? {
        val resp = if (pid == 0 && responseFormat == "object") {
            getJson("$apiUrl&pid=0")
        } else {
            when (responseFormat) {
                "object" -> getJson("$apiUrl&pid=$pid")
                else -> null  // will use array path below
            }
        }
        return when (responseFormat) {
            "object" -> resp?.optJSONArray("post")
            else -> getJsonArray("$apiUrl&pid=$pid")
        }
    }

    private fun postId(obj: JSONObject): String = obj.opt("id")?.toString().orEmpty()

    private fun buildWallpaper(
        post: JSONObject,
        base: String,
        manifest: PluginManifest,
        extras: Map<String, String>,
        nsfw: Boolean,
    ): BrainrotWallpaper? {
        val id = postId(post).ifBlank { return null }
        val fullUrl = resolveImageUrl(post, base, extras)?.ifBlank { return null } ?: return null
        val isVideo = MediaType.isVideoUrl(fullUrl)
        // preview_url is always a static frame/thumbnail, even for video posts — safe for grid/thumb use.
        val thumbUrl = post.optString("preview_url").ifBlank { fullUrl }
        // For video posts, always play the full-quality file rather than a (possibly static-frame) sample.
        val sampleUrl = if (isVideo) fullUrl else post.optString("sample_url").ifBlank { fullUrl }
        val pageUrlTemplate = extras["pageUrlTemplate"] ?: "{base}/index.php?page=post&s=view&id={id}"
        val pageUrl = pageUrlTemplate.replace("{base}", base).replace("{id}", id)
        return BrainrotWallpaper(
            id = id,
            source = manifest.id.lowercase(),
            thumbUrl = thumbUrl,
            sampleUrl = sampleUrl,
            fullUrl = fullUrl,
            resolution = "${post.optInt("width")}x${post.optInt("height")}",
            pageUrl = pageUrl,
            tags = post.optString("tags").split(' ').filter { it.isNotBlank() },
            isVideo = isVideo,
            isNsfw = nsfw
        )
    }

    private fun resolveImageUrl(post: JSONObject, base: String, extras: Map<String, String>): String? =
        when (extras["imageUrl"] ?: "file_url") {
            "safebooru" -> {
                val dir = post.optString("directory").ifBlank { return null }
                val img = post.optString("image").ifBlank { return null }
                "$base/images/$dir/$img"
            }
            else -> post.optString("file_url").ifBlank { null }
        }
}
