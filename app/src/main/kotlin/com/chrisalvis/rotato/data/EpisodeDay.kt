package com.chrisalvis.rotato.data

import java.io.File
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Episode days: on the local day a followed show airs a new episode, rotation draws only from
 * that show's images. Broadcast slots come from MyAnimeList in Japan time and are converted to
 * this phone's time zone, so a Saturday 01:30 JST show lands on Friday afternoon in the US.
 */
object EpisodeDay {
    private val JST: ZoneId = ZoneId.of("Asia/Tokyo")

    /** Series tags of followed shows airing today, from collections in rotation with episode days on. */
    fun tagsAiringToday(lists: List<LocalList>, now: ZonedDateTime = ZonedDateTime.now()): Set<String> =
        lists.asSequence()
            .filter { it.useAsRotation }
            .mapNotNull { it.malWatching }
            .filter { it.episodeDays }
            .flatMap { c -> c.airing.asSequence() }
            .filter { (_, slot) -> airsToday(slot, now) }
            .map { it.key }
            .toSet()

    /**
     * The files in [pool] that belong to a show airing today, or empty when nothing airs today
     * (or none of its images has reached the pool yet), so rotation carries on as usual.
     */
    fun todaysFiles(
        lists: List<LocalList>,
        entries: List<LocalWallpaperEntry>,
        pool: List<File>,
        now: ZonedDateTime = ZonedDateTime.now(),
    ): List<File> {
        val tags = tagsAiringToday(lists, now)
        if (tags.isEmpty()) return emptyList()
        val followingIds = lists.filter { it.malWatching?.episodeDays == true && it.useAsRotation }.mapTo(HashSet()) { it.id }
        val keys = entries.asSequence()
            .filter { it.listId in followingIds && (it.followTag in tags || it.tags.any { t -> normalizeTag(t) in tags }) }
            .flatMap { poolKeys(it.source, it.sourceId) }
            .toHashSet()
        return pool.filter { it.nameWithoutExtension in keys }
    }

    /** True when an episode in [slot] ("saturday 01:30", Japan time) airs on [now]'s local date. */
    internal fun airsToday(slot: String, now: ZonedDateTime): Boolean {
        val parts = slot.trim().split(' ')
        val day = runCatching { DayOfWeek.valueOf(parts[0].uppercase()) }.getOrNull() ?: return false
        val (h, m) = parts.getOrNull(1)?.split(':')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 } ?: return false
        // MAL sometimes writes late-night slots past midnight as 24:00-29:59 of the day before.
        val time = LocalTime.of(h % 24, m.coerceIn(0, 59))
        val shift = (h / 24).toLong()
        val today = now.toLocalDate()
        val jstToday = now.withZoneSameInstant(JST).toLocalDate()
        return (-2L..2L).any { offset ->
            val date = jstToday.plusDays(offset)
            date.dayOfWeek == day &&
                ZonedDateTime.of(date.plusDays(shift), time, JST).withZoneSameInstant(now.zone).toLocalDate() == today
        }
    }
}
