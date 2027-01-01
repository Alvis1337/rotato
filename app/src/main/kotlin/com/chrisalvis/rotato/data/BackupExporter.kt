package com.chrisalvis.rotato.data

import android.content.Context
import com.chrisalvis.rotato.data.plugins.PluginRepository
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/**
 * The full settings backup (sources and keys, preferences, collections, installed plugins) as
 * pretty-printed JSON. Shared by the manual Export button and the automatic backup worker.
 */
suspend fun buildBackupJson(context: Context): String {
    val sourcesPrefs = LocalSourcesPreferences(context)
    val preferences = RotatoPreferences(context)
    val malPrefs = MalPreferences(context)
    val localLists = LocalListsPreferences(context)
    val pluginRepository = PluginRepository(context)
    val sources = sourcesPrefs.sources.first()
    val prefs = preferences.settings.first()
    val nsfwMode = preferences.nsfwModeSetting.first()
    val nsfwHidden = preferences.nsfwHidden.first()
    val minRes = preferences.brainrotFilters.first().minResolution
    val aspectRatio = preferences.brainrotFilters.first().aspectRatio
    val chargingTriggerEnabled = preferences.chargingTriggerEnabled.first()
    val autoFavoriteEnabled = preferences.autoFavoriteEnabled.first()
    val autoFavoriteMinutes = preferences.autoFavoriteMinutes.first()
    val widgetCollectionId = preferences.widgetCollectionId.first()
    val malUsername = malPrefs.username.first()
    val malStatuses = malPrefs.filterStatuses.first()
    val malMinScore = malPrefs.filterMinScore.first()
    val collectionLists = localLists.lists.first()
    val collectionWallpapers = localLists.allWallpapers.first()
    val installedPlugins = pluginRepository.installedManifests.first()
    val taste = TastePreferences(context)
    val sfwTiers = taste.sfwTagTiers.first()
    val nsfwTiers = taste.nsfwTagTiers.first()
    val profiles = taste.interestProfiles.first()
    val blacklist = preferences.globalBlacklist.first()
    val blockedUrls = preferences.blockedUrls.first()

    val sourcesArr = JSONArray().also { arr ->
        sources.forEach { s ->
            arr.put(JSONObject().apply {
                put("pluginId", s.pluginId)
                put("instanceId", s.instanceId)
                put("baseUrl", s.baseUrl)
                put("enabled", s.enabled)
                put("apiKey", s.apiKey)
                put("apiUser", s.apiUser)
                put("tags", s.tags)
                put("wallhavenPurity", s.wallhavenPurity)
                s.nsfwEnabled?.let { put("nsfwEnabled", it) }
                if (s.extraConfig.isNotEmpty()) {
                    put("extraConfig", JSONObject().apply {
                        s.extraConfig.forEach { (k, v) -> put(k, v) }
                    })
                }
            })
        }
    }
    val listsArr = JSONArray().also { arr ->
        collectionLists.forEach { l ->
            arr.put(JSONObject().apply {
                put("id", l.id)
                put("name", l.name)
                put("createdAt", l.createdAt)
                put("useAsRotation", l.useAsRotation)
                put("isLocked", l.isLocked)
                put("rotationTarget", l.rotationTarget.name)
                put("coverUrl", l.coverUrl)
                put("blurExempt", l.blurExempt)
                l.rotationIntervalMinutes?.let { put("rotationIntervalMinutes", it) }
                l.smartRule?.takeIf { !it.isEmpty }?.let { rule ->
                    put("smartRule", JSONObject().apply {
                        put("requireAll", JSONArray(rule.requireAll))
                        put("requireAny", JSONArray(rule.requireAny))
                        put("excludeAny", JSONArray(rule.excludeAny))
                    })
                }
                l.malWatching?.let { put("malWatching", malWatchingJson(it)) }
                l.malConfig?.let { config ->
                    put("malConfig", JSONObject().apply {
                        put("animeTitle", config.animeTitle)
                        put("animeQuery", config.animeQuery)
                        put("characterTags", JSONArray(config.characterTags))
                        put("sourcePluginId", config.sourcePluginId ?: "")
                        put("sourceInstanceId", config.sourceInstanceId)
                        put("fillCount", config.fillCount)
                        put("matchAny", config.matchAny)
                        put("autoAddToLibrary", config.autoAddToLibrary)
                        config.nsfwOverride?.let { put("nsfwOverride", it) }
                        put("minResolution", config.minResolution.name)
                        put("aspectRatio", config.aspectRatio.name)
                        put("useMalFilter", config.useMalFilter)
                    })
                }
            })
        }
    }
    val wallpapersArr = JSONArray().also { arr ->
        collectionWallpapers.filter { it.source != "device" }.forEach { e ->
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("listId", e.listId)
                put("sourceId", e.sourceId)
                put("source", e.source)
                put("thumbUrl", e.thumbUrl)
                put("sampleUrl", e.sampleUrl)
                put("fullUrl", e.fullUrl)
                put("resolution", e.resolution)
                put("pageUrl", e.pageUrl)
                put("tags", JSONArray(e.tags))
                put("addedAt", e.addedAt)
                put("isVideo", e.isVideo)
                put("isNsfw", e.isNsfw)
                if (e.followTag.isNotBlank()) put("followTag", e.followTag)
            })
        }
    }
    return JSONObject().apply {
        put("version", 4)
        put("sources", sourcesArr)
        put("preferences", JSONObject().apply {
            put("intervalMinutes", prefs.intervalMinutes)
            put("shuffleMode", prefs.shuffleMode)
            put("wallpaperTarget", prefs.wallpaperTarget.name)
            put("nsfwMode", nsfwMode)
            put("nsfwHidden", nsfwHidden)
            put("minResolution", minRes.name)
            put("aspectRatio", aspectRatio.name)
            put("chargingTriggerEnabled", chargingTriggerEnabled)
            put("autoFavoriteEnabled", autoFavoriteEnabled)
            put("autoFavoriteMinutes", autoFavoriteMinutes)
            put("widgetCollectionId", widgetCollectionId)
        })
        put("mal", JSONObject().apply {
            put("username", malUsername)
            put("filterStatuses", JSONArray(malStatuses.toList()))
            put("filterMinScore", malMinScore)
        })
        put("collections", listsArr)
        put("collectionWallpapers", wallpapersArr)
        put("installedPlugins", JSONArray().also { arr ->
            installedPlugins.forEach { m -> arr.put(m.toJson()) }
        })
        // Tag tiers (Never included), the blacklist, blocked images and profiles. The iPhone app
        // reads and writes the same section, so taste moves between phones.
        put("taste", JSONObject().apply {
            put("sfwTagTiers", JSONObject().also { o -> sfwTiers.forEach { (k, v) -> o.put(k, v.name) } })
            put("nsfwTagTiers", JSONObject().also { o -> nsfwTiers.forEach { (k, v) -> o.put(k, v.name) } })
            put("globalBlacklist", JSONArray(blacklist.toList()))
            put("blockedUrls", JSONArray(blockedUrls.toList()))
            put("interestProfiles", JSONArray().also { arr -> profiles.forEach { arr.put(it.toJson()) } })
        })
    }.toString(2)
}

/**
 * [this] with the collection settings a backup entry [o] carries beyond name, lock and MAL config.
 * Older backups don't have them, so anything missing keeps its current value.
 */
fun LocalList.withBackupSettings(o: JSONObject): LocalList {
    fun strings(rule: JSONObject, key: String): List<String> =
        rule.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } } ?: emptyList()
    val rule = o.optJSONObject("smartRule")?.let { r ->
        SmartRule(requireAll = strings(r, "requireAll"), requireAny = strings(r, "requireAny"), excludeAny = strings(r, "excludeAny"))
    }?.takeIf { !it.isEmpty }
    return copy(
        rotationTarget = runCatching { ScreenRotationTarget.valueOf(o.optString("rotationTarget", rotationTarget.name)) }
            .getOrDefault(rotationTarget),
        coverUrl = o.optString("coverUrl", coverUrl),
        blurExempt = o.optBoolean("blurExempt", blurExempt),
        smartRule = rule ?: smartRule,
        rotationIntervalMinutes = if (o.has("rotationIntervalMinutes")) o.optInt("rotationIntervalMinutes") else rotationIntervalMinutes,
        malWatching = parseMalWatching(o.optJSONObject("malWatching")) ?: malWatching,
    )
}

/**
 * Merges a backup's "taste" section into this phone: tiers from the backup win for the tags it
 * names, blacklisted tags and blocked images are added, and profiles not here yet are added.
 * Backups without the section (older ones) leave taste as it is.
 */
suspend fun restoreTasteFromBackup(context: Context, root: JSONObject) {
    val o = root.optJSONObject("taste") ?: return
    val taste = TastePreferences(context)
    val prefs = RotatoPreferences(context)
    fun tiers(key: String, nsfw: Boolean): List<Triple<String, TagTier, Boolean>> {
        val obj = o.optJSONObject(key) ?: return emptyList()
        return obj.keys().asSequence().mapNotNull { k ->
            val tier = runCatching { TagTier.valueOf(obj.optString(k).uppercase()) }.getOrNull() ?: return@mapNotNull null
            if (k.isBlank()) null else Triple(k, tier, nsfw)
        }.toList()
    }
    (tiers("sfwTagTiers", false) + tiers("nsfwTagTiers", true)).forEach { (tag, tier, nsfw) ->
        taste.setTagTier(tag, tier, nsfw)
    }
    o.optJSONArray("globalBlacklist")?.let { arr ->
        val add = (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotBlank() }
        if (add.isNotEmpty()) prefs.setGlobalBlacklist(prefs.globalBlacklist.first() + add)
    }
    o.optJSONArray("blockedUrls")?.let { arr ->
        (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.forEach { prefs.blockUrl(it) }
    }
    o.optJSONArray("interestProfiles")?.let { arr ->
        val have = taste.interestProfiles.first().map { it.id }.toSet()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i)?.let { runCatching { InterestProfile.fromJson(it) }.getOrNull() } ?: continue
            if (p.name.isNotBlank() && p.id !in have) taste.saveProfile(p)
        }
    }
}
