@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.chrisalvis.rotato.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.Disposable
import coil.request.ImageRequest
import com.chrisalvis.rotato.data.BlockedImageGate
import com.chrisalvis.rotato.data.RotatoPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What a viewer page will show: [still] is its picture (a video's poster), [video] what it plays. */
internal data class PreloadPage(val still: String?, val video: String?)

/** Longer than a page takes to fly past, so flicking through doesn't start a download per page. */
private const val SETTLE_MS = 150L
private const val VIDEO_BYTES = 4L * 1024 * 1024
private const val VIDEO_BYTES_DATA_SAVER = 1L * 1024 * 1024

/**
 * Gets the pages a full-size viewer is about to reach ready, in the direction the person is
 * swiping. The pager itself loads the pictures one page either side, so pictures start two away;
 * videos only stream on the page in view, so their opening seconds are fetched from the next page on.
 *
 * Everything requested goes through the Never-tag gate ([BlockedImageGate]): pictures by way of
 * the app's image loader, videos by way of [videoDataSourceFactory].
 */
@Composable
internal fun PreloadAhead(
    current: Int,
    size: Int,
    active: Boolean = true,
    /** How many pages out pictures are fetched; fewer where the viewer loads full-size originals. */
    pictureReach: Int = 3,
    pageAt: (Int) -> PreloadPage?,
) {
    val context = LocalContext.current
    val latestPageAt by rememberUpdatedState(pageAt)
    // [0] the page last seen, [1] pages gone back in a row. One step back is often a swipe that
    // didn't make it over, so it takes two before the pages behind are preloaded instead.
    val travel = remember { intArrayOf(current, 0) }
    val pictures = remember { HashMap<String, Disposable>() }
    // Compared by content, so a page removed or blocked ahead redoes this, and an unrelated change doesn't.
    val around = (-3..3).map { if (current + it in 0 until size) pageAt(current + it) else null }
    LaunchedEffect(current, around, active) {
        if (!active) return@LaunchedEffect
        if (current > travel[0]) travel[1] = 0 else if (current < travel[0]) travel[1]++
        travel[0] = current
        val direction = if (travel[1] >= 2 && current > 0) -1 else 1
        fun stills(reach: Int) = (2..reach).mapNotNull { latestPageAt(current + it * direction)?.still }
            .filter { it.startsWith("http") }
        // Straight away: a picture now next door is being loaded by the pager itself, and Coil
        // would otherwise download it twice at once.
        val near = stills(pictureReach).toSet()
        pictures.entries.removeAll { (url, request) -> (url !in near).also { if (it) request.dispose() } }
        delay(SETTLE_MS)
        val saving = context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered &&
            RotatoPreferences(context).discoverDataSaver.first()
        val reach = if (saving) 1 else 2

        VideoPrefetch.want(
            context,
            (1..reach).mapNotNull { latestPageAt(current + it * direction)?.video },
            if (saving) VIDEO_BYTES_DATA_SAVER else VIDEO_BYTES,
        )
        stills(if (saving) 2 else pictureReach)
            .filter { it !in pictures }
            .forEach { url ->
                // Only the file on disk matters here; a small decode keeps a 4K original out of memory.
                pictures[url] = context.imageLoader.enqueue(
                    ImageRequest.Builder(context)
                        .data(url)
                        .diskCacheKey(url)
                        .memoryCachePolicy(CachePolicy.DISABLED)
                        .size(128)
                        .build()
                )
            }
    }
    if (active) DisposableEffect(Unit) {
        onDispose {
            VideoPrefetch.stop()
            pictures.values.forEach { it.dispose() }
            pictures.clear()
        }
    }
}

/**
 * Puts the start of upcoming videos in [VideoCache], one at a time and nearest first, so they
 * don't compete with each other for the connection. A download for a page no longer coming up is
 * dropped; whatever it had fetched stays cached.
 */
internal object VideoPrefetch {
    private class Running(val url: String, val job: Job)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var queue: List<String> = emptyList()
    private var budget = VIDEO_BYTES
    private var running: Running? = null
    /** URL to the bytes asked for, for videos already warmed. */
    private val done = HashMap<String, Long>()

    /** Replaces what should be warmed: [urls] in order, the first [bytes] of each. */
    fun want(context: Context, urls: List<String>, bytes: Long) {
        val app = context.applicationContext
        synchronized(lock) {
            budget = bytes
            queue = urls.filter { it.startsWith("http") }.distinct()
            // One already told to stop can't be kept on, so it stays queued to be picked up again.
            running?.let { if (it.url in queue && it.job.isActive) queue = queue - it.url else it.job.cancel() }
            startNext(app)
        }
    }

    fun stop() = synchronized(lock) {
        queue = emptyList()
        running?.job?.cancel()
        Unit
    }

    /**
     * Call before playing [url]. A download still writing to the cache locks its part of the file,
     * and the player would then fetch the video past the cache, from the start. This ends the
     * download first, so the player picks up where it got to.
     */
    suspend fun handOver(url: String) {
        val job = synchronized(lock) {
            queue = queue - url
            running?.takeIf { it.url == url }?.job?.also { it.cancel() }
        } ?: return
        withTimeoutOrNull(300) { job.join() }
    }

    /** True when the start of [url] has been fetched ahead. */
    fun isWarmed(url: String): Boolean = synchronized(lock) { url in done }

    /** Call with [lock] held. */
    private fun startNext(app: Context) {
        if (running != null) return
        val url = queue.firstOrNull() ?: return
        queue = queue.drop(1)
        val bytes = budget
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                warm(app, url, bytes)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline, refused or gone: the player reports it if the person gets there.
            }
        }
        running = Running(url, job)
        job.invokeOnCompletion {
            synchronized(lock) {
                running = null
                startNext(app)
            }
        }
        job.start()
    }

    private suspend fun warm(app: Context, url: String, bytes: Long) {
        if (BlockedImageGate.refuses(url)) return
        val cache = VideoCache.get(app)
        val already = synchronized(lock) { done[url] ?: 0L }
        // The cache drops old videos on its own, so check the start is still there.
        if (already >= bytes && cache.isCached(url, 0, 1)) return
        val factory = videoDataSourceFactory(app, url)
        fetch(factory, url, 0, bytes)
        // Some MP4s keep their index after the picture data, and nothing can play without it.
        mp4IndexOffset(readStart(factory, url))?.let { if (it >= bytes) fetch(factory, url, it, 2L * 1024 * 1024) }
        synchronized(lock) {
            if (done.size > 500) done.clear()
            done[url] = bytes
        }
    }

    /** Blocks on the network, so cancelling has to go through the writer itself. */
    private suspend fun fetch(factory: CacheDataSource.Factory, url: String, from: Long, length: Long) = coroutineScope {
        val spec = DataSpec.Builder().setUri(Uri.parse(url)).setPosition(from).setLength(length).build()
        val writer = CacheWriter(factory.createDataSource(), spec, null, null)
        val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { writer.cancel() }
        }
        try {
            // Videos shorter than the budget just end early.
            writer.cache()
        } catch (e: java.io.IOException) {
            ensureActive()
            throw e
        } finally {
            canceller.cancel()
        }
    }

    private fun readStart(factory: CacheDataSource.Factory, url: String): ByteArray {
        val source = factory.createDataSource()
        val buffer = ByteArray(4096)
        var size = 0
        try {
            source.open(DataSpec.Builder().setUri(Uri.parse(url)).setLength(buffer.size.toLong()).build())
            while (size < buffer.size) {
                val n = source.read(buffer, size, buffer.size - size)
                if (n < 0) break
                size += n
            }
        } finally {
            source.close()
        }
        return buffer.copyOf(size)
    }
}

/**
 * Where an MP4's index (its "moov" box) should start when it comes after the picture data, read
 * from the [start] of the file. Null when the index comes first, or this isn't an MP4.
 */
internal fun mp4IndexOffset(start: ByteArray): Long? {
    fun number(at: Int, bytes: Int): Long {
        var value = 0L
        for (i in 0 until bytes) value = (value shl 8) or (start[at + i].toLong() and 0xFF)
        return value
    }
    var at = 0L
    while (at in 0..(start.size - 16L)) {
        val i = at.toInt()
        val type = String(start, i + 4, 4, Charsets.ISO_8859_1)
        if (at == 0L && type != "ftyp") return null
        if (type == "moov") return null
        // A size of 1 means the real one follows as 64 bits; 0 means "to the end of the file".
        val size = number(i, 4).let { if (it == 1L) number(i + 8, 8) else it }
        if (size < 8) return null
        at += size
        if (type == "mdat") return at.takeIf { it > 0 }
    }
    return null
}
