package com.chrisalvis.rotato.data.plugins

import com.chrisalvis.rotato.data.matches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

internal val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

internal val http = com.chrisalvis.rotato.data.SharedHttp.withTimeouts(15, 20).newBuilder()
    .addInterceptor { chain ->
        val trouble = FetchTrouble.current.get()
        try {
            chain.proceed(chain.request()).also { resp ->
                // "Not found" is an answer: the site is fine, it just has nothing for this search.
                if (resp.isSuccessful || resp.code == 404) trouble?.answered()
                else trouble?.failed("The site answered with error ${resp.code}")
            }
        } catch (e: java.io.IOException) {
            trouble?.failed(e.message ?: e.javaClass.simpleName)
            throw e
        }
    }
    .build()

/** The site couldn't be reached or refused every request, as opposed to having no matches. */
class SourceUnavailableException(message: String) : java.io.IOException(message)

/**
 * What happened to the requests of one page load. The engines turn every failure into "no
 * results", so without this being offline looked the same as a search nothing matches.
 */
internal class FetchTrouble {
    private val answers = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var problem: String? = null

    /** The latest request failed or was refused, so asking for more pages won't help. */
    @Volatile var lastFailed = false
        private set

    fun answered() { answers.incrementAndGet(); lastFailed = false }
    fun failed(message: String) { problem = message; lastFailed = true }

    /** Why there's no result, when no request got an answer. */
    val reason: String? get() = problem?.takeIf { answers.get() == 0 }

    companion object {
        /** Set for the duration of a load; follows it across threads as a coroutine context element. */
        val current = ThreadLocal<FetchTrouble?>()
    }
}

/** Runs [load], and throws [SourceUnavailableException] if it came back empty because no request was answered. */
internal suspend fun <T> reportingTrouble(isEmpty: (T) -> Boolean, load: suspend () -> T): T {
    val trouble = FetchTrouble()
    val result = withContext(FetchTrouble.current.asContextElement(trouble)) { load() }
    if (isEmpty(result)) trouble.reason?.let { throw SourceUnavailableException(it) }
    return result
}

internal fun String.urlEncode() = URLEncoder.encode(this, "UTF-8")

/**
 * Loads with the blocked-tag excludes first, then once more without them if the site refused the
 * search or returned nothing. The tag limits the excludes are fitted to are best guesses; a site
 * that counts differently answers an over-limit search with an error, and the source went dry.
 * Posts from the retry are still filtered on the phone, so nothing blocked gets through.
 */
internal inline fun <T> withExcludeFallback(
    pluginId: String,
    filters: com.chrisalvis.rotato.data.BrainrotFilters,
    isEmpty: (T) -> Boolean,
    load: (com.chrisalvis.rotato.data.BrainrotFilters) -> T?,
): T? {
    val first = load(filters)
    if (filters.serverExcludeTags.isEmpty() || (first != null && !isEmpty(first))) return first
    val second = load(filters.copy(serverExcludeTags = emptyList())) ?: return first
    if (first == null && !isEmpty(second)) {
        com.chrisalvis.rotato.data.AppErrorLog.log(pluginId, "Search with Never-tag excludes was refused; retried without them")
    }
    return second
}

internal fun getJson(url: String, vararg headers: Pair<String, String>): JSONObject? = try {
    val req = Request.Builder().url(url)
        .header("User-Agent", BROWSER_UA)
        .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
        .build()
    http.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) null
        else JSONObject(resp.body?.string() ?: return@use null)
    }
} catch (e: Exception) { null }

internal fun getJsonArray(url: String, vararg headers: Pair<String, String>): JSONArray? = try {
    val req = Request.Builder().url(url)
        .header("User-Agent", BROWSER_UA)
        .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
        .build()
    http.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) null
        else JSONArray(resp.body?.string() ?: return@use null)
    }
} catch (e: Exception) { null }

/**
 * Normalises a free-text anime title into a single booru compound tag: lowercase, spaces become
 * underscores. Punctuation is kept because it is part of real tags:
 *   "Fate/Zero" → "fate/zero", "Steins;Gate" → "steins;gate", "shaula_(re:zero)" stays as is.
 * A leading "-" or "~" is dropped so a title can't turn into an exclude or OR operator.
 * Use this only for MAL-derived titles; for user search queries use [normalizeUserQuery].
 */
internal fun normalizeBooruQuery(q: String): String =
    q.trim()
        .lowercase()
        .filterNot { it.isISOControl() }
        .replace(Regex("\\s+"), "_")
        .replace(Regex("_+"), "_")
        .trim('_')
        .trimStart('-', '~')

/**
 * Normalises an explicit user search query for booru APIs. Tokens stay space-separated (ANDed
 * tags); each is lowercased with control characters removed and trailing underscores trimmed.
 * Everything else is kept: "-tag" excludes, "~tag" ORs, "*" wildcards, and punctuation in real
 * tags such as "fate/grand_order", "k-on!" or "jojo's_bizarre_adventure". URL encoding
 * happens later.
 */
internal fun normalizeUserQuery(q: String): String =
    q.trim()
        .split(Regex("\\s+"))
        .map { token -> token.lowercase().filterNot { it.isISOControl() }.trimEnd('_') }
        .filter { it.isNotBlank() && it != "-" && it != "~" }
        .joinToString(" ")

/**
 * Up to [budget] of [tags] as `-tag` excludes, for sites that cap how many tags one search may
 * hold. Tags the search itself names are skipped (excluding a searched tag would empty it), as
 * are metatags and wildcards.
 */
internal fun excludeTokens(tags: List<String>, queryTokens: List<String>, budget: Int): List<String> {
    if (budget <= 0 || tags.isEmpty()) return emptyList()
    val named = queryTokens.mapTo(HashSet()) { it.trimStart('-', '~') }
    return tags.asSequence()
        .map { it.trim().lowercase() }
        .filter { t -> t.isNotEmpty() && t[0] != '-' && t !in named && t.none { it.isWhitespace() || it == ':' || it == '*' || it == '~' } }
        .distinct()
        .take(budget)
        .map { "-$it" }
        .toList()
}

/** Status code and body, or null when the site couldn't be reached at all. */
internal fun getResponse(url: String, vararg headers: Pair<String, String>): Pair<Int, String>? = try {
    val req = Request.Builder().url(url)
        .header("User-Agent", BROWSER_UA)
        .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
        .build()
    http.newCall(req).execute().use { resp -> resp.code to resp.body?.string().orEmpty() }
} catch (e: Exception) { null }

internal fun getText(url: String, vararg headers: Pair<String, String>): String? = try {
    val req = Request.Builder().url(url)
        .header("User-Agent", BROWSER_UA)
        .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
        .build()
    http.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
} catch (e: Exception) { null }

/**
 * Tag name/count pairs from a booru tag listing, whichever shape the site answers in: a JSON
 * array, Gelbooru's `{"tag": [...]}`, or the XML Gelbooru 0.2 sites (Safebooru, Rule34) return.
 */
internal fun parseTagListing(body: String): List<Pair<String, Int>> {
    val text = body.trim()
    fun fromArray(arr: JSONArray) = (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val name = o.optString("name").ifBlank { return@mapNotNull null }
        name to (if (o.has("post_count")) o.optInt("post_count") else o.optInt("count"))
    }
    return runCatching {
        when {
            text.startsWith("[") -> fromArray(JSONArray(text))
            text.startsWith("{") -> JSONObject(text).optJSONArray("tag")?.let(::fromArray).orEmpty()
            else -> Regex("<tag\\s[^>]*>").findAll(text).mapNotNull { m ->
                val attrs = Regex("(\\w+)=\"([^\"]*)\"").findAll(m.value).associate { it.groupValues[1] to it.groupValues[2] }
                val name = attrs["name"]?.ifBlank { null } ?: return@mapNotNull null
                android.text.Html.fromHtml(name, android.text.Html.FROM_HTML_MODE_LEGACY).toString() to (attrs["count"]?.toIntOrNull() ?: 0)
            }.toList()
        }
    }.getOrDefault(emptyList())
}

internal fun pickRandom(arr: JSONArray, exclude: List<String> = emptyList()): JSONObject? {
    if (arr.length() == 0) return null
    val indices = (0 until arr.length()).shuffled()
    for (i in indices) {
        val obj = arr.optJSONObject(i) ?: continue
        if (exclude.isEmpty() || !exclude.contains(obj.optString("id"))) return obj
    }
    return null
}

internal fun pickFiltered(
    arr: JSONArray,
    filters: com.chrisalvis.rotato.data.BrainrotFilters,
    exclude: List<String> = emptyList(),
    entry: (JSONObject) -> Pair<String, Pair<Int, Int>>,
): JSONObject? {
    if (arr.length() == 0) return null
    val indices = (0 until arr.length()).shuffled()
    for (i in indices) {
        val obj = arr.optJSONObject(i) ?: continue
        val (id, dims) = entry(obj)
        if (exclude.contains(id)) continue
        val (w, h) = dims
        if (filters.matches(w, h, com.chrisalvis.rotato.data.MediaType.isVideoUrl(obj.optString("file_url")))) return obj
    }
    return null
}

/** Wraps a blocking fetch block in IO context — all plugin fetch() implementations use this. */
internal suspend fun <T> onIO(block: () -> T): T = withContext(Dispatchers.IO) { block() }
