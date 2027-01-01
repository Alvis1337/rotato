package com.chrisalvis.rotato.data

import org.json.JSONArray
import org.json.JSONObject

data class WallpaperHistoryItem(
    val thumbUrl: String,
    val sampleUrl: String = "",
    val fullUrl: String,
    val source: String,
    val timestamp: Long,
    val tags: List<String> = emptyList(),
    val pageUrl: String = "",
    /** False on entries recorded before this was kept; History also checks the saved images. */
    val isNsfw: Boolean = false,
)

fun List<WallpaperHistoryItem>.toJson(): String = JSONArray().also { arr ->
    forEach { item ->
        arr.put(JSONObject().apply {
            put("thumbUrl", item.thumbUrl)
            put("sampleUrl", item.sampleUrl)
            put("fullUrl", item.fullUrl)
            put("source", item.source)
            put("timestamp", item.timestamp)
            put("tags", JSONArray().also { ta -> item.tags.forEach { ta.put(it) } })
            put("pageUrl", item.pageUrl)
            if (item.isNsfw) put("isNsfw", true)
        })
    }
}.toString()

fun historyFromJson(json: String): List<WallpaperHistoryItem> = try {
    val arr = JSONArray(json)
    arr.mapObjectsSafely { o ->
        val tagsArr = o.optJSONArray("tags")
        val tags = if (tagsArr != null) (0 until tagsArr.length()).map { tagsArr.getString(it) } else emptyList()
        WallpaperHistoryItem(
            thumbUrl = o.optString("thumbUrl"),
            sampleUrl = o.optString("sampleUrl", ""),
            fullUrl = o.optString("fullUrl"),
            source = o.optString("source"),
            timestamp = o.optLong("timestamp"),
            tags = tags,
            pageUrl = o.optString("pageUrl", ""),
            isNsfw = o.optBoolean("isNsfw", false),
        )
    }
} catch (_: Exception) { emptyList() }
