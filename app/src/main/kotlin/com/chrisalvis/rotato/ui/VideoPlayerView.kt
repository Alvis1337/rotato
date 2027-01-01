@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.chrisalvis.rotato.ui

import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Some booru CDNs (Gelbooru) reject hotlinked requests without a Referer header and redirect
 * to a "hotlink blocked" page instead of the actual file. Coil already works around this for
 * static images via an OkHttp interceptor in RotatoApp — ExoPlayer uses its own network stack
 * and never sees that interceptor, so video playback needs the same header applied here.
 */
private fun refererFor(url: String): String? = when {
    url.contains("gelbooru.com", ignoreCase = true) -> "https://gelbooru.com/"
    else -> null
}

/**
 * Bounds how many grid-preview videos can autoplay at once. Scrolling grids can mount several
 * video tiles simultaneously (visible + lazy-layout buffer); without a cap that means that many
 * concurrent ExoPlayer instances each streaming their own video, which is a real data/battery cost.
 * Tiles that lose the race fall back to a static poster + play badge instead of live playback.
 */
object VideoPreviewLimiter {
    private const val MAX_CONCURRENT = 3
    private val active = AtomicInteger(0)

    fun tryAcquire(): Boolean {
        while (true) {
            val current = active.get()
            if (current >= MAX_CONCURRENT) return false
            if (active.compareAndSet(current, current + 1)) return true
        }
    }

    fun release() {
        active.updateAndGet { (it - 1).coerceAtLeast(0) }
    }
}

/**
 * Acquires a grid-preview playback slot for as long as this composable is in the composition
 * and [enabled] stays true. Pass `enabled = false` (e.g. autoplay previews turned off in
 * Settings) to skip acquiring a slot entirely — never returns true in that case.
 */
@Composable
fun rememberVideoPreviewSlot(enabled: Boolean): Boolean {
    var acquired by remember { mutableStateOf(false) }
    // A full-screen player needs the hardware decoders the grid previews hold; while one is
    // open, previews fall back to their posters.
    val blocked = FullscreenVideo.open > 0
    DisposableEffect(enabled, blocked) {
        acquired = enabled && !blocked && VideoPreviewLimiter.tryAcquire()
        onDispose { if (acquired) VideoPreviewLimiter.release() }
    }
    return acquired
}

/**
 * One disk cache for every player. Booru videos are short clips played on a loop; without a
 * cache each loop downloaded the whole file again, wasting data and stalling large (4K) clips
 * mid-loop on slower connections.
 */
object VideoCache {
    @Volatile private var cache: androidx.media3.datasource.cache.SimpleCache? = null

    fun get(context: android.content.Context): androidx.media3.datasource.cache.SimpleCache =
        cache ?: synchronized(this) {
            cache ?: androidx.media3.datasource.cache.SimpleCache(
                java.io.File(context.applicationContext.cacheDir, "video"),
                androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(400L * 1024 * 1024),
                androidx.media3.database.StandaloneDatabaseProvider(context.applicationContext),
            ).also { cache = it }
        }
}

/**
 * How every remote video is read, whether playing or preloading: through [VideoCache], with the
 * Referer its site wants. ExoPlayer doesn't use the app's HTTP stack, so the Never-tag gate is
 * applied here too: a blocked post's video is never requested from its site.
 */
internal fun videoDataSourceFactory(
    context: android.content.Context,
    url: String,
): androidx.media3.datasource.cache.CacheDataSource.Factory {
    val http = DefaultHttpDataSource.Factory().apply {
        refererFor(url)?.let { referer -> setDefaultRequestProperties(mapOf("Referer" to referer)) }
    }
    val gated = androidx.media3.datasource.ResolvingDataSource.Factory(http) { spec ->
        if (com.chrisalvis.rotato.data.BlockedImageGate.refuses(spec.uri.toString())) {
            throw java.io.IOException("Blocked by a Never tag")
        }
        spec
    }
    return androidx.media3.datasource.cache.CacheDataSource.Factory()
        .setCache(VideoCache.get(context))
        .setUpstreamDataSourceFactory(gated)
}

/**
 * Counts full-screen players on screen. Phones have only a few hardware video decoders; when grid
 * previews kept theirs while the viewer opened, large videos (4K60 is common on Gelbooru) fell
 * through to the software decoder, which ran out of memory: "Couldn't load video".
 */
object FullscreenVideo {
    var open by mutableIntStateOf(0)
}

/**
 * Mute choice for full-screen and feed videos, remembered across app restarts: once unmuted,
 * later videos play with sound. Players on screen follow a change straight away. Grid previews
 * never read this; they're always muted.
 */
object VideoMuteState {
    private const val PREFS = "video_sound"
    private var prefs: android.content.SharedPreferences? = null
    private var state by mutableStateOf(true)

    /** Players that show a mute button (full-screen viewer, feed) currently on screen. */
    var onScreen by mutableIntStateOf(0)

    var muted: Boolean
        get() = state
        set(value) {
            state = value
            prefs?.edit()?.putBoolean("muted", value)?.apply()
        }

    /** Volume up unmutes, for windows (dialogs) that MainActivity.onKeyDown never sees. */
    fun onVolumeKey(event: androidx.compose.ui.input.key.KeyEvent): Boolean {
        if (event.type == androidx.compose.ui.input.key.KeyEventType.KeyDown &&
            event.key == androidx.compose.ui.input.key.Key.VolumeUp && onScreen > 0 && muted
        ) muted = false
        return false
    }

    fun load(context: android.content.Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .also { state = it.getBoolean("muted", true) }
    }
}

/** Lets volume up unmute videos inside a dialog, which has its own window and key dispatch. */
@Composable
fun Modifier.volumeUpUnmutes(): Modifier {
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    return this
        .onPreviewKeyEvent(VideoMuteState::onVolumeKey)
        .focusRequester(focus)
        .focusable()
}

/** Playback speed picked with the speed button; kept for the rest of the session so the next video plays the same. */
object VideoSpeedState {
    val steps = listOf(1f, 1.5f, 2f, 0.5f)
    var speed by mutableFloatStateOf(1f)
    fun next() { speed = steps[(steps.indexOf(speed) + 1) % steps.size] }
    fun label(value: Float = speed): String =
        (if (value % 1f == 0f) value.toInt().toString() else value.toString().removePrefix("0")) + "×"
}

/** How long a video may sit loading before a slideshow stops waiting for it. */
private const val STUCK_MS = 20_000L

private fun formatDuration(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}

/**
 * Plays a video URL in a loop. Player is created/released alongside this composable's lifecycle.
 *
 * Never uses ExoPlayer's built-in [PlayerView] controller — its native bottom control bar
 * (timeline/settings) has no awareness of the app's own Compose overlays and ends up fighting
 * them for the same screen space. Instead, when [allowTapToToggle] is set, a single tap
 * play/pauses and an optional [showSeekBar]/double-tap-to-seek are drawn in Compose that we
 * fully control.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun VideoPlayerView(
    url: String,
    modifier: Modifier = Modifier,
    muted: Boolean = true,
    allowTapToToggle: Boolean = false,
    showMuteButton: Boolean = false,
    showSeekBar: Boolean = false,
    allowDoubleTapSeek: Boolean = false,
    // Callers that draw their own bottom-aligned overlay (caption/tags/actions) over the video
    // must pass that overlay's measured height here, or its touch targets will sit on top of —
    // and steal taps from — the seek bar, since both are independently BottomCenter-aligned over
    // the same full-screen area.
    seekBarBottomInset: Dp = 0.dp,
    /** Still shown (fitted) until the first video frame is on screen at its proper shape. */
    posterUrl: String? = null,
    /** A hairline of playback progress along the bottom edge, for the full-screen feed. */
    progressLine: Boolean = false,
    /** Double-tap and long-press for the caller (e.g. the feed's save and open); the tap layer would otherwise swallow them. */
    onDoubleTap: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    /**
     * Viewer mode: the caller owns its chrome and passes whether it shows. A tap then toggles it
     * (instead of play/pause); the seek bar, speed, mute and the centre play/pause and ±10 buttons
     * show only with it, and it hides itself a moment after playback starts. Holding either side
     * plays at 2× until released.
     */
    controlsVisible: Boolean = true,
    onControlsVisibleChange: ((Boolean) -> Unit)? = null,
    /** Bumped by the caller when its own chrome is touched; restarts the auto-hide countdown. */
    controlsActivity: Int = 0,
    /** Called each time the video reaches its end (it loops), e.g. for a slideshow to move on. */
    onPlayedThrough: (() -> Unit)? = null,
    /** Called when the video can't be played, or has been stuck loading for [STUCK_MS]. */
    onUnplayable: (() -> Unit)? = null,
    /** Called when playback starts, also after [onUnplayable] if the video recovers. */
    onPlaying: (() -> Unit)? = null,
    /** How far through the video playback is, 0 to 1, updated a few times a second (needs [showSeekBar] or [progressLine]). */
    onProgress: ((Float) -> Unit)? = null,
) {
    val managed = onControlsVisibleChange != null
    val showControls = !managed || controlsVisible
    val context = LocalContext.current
    remember { VideoMuteState.load(context) }
    var isMuted by remember(url) { mutableStateOf(if (showMuteButton) VideoMuteState.muted else muted) }
    // Bumped by Retry to rebuild the player after an error.
    var attempt by remember(url) { mutableIntStateOf(0) }
    val fullscreen = showSeekBar
    if (fullscreen) {
        DisposableEffect(Unit) {
            FullscreenVideo.open++
            onDispose { FullscreenVideo.open-- }
        }
    }
    val exoPlayer = remember(url, attempt) {
        // Library videos are files already on the phone: play them directly, not through the cache.
        val isLocal = url.startsWith("file:") || url.startsWith("content:") || url.startsWith("/")
        val dataSourceFactory: androidx.media3.datasource.DataSource.Factory = if (isLocal) {
            androidx.media3.datasource.DefaultDataSource.Factory(context)
        } else videoDataSourceFactory(context, url)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // If a decoder refuses to start, try the next one instead of failing playback outright.
        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(
                // A preloaded video starts once a second is ready rather than the default 2.5: the
                // preloaded part of a 4K clip can be shorter than that, and would wait anyway.
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                        androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                        if (VideoPrefetch.isWarmed(url)) 1_000 else androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                        androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                    )
                    .build()
            )
            .build()
            .apply {
                if (com.chrisalvis.rotato.BuildConfig.DEBUG) addAnalyticsListener(androidx.media3.exoplayer.util.EventLogger())
                setMediaItem(MediaItem.fromUri(url))
                repeatMode = ExoPlayer.REPEAT_MODE_ALL
                volume = if (isMuted) 0f else 1f
                playWhenReady = true
            }
    }
    if (showMuteButton) {
        DisposableEffect(Unit) {
            VideoMuteState.onScreen++
            onDispose { VideoMuteState.onScreen-- }
        }
        // Follow a change made elsewhere (another page, or the volume keys).
        LaunchedEffect(exoPlayer, VideoMuteState.muted) {
            isMuted = VideoMuteState.muted
            exoPlayer.volume = if (isMuted) 0f else 1f
        }
    }
    // Stop (and go quiet) when the app leaves the screen; pick up again on return if it was playing.
    val wasPlaying = remember(exoPlayer) { booleanArrayOf(false) }
    androidx.lifecycle.compose.LifecycleStartEffect(exoPlayer) {
        if (wasPlaying[0]) exoPlayer.play()
        wasPlaying[0] = false
        onStopOrDispose {
            runCatching {
                wasPlaying[0] = exoPlayer.playWhenReady
                exoPlayer.pause()
            }
        }
    }
    LaunchedEffect(exoPlayer) {
        // Full screen: give the grid previews a couple of frames to release their decoders first.
        if (fullscreen) repeat(2) { withFrameNanos { } }
        VideoPrefetch.handOver(url)
        exoPlayer.prepare()
    }
    var isPlaying by remember(exoPlayer) { mutableStateOf(true) }
    var isBuffering by remember(exoPlayer) { mutableStateOf(true) }
    var hasError by remember(exoPlayer) { mutableStateOf(false) }
    var positionMs by remember(exoPlayer) { mutableLongStateOf(0L) }
    var durationMs by remember(exoPlayer) { mutableLongStateOf(0L) }
    var seekFeedback by remember(exoPlayer) { mutableStateOf<Int?>(null) } // seek delta in seconds, for the transient overlay
    var userSeeking by remember(exoPlayer) { mutableStateOf(false) }
    // Holding the video plays it at 2× until the finger lifts.
    var holdingFast by remember(exoPlayer) { mutableStateOf(false) }
    // Bumped by any touch on the controls, so they stay up while being used.
    var controlsTouch by remember(exoPlayer) { mutableIntStateOf(0) }
    val holdScope = androidx.compose.runtime.rememberCoroutineScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    // The chosen speed belongs to the viewers, where its button is; elsewhere (Play, previews)
    // videos play at normal speed unless held.
    val usesChosenSpeed = managed && showSeekBar
    LaunchedEffect(exoPlayer, VideoSpeedState.speed, holdingFast, usesChosenSpeed) {
        exoPlayer.setPlaybackSpeed(if (holdingFast) 2f else if (usesChosenSpeed) VideoSpeedState.speed else 1f)
    }
    val latestControlsVisible by androidx.compose.runtime.rememberUpdatedState(controlsVisible)
    if (managed) {
        val hide by androidx.compose.runtime.rememberUpdatedState(onControlsVisibleChange)
        // Waits for real playback (not the first buffering), so nothing hides before a frame shows.
        LaunchedEffect(controlsVisible, isPlaying, isBuffering, userSeeking, controlsTouch, controlsActivity, hasError) {
            if (controlsVisible && isPlaying && !isBuffering && !userSeeking && !hasError) {
                delay(2_500)
                hide?.invoke(false)
            }
        }
        // Holding for 2× hides everything so the video is the only thing on screen.
        LaunchedEffect(holdingFast) { if (holdingFast) hide?.invoke(false) }
    }
    var draggedFraction by remember(exoPlayer) { mutableFloatStateOf(0f) }
    // The texture view paints its first frame stretched to the whole view before the player's
    // frame layout learns the video's shape, so it stays invisible until a frame has rendered
    // and a couple of layout passes have fitted it.
    var firstFrame by remember(exoPlayer) { mutableStateOf(false) }
    var videoShown by remember(exoPlayer) { mutableStateOf(false) }
    LaunchedEffect(firstFrame) {
        if (!firstFrame) return@LaunchedEffect
        repeat(2) { withFrameNanos { } }
        videoShown = true
    }

    val started by androidx.compose.runtime.rememberUpdatedState(onPlaying)
    val playedThrough by androidx.compose.runtime.rememberUpdatedState(onPlayedThrough)
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // The single item looping back to the start is the end of one full play.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) playedThrough?.invoke()
            }
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) started?.invoke()
            }
            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) durationMs = exoPlayer.duration.coerceAtLeast(0L)
            }
            override fun onRenderedFirstFrame() {
                firstFrame = true
            }
            override fun onPlayerError(error: PlaybackException) {
                hasError = true
                isBuffering = false
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    val unplayable by androidx.compose.runtime.rememberUpdatedState(onUnplayable)
    LaunchedEffect(exoPlayer, hasError, isBuffering) {
        if (!hasError) {
            if (!isBuffering) return@LaunchedEffect
            delay(STUCK_MS)
            // Paused, by the user or because the app is in the background: nothing is stuck.
            while (!exoPlayer.playWhenReady) delay(1_000)
        }
        unplayable?.invoke()
    }

    val progressCallback by androidx.compose.runtime.rememberUpdatedState(onProgress)
    if (showSeekBar || progressLine) {
        LaunchedEffect(exoPlayer) {
            while (true) {
                if (!userSeeking) positionMs = exoPlayer.currentPosition
                val total = exoPlayer.duration
                if (total > 0) progressCallback?.invoke((exoPlayer.currentPosition.toFloat() / total).coerceIn(0f, 1f))
                delay(250)
            }
        }
    }

    if (seekFeedback != null) {
        LaunchedEffect(seekFeedback) {
            delay(600)
            seekFeedback = null
        }
    }

    fun toggleMute() {
        isMuted = !isMuted
        exoPlayer.volume = if (isMuted) 0f else 1f
        if (showMuteButton) VideoMuteState.muted = isMuted
    }

    fun seekBy(deltaSeconds: Int) {
        val target = (exoPlayer.currentPosition + deltaSeconds * 1000L)
            .coerceIn(0L, durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        exoPlayer.seekTo(target)
        positionMs = target
        seekFeedback = deltaSeconds
    }

    Box(modifier = modifier.fillMaxSize()) {
        if (!videoShown && !posterUrl.isNullOrBlank()) {
            coil.compose.AsyncImage(
                model = posterUrl,
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
        AndroidView(
            modifier = Modifier.fillMaxSize().graphicsLayer { alpha = if (videoShown || hasError) 1f else 0f },
            factory = { ctx ->
                // TextureView-backed (see the layout): it moves with the window when the phone
                // unfolds and respects Compose layers, where a SurfaceView could stay black.
                (android.view.LayoutInflater.from(ctx).inflate(com.chrisalvis.rotato.R.layout.video_player_texture, null) as PlayerView).apply {
                    player = exoPlayer
                    useController = false
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                }
            },
            // The view outlives a change of url (Skip puts the next video on the same pager page),
            // so it must be pointed at the new player; otherwise it keeps the released one's last frame.
            update = { view -> if ((view as PlayerView).player !== exoPlayer) view.player = exoPlayer },
        )

        // A plain Compose node (not the AndroidView above) so the seek bar drawn later in this
        // Box correctly wins touch priority in its region. AndroidView-embedded native views
        // participate in Android's own touch dispatch ahead of Compose z-order, so attaching this
        // gesture directly to the PlayerView would let it steal taps/drags meant for the Slider.
        if (allowTapToToggle) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(exoPlayer, allowDoubleTapSeek, onDoubleTap, onLongPress, managed) {
                        detectTapGestures(
                            onPress = {
                                // Without a caller long-press, holding plays at 2× until release.
                                if (onLongPress == null) {
                                    val wasPlaying = exoPlayer.playWhenReady
                                    val fast = holdScope.launch {
                                        delay(viewConfiguration.longPressTimeoutMillis)
                                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                        exoPlayer.playWhenReady = true
                                        holdingFast = true
                                    }
                                    // finally: the gesture can be cancelled mid-hold (the page
                                    // changes, the player is rebuilt); 2× must never stick.
                                    try {
                                        tryAwaitRelease()
                                    } finally {
                                        fast.cancel()
                                        if (holdingFast) {
                                            holdingFast = false
                                            // A paused video goes back to paused after the hold.
                                            if (!wasPlaying) runCatching { exoPlayer.playWhenReady = false }
                                        }
                                    }
                                }
                            },
                            onTap = {
                                if (managed) {
                                    onControlsVisibleChange?.invoke(!latestControlsVisible)
                                } else {
                                    exoPlayer.playWhenReady = !exoPlayer.playWhenReady
                                    isPlaying = exoPlayer.playWhenReady
                                }
                            },
                            onDoubleTap = { offset ->
                                if (allowDoubleTapSeek) {
                                    if (offset.x < size.width / 2f) seekBy(-10) else seekBy(10)
                                } else onDoubleTap?.invoke()
                            },
                            // Always set, so a hold never ends in a tap; the 2× itself runs from onPress.
                            onLongPress = { onLongPress?.invoke() },
                        )
                    }
            )
        }

        if (isBuffering && !hasError) {
            CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.align(Alignment.Center).size(if (allowTapToToggle) 40.dp else 20.dp)
            )
        }

        if (hasError) {
            if (allowTapToToggle) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        Icons.Default.ErrorOutline,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier.size(40.dp)
                    )
                    Text(
                        "Couldn't load video",
                        color = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    Text(
                        "Retry",
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .background(Color.White.copy(alpha = 0.18f), CircleShape)
                            .clickable { attempt++ }
                            .padding(horizontal = 18.dp, vertical = 8.dp)
                    )
                }
            } else {
                Icon(
                    Icons.Default.ErrorOutline,
                    contentDescription = "Video unavailable",
                    tint = Color.White.copy(alpha = 0.8f),
                    modifier = Modifier.align(Alignment.Center).size(20.dp)
                )
            }
        }

        if (managed) {
            AnimatedVisibility(
                visible = controlsVisible && !hasError && !holdingFast,
                modifier = Modifier.align(Alignment.Center),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(32.dp),
                ) {
                    CentreButton(Icons.Default.Replay10, "Back 10 seconds", 52.dp) { seekBy(-10); controlsTouch++ }
                    if (isBuffering && isPlaying) {
                        Box(Modifier.size(72.dp))
                    } else {
                        CentreButton(
                            if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            if (isPlaying) "Pause" else "Play",
                            72.dp,
                        ) {
                            exoPlayer.playWhenReady = !exoPlayer.playWhenReady
                            isPlaying = exoPlayer.playWhenReady
                            controlsTouch++
                        }
                    }
                    CentreButton(Icons.Default.Forward10, "Forward 10 seconds", 52.dp) { seekBy(10); controlsTouch++ }
                }
            }
        } else if (allowTapToToggle && !isPlaying && !isBuffering && !hasError) {
            Icon(
                Icons.Default.PlayArrow,
                contentDescription = "Play",
                tint = Color.White,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(64.dp)
                    .background(Color.Black.copy(alpha = 0.4f), CircleShape)
                    .padding(12.dp)
            )
        }

        AnimatedVisibility(
            visible = holdingFast,
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 12.dp),
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text("2×", color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Icon(Icons.Default.FastForward, contentDescription = null, tint = Color.White, modifier = Modifier.padding(start = 4.dp).size(18.dp))
            }
        }

        AnimatedVisibility(
            visible = seekFeedback != null,
            modifier = Modifier.align(Alignment.Center),
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            val delta = seekFeedback ?: 0
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Icon(
                    if (delta < 0) Icons.Default.Replay10 else Icons.Default.Forward10,
                    contentDescription = null,
                    tint = Color.White
                )
                Text(
                    "${if (delta < 0) "-" else "+"}${kotlin.math.abs(delta)}s",
                    color = Color.White,
                    modifier = Modifier.padding(start = 6.dp)
                )
            }
        }

        if (showMuteButton && !(managed && showSeekBar) && showControls) {
            Icon(
                if (isMuted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                contentDescription = if (isMuted) "Unmute" else "Mute",
                tint = Color.White,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(12.dp)
                    .size(36.dp)
                    .background(Color.Black.copy(alpha = 0.4f), CircleShape)
                    .clickable { toggleMute() }
                    .padding(8.dp)
            )
        }

        if ((progressLine && !showSeekBar || managed && !showControls) && durationMs > 0) {
            androidx.compose.material3.LinearProgressIndicator(
                progress = { (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) },
                color = Color.White,
                trackColor = Color.White.copy(alpha = 0.2f),
                drawStopIndicator = {},
                gapSize = 0.dp,
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(2.dp),
            )
        }
        if (showSeekBar && showControls && durationMs > 0) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = seekBarBottomInset)
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                val shownPosition = if (userSeeking) (draggedFraction * durationMs).toLong() else positionMs
                Text(
                    formatDuration(shownPosition),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall
                )
                val seekColors = SliderDefaults.colors(
                    thumbColor = Color.White,
                    activeTrackColor = Color.White,
                    inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                )
                val seekInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                Slider(
                    value = if (userSeeking) draggedFraction else (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f),
                    onValueChange = {
                        controlsTouch++
                        userSeeking = true
                        draggedFraction = it
                    },
                    onValueChangeFinished = {
                        val target = (draggedFraction * durationMs).toLong()
                        exoPlayer.seekTo(target)
                        positionMs = target
                        userSeeking = false
                    },
                    colors = seekColors,
                    interactionSource = seekInteraction,
                    // A slim scrubber like other video players, not the tall default slider.
                    thumb = {
                        SliderDefaults.Thumb(
                            interactionSource = seekInteraction,
                            colors = seekColors,
                            thumbSize = androidx.compose.ui.unit.DpSize(14.dp, 14.dp),
                        )
                    },
                    track = { state ->
                        SliderDefaults.Track(
                            sliderState = state,
                            colors = seekColors,
                            drawStopIndicator = null,
                            thumbTrackGapSize = 0.dp,
                            modifier = Modifier.height(3.dp),
                        )
                    },
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text(
                    formatDuration(durationMs),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall
                )
                if (managed) {
                    Text(
                        VideoSpeedState.label(),
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        modifier = Modifier
                            .padding(start = 10.dp)
                            .background(Color.White.copy(alpha = 0.16f), CircleShape)
                            .clickable(onClickLabel = "Change speed") { VideoSpeedState.next(); controlsTouch++ }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                    if (showMuteButton) Icon(
                        if (isMuted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                        contentDescription = if (isMuted) "Unmute" else "Mute",
                        tint = Color.White,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .size(32.dp)
                            .background(Color.White.copy(alpha = 0.16f), CircleShape)
                            .clickable { toggleMute(); controlsTouch++ }
                            .padding(7.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CentreButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, size: Dp, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .background(Color.Black.copy(alpha = 0.5f), CircleShape)
            .clickable(onClickLabel = label, onClick = onClick)
    ) {
        Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(size * 0.45f))
    }
}
