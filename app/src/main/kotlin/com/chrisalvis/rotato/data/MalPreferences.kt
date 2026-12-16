package com.chrisalvis.rotato.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

/**
 * One show from the user's MAL list. [title] is MAL's main (usually romaji) title; [englishTitle],
 * [synonyms], [picture], [status] and [year] arrived later and are blank/empty on lists saved
 * before then until the next refresh.
 */
data class MalAnimeEntry(
    val title: String,
    val score: Int,
    val englishTitle: String = "",
    val synonyms: List<String> = emptyList(),
    val picture: String = "",
    val status: String = "",
    val year: Int = 0,
    val mediaType: String = "",
    /** MAL's Japanese title (kanji/kana, e.g. "進撃の巨人"); blank on lists saved before it was kept. */
    val japaneseTitle: String = "",
    /** When a new episode airs, in Japan time ("saturday", "01:30"); blank when MAL has none. Not saved. */
    val broadcastDay: String = "",
    val broadcastTime: String = "",
    /** MAL's airing status ("currently_airing", "finished_airing", ...). Not saved. */
    val airingStatus: String = "",
) {
    /** The name people know it by: English when MAL has one. */
    val displayTitle: String get() = englishTitle.ifBlank { title }
    /** MAL's title, shown under [displayTitle] when they differ. */
    val originalTitle: String? get() = title.takeIf { englishTitle.isNotBlank() && !it.equals(englishTitle, ignoreCase = true) }
    val hasDetails: Boolean get() = picture.isNotBlank() || englishTitle.isNotBlank() || status.isNotBlank()
}

/** Human label for a MAL list status. */
fun malStatusLabel(status: String): String = when (status) {
    "watching" -> "Watching"
    "completed" -> "Completed"
    "on_hold" -> "On hold"
    "dropped" -> "Dropped"
    "plan_to_watch" -> "Plan to watch"
    else -> status.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

class MalPreferences(private val context: Context) {

    companion object {
        val MAL_ACCESS_TOKEN = stringPreferencesKey("mal_access_token")
        val MAL_REFRESH_TOKEN = stringPreferencesKey("mal_refresh_token")
        val MAL_USERNAME = stringPreferencesKey("mal_username")
        /** JSON array of {title, score} objects */
        val MAL_ANIME_ENTRIES_JSON = stringPreferencesKey("mal_anime_entries_json")
        /** Legacy key — plain title array written by earlier builds; read-only for migration. */
        private val MAL_ANIME_LIST_JSON_LEGACY = stringPreferencesKey("mal_anime_list_json")
        val MAL_CODE_VERIFIER = stringPreferencesKey("mal_code_verifier")
        /** JSON object: MAL title → the series tag image sites use for it ("" = none found). */
        private val MAL_SERIES_TAGS_JSON = stringPreferencesKey("mal_series_tags_json")
        /** JSON array of status strings, e.g. ["completed","watching"] */
        val MAL_FILTER_STATUSES = stringPreferencesKey("mal_filter_statuses")
        val MAL_FILTER_MIN_SCORE = intPreferencesKey("mal_filter_min_score")

        val DEFAULT_STATUSES = setOf("completed", "watching")
    }

    val accessToken: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[MAL_ACCESS_TOKEN] ?: "" }

    val refreshToken: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[MAL_REFRESH_TOKEN] ?: "" }

    val username: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[MAL_USERNAME] ?: "" }

    val filterStatuses: Flow<Set<String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val json = prefs[MAL_FILTER_STATUSES] ?: return@map DEFAULT_STATUSES
            runCatching {
                val arr = JSONArray(json)
                List(arr.length()) { arr.getString(it) }.toSet()
            }.getOrDefault(DEFAULT_STATUSES)
        }

    val filterMinScore: Flow<Int> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[MAL_FILTER_MIN_SCORE] ?: 0 }

    val animeEntries: Flow<List<MalAnimeEntry>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            // Prefer new format; fall back to legacy plain-title list (score=0) for migration.
            val newJson = prefs[MAL_ANIME_ENTRIES_JSON]
            val rawJson = if (!newJson.isNullOrBlank() && newJson != "[]") {
                newJson
            } else {
                val legacy = prefs[MAL_ANIME_LIST_JSON_LEGACY]
                if (!legacy.isNullOrBlank() && legacy != "[]") {
                    val arr = JSONArray(legacy)
                    val out = JSONArray()
                    for (i in 0 until arr.length()) {
                        out.put(JSONObject().put("title", arr.getString(i)).put("score", 0))
                    }
                    out.toString()
                } else "[]"
            }
            runCatching {
                val arr = JSONArray(rawJson)
                List(arr.length()) {
                    val obj = arr.getJSONObject(it)
                    MalAnimeEntry(
                        title = obj.getString("title"),
                        score = obj.optInt("score"),
                        englishTitle = obj.optString("en"),
                        synonyms = obj.optJSONArray("syn")?.let { a -> List(a.length()) { i -> a.optString(i) }.filter { it.isNotBlank() } }.orEmpty(),
                        picture = obj.optString("pic"),
                        status = obj.optString("status"),
                        year = obj.optInt("year"),
                        mediaType = obj.optString("type"),
                        japaneseTitle = obj.optString("ja"),
                    )
                }
            }.getOrDefault(emptyList())
        }

    /** Shows that pass the current min-score preference — what Discover's MAL feed draws from. */
    val filteredEntries: Flow<List<MalAnimeEntry>> = combine(animeEntries, filterMinScore) { entries, minScore ->
        entries.filter { it.score >= minScore || minScore == 0 }
    }

    /** Titles pre-filtered by the current min-score preference — used by BrainrotViewModel. */
    val animeList: Flow<List<String>> = filteredEntries.map { list -> list.map { it.title } }

    /**
     * Series tags already worked out for MAL shows, by MAL title. A show's English, romaji and
     * Japanese names are looked up once (see [AnimeTagResolver.resolveSeriesTag]); "" means
     * nothing was found and the cleaned title is searched instead.
     */
    val seriesTags: Flow<Map<String, String>> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            runCatching {
                val obj = JSONObject(prefs[MAL_SERIES_TAGS_JSON] ?: "{}")
                buildMap { obj.keys().forEach { k -> put(k, obj.optString(k)) } }
            }.getOrDefault(emptyMap())
        }

    suspend fun putSeriesTags(found: Map<String, String>) {
        if (found.isEmpty()) return
        context.dataStore.edit { prefs ->
            val obj = runCatching { JSONObject(prefs[MAL_SERIES_TAGS_JSON] ?: "{}") }.getOrDefault(JSONObject())
            found.forEach { (title, tag) -> obj.put(title, tag) }
            prefs[MAL_SERIES_TAGS_JSON] = obj.toString()
        }
    }

    val isLoggedIn: Flow<Boolean> = accessToken.map { it.isNotBlank() }

    val codeVerifier: Flow<String> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { it[MAL_CODE_VERIFIER] ?: "" }

    suspend fun setTokens(accessToken: String, refreshToken: String) {
        context.dataStore.edit { prefs ->
            prefs[MAL_ACCESS_TOKEN] = accessToken
            prefs[MAL_REFRESH_TOKEN] = refreshToken
        }
    }

    suspend fun setUsername(username: String) {
        context.dataStore.edit { it[MAL_USERNAME] = username }
    }

    /** Atomically persist all auth state and clear the PKCE verifier in one DataStore transaction. */
    suspend fun setAuthAndClearVerifier(accessToken: String, refreshToken: String, username: String) {
        context.dataStore.edit { prefs ->
            prefs[MAL_ACCESS_TOKEN] = accessToken
            prefs[MAL_REFRESH_TOKEN] = refreshToken
            prefs[MAL_USERNAME] = username
            prefs.remove(MAL_CODE_VERIFIER)
        }
    }

    suspend fun setAnimeEntries(entries: List<MalAnimeEntry>) {
        val arr = JSONArray()
        entries.forEach { entry ->
            arr.put(
                JSONObject()
                    .put("title", entry.title)
                    .put("score", entry.score)
                    .put("en", entry.englishTitle)
                    .put("syn", JSONArray(entry.synonyms))
                    .put("pic", entry.picture)
                    .put("status", entry.status)
                    .put("year", entry.year)
                    .put("type", entry.mediaType)
                    .put("ja", entry.japaneseTitle)
            )
        }
        context.dataStore.edit { it[MAL_ANIME_ENTRIES_JSON] = arr.toString() }
    }

    suspend fun setFilterStatuses(statuses: Set<String>) {
        context.dataStore.edit { it[MAL_FILTER_STATUSES] = JSONArray(statuses.toList()).toString() }
    }

    suspend fun setFilterMinScore(score: Int) {
        context.dataStore.edit { it[MAL_FILTER_MIN_SCORE] = score }
    }

    suspend fun setCodeVerifier(verifier: String) {
        context.dataStore.edit { it[MAL_CODE_VERIFIER] = verifier }
    }

    suspend fun clearCodeVerifier() {
        context.dataStore.edit { it.remove(MAL_CODE_VERIFIER) }
    }

    suspend fun clearAuth() {
        context.dataStore.edit { prefs ->
            prefs.remove(MAL_ACCESS_TOKEN)
            prefs.remove(MAL_REFRESH_TOKEN)
            prefs.remove(MAL_USERNAME)
            prefs.remove(MAL_ANIME_ENTRIES_JSON)
            prefs.remove(MAL_SERIES_TAGS_JSON)
            prefs.remove(MAL_CODE_VERIFIER)
        }
    }
}
