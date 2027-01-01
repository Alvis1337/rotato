package com.chrisalvis.rotato.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.chrisalvis.rotato.data.FeedRepository
import com.chrisalvis.rotato.data.LocalListsPreferences
import com.chrisalvis.rotato.data.RotatoPreferences
import com.chrisalvis.rotato.data.ScheduleEntry
import com.chrisalvis.rotato.data.SchedulePreferences
import com.chrisalvis.rotato.data.sanitizeFilename
import com.chrisalvis.rotato.data.poolKey
import com.chrisalvis.rotato.data.poolKeys
import com.chrisalvis.rotato.data.findPoolFile
import com.chrisalvis.rotato.data.poolFilesInUse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class ScheduleReceiver : BroadcastReceiver() {

    companion object {
        const val EXTRA_ENTRY_ID = "schedule_entry_id"
        const val EXTRA_NAVIGATE_TO = "navigate_to"
        private const val TAG = "ScheduleReceiver"
        /** How long a switch waits on downloads before handing the rest to [PoolSyncWorker]. */
        internal const val QUICK_SYNC_MS = 5_000L
        private const val BACKGROUND_NOTE = "finishing in background"

        /**
         * Apply a schedule entry: update rotation flags, sync image pool, enqueue WallpaperWorker,
         * and arm the next alarm. The biometric lock is intentionally not checked here — scheduled
         * application is an explicit user authorization and must work even when the process is dead.
         */
        /**
         * Returns the trigger result string (e.g. "applied (12 images)") that was also
         * recorded to the schedule status. Callers can surface this in a snackbar.
         */
        suspend fun applyEntry(
            context: Context,
            entry: ScheduleEntry,
            allEntries: List<ScheduleEntry>,
            schedPrefs: SchedulePreferences,
            listPrefs: LocalListsPreferences,
        ): String {
            schedPrefs.clearLockedEvent(entry.id)

            val scheduledListIds = allEntries
                .asSequence()
                .filter { it.enabled }
                .flatMap { it.listIds.asSequence() }
                .filter { it.isNotBlank() }
                .toSet()
            // Pool files the incoming collections also use must survive the outgoing cleanup,
            // otherwise they'd be deleted and immediately re-downloaded (or lost when offline).
            val incomingKeys = if (entry.listIds.isEmpty()) emptySet() else listPrefs.allWallpapers.first()
                .filter { it.listId in entry.listIds }
                .flatMap { poolKeys(it.source, it.sourceId) }
                .toSet()
            scheduledListIds.forEach { listId ->
                val active = listId in entry.listIds
                listPrefs.setUseAsRotation(listId, active)
                if (!active) removeRotationFiles(context, listId, listPrefs, keepKeys = incomingKeys)
            }

            val (imagesInPool, deferred) = syncRotationPoolOrDefer(context, entry.listIds, listPrefs)
            val images = if (imagesInPool == 1) "1 image" else "$imagesInPool images"
            val triggerResult = when {
                deferred -> "applied ($images, $BACKGROUND_NOTE)"
                imagesInPool == 0 -> "applied (empty pool!)"
                else -> "applied ($images)"
            }
            schedPrefs.recordTrigger(entry.id, triggerResult)

            enqueueRotation(context)

            ScheduleManager.scheduleIfEnabled(context, entry)
            return triggerResult
        }

        /**
         * The day after [ended]'s date range is over: apply whatever the other schedules call
         * for now (the one that would have fired most recently), or the main rotation queue if
         * none would have. Another seasonal schedule still in its range wins over weekly ones.
         */
        suspend fun applyAfterSeason(
            context: Context,
            ended: ScheduleEntry,
            allEntries: List<ScheduleEntry>,
            schedPrefs: SchedulePreferences,
            listPrefs: LocalListsPreferences,
        ): String {
            val others = allEntries.filter { it.enabled && it.id != ended.id }
            val seasonal = others.filter { it.seasonActive() }
            val candidates = seasonal.ifEmpty { others.filter { !it.isSeasonal } }
            val next = candidates
                .mapNotNull { e -> ScheduleManager.previousTriggerTime(e)?.let { e to it } }
                .maxByOrNull { it.second }
                ?.first
            val result = if (next != null) {
                applyEntry(context, next, allEntries, schedPrefs, listPrefs)
                "season over, back to another schedule"
            } else {
                // No schedule would be on now: turn every scheduled collection off.
                applyEntry(context, ScheduleEntry(id = "season-end", days = emptySet(), startHour = 0, startMinute = 0), allEntries, schedPrefs, listPrefs)
                "season over, back to the main queue"
            }
            schedPrefs.recordTrigger(ended.id, result)
            ScheduleManager.scheduleIfEnabled(context, ended)
            return result
        }

        /** One switch at a time, so a missed schedule being caught up and its late alarm can't both run. */
        private val switching = Mutex()

        /**
         * Re-arms every schedule's alarm, first applying one that was due while the phone was off
         * or whose late alarm hasn't arrived yet. Arming alone replaced the overdue alarm with the
         * next occurrence, so that day's switch never happened.
         */
        suspend fun rearmAll(context: Context) = withContext(Dispatchers.IO) {
            switching.withLock {
                val schedPrefs = SchedulePreferences(context)
                val entries = schedPrefs.entries.first()
                try {
                    applyMissed(context, entries, schedPrefs)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Couldn't catch up on a missed schedule", e)
                } finally {
                    // Read again: catching up can take a while, and a schedule may have been edited meanwhile.
                    withContext(kotlinx.coroutines.NonCancellable) {
                        ScheduleManager.scheduleAll(context, schedPrefs.entries.first())
                    }
                }
            }
        }

        private suspend fun applyMissed(context: Context, entries: List<ScheduleEntry>, schedPrefs: SchedulePreferences) {
            val listPrefs = LocalListsPreferences(context)
            val endedSeason = entries.firstOrNull {
                it.enabled && it.isSeasonal && it.revertAtEnd && !it.inDateRange() && ScheduleManager.seasonEndOverdue(context, it)
            }
            if (endedSeason != null) {
                Log.d(TAG, "Season end was missed for ${endedSeason.id}")
                applyAfterSeason(context, endedSeason, entries, schedPrefs, listPrefs)
                return
            }
            val enabled = entries.filter { it.enabled }
            val seasonOn = enabled.any { it.seasonActive() }
            // Only the schedule that should be on now; earlier ones were replaced by it anyway.
            val due = enabled.filter { it.isSeasonal == seasonOn }
                .mapNotNull { e -> ScheduleManager.previousTriggerTime(e)?.let { e to it } }
                .maxByOrNull { it.second }?.first ?: return
            if (!ScheduleManager.overdue(context, due)) return
            Log.d(TAG, "Schedule ${due.id} was missed; applying it now")
            applyEntry(context, due, entries, schedPrefs, listPrefs)
        }

        internal fun enqueueRotation(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    "schedule_trigger",
                    ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<WallpaperWorker>()
                        .setInputData(workDataOf(WallpaperWorker.KEY_MANUAL to true))
                        .build(),
                )
        }

        /**
         * Fills the pool for [listIds], giving the downloads [QUICK_SYNC_MS]; whatever isn't done
         * by then is finished by [PoolSyncWorker] once there's a connection. Returns the images of
         * [listIds] now on disk and whether the rest was handed off to the background.
         */
        internal suspend fun syncRotationPoolOrDefer(
            context: Context,
            listIds: Set<String>,
            listPrefs: LocalListsPreferences,
        ): Pair<Int, Boolean> {
            val synced = withTimeoutOrNull(QUICK_SYNC_MS) { syncRotationPool(context, listIds, listPrefs) }
            if (synced != null) {
                PoolSyncWorker.cancel(context)
                return synced to false
            }
            val partial = countPooled(context, listIds, listPrefs)
            PoolSyncWorker.enqueue(context, listIds, rotateWhenDone = partial == 0)
            return partial to true
        }

        /** Wallpapers of [listIds] that are already in the pool. */
        internal suspend fun countPooled(
            context: Context,
            listIds: Set<String>,
            listPrefs: LocalListsPreferences,
        ): Int {
            val onDisk = File(context.filesDir, "rotato_images").listFiles()?.toList().orEmpty()
            return listPrefs.allWallpapers.first()
                .filter { it.listId in listIds }
                .count { wp -> onDisk.findPoolFile(wp.source, wp.sourceId) != null }
        }

        internal suspend fun syncRotationPool(
            context: Context,
            listIds: Set<String>,
            listPrefs: LocalListsPreferences,
        ): Int {
            val imageDir = File(context.filesDir, "rotato_images").also { it.mkdirs() }
            if (listIds.isEmpty()) {
                return imageDir.listFiles()?.count() ?: 0
            }
            val wallpapers = listPrefs.allWallpapers.first().filter { it.listId in listIds }
            downloadMissing(context, wallpapers)

            // Remove files that are tracked in OTHER collections but not the active one.
            // applyEntry already calls removeRotationFiles for other *scheduled* lists, but may
            // miss lists that were unscheduled. Files that were removed from ALL collections
            // cannot be identified without a per-file manifest and are left in place.
            val validKeys = wallpapers.flatMap { poolKeys(it.source, it.sourceId) }.toSet()
            val allEntries = listPrefs.allWallpapers.first()
            val otherCollectionKeys = allEntries
                .filter { it.listId !in listIds }
                .flatMap { poolKeys(it.source, it.sourceId) }
                .toSet()
            // Collections still linked to rotation (ones no schedule manages stay linked) keep
            // their files. Deleting them here only made the Library sync download them all
            // again: the pool count collapsed after "Apply now" and every file was re-fetched.
            val stillLinkedIds = listPrefs.lists.first().filter { it.useAsRotation }.mapTo(HashSet()) { it.id }
            val stillLinkedKeys = allEntries
                .filter { it.listId in stillLinkedIds }
                .flatMap { poolKeys(it.source, it.sourceId) }
                .toSet()
            // Library photos saved to a collection are that collection's only copy.
            val inUse = allEntries.poolFilesInUse()
            imageDir.listFiles()?.forEach { file ->
                val stem = file.nameWithoutExtension
                if (stem !in validKeys && stem in otherCollectionKeys && stem !in stillLinkedKeys && file.name !in inUse) file.delete()
            }

            // Count only this list's wallpapers that are now present on disk.
            val onDisk = imageDir.listFiles()?.toList().orEmpty()
            return wallpapers.count { wp -> onDisk.findPoolFile(wp.source, wp.sourceId) != null }
        }

        /**
         * Gets [entries] that aren't in the rotation pool yet, leaving out ones whose pool key is
         * in [skip]. Returns how many arrived.
         */
        internal suspend fun downloadMissing(
            context: Context,
            entries: List<com.chrisalvis.rotato.data.LocalWallpaperEntry>,
            skip: Set<String> = emptySet(),
        ): Int = withContext(Dispatchers.IO) {
            val imageDir = File(context.filesDir, "rotato_images").also { it.mkdirs() }
            val feedRepo = FeedRepository(imageDir)
            val prefs = RotatoPreferences(context)
            var added = 0
            entries.forEach { entry ->
                if (skip.isNotEmpty() && poolKeys(entry.source, entry.sourceId).any { it in skip }) return@forEach
                val key = poolKey(entry.source, entry.sourceId)
                val alreadyOnDisk = imageDir.listFiles()?.toList().orEmpty().findPoolFile(entry.source, entry.sourceId) != null
                if (alreadyOnDisk) return@forEach
                when {
                    entry.source == "device" && entry.fullUrl.startsWith("list_images/") -> {
                        val src = File(context.filesDir, entry.fullUrl)
                        if (src.exists()) {
                            val ext = src.extension.ifBlank { "jpg" }
                            if (runCatching { src.copyTo(File(imageDir, "$key.$ext"), overwrite = true) }.isSuccess) added++
                        }
                    }
                    entry.fullUrl.isNotBlank() -> {
                        val fileName = feedRepo.downloadWallpaper(entry.sourceId, entry.fullUrl, entry.sampleUrl.ifBlank { entry.thumbUrl }, source = entry.source)
                        if (fileName != null) {
                            added++
                            if (entry.isNsfw) prefs.setFileNsfw(fileName, true)
                        }
                    }
                }
            }
            added
        }

        /**
         * Downloads what the collections in rotation ([listIds], or all of them) are still missing,
         * for images added while the app is closed. Ones deleted from the Library stay deleted.
         */
        internal suspend fun downloadForRotation(context: Context, listIds: Set<String>? = null): Int {
            val listPrefs = LocalListsPreferences(context)
            val linked = listPrefs.lists.first().filter { it.useAsRotation && (listIds == null || it.id in listIds) }.mapTo(HashSet()) { it.id }
            if (linked.isEmpty()) return 0
            return downloadMissing(
                context,
                listPrefs.allWallpapers.first().filter { it.listId in linked },
                skip = RotatoPreferences(context).libraryRemovedKeys.first(),
            )
        }

        /**
         * Takes [listId] out of rotation: clears its flag and removes its images from the pool,
         * keeping any that another collection still in rotation also holds. Only flipping the
         * flag left every image already copied into the pool cycling as before.
         */
        suspend fun unlinkFromRotation(context: Context, listId: String, listPrefs: LocalListsPreferences) = withContext(Dispatchers.IO) {
            listPrefs.setUseAsRotation(listId, false)
            val stillLinkedIds = listPrefs.lists.first()
                .filter { it.useAsRotation && it.id != listId }
                .mapTo(HashSet()) { it.id }
            val keepKeys = if (stillLinkedIds.isEmpty()) emptySet() else listPrefs.allWallpapers.first()
                .filter { it.listId in stillLinkedIds }
                .flatMap { poolKeys(it.source, it.sourceId) }
                .toSet()
            removeRotationFiles(context, listId, listPrefs, keepKeys)
        }

        internal suspend fun removeRotationFiles(
            context: Context,
            listId: String,
            listPrefs: LocalListsPreferences,
            keepKeys: Set<String> = emptySet(),
        ) {
            val wallpapers = listPrefs.wallpapersForList(listId).first()
            val imageDir = File(context.filesDir, "rotato_images")
            val inUse = listPrefs.allWallpapers.first().poolFilesInUse()
            wallpapers.forEach { entry ->
                val file = imageDir.listFiles()?.toList().orEmpty().findPoolFile(entry.source, entry.sourceId)
                if (file != null && file.nameWithoutExtension !in keepKeys && file.name !in inUse) file.delete()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val entryId = intent.getStringExtra(EXTRA_ENTRY_ID) ?: return
        Log.d(TAG, "onReceive: entryId=$entryId")
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            val schedPrefs = SchedulePreferences(context)
            var fired: ScheduleEntry? = null
            try {
                withTimeout(8_000L) {
                    val listPrefs = LocalListsPreferences(context)
                    val entries = schedPrefs.entries.first()
                    val entry = entries.find { it.id == entryId } ?: run {
                        // Entry was deleted after the alarm was set — nothing to do.
                        schedPrefs.recordTrigger(entryId, "entry not found")
                        return@withTimeout
                    }

                    fired = entry
                    switching.withLock {
                    // The app starting up may have caught up on this alarm already.
                    val isSeasonEnd = intent.action == ScheduleManager.ACTION_SEASON_END
                    val dueAt = if (isSeasonEnd) ScheduleManager.previousSeasonEndTime(entry) else ScheduleManager.previousTriggerTime(entry)
                    val lastRan = schedPrefs.entries.first().find { it.id == entryId }?.lastFiredMs ?: 0L
                    if (dueAt != null && lastRan >= dueAt) return@withTimeout
                    if (!entry.enabled) {
                        // Entry was disabled after alarm was queued — skip silently.
                        schedPrefs.recordTrigger(entryId, "skipped: disabled")
                        return@withTimeout
                    }

                    if (intent.action == ScheduleManager.ACTION_SEASON_END) {
                        if (entry.isSeasonal && entry.revertAtEnd) {
                            applyAfterSeason(context, entry, entries, schedPrefs, listPrefs)
                        }
                        return@withTimeout
                    }
                    // While a seasonal schedule's dates are on, weekly schedules stand aside.
                    if (!entry.isSeasonal && entries.any { it.id != entry.id && it.seasonActive() }) {
                        schedPrefs.recordTrigger(entryId, "skipped: seasonal schedule on")
                        return@withTimeout
                    }

                    Log.d(TAG, "  listIds=${entry.listIds}")
                    applyEntry(context, entry, entries, schedPrefs, listPrefs)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Timed out processing entry $entryId", e)
                val entry = fired?.takeIf { it.enabled }
                if (entry == null) {
                    runCatching { schedPrefs.recordTrigger(entryId, "error: timeout") }
                } else {
                    // Pool sync ran long; rotate from whatever made it onto disk and let the
                    // background sync download the rest.
                    runCatching {
                        val partial = countPooled(context, entry.listIds, LocalListsPreferences(context))
                        PoolSyncWorker.enqueue(context, entry.listIds, rotateWhenDone = partial == 0)
                        schedPrefs.recordTrigger(entryId, "applied ($BACKGROUND_NOTE)")
                    }
                    enqueueRotation(context)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Unhandled error processing entry $entryId", e)
                runCatching { schedPrefs.recordTrigger(entryId, "error: ${e.javaClass.simpleName}") }
            } finally {
                // Re-arm the next occurrence even when applying this one failed or timed out,
                // otherwise the schedule silently stops until the user edits it or reboots.
                fired?.let { runCatching { ScheduleManager.scheduleIfEnabled(context, it) } }
                pendingResult.finish()
            }
        }
    }
}
