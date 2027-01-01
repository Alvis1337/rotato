package com.chrisalvis.rotato.worker

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PointF
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.chrisalvis.rotato.MainActivity
import com.chrisalvis.rotato.R
import com.chrisalvis.rotato.RotatoApp
import com.chrisalvis.rotato.data.FeedRepository
import com.chrisalvis.rotato.data.FillHelper
import com.chrisalvis.rotato.data.ImageRepository
import com.chrisalvis.rotato.data.LocalList
import com.chrisalvis.rotato.data.LocalListsPreferences
import com.chrisalvis.rotato.data.LocalSource
import com.chrisalvis.rotato.data.LocalSourcesPreferences
import com.chrisalvis.rotato.data.LocalWallpaperEntry
import com.chrisalvis.rotato.data.RotatoPreferences
import com.chrisalvis.rotato.data.RotationError
import com.chrisalvis.rotato.data.RotationErrorType
import com.chrisalvis.rotato.data.ScheduleEntry
import com.chrisalvis.rotato.data.SchedulePreferences
import com.chrisalvis.rotato.data.WallpaperHistoryItem
import com.chrisalvis.rotato.data.ScreenRotationTarget
import com.chrisalvis.rotato.data.WallpaperTarget
import com.chrisalvis.rotato.data.historyFromJson
import com.chrisalvis.rotato.data.FocusPoints
import com.chrisalvis.rotato.data.fitWithFocus
import com.chrisalvis.rotato.data.setWallpaperBitmap
import com.chrisalvis.rotato.data.loadScaledBitmap
import com.chrisalvis.rotato.data.foldPairWallpaperFor
import com.chrisalvis.rotato.data.wallpaperTargetSize
import com.chrisalvis.rotato.data.sanitizeFilename
import com.chrisalvis.rotato.data.poolKey
import com.chrisalvis.rotato.data.poolKeys
import com.chrisalvis.rotato.data.findPoolFile
import com.chrisalvis.rotato.data.toJson
import com.chrisalvis.rotato.data.applyWallpaperFile
import com.chrisalvis.rotato.live.LiveWallpaper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.concurrent.TimeUnit

class WallpaperWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val result = rotate()
        // Keep a sub-15-minute self-chain alive even when this run was skipped (auto-pause,
        // empty pool) or failed; previously only a successful set re-armed the chain. Only chain
        // links re-arm, and with the interval as it is now: the one baked into inputData goes
        // stale once the user picks a different interval.
        // Keeps the charge trigger armed even if it was turned on some other way (backup restore).
        runCatching {
            ChargingTriggerWorker.sync(applicationContext, RotatoPreferences(applicationContext).chargingTriggerEnabled.first())
        }
        if (inputData.getLong(KEY_INTERVAL_MINUTES, 0L) > 0L) {
            val settings = RotatoPreferences(applicationContext).settings.first()
            val intervalMinutes = settings.intervalMinutes.toLong()
            if (settings.isEnabled && intervalMinutes in 1..14) {
                scheduleNextRun(intervalMinutes)
            }
        }
        return result
    }

    private suspend fun rotate(): Result {
        // Place rules first, so this rotation already draws from the collection for where you are.
        runCatching { com.chrisalvis.rotato.data.PlaceRules.apply(applicationContext, rotate = false) }
        // Then weather rules, so a rainy-day collection wins over the place one when both apply.
        runCatching { com.chrisalvis.rotato.data.WeatherRules.apply(applicationContext, rotate = false) }
        val repository = ImageRepository(applicationContext)
        val prefs = RotatoPreferences(applicationContext)
        val listPrefs = LocalListsPreferences(applicationContext)
        val schedPrefs = SchedulePreferences(applicationContext)
        val imageDir = File(applicationContext.filesDir, "rotato_images").also { it.mkdirs() }
        val feedRepository = FeedRepository(imageDir)

        val (settings, autoPause, _, allWallpapers, scheduleEntries, lists,
             autoFavoriteEnabled, autoFavoriteMinutes,
             lastWallpaperThumbUrl, lastWallpaperFullUrl, lastWallpaperSource, lastWallpaperSetMs) = coroutineScope {
            val sDeferred  = async { prefs.settings.first() }
            val aDeferred  = async { prefs.autoPauseSettings.first() }
            val hDeferred  = async { prefs.historyJson.first() }
            val wDeferred  = async { listPrefs.allWallpapers.first() }
            val eDeferred  = async { schedPrefs.entries.first() }
            val lDeferred  = async { listPrefs.lists.first() }
            val afEnDeferred  = async { prefs.autoFavoriteEnabled.first() }
            val afMinDeferred = async { prefs.autoFavoriteMinutes.first() }
            val twThumbDeferred  = async { prefs.lastWallpaperThumbUrl.first() }
            val twFullDeferred   = async { prefs.lastWallpaperFullUrl.first() }
            val twSrcDeferred    = async { prefs.lastWallpaperSource.first() }
            val twMsDeferred     = async { prefs.lastWallpaperSetMs.first() }
            Duodecuple(
                sDeferred.await(),
                aDeferred.await(),
                historyFromJson(hDeferred.await()),
                wDeferred.await(),
                eDeferred.await(),
                lDeferred.await(),
                afEnDeferred.await(),
                afMinDeferred.await(),
                twThumbDeferred.await(),
                twFullDeferred.await(),
                twSrcDeferred.await(),
                twMsDeferred.await(),
            )
        }

        // Auto-pause only applies to automatic rotations. An explicit user action (Set now,
        // Skip, widget, Stealth tile, a schedule firing) must not silently report success
        // without changing anything.
        val manual = inputData.getBoolean(KEY_MANUAL, false)

        // Auto-pause: night window
        val currentHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (!manual && autoPause.isInNightWindow(currentHour)) {
            prefs.setLastSkipReason("Paused: night schedule is active")
            return Result.success()
        }

        // Now playing mode is showing album art (or an artist's collection): rotation waits until
        // the music stops, then the wallpaper from before comes back.
        if (!manual && com.chrisalvis.rotato.data.NowPlaying.isShowing(applicationContext)) {
            prefs.setLastSkipReason("Paused: music is playing (Now playing mode)")
            return Result.success()
        }

        // Auto-pause: charging
        if (!manual && autoPause.chargingEnabled) {
            val bm = applicationContext.getSystemService(BatteryManager::class.java)
            if (bm?.isCharging == true) {
                prefs.setLastSkipReason("Paused: charging-only mode")
                return Result.success()
            }
        }

        // Auto-pause: screen on (skip rotation while device is interactive)
        if (!manual && !autoPause.rotateScreenOn) {
            val pm = applicationContext.getSystemService(PowerManager::class.java)
            if (pm?.isInteractive == true) {
                prefs.setLastSkipReason("Paused: rotates when screen is off")
                return Result.success()
            }
        }

        val allRotationLists = lists.filter { it.useAsRotation }
        val now = System.currentTimeMillis()
        // Lists still inside their own rotation interval. Screen membership comes from every
        // rotation list; the cooldown only narrows the pool on top of that (see below).
        val coolingListIds = allRotationLists.filter { list ->
            val intervalMs = list.rotationIntervalMinutes?.let { it * 60_000L } ?: return@filter false
            // Some slack: the system runs rotations a little early or late, and a list with the
            // same interval as the rotation itself must not sit out every other one.
            now - list.lastRotationMs < intervalMs - minOf(intervalMs / 4, 15 * 60_000L)
        }.mapTo(HashSet()) { it.id }
        val hasPerScreen = allRotationLists.any { it.rotationTarget != ScreenRotationTarget.BOTH }
        // Content filter on: locked collections and NSFW images never come up, scheduled or not.
        val nsfwHiddenNow = prefs.nsfwHidden.first()
        val activeScheduledListIds = findActiveScheduledListIds(scheduleEntries, if (nsfwHiddenNow) lists.filter { !it.isLocked } else lists)
        // Only the candidates here: picking one advances the in-order index, so it waits until
        // Up next has had its turn (a queued wallpaper used to cost the schedule a step).
        val scheduledWallpapers = activeScheduledListIds
            .takeIf { it.isNotEmpty() && !(hasPerScreen && settings.wallpaperTarget == WallpaperTarget.BOTH) }
            ?.let { listIds -> allWallpapers.filter { it.listId in listIds && !(nsfwHiddenNow && it.isNsfw) } }
            .orEmpty()

        val allSources = LocalSourcesPreferences(applicationContext).sources.first()

        // Library videos join the rotation only while Rotato's live wallpaper is on to play them.
        val allImages = withContext(Dispatchers.IO) {
            if (LiveWallpaper.isActive(applicationContext)) repository.getMedia() else repository.getImages()
        }

        // Stealth mode: while active, rotation draws exclusively from the designated stealth
        // collection, overriding schedules, Up Next and normal per-screen pools — a "panic button".
        // Entries not in the pool yet are fetched like a scheduled pick; if none can be had, the
        // wallpaper is left as it is rather than falling back to the normal pool.
        // Stealth with no collection set counts as off. One that was deleted leaves the wallpaper as it is.
        val stealthCollectionId = if (prefs.stealthActive.first()) prefs.stealthCollectionId.first() else ""
        val stealthActive = stealthCollectionId.isNotBlank()
        val stealthWallpapers = if (stealthCollectionId.isNotBlank())
            allWallpapers.filter { it.listId == stealthCollectionId } else emptyList()
        val stealthFiles: List<File> = if (!stealthActive) emptyList() else {
            val inPool = stealthWallpapers.mapNotNull { entry -> allImages.findPoolFile(entry.source, entry.sourceId) }
            if (inPool.isNotEmpty()) inPool else {
                var fetched: File? = null
                for (entry in stealthWallpapers.shuffled().take(3)) {
                    fetched = resolveScheduledTargetFile(entry, feedRepository, imageDir, prefs, danbooruAuthHeader(entry, allSources))
                    if (fetched != null) break
                }
                listOfNotNull(fetched)
            }
        }
        if (stealthActive && stealthFiles.isEmpty()) {
            prefs.addRotationError(RotationError(
                RotationErrorType.POOL_EMPTY,
                "Stealth mode is on but its collection has nothing available — wallpaper left unchanged"
            ))
            return Result.success()
        }
        val scheduleActive = !stealthActive && scheduledWallpapers.isNotEmpty()

        // Scheduled collections still inside their own interval sit out too.
        val scheduledPool = scheduledWallpapers.filter { it.listId !in coolingListIds }.ifEmpty { scheduledWallpapers }
        // Files only collections inside their own interval hold sit this rotation out.
        val ready = if (coolingListIds.isEmpty()) allImages else withContext(Dispatchers.IO) {
            fun filesOf(ids: Set<String>) = allWallpapers.filter { it.listId in ids }
                .mapNotNullTo(HashSet()) { allImages.findPoolFile(it.source, it.sourceId)?.name }
            val waiting = filesOf(coolingListIds) - filesOf(allRotationLists.mapTo(HashSet()) { it.id } - coolingListIds)
            allImages.filter { it.name !in waiting }
        }
        // Everything there is belongs to collections whose interval isn't up: nothing to do yet,
        // unless the user (or a schedule starting) asked for a change.
        val waitsForInterval = !manual && !stealthActive && when {
            scheduleActive -> scheduledWallpapers.all { it.listId in coolingListIds }
            hasPerScreen && settings.wallpaperTarget == WallpaperTarget.BOTH -> false
            else -> ready.isEmpty() && allImages.isNotEmpty()
        }

        // Build per-screen file sets when per-screen pools are configured and target is BOTH.
        val homeFiles: List<File>
        val lockFiles: List<File>
        var wholePool = false
        if (stealthActive) {
            homeFiles = stealthFiles
            lockFiles = stealthFiles
        } else if (hasPerScreen && settings.wallpaperTarget == WallpaperTarget.BOTH && !scheduleActive) {
            fun listIdsFor(screen: ScreenRotationTarget) = allRotationLists
                .filter { it.rotationTarget == screen || it.rotationTarget == ScreenRotationTarget.BOTH }
                .mapTo(HashSet()) { it.id }
            val homeListIds = listIdsFor(ScreenRotationTarget.HOME_ONLY)
            val lockListIds = listIdsFor(ScreenRotationTarget.LOCK_ONLY)
            fun filesForLists(ids: Set<String>) = allWallpapers
                .filter { it.listId in ids }
                .mapNotNull { entry -> allImages.findPoolFile(entry.source, entry.sourceId) }
                .distinct()
            fun screenPool(ids: Set<String>, otherIds: Set<String>): List<File> {
                // Lists on cooldown sit out, unless that would leave this screen with nothing.
                val linked = filesForLists(ids - coolingListIds).ifEmpty { filesForLists(ids) }
                if (linked.isNotEmpty()) return linked
                // Nothing linked to this screen: use the library, but never the other screen's own files.
                val otherOnly = filesForLists(otherIds - ids).mapTo(HashSet()) { it.absolutePath }
                return allImages.filter { it.absolutePath !in otherOnly }
            }
            homeFiles = screenPool(homeListIds, lockListIds)
            lockFiles = screenPool(lockListIds, homeListIds)
        } else {
            wholePool = true
            homeFiles = ready.ifEmpty { allImages }
            lockFiles = homeFiles
        }
        // Content filter on: NSFW images and anything only in a locked collection sit out of rotation.
        val filterOut: Set<String> = if (nsfwHiddenNow) {
            val lockedIds = lists.filter { it.isLocked }.mapTo(HashSet()) { it.id }
            val openKeys = allWallpapers.filter { it.listId !in lockedIds }.mapTo(HashSet()) { it.source to it.sourceId }
            val lockedOnly = allWallpapers
                .filter { it.listId in lockedIds && (it.source to it.sourceId) !in openKeys }
                .mapNotNull { allImages.findPoolFile(it.source, it.sourceId)?.name }
            prefs.nsfwFileNames.first() + lockedOnly
        } else emptySet()
        val readyPool = if (filterOut.isEmpty()) homeFiles else homeFiles.filter { it.name !in filterOut }
        // The filter can take out everything that isn't inside its interval; what's waiting is
        // still there for a change the user asked for.
        val basePool = if (wholePool && readyPool.isEmpty()) allImages.filter { it.name !in filterOut } else readyPool
        val filteredToWaiting = !manual && wholePool && !scheduleActive && readyPool.isEmpty() && basePool.isNotEmpty()
        // Episode day: a followed show airing today takes over (stealth and schedules still win).
        val episodeFiles = if (stealthActive || scheduleActive) emptyList()
            else com.chrisalvis.rotato.data.EpisodeDay.todaysFiles(lists, allWallpapers, basePool)
        val homePool = episodeFiles.ifEmpty { basePool }
        // "Keep NSFW off the lock screen" also covers the image picked for the lock screen itself.
        val nsfwHomeOnly = prefs.nsfwHomeOnly.first()
        val lockOut = if (nsfwHomeOnly) filterOut + prefs.nsfwFileNames.first() else filterOut
        val lockPool = if (lockOut.isEmpty()) lockFiles else lockFiles.filter { it.name !in lockOut }

        var mainQueueCount: Int? = null
        // Lined up from the Now screen: shown first, in order (stealth mode still wins).
        val queued = if (!stealthActive) {
            // A queued video can only play through the live wallpaper, and filtered images sit out;
            // both are passed over but stay queued for when they can be shown.
            val liveActive = LiveWallpaper.isActive(applicationContext)
            prefs.popUpNext(
                exists = { path -> File(path).exists() },
                eligible = { path -> File(path).let { it.name !in filterOut && (liveActive || !LiveWallpaper.isVideoFile(it)) } },
            )?.let(::File)
        } else null
        if (queued == null && (waitsForInterval || filteredToWaiting)) {
            prefs.setLastSkipReason("Waiting: every collection in rotation is inside its own interval")
            return Result.success()
        }
        val effectiveScheduledEntry = if (queued == null && scheduleActive) {
            selectScheduledWallpaper(scheduledPool, settings.shuffleMode, prefs, lastWallpaperFullUrl)
        } else null
        // Kept apart so the scheduled entry is credited only when it really supplied the file.
        val scheduledFile = resolveScheduledTargetFile(effectiveScheduledEntry, feedRepository, imageDir, prefs, danbooruAuthHeader(effectiveScheduledEntry, allSources))
        val targetFile = queued
            ?: scheduledFile
            ?: run {
                mainQueueCount = basePool.size
                if (homePool.isEmpty() && restockEmptyPool()) return Result.success()
                if (homePool.isEmpty()) {
                    if (settings.isEnabled) {
                        prefs.addRotationError(RotationError(
                            RotationErrorType.POOL_EMPTY,
                            "Rotation ran but the library pool is empty — add photos or link a collection"
                        ))
                    }
                    return Result.success()
                }
                selectMainQueueFile(
                    homePool, settings.shuffleMode, settings.currentIndex, prefs,
                    orderPool = when {
                        episodeFiles.isNotEmpty() -> "episode"
                        stealthActive -> "stealth"
                        else -> null
                    },
                )
            }

        /** Starts the interval over for every collection in rotation that holds one of [files], not just the first found. */
        suspend fun markCollectionsShown(files: List<File>, at: Long, listId: String? = null) {
            val stems = files.mapTo(HashSet()) { it.nameWithoutExtension }
            val shown = allWallpapers
                .filter { e -> poolKeys(e.source, e.sourceId).any { it in stems } }
                .mapTo(HashSet()) { it.listId }
            if (listId != null) shown += listId
            allRotationLists.filter { it.id in shown && it.rotationIntervalMinutes != null }
                .forEach { listPrefs.setLastRotationMs(it.id, at) }
        }

        // For per-screen mode, pick a separate lock file (different from home when possible).
        // A video plays on both screens through the live wallpaper; nothing else to pick.
        if (LiveWallpaper.isVideoFile(targetFile)) {
            val error = applyWallpaperFile(applicationContext, targetFile)
            if (error != null) {
                prefs.addRotationError(RotationError(RotationErrorType.SET_FAILED, error))
                return Result.failure()
            }
            prefs.recordRotationAndIncrement()
            markCollectionsShown(listOf(targetFile), System.currentTimeMillis())
            restock(prefs)
            return Result.success()
        }

        val lockTargetFile = if (hasPerScreen && settings.wallpaperTarget == WallpaperTarget.BOTH && !scheduleActive) {
            val candidates = lockPool.filter { it.absolutePath != targetFile.absolutePath && !LiveWallpaper.isVideoFile(it) }
            candidates.randomOrNull() ?: targetFile
        } else targetFile

        return try {
            val wallpaperManager = WallpaperManager.getInstance(applicationContext)
            val target = wallpaperTargetSize(applicationContext)

            // A focus point set by hand in the preview wins over smart crop for that image.
            var homeFocus: PointF? = null
            var lockFocus: PointF? = null
            fun scaleBitmap(bitmap: Bitmap, file: File, lock: Boolean = false): Bitmap {
                val (fitted, focus) = fitWithFocus(bitmap, settings.wallpaperFit, target, FocusPoints.get(applicationContext, file))
                if (lock) lockFocus = focus else homeFocus = focus
                return fitted
            }

            // A fold-paired image brings its partner along: one for the cover screen, one for
            // the inner screen, combined into a single wallpaper with per-screen crops.
            val foldPair = foldPairWallpaperFor(applicationContext, targetFile, settings.wallpaperFit)
            val pairCrops = foldPair?.crops

            val screenBitmap = foldPair?.bitmap ?: run {
                val homeBitmap = loadScaledBitmap(applicationContext, targetFile.absolutePath)
                    ?: run {
                        val errorType = if (targetFile.exists()) RotationErrorType.IMAGE_CORRUPT else RotationErrorType.IMAGE_MISSING
                        prefs.addRotationError(RotationError(errorType, "Could not load: ${targetFile.name}"))
                        return Result.failure()
                    }
                scaleBitmap(homeBitmap, targetFile).also { homeBitmap.recycle() }
            }

            val isTargetNsfw = com.chrisalvis.rotato.data.showsNsfw(prefs, targetFile, paired = foldPair != null)
            // Opt-in: NSFW-tagged wallpapers stay off the lock screen regardless of the global target.
            val hideOnLock = isTargetNsfw && nsfwHomeOnly
            val effectiveTarget = if (hideOnLock) WallpaperTarget.HOME_ONLY else settings.wallpaperTarget

            try {
                when (effectiveTarget) {
                    WallpaperTarget.HOME_ONLY -> setWallpaperBitmap(applicationContext, wallpaperManager, screenBitmap, WallpaperManager.FLAG_SYSTEM, settings.wallpaperFit, settings.wallpaperEffects, pairCrops, homeFocus, nsfw = isTargetNsfw, hideOnLock = hideOnLock)
                    WallpaperTarget.LOCK_ONLY -> setWallpaperBitmap(applicationContext, wallpaperManager, screenBitmap, WallpaperManager.FLAG_LOCK, settings.wallpaperFit, settings.wallpaperEffects, pairCrops, homeFocus, nsfw = isTargetNsfw, hideOnLock = hideOnLock)
                    WallpaperTarget.BOTH -> {
                        if (hasPerScreen && lockTargetFile != targetFile && pairCrops == null) {
                            setWallpaperBitmap(applicationContext, wallpaperManager, screenBitmap, WallpaperManager.FLAG_SYSTEM, settings.wallpaperFit, settings.wallpaperEffects, pairCrops, homeFocus, nsfw = isTargetNsfw, hideOnLock = hideOnLock)
                            val lockBitmap = loadScaledBitmap(applicationContext, lockTargetFile.absolutePath)
                            if (lockBitmap != null) {
                                val lockScreenBitmap = scaleBitmap(lockBitmap, lockTargetFile, lock = true)
                                lockBitmap.recycle()
                                try { setWallpaperBitmap(applicationContext, wallpaperManager, lockScreenBitmap, WallpaperManager.FLAG_LOCK, settings.wallpaperFit, settings.wallpaperEffects, pairCrops, lockFocus) }
                                finally { lockScreenBitmap.recycle() }
                            } else {
                                // Lock image unreadable — fall back to home screen image and record a warning
                                val errorType = if (lockTargetFile.exists()) RotationErrorType.IMAGE_CORRUPT else RotationErrorType.IMAGE_MISSING
                                prefs.addRotationError(RotationError(errorType, "Lock screen image unavailable: ${lockTargetFile.name}"))
                                setWallpaperBitmap(applicationContext, wallpaperManager, screenBitmap, WallpaperManager.FLAG_LOCK, settings.wallpaperFit, settings.wallpaperEffects, pairCrops, homeFocus, nsfw = isTargetNsfw, hideOnLock = hideOnLock)
                            }
                        } else {
                            setWallpaperBitmap(applicationContext, wallpaperManager, screenBitmap, WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK, settings.wallpaperFit, settings.wallpaperEffects, pairCrops, homeFocus, nsfw = isTargetNsfw, hideOnLock = hideOnLock)
                        }
                    }
                }

                val now = System.currentTimeMillis()
                prefs.recordRotationAndIncrement()
                prefs.pushAppliedWallpaper(targetFile.absolutePath)

                val matchingEntry = effectiveScheduledEntry?.takeIf { scheduledFile != null && targetFile == scheduledFile }
                    ?: allWallpapers.find { poolKey(it.source, it.sourceId) == targetFile.nameWithoutExtension }
                    ?: allWallpapers.find { sanitizeFilename(it.sourceId) == targetFile.nameWithoutExtension }

                markCollectionsShown(listOf(targetFile, lockTargetFile), now, matchingEntry?.listId)

                maybeAutoFavoritePreviousWallpaper(
                    listPrefs = listPrefs,
                    autoFavoriteEnabled = autoFavoriteEnabled,
                    autoFavoriteMinutes = autoFavoriteMinutes,
                    lastWallpaperThumbUrl = lastWallpaperThumbUrl,
                    lastWallpaperFullUrl = lastWallpaperFullUrl,
                    lastWallpaperSource = lastWallpaperSource,
                    lastWallpaperSetMs = lastWallpaperSetMs,
                    now = now,
                )

                val currentThumbUrl = matchingEntry?.thumbUrl ?: targetFile.absolutePath
                val currentFullUrl = matchingEntry?.fullUrl ?: targetFile.absolutePath
                val currentSource = matchingEntry?.source ?: "local"
                val historyItem = WallpaperHistoryItem(
                    thumbUrl = currentThumbUrl,
                    sampleUrl = matchingEntry?.sampleUrl ?: "",
                    fullUrl = currentFullUrl,
                    source = currentSource,
                    timestamp = now,
                    tags = matchingEntry?.tags ?: emptyList(),
                    pageUrl = matchingEntry?.pageUrl ?: "",
                    isNsfw = isTargetNsfw,
                )
                prefs.recordWallpaperShown(historyItem)

                postWallpaperSetNotification(screenBitmap, isTargetNsfw && prefs.nsfwBlurEnabled.first(), matchingEntry?.pageUrl.orEmpty(), currentSource)
            } finally {
                screenBitmap.recycle()
            }

            RotatoWidgetProvider.refreshAll(applicationContext)

            mainQueueCount?.takeIf { it in 1..4 }?.let { postLowQueueNotification(it) }

            restock(prefs)

            prefs.setLastSkipReason(null)
            Result.success()
        } catch (e: CancellationException) {
            // Superseded by a newer request (ExistingWorkPolicy.REPLACE); not a failure.
            throw e
        } catch (e: Exception) {
            prefs.addRotationError(RotationError(
                RotationErrorType.SET_FAILED,
                "Failed to set wallpaper: ${e.localizedMessage ?: e.javaClass.simpleName}"
            ))
            // Only retry transient network/IO errors; permanent failures (bad file,
            // permission denied, corrupt state) should not loop indefinitely.
            if (e is java.io.IOException || e is java.net.SocketTimeoutException) {
                // The retry should still show what was lined up.
                queued?.let { prefs.queueUpNext(it.absolutePath, first = true) }
                Result.retry()
            } else {
                Result.failure()
            }
        }
    }

    /** After a change: tops up collections running low and ones that follow MyAnimeList. */
    private suspend fun restock(prefs: RotatoPreferences) {
        if (prefs.autoRefillEnabled.first()) {
            val minCount = prefs.autoRefillMinCount.first()
            try {
                FillHelper(applicationContext).autoRefillLowCollections(minCount)
                // New images only reached the pool once the app was opened.
                ScheduleReceiver.downloadForRotation(applicationContext)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                android.util.Log.e("WallpaperWorker", "autoRefill failed", e)
            }
        }

        // Collections that follow the MAL Watching list catch up every few hours.
        try {
            com.chrisalvis.rotato.data.MalWatchingSync.syncDue(applicationContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("WallpaperWorker", "Watching sync failed", e)
        }
    }

    /**
     * The pool is empty: nothing below the wallpaper change runs, which is where collections that
     * follow MyAnimeList catch up and missing files are fetched, so it would stay empty. Does that
     * here and rotates again if anything arrived.
     */
    private suspend fun restockEmptyPool(): Boolean = try {
        com.chrisalvis.rotato.data.MalWatchingSync.syncDue(applicationContext)
        val pool = File(applicationContext.filesDir, "rotato_images")
        val before = pool.list()?.size ?: 0
        ScheduleReceiver.downloadForRotation(applicationContext)
        ((pool.list()?.size ?: 0) > before).also { if (it) ScheduleReceiver.enqueueRotation(applicationContext) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.e("WallpaperWorker", "Couldn't refill the empty pool", e)
        false
    }

    private fun findActiveScheduledListIds(entries: List<ScheduleEntry>, lists: List<LocalList>): Set<String> {
        val scheduledListIds = entries.asSequence()
            .filter { it.enabled }
            .flatMap { it.listIds.asSequence() }
            .filter { it.isNotBlank() }
            .toSet()
        if (scheduledListIds.isEmpty()) return emptySet()
        return lists.filter { it.useAsRotation && it.id in scheduledListIds }.mapTo(linkedSetOf()) { it.id }
    }

    private suspend fun selectScheduledWallpaper(
        wallpapers: List<LocalWallpaperEntry>,
        shuffleMode: Boolean,
        prefs: RotatoPreferences,
        currentFullUrl: String,
    ): LocalWallpaperEntry? {
        if (wallpapers.isEmpty()) return null
        return if (shuffleMode) {
            // Don't draw what's showing now (or the last few) again while there is anything else.
            val recentStems = recentAppliedPaths(prefs, wallpapers.size).mapTo(HashSet()) { File(it).nameWithoutExtension }
            wallpapers.filter { entry ->
                (currentFullUrl.isBlank() || entry.fullUrl != currentFullUrl) && poolKeys(entry.source, entry.sourceId).none { it in recentStems }
            }.ifEmpty { wallpapers }.random()
        } else {
            wallpapers[prefs.nextInOrder("schedule", wallpapers.size)]
        }
    }

    private suspend fun resolveScheduledTargetFile(
        entry: LocalWallpaperEntry?,
        feedRepository: FeedRepository,
        imageDir: File,
        prefs: RotatoPreferences,
        authHeader: String? = null,
    ): File? {
        if (entry == null) return null
        return withContext(Dispatchers.IO) {
            when {
                entry.source == "device" && entry.fullUrl.startsWith("list_images/") -> {
                    File(applicationContext.filesDir, entry.fullUrl).takeIf { it.exists() }
                }
                entry.fullUrl.isBlank() -> null
                // Saved ahead on Wi-Fi by the offline pack: works with no signal.
                com.chrisalvis.rotato.data.OfflinePack.fileFor(applicationContext, entry) != null ->
                    com.chrisalvis.rotato.data.OfflinePack.fileFor(applicationContext, entry)
                else -> {
                    val fileName = feedRepository.downloadWallpaper(entry.sourceId, entry.fullUrl, entry.sampleUrl.ifBlank { entry.thumbUrl }, authHeader, source = entry.source)
                        ?: return@withContext null
                    if (entry.isNsfw) prefs.setFileNsfw(fileName, true)
                    imageDir.listFiles()?.firstOrNull { it.isFile && it.name == fileName }
                }
            }
        }
    }

    private fun danbooruAuthHeader(entry: LocalWallpaperEntry?, sources: List<LocalSource>): String? {
        if (entry == null) return null
        val url = entry.fullUrl
        if (!url.contains("cdn.donmai.us") && !url.contains("danbooru.donmai.us")) return null
        val src = sources.firstOrNull {
            it.pluginId.equals("DANBOORU", ignoreCase = true) &&
            it.apiKey.isNotBlank() && it.apiUser.isNotBlank()
        } ?: return null
        return "Basic ${android.util.Base64.encodeToString(
            "${src.apiUser}:${src.apiKey}".toByteArray(), android.util.Base64.NO_WRAP)}"
    }

    private suspend fun selectMainQueueFile(
        images: List<File>,
        shuffleMode: Boolean,
        currentIndex: Int,
        prefs: RotatoPreferences,
        /** Set for pools other than the main queue, which keep their own place in order. */
        orderPool: String? = null,
    ): File {
        return if (shuffleMode) {
            val wallpaperRatings = prefs.wallpaperRatings.first()
            val matched = if (prefs.matchTimeOfDay.first()) timeOfDayPool(images) else images
            // Don't draw what's showing now (or the last few) again while there is anything else.
            val recent = recentAppliedPaths(prefs, matched.size).toHashSet()
            val pool = matched.filter { it.absolutePath !in recent }.ifEmpty { matched }
            val weightedImages = buildList {
                pool.forEach { file ->
                    val weight = when ((wallpaperRatings[file.name] ?: 0).coerceIn(0, 5)) {
                        5 -> 5
                        4 -> 4
                        3 -> 3
                        2 -> 2
                        1 -> 1
                        else -> 2
                    }
                    repeat(weight) { add(file) }
                }
            }
            weightedImages.random()
        } else if (orderPool != null) {
            images[prefs.nextInOrder(orderPool, images.size)]
        } else {
            val nextIndex = currentIndex % images.size
            prefs.setCurrentIndex((nextIndex + 1) % images.size)
            images[nextIndex]
        }
    }

    /** The latest applied wallpaper paths, newest first, capped so at least one of [poolSize] stays free. */
    private suspend fun recentAppliedPaths(prefs: RotatoPreferences, poolSize: Int): List<String> {
        val count = (poolSize - 1).coerceIn(0, RECENT_AVOID_COUNT)
        if (count == 0) return emptyList()
        return prefs.appliedWallpaperPaths.first().asReversed().distinct().take(count)
    }

    /**
     * Night (8pm–7am) or dark mode: the darker images in [images]; daytime: the brighter ones.
     * Falls back to the whole pool when fewer than two images fit, so rotation never stalls.
     */
    private fun timeOfDayPool(images: List<File>): List<File> {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val darkMode = (applicationContext.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val wantDark = darkMode || hour >= 20 || hour < 7
        val looks = com.chrisalvis.rotato.data.ImageAnalysis.looksFor(applicationContext, images)
        val matching = images.filter { f ->
            val b = looks[f.name]?.brightness ?: return@filter false
            if (wantDark) b <= com.chrisalvis.rotato.data.ImageAnalysis.DARK_THRESHOLD else b > com.chrisalvis.rotato.data.ImageAnalysis.DARK_THRESHOLD
        }
        return if (matching.size >= 2) matching else images
    }

    private suspend fun maybeAutoFavoritePreviousWallpaper(
        listPrefs: LocalListsPreferences,
        autoFavoriteEnabled: Boolean,
        autoFavoriteMinutes: Int,
        lastWallpaperThumbUrl: String,
        lastWallpaperFullUrl: String,
        lastWallpaperSource: String,
        lastWallpaperSetMs: Long,
        now: Long,
    ) {
        if (!autoFavoriteEnabled || lastWallpaperSetMs <= 0L) return
        val keepThresholdMs = TimeUnit.MINUTES.toMillis(autoFavoriteMinutes.toLong().coerceAtLeast(1L))
        if (now - lastWallpaperSetMs < keepThresholdMs) return

        val wallpaper = FavoriteWallpaperReceiver.wallpaperFromUrls(
            thumbUrl = lastWallpaperThumbUrl,
            fullUrl = lastWallpaperFullUrl,
            source = lastWallpaperSource,
            isNsfw = historyFromJson(RotatoPreferences(applicationContext).historyJson.first())
                .firstOrNull { it.fullUrl == lastWallpaperFullUrl }?.isNsfw == true,
        ) ?: return
        FavoriteWallpaperReceiver.saveWallpaperToFavorites(listPrefs, wallpaper)
    }

    private fun postWallpaperSetNotification(bitmap: Bitmap, blurThumbnail: Boolean, pageUrl: String, source: String) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return

        // Tapping opens the image's page on its source site (artist, tags, related posts) when
        // there is one; local photos open Rotato.
        val sourcePage = pageUrl.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        val openIntent = PendingIntent.getActivity(
            applicationContext, 0,
            if (sourcePage != null) {
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse(sourcePage)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } else {
                Intent(applicationContext, MainActivity::class.java)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val skipIntent = PendingIntent.getBroadcast(
            applicationContext, 1,
            Intent(applicationContext, SkipWallpaperReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val favoriteIntent = PendingIntent.getBroadcast(
            applicationContext, 2,
            Intent(applicationContext, FavoriteWallpaperReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val dislikeIntent = PendingIntent.getBroadcast(
            applicationContext, 4,
            Intent(applicationContext, DislikeWallpaperReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val thumb = centerCropBitmap(bitmap, NOTIF_THUMB_W, NOTIF_THUMB_H).let { if (blurThumbnail) it.alsoBlurAndRecycle() else it }
        val bigPicture = centerCropBitmap(bitmap, NOTIF_BIG_W, NOTIF_BIG_H).let { if (blurThumbnail) it.alsoBlurAndRecycle() else it }
        val notif = NotificationCompat.Builder(applicationContext, RotatoApp.CHANNEL_WALLPAPER_SET)
            .setContentTitle("Wallpaper changed")
            .setContentText(if (sourcePage != null) "Tap to see it on ${source.replaceFirstChar { it.uppercase() }}" else "Tap to open Rotato")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setLargeIcon(thumb)
            .setStyle(NotificationCompat.BigPictureStyle().bigPicture(bigPicture))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .addAction(0, "Skip", skipIntent)
            .addAction(0, "⭐ Save", favoriteIntent)
            .addAction(0, "🚫 Block", dislikeIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        nm.notify(NOTIF_ID_WALLPAPER_SET, notif)
        thumb.recycle()
        bigPicture.recycle()
    }

    private fun postLowQueueNotification(count: Int) {
        if (count == lastLowQueueNotifCount) return
        lastLowQueueNotifCount = count
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return

        val openIntent = PendingIntent.getActivity(
            applicationContext, 3,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif = NotificationCompat.Builder(applicationContext, RotatoApp.CHANNEL_LOW_QUEUE)
            .setContentTitle("Wallpaper queue is low")
            .setContentText("Only $count photo${if (count == 1) "" else "s"} left — add more to keep rotating")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        nm.notify(NOTIF_ID_LOW_QUEUE, notif)
    }

    private fun scheduleNextRun(intervalMinutes: Long) {
        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()
        val next = OneTimeWorkRequestBuilder<WallpaperWorker>()
            .setInitialDelay(intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setInputData(workDataOf(KEY_INTERVAL_MINUTES to intervalMinutes))
            .build()
        WorkManager.getInstance(applicationContext)
            .enqueueUniqueWork(CHAIN_WORK_NAME, ExistingWorkPolicy.REPLACE, next)
    }

    companion object {
        const val KEY_INTERVAL_MINUTES = "interval_minutes"
        const val KEY_MANUAL = "manual"
        const val CHAIN_WORK_NAME = "rotato_chain"
        private const val NOTIF_ID_WALLPAPER_SET = 1001
        private const val NOTIF_ID_LOW_QUEUE = 1002
        private const val NOTIF_THUMB_W = 128
        private const val NOTIF_THUMB_H = 128
        private const val NOTIF_BIG_W = 1024
        private const val NOTIF_BIG_H = 512
        /** How many recent wallpapers shuffle steers away from. */
        private const val RECENT_AVOID_COUNT = 5

        // Only notify once per distinct count so we don't fire every rotation while queue is low.
        @Volatile private var lastLowQueueNotifCount = Int.MAX_VALUE
    }
}

private data class Duodecuple<A, B, C, D, E, F, G, H, I, J, K, L>(
    val first: A, val second: B, val third: C, val fourth: D,
    val fifth: E, val sixth: F, val seventh: G, val eighth: H,
    val ninth: I, val tenth: J, val eleventh: K, val twelfth: L,
)

private fun centerCropBitmap(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
    val srcW = src.width
    val srcH = src.height
    val srcRatio = srcW.toFloat() / srcH
    val dstRatio = targetW.toFloat() / targetH
    val cropW: Int
    val cropH: Int
    if (srcRatio > dstRatio) {
        cropH = srcH
        cropW = (srcH * dstRatio).toInt()
    } else {
        cropW = srcW
        cropH = (srcW / dstRatio).toInt()
    }
    val x = (srcW - cropW) / 2
    val y = (srcH - cropH) / 2
    val cropped = Bitmap.createBitmap(src, x, y, cropW, cropH)
    val scaled = Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
    if (cropped !== src) cropped.recycle()
    return scaled
}

/**
 * Cheap privacy blur for a notification thumbnail: downscale hard then upscale back with
 * filtering. No RenderScript/RenderEffect dependency needed for a small, disposable bitmap —
 * this just needs to obscure content, not look pretty. Recycles the receiver.
 */
private fun Bitmap.alsoBlurAndRecycle(): Bitmap {
    val downW = (width / 12).coerceAtLeast(1)
    val downH = (height / 12).coerceAtLeast(1)
    val small = Bitmap.createScaledBitmap(this, downW, downH, true)
    val blurred = Bitmap.createScaledBitmap(small, width, height, true)
    small.recycle()
    recycle()
    return blurred
}
