package com.chrisalvis.rotato.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.chrisalvis.rotato.data.BrainrotWallpaper
import com.chrisalvis.rotato.data.LocalList
import com.chrisalvis.rotato.data.MediaType
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Swipe right on what you like and left on what you don't; the tags you agree on teach "For you". */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SwipeScreen(
    lists: List<LocalList>,
    /** Saves to a collection; null makes a first one. */
    onSave: (BrainrotWallpaper, LocalList?) -> Unit,
    onOpenLearned: () -> Unit,
    onOpenSources: () -> Unit,
    onNavigateBack: () -> Unit,
    vm: SwipeViewModel = viewModel(),
) {
    val cards by vm.cards.collectAsStateWithLifecycle()
    val empty by vm.empty.collectAsStateWithLifecycle()
    val count by vm.count.collectAsStateWithLifecycle()
    val lesson by vm.lesson.collectAsStateWithLifecycle()
    val canUndo by vm.canUndo.collectAsStateWithLifecycle()
    val learning by vm.learning.collectAsStateWithLifecycle()
    val blurNsfw by vm.nsfwBlurEnabled.collectAsStateWithLifecycle()
    val top = cards.firstOrNull()
    // Set by a button to throw the top card that way, the same as a drag would.
    var thrown by remember { mutableStateOf<Pair<String, Boolean?>?>(null) }
    var saveMenu by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Swipe") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
                actions = { TextButton(onClick = onOpenLearned) { Text("What it learned") } },
            )
        },
    ) { inner ->
        if (learning == false) {
            Message(
                "Learning is off, so swipes wouldn't teach For you anything.",
                "Turn on", vm::turnOnLearning, Modifier.fillMaxSize().padding(inner),
            )
            return@Scaffold
        }
        Column(
            Modifier.fillMaxSize().padding(inner).padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val width = constraints.maxWidth.toFloat()
                if (top == null) {
                    EmptyDeck(empty, vm::retry, onOpenSources)
                } else {
                    // Back to front. Keyed, so the card behind keeps its loaded picture as it comes up.
                    cards.take(3).reversed().forEach { wp ->
                        val id = "${wp.source}:${wp.id}"
                        key(id) {
                            SwipeCard(
                                wp = wp,
                                onTop = wp == top,
                                // The third card is there to load its picture, out of sight.
                                shown = wp == top || wp == cards.getOrNull(1),
                                width = width,
                                blurNsfw = blurNsfw,
                                thrown = thrown?.takeIf { it.first == id },
                                onAnswer = { like -> thrown = null; vm.answer(wp, like) },
                            )
                        }
                    }
                }
            }
            Column(
                Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(top = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                val told = lesson
                Text(
                    when {
                        told != null -> (if (told.liked) "Liking more: " else "Liking less: ") + told.tags.joinToString(", ") { it.replace('_', ' ') }
                        count == 0 -> "Right if you like it, left if you don't."
                        else -> "$count ${if (count == 1) "swipe" else "swipes"} so far"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (count < KNOWS_YOU_AT) "For you gets better from about $KNOWS_YOU_AT swipes ($count done)" else "What it learns stays on this phone",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val ready = top != null && thrown == null
            fun throwTop(like: Boolean?) { top?.let { thrown = "${it.source}:${it.id}" to like } }
            Row(
                Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = vm::undo, enabled = canUndo && thrown == null) {
                    Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo the last swipe")
                }
                FilledTonalIconButton(onClick = { throwTop(false) }, enabled = ready, modifier = Modifier.size(64.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Not for me", modifier = Modifier.size(30.dp))
                }
                FilledIconButton(onClick = { throwTop(true) }, enabled = ready, modifier = Modifier.size(64.dp)) {
                    Icon(Icons.Default.Favorite, contentDescription = "Like", modifier = Modifier.size(30.dp))
                }
                Box {
                    IconButton(onClick = { if (lists.isEmpty()) top?.let { onSave(it, null) } else saveMenu = true }, enabled = ready) {
                        Icon(Icons.Default.BookmarkBorder, contentDescription = "Save to a collection")
                    }
                    DropdownMenu(expanded = saveMenu && top != null, onDismissRequest = { saveMenu = false }) {
                        lists.forEach { list ->
                            DropdownMenuItem(text = { Text(list.name) }, onClick = { saveMenu = false; top?.let { onSave(it, list) } })
                        }
                    }
                }
            }
            TextButton(onClick = { throwTop(null) }, enabled = ready, modifier = Modifier.padding(bottom = 4.dp)) { Text("Not sure") }
        }
    }
}

/** Where testing on made-up people had the top tags mostly right. */
private const val KNOWS_YOU_AT = 40

@Composable
private fun SwipeCard(
    wp: BrainrotWallpaper,
    onTop: Boolean,
    shown: Boolean,
    width: Float,
    blurNsfw: Boolean,
    thrown: Pair<String, Boolean?>?,
    onAnswer: (Boolean?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val x = remember { Animatable(0f) }
    val fade = remember { Animatable(1f) }
    var leaving by remember { mutableStateOf(false) }
    var revealed by rememberNsfwRevealed("${wp.source}:${wp.id}")
    var failed by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    val blurred = wp.isNsfw && blurNsfw && !revealed

    suspend fun leave(like: Boolean?) {
        if (leaving) return
        leaving = true
        when (like) {
            true -> x.animateTo(width * 1.4f, tween(180))
            false -> x.animateTo(-width * 1.4f, tween(180))
            null -> fade.animateTo(0f, tween(150))
        }
        onAnswer(like)
    }
    LaunchedEffect(thrown) { if (thrown != null) leave(thrown.second) }

    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                translationX = x.value
                rotationZ = if (width > 0f) x.value / width * 12f else 0f
                alpha = if (shown) fade.value else 0f
                val scale = if (onTop) 1f else 0.95f
                scaleX = scale
                scaleY = scale
            }
            .clip(RoundedCornerShape(24.dp))
            .background(Color.Black)
            .draggable(
                state = rememberDraggableState { by -> if (!leaving) scope.launch { x.snapTo(x.value + by) } },
                orientation = Orientation.Horizontal,
                enabled = onTop && !leaving,
                onDragStopped = { speed ->
                    val at = x.value
                    // Far enough, or flicked that way.
                    val goes = abs(at) > width * 0.3f || (abs(speed) > 1_200f && at * speed > 0f && abs(at) > width * 0.05f)
                    // In the card's own scope: the drag's ends when the card stops taking drags.
                    scope.launch { if (goes) leave(at > 0f) else x.animateTo(0f) }
                },
            )
            .then(if (blurred && onTop) Modifier.clickable { revealed = true } else Modifier),
    ) {
        val url = wp.sampleUrl.takeIf { it.isNotBlank() && it != wp.fullUrl && !MediaType.isVideoUrl(it) } ?: wp.gridUrl
        // The whole picture, never cropped, over a blurred copy of itself.
        Box(Modifier.fillMaxSize().nsfwContentBlur(wp.isNsfw, blurNsfw, revealed)) {
            // Once the picture is in, so it isn't downloaded twice at the same time.
            if (loaded) AsyncImage(
                model = url, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().blur(36.dp).graphicsLayer { alpha = 0.55f },
            )
            AsyncImage(
                model = url,
                contentDescription = if (blurred) "Hidden picture" else wp.tags.take(5).joinToString(", ") { it.replace('_', ' ') },
                contentScale = ContentScale.Fit,
                onError = { failed = true },
                onSuccess = { loaded = true; failed = false },
                modifier = Modifier.fillMaxSize(),
            )
        }
        NsfwBlurLayer(wp.isNsfw, blurNsfw, revealed)
        if (failed) Text(
            "This picture didn't load. Tap Not sure to go on.",
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.Center).padding(32.dp),
        )
        if (onTop) listOf(true, false).forEach { like ->
            Text(
                if (like) "LIKE" else "NOPE",
                color = Color.White,
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier
                    .align(if (like) Alignment.TopStart else Alignment.TopEnd)
                    .padding(20.dp)
                    .graphicsLayer { alpha = ((if (like) x.value else -x.value) / (width * 0.25f)).coerceIn(0f, 1f) }
                    .background(if (like) Color(0xFF2E7D32) else Color(0xFFC62828), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun EmptyDeck(why: SwipeEmpty, onRetry: () -> Unit, onOpenSources: () -> Unit) {
    val fill = Modifier.fillMaxSize()
    when (why) {
        SwipeEmpty.LOADING -> Box(fill, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        SwipeEmpty.NO_SOURCES -> Message("Add a source to get pictures to swipe on.", "Sources", onOpenSources, fill)
        SwipeEmpty.NO_TAGGED_SOURCES ->
            Message("None of the sources you have on send tags, and tags are what this learns from. Turn on a booru or Zerochan.", "Sources", onOpenSources, fill)
        SwipeEmpty.WIFI_ONLY -> Message("Discover is set to Wi-Fi only, and you're not on Wi-Fi.", "Try again", onRetry, fill)
        SwipeEmpty.UNREACHABLE -> Message("Couldn't reach your sources.", "Try again", onRetry, fill)
        SwipeEmpty.RAN_OUT -> Message("No new pictures match your filters right now.", "Try again", onRetry, fill)
    }
}

@Composable
private fun Message(text: String, action: String, onAction: () -> Unit, modifier: Modifier) {
    Column(
        modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Text(text, textAlign = TextAlign.Center)
        Button(onClick = onAction) { Text(action) }
    }
}
