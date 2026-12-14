package com.chrisalvis.rotato.data

import android.util.Log
import com.chrisalvis.rotato.data.plugins.normalizeBooruQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** A booru tag and how many posts carry it. */
data class TagMatch(val name: String, val postCount: Int) {
    /** "my_hero_academia" → "My Hero Academia". */
    val label: String get() = name.replace('_', ' ').split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
}

/**
 * Turns a MAL show into the tags image sites actually use. Booru sites tag a series once
 * (no "3rd Season", no subtitles), often under a name that differs from MAL's, so the English
 * title, MAL's title and its synonyms are cleaned up and looked up as series tags (aliases
 * included) on Danbooru, whose tag names the other boorus largely share.
 */
object AnimeTagResolver {
    private const val TAG = "AnimeTagResolver"
    private const val CATEGORY_COPYRIGHT = 3
    private const val CATEGORY_CHARACTER = 4

    private val http: OkHttpClient = SharedHttp.withTimeouts(10, 15)

    private val SEASON_SUFFIX = Regex(
        "(?i)(?:\\s+|\\s*[:\\-–]\\s*)(the\\s+)?(\\d+(st|nd|rd|th)\\s+season|season\\s*\\d+|s\\d+|part\\s*\\d+|cour\\s*\\d+|" +
            "final\\s+season|the\\s+final|the\\s+movie|movie|film|ova|specials?|recap|ii+|iv|\\d+)\\s*$"
    )

    /** Japanese season markers at the end: "第2期", "第3シーズン", "2期", "ファイナルシーズン", "完結編". */
    private val JA_SEASON_SUFFIX = Regex(
        "\\s*(第?[0-9０-９一二三四五六七八九十]+(期|シーズン|クール|章|部)|ファイナルシーズン|最終章|完結編|続編|特別編|OVA|総集編)\\s*$"
    )
    /** "劇場版" (the movie) leads the title rather than following it. */
    private val JA_MOVIE_PREFIX = Regex("^\\s*劇場版\\s*")

    /**
     * Title variants worth looking up as tags, most specific first, without season/part suffixes.
     * English and romaji names only: booru tag names are ASCII, so a Japanese-script title is
     * looked up through [japaneseNames] instead. Accents are dropped ("Pokémon" → "pokemon").
     */
    fun candidateQueries(entry: MalAnimeEntry): List<String> {
        val titles = (listOf(entry.englishTitle, entry.title) + entry.synonyms)
            .map(::stripAccents)
            .filter { it.isNotBlank() && isLatin(it) }
        val out = LinkedHashSet<String>()
        for (t in titles) {
            var base = t
            repeat(3) { base = base.replace(SEASON_SUFFIX, "") }
            val beforeColon = base.substringBefore(':').trim()
            listOf(base, beforeColon).forEach { v ->
                normalizeBooruQuery(v.replace(Regex("[\"'’!?.,]"), "")).takeIf { it.length >= 2 }?.let(out::add)
            }
        }
        // The titles as they are, in case a suffix was really part of the name ("Mob Psycho 100").
        titles.forEach { t -> normalizeBooruQuery(t).takeIf { it.length >= 2 }?.let(out::add) }
        return out.toList()
    }

    /**
     * The romaji title cleaned the same way, for searching when no tag was found: MAL's own title
     * is romaji, which is how boorus name most series, and season suffixes never match a tag.
     */
    fun fallbackQuery(entry: MalAnimeEntry): String =
        candidateQueries(entry.copy(englishTitle = "", synonyms = emptyList())).firstOrNull()
            ?: candidateQueries(entry).firstOrNull()
            ?: normalizeBooruQuery(entry.title)

    /** Japanese-script names of [entry] (MAL's Japanese title and synonyms), with and without season suffixes. */
    fun japaneseNames(entry: MalAnimeEntry): List<String> {
        val names = (listOf(entry.japaneseTitle) + entry.synonyms + listOf(entry.title))
            .map { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFKC).trim() }
            .filter { it.isNotBlank() && hasJapanese(it) }
        val out = LinkedHashSet<String>()
        for (n in names) {
            out += n
            var base = n.replace(JA_MOVIE_PREFIX, "")
            repeat(2) { base = base.replace(JA_SEASON_SUFFIX, "").trim() }
            if (base.isNotBlank()) out += base
            // "【推しの子】" and "かぐや様は告らせたい～天才たちの恋愛頭脳戦～" are tagged without the brackets/subtitle.
            base.replace(Regex("[【】「」『』]"), "").trim().takeIf { it.isNotBlank() }?.let(out::add)
            base.split('～', '~', '〜', ' ', '　').first().trim().takeIf { it.length >= 2 }?.let(out::add)
        }
        return out.toList()
    }

    private fun stripAccents(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    private fun isLatin(s: String): Boolean = s.none { it.code > 0x24F } && s.any { it.isLetterOrDigit() }

    private fun hasJapanese(s: String): Boolean = s.any {
        it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' || it in '\uFF66'..'\uFF9F'
    }

    /**
     * Series tags that match [entry], best first (most posts). Empty when nothing was found or
     * the lookup failed; callers then fall back to the cleaned title.
     */
    suspend fun seriesTags(entry: MalAnimeEntry): List<TagMatch> = findSeriesTags(entry).first

    /**
     * The one series tag sites use for [entry]: its English and romaji names are tried as tags
     * and tag aliases ("attack_on_titan" is an alias of "shingeki_no_kyojin"), then its Japanese
     * name against the "other names" Danbooru's wiki lists for each tag ("進撃の巨人"). "" when
     * none matched; null when a lookup failed, so the show is tried again later.
     */
    suspend fun resolveSeriesTag(entry: MalAnimeEntry): String? {
        val (found, failed) = findSeriesTags(entry)
        return found.firstOrNull()?.name ?: if (failed) null else ""
    }

    private suspend fun findSeriesTags(entry: MalAnimeEntry): Pair<List<TagMatch>, Boolean> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, TagMatch>()
        var failed = false
        for (q in candidateQueries(entry).take(6)) {
            // Exact name or alias first, then a prefix match ("one_piece" → "one_piece_(anime)").
            for (pattern in listOf(q, "$q*")) {
                val hits = lookup(pattern, CATEGORY_COPYRIGHT)
                if (hits == null) failed = true
                hits?.forEach { m -> found.putIfAbsent(m.name, m) }
            }
            if (found.values.any { it.postCount >= 200 }) break
        }
        // Nothing (or only a stray prefix match) under the English/romaji names: try the Japanese name.
        if (found.values.none { it.postCount >= 200 }) {
            for (name in japaneseNames(entry).take(4)) {
                val hits = byJapaneseName(name)
                if (hits == null) failed = true
                hits?.forEach { m -> found.putIfAbsent(m.name, m) }
                if (!hits.isNullOrEmpty()) break
            }
        }
        val best = found.values.filter { it.postCount > 0 }.sortedByDescending { it.postCount }.take(5)
        best to (failed && best.isEmpty())
    }

    /** Copyright tags whose Danbooru wiki lists [name] among its other (Japanese) names. */
    private fun byJapaneseName(name: String): List<TagMatch>? {
        val url = "https://danbooru.donmai.us/wiki_pages.json?search[other_names_match]=${enc(name)}" +
            "&search[is_deleted]=false&limit=5&only=title"
        val body = get(url) ?: return null
        val titles = runCatching {
            val arr = JSONArray(body)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optString("title")?.takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
        // The wiki title is the tag; keep only series (copyright) tags, with their post counts.
        return titles.flatMap { lookup(it, CATEGORY_COPYRIGHT).orEmpty() }
    }

    /**
     * Search queries for MAL shows, by MAL title: each show's series tag where one is known,
     * otherwise its cleaned romaji title. Shows not looked up yet are resolved first, waiting at
     * most [waitMs] (the rest keep resolving in the background and are used next time).
     */
    suspend fun queriesFor(prefs: MalPreferences, entries: List<MalAnimeEntry>, waitMs: Long = 4_000): Map<String, String> {
        val known = prefs.seriesTags.first()
        val todo = synchronized(inFlight) {
            entries.filter { it.title !in known && it.title !in inFlight }.distinctBy { it.title }
                .also { list -> list.forEach { inFlight += it.title } }
        }
        if (todo.isNotEmpty()) {
            val job = backgroundScope.async {
                val found = HashMap<String, String>()
                try {
                    // A few at a time: Danbooru limits how fast anonymous clients may ask.
                    todo.chunked(3).forEach { batch ->
                        batch.map { e -> async { e.title to resolveSeriesTag(e) } }.awaitAll()
                            .forEach { (title, tag) ->
                                // "Nothing found" is only final once the Japanese title was tried too;
                                // lists saved before it was kept get it on the next MAL refresh.
                                val tried = batch.first { it.title == title }.japaneseTitle.isNotBlank()
                                if (tag != null && (tag.isNotBlank() || tried)) found[title] = tag
                            }
                    }
                } finally {
                    // Whatever was found is kept, even if the rest failed or was cut short.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { prefs.putSeriesTags(found) }
                    synchronized(inFlight) { todo.forEach { inFlight -= it.title } }
                }
                found
            }
            withTimeoutOrNull(waitMs) { job.await() }
        }
        val tags = prefs.seriesTags.first()
        return entries.associate { e -> e.title to (tags[e.title]?.takeIf { it.isNotBlank() } ?: fallbackQuery(e)) }
    }

    /**
     * Search for a MAL collection. Collections made before series tags were looked up (or when
     * the lookup failed) saved MAL's raw title as their query, season suffix and all; those now
     * search the show's series tag. A tag the user picked, and picked characters, are kept.
     */
    suspend fun managedQuery(prefs: MalPreferences, config: MalCollectionConfig): String {
        val saved = config.booruQuery
        val rawTitle = normalizeBooruQuery(config.animeTitle)
        if (config.characterTags.isNotEmpty() || (config.animeQuery.isNotBlank() && normalizeBooruQuery(config.animeQuery) != rawTitle)) return saved
        val entry = prefs.animeEntries.first().firstOrNull { it.title == config.animeTitle }
            ?: MalAnimeEntry(config.animeTitle, 0)
        return queriesFor(prefs, listOf(entry), waitMs = 8_000)[entry.title]?.ifBlank { null } ?: saved
    }

    /** Titles being looked up right now, so overlapping feed loads don't ask twice. */
    private val inFlight = HashSet<String>()

    private val backgroundScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** The most-drawn characters of a series tag. */
    suspend fun characters(seriesTag: String, limit: Int = 16): List<TagMatch> = withContext(Dispatchers.IO) {
        val url = "https://danbooru.donmai.us/related_tag.json?query=${enc(seriesTag)}&category=$CATEGORY_CHARACTER&limit=$limit"
        val body = get(url) ?: return@withContext emptyList()
        runCatching {
            val json = JSONObject(body)
            val related = json.optJSONArray("related_tags")
            if (related != null) {
                (0 until related.length()).mapNotNull { i ->
                    val tag = related.optJSONObject(i)?.optJSONObject("tag") ?: return@mapNotNull null
                    if (tag.optInt("category", CATEGORY_CHARACTER) != CATEGORY_CHARACTER) return@mapNotNull null
                    TagMatch(tag.optString("name"), tag.optInt("post_count"))
                }
            } else {
                // Older response shape: "tags": [["name", count], ...]
                val tags = json.optJSONArray("tags") ?: JSONArray()
                (0 until tags.length()).mapNotNull { i ->
                    val pair = tags.optJSONArray(i) ?: return@mapNotNull null
                    TagMatch(pair.optString(0), pair.optInt(1))
                }
            }
        }.getOrDefault(emptyList())
            .filter { it.name.isNotBlank() }
            .distinctBy { it.name }
            .take(limit)
    }

    /**
     * Tag autocomplete for a typed name (any category), used for "add a character". Danbooru
     * names characters family name first in romaji with long vowels spelled out
     * ("kamado_tanjirou"), so English-order or short-vowel typing ("Tanjiro Kamado") and Japanese
     * script ("竈門炭治郎") are matched too.
     */
    suspend fun search(text: String, category: Int? = CATEGORY_CHARACTER): List<TagMatch> = withContext(Dispatchers.IO) {
        val typed = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).trim()
        if (hasJapanese(typed)) {
            if (typed.length < 2) return@withContext emptyList()
            val url = "https://danbooru.donmai.us/wiki_pages.json?search[other_names_match]=${enc(typed)}*" +
                "&search[is_deleted]=false&limit=8&only=title"
            val titles = get(url)?.let { body ->
                runCatching {
                    val arr = JSONArray(body)
                    (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optString("title")?.takeIf { it.isNotBlank() } }
                }.getOrNull()
            }.orEmpty()
            return@withContext titles.flatMap { lookup(it, category, limit = 1).orEmpty() }
                .distinctBy { it.name }.sortedByDescending { it.postCount }
        }
        val q = normalizeBooruQuery(stripAccents(typed))
        if (q.length < 2) return@withContext emptyList()
        val direct = lookup("$q*", category, limit = 8).orEmpty()
        val words = q.split('_').filter { it.isNotBlank() }
        if (direct.isNotEmpty() || words.size != 2 || words.any { it.contains('*') }) return@withContext direct
        // Two names: swap the order and let each name run on ("tanjiro" → "tanjirou").
        val (first, last) = words
        (lookup("$last*_$first*", category, limit = 8).orEmpty() + lookup("$first*_$last*", category, limit = 8).orEmpty())
            .distinctBy { it.name }.sortedByDescending { it.postCount }.take(8)
    }

    /** Matching tags, or null when Danbooru couldn't be reached. */
    private fun lookup(pattern: String, category: Int?, limit: Int = 5): List<TagMatch>? {
        val cat = category?.let { "&search[category]=$it" }.orEmpty()
        val url = "https://danbooru.donmai.us/tags.json?search[name_or_alias_matches]=${enc(pattern)}$cat" +
            "&search[hide_empty]=true&search[order]=count&limit=$limit"
        val body = get(url) ?: return null
        return runCatching {
            val arr = JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                TagMatch(o.optString("name"), o.optInt("post_count")).takeIf { it.name.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    private fun get(url: String): String? = try {
        http.newCall(Request.Builder().url(url).header("User-Agent", "Rotato/1.0").build()).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.string() else null
        }
    } catch (e: Exception) {
        Log.w(TAG, "lookup failed: ${e.message}")
        null
    }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8.name())
}
