package com.chrisalvis.rotato

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.res.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import com.chrisalvis.rotato.data.AppErrorLog
import com.chrisalvis.rotato.data.recordDisplaySize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.debounce
import com.chrisalvis.rotato.data.dataStore
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import com.chrisalvis.rotato.worker.UnfoldWatcherService
import com.chrisalvis.rotato.data.RotatoPreferences
import okhttp3.Interceptor
import okhttp3.OkHttpClient

class RotatoApp : Application(), ImageLoaderFactory {

    /** Session-level unlocked list IDs — shared across all ViewModels. */
    val unlockedListIds = MutableStateFlow<Set<String>>(emptySet())

    /** Content filter from Settings; while on, locked collections can't be unlocked at all. */
    val nsfwHidden = MutableStateFlow(false)

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        AppErrorLog.init(this)
        createNotificationChannels()
        recordDisplaySize(this)
        // Alarms are wiped by force-stop and by revoking the exact-alarm permission; BOOT_COMPLETED
        // alone doesn't restore them in those cases. scheduleAll is idempotent.
        // Unlocked collections re-lock once the app has sat in the background for a while, so a
        // phone handed to someone later doesn't still show them.
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            private var backgroundedAt = 0L
            override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
                backgroundedAt = android.os.SystemClock.elapsedRealtime()
            }
            override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                if (backgroundedAt != 0L &&
                    android.os.SystemClock.elapsedRealtime() - backgroundedAt > RELOCK_AFTER_MS
                ) unlockedListIds.value = emptySet()
                backgroundedAt = 0L
            }
        })
        appScope.launch {
            com.chrisalvis.rotato.data.RotatoPreferences(this@RotatoApp).nsfwHidden.collect { hidden ->
                nsfwHidden.value = hidden
                if (hidden) unlockedListIds.value = emptySet()
            }
        }
        appScope.launch {
            com.chrisalvis.rotato.data.RotatoPreferences(this@RotatoApp).enhanceLowRes.collect {
                com.chrisalvis.rotato.data.enhanceLowResImages = it
            }
        }
        // Key/value backup only uploads after dataChanged(); nothing ever called it, so the
        // "Google Drive backup" setting never actually backed anything up after the first time.
        appScope.launch {
            this@RotatoApp.dataStore.data
                .drop(1)
                .debounce(30_000)
                .collect { runCatching { android.app.backup.BackupManager(this@RotatoApp).dataChanged() } }
        }
        // Collections live in their own database now, so their changes need the same nudge.
        appScope.launch {
            com.chrisalvis.rotato.data.LocalListsPreferences(this@RotatoApp).allWallpapers
                .drop(1)
                .debounce(30_000)
                .collect { runCatching { android.app.backup.BackupManager(this@RotatoApp).dataChanged() } }
        }
        appScope.launch {
            com.chrisalvis.rotato.data.LocalListsPreferences(this@RotatoApp).lists
                .drop(1)
                .debounce(30_000)
                .collect { runCatching { android.app.backup.BackupManager(this@RotatoApp).dataChanged() } }
        }
        appScope.launch {
            runCatching { com.chrisalvis.rotato.worker.ScheduleReceiver.rearmAll(this@RotatoApp) }
            UnfoldWatcherService.sync(this@RotatoApp, RotatoPreferences(this@RotatoApp).rotateOnUnfold.first())
            com.chrisalvis.rotato.data.PlaceRules.register(this@RotatoApp)
            runCatching { com.chrisalvis.rotato.worker.DailyPickWorker.sync(this@RotatoApp) }
            runCatching { com.chrisalvis.rotato.data.LearnedTaste(this@RotatoApp).dropOldScores() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Folding/unfolding swaps the active panel; remember both so rotated wallpapers
        // are sized to cover the outer and inner screens.
        recordDisplaySize(this)
    }

    override fun newImageLoader(): ImageLoader {
        // From the shared stack, whose first interceptor is the Never-tag gate: an image from a
        // post a Never tag blocked is never requested from its site.
        val client = com.chrisalvis.rotato.data.SharedHttp.base.newBuilder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val newReq = when {
                    // Gelbooru's image CDN requires a Referer header or it redirects to hotlink.php
                    host.endsWith("gelbooru.com") ->
                        req.newBuilder()
                            .header("Referer", "https://gelbooru.com/")
                            .header("User-Agent", BROWSER_UA)
                            .build()
                    host.endsWith("rule34.xxx") ->
                        req.newBuilder()
                            .header("Referer", "https://rule34.xxx/")
                            .header("User-Agent", BROWSER_UA)
                            .build()
                    // Zerochan blocks default/generic User-Agents on its CDN, same as its JSON API
                    // (see ZerochanEngine.ZEROCHAN_UA) — without this, image loads fail silently.
                    host.endsWith("zerochan.net") ->
                        req.newBuilder().header("User-Agent", "Rotato wallpaper app - alvis").build()
                    // Wikimedia answers OkHttp's default User-Agent with 403; its policy asks
                    // clients to identify themselves.
                    host.endsWith("wikimedia.org") || host.endsWith("wikipedia.org") ->
                        req.newBuilder().header("User-Agent", "Rotato/1.0 (https://github.com/Alvis1337/rotato)").build()
                    else -> req
                }
                // Booru CDNs throttle a screenful of tiles arriving at once (429/503). Back off and
                // retry a couple of times instead of leaving the tile broken.
                var response = chain.proceed(newReq)
                var attempt = 0
                while ((response.code == 429 || response.code == 503) && attempt < 2) {
                    response.close()
                    attempt++
                    try {
                        Thread.sleep(700L * attempt)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw java.io.IOException("Interrupted while retrying", e)
                    }
                    response = chain.proceed(newReq)
                }
                response
            })
            .addInterceptor(com.chrisalvis.rotato.data.ImageLoadProgress.interceptor)
            // Discover fills a whole screen of tiles from one or two hosts at once; OkHttp's
            // default of 5 requests per host left most tiles queued behind slow downloads.
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 12 })
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            // A download that only trickles never trips the read timeout; end it so it can be retried.
            .callTimeout(2, java.util.concurrent.TimeUnit.MINUTES)
            .build()
        return ImageLoader.Builder(this)
            .okHttpClient(client)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_WALLPAPER_SET,
                "Wallpaper Changed",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Shown when a new wallpaper is set by rotation" }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_LOW_QUEUE,
                "Low Wallpaper Queue",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Shown when the rotation pool is running low" }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_WORKER,
                "Wallpaper Worker",
                NotificationManager.IMPORTANCE_MIN
            ).apply { description = "Background worker for wallpaper rotation" }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_LOCKED_LIST,
                "Locked Collections",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Alert when a scheduled collection is locked" }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_FILL,
                "Collection Fill",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Progress while filling a collection from sources" }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_UNFOLD,
                "New Wallpaper On Unfold",
                NotificationManager.IMPORTANCE_MIN
            ).apply { description = "Silent notification Android requires while Rotato watches for the phone being unfolded" }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DAILY_PICK,
                "Daily Pick",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "One fresh wallpaper picked for you each day"
                setSound(null, null)
            }
        )
    }

    companion object {
        private const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        const val CHANNEL_WALLPAPER_SET = "rotato_wallpaper_set"
        const val CHANNEL_LOW_QUEUE = "rotato_low_queue"
        const val CHANNEL_WORKER = "rotato_worker"
        const val CHANNEL_LOCKED_LIST = "rotato_locked_list"
        const val CHANNEL_FILL = "rotato_fill"
        const val CHANNEL_UNFOLD = "rotato_unfold"
        const val CHANNEL_DAILY_PICK = "rotato_daily_pick"
        private const val RELOCK_AFTER_MS = 5 * 60_000L
    }
}

