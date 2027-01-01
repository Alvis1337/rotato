package com.chrisalvis.rotato.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chrisalvis.rotato.data.AppErrorLog
import com.chrisalvis.rotato.data.LearnedTaste
import com.chrisalvis.rotato.data.TasteStore
import com.chrisalvis.rotato.data.RotatoPreferences
import com.chrisalvis.rotato.data.TagTier
import com.chrisalvis.rotato.data.TastePreferences
import com.chrisalvis.rotato.data.normalizeTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "What did you like about this?" after saving a picture, and "What didn't you like?" after hiding
 * one. Any screen can ask; [TastePromptHost], at the root of the app, shows the box.
 */
object TastePrompt {
    data class Question(
        val id: Long,
        val tags: List<String>,
        val liked: Boolean,
        val isNsfw: Boolean,
        /** Several pictures saved together. */
        val several: Boolean,
        /** Came up by itself after a save or a hide, rather than asked for. */
        val auto: Boolean,
    )

    private const val MAX_TAGS = 80

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var nextId = 0L
    private val _question = MutableStateFlow<Question?>(null)
    val question: StateFlow<Question?> = _question.asStateFlow()

    /** The Taste screen's switch for asking after a save or a hide, kept current by the host. */
    @Volatile internal var autoEnabled = true
    /** Hosts on screen; with none nothing could answer, so nothing is asked. */
    @Volatile internal var hosts = 0

    /** After a save ([liked]) or a hide. Does nothing when switched off or there are no tags. */
    fun askAfter(liked: Boolean, tags: List<String>, isNsfw: Boolean, several: Boolean = false) {
        if (autoEnabled) show(liked, tags, isNsfw, several, auto = true)
    }

    /** Asked for from a picture's details: always asks. */
    fun askLiked(tags: List<String>, isNsfw: Boolean) = show(true, tags, isNsfw, several = false, auto = false)

    private fun show(liked: Boolean, tags: List<String>, isNsfw: Boolean, several: Boolean, auto: Boolean) {
        val shown = tags.filter { it.isNotBlank() }.distinctBy(::normalizeTag).take(MAX_TAGS)
        // One at a time: a box that's already up keeps its ticks.
        if (hosts == 0 || shown.isEmpty() || _question.value != null) return
        _question.value = Question(nextId++, shown, liked, isNsfw, several, auto)
    }

    fun close() {
        _question.value = null
    }

    /** Waits for the box to go away, so an Undo isn't timed out behind it. */
    suspend fun awaitClosed() {
        question.first { it == null }
    }

    /** Files the ticked tags in the chosen taste, and teaches "For you" the same thing. */
    internal fun answer(context: Context, q: Question, picked: List<String>, toNsfw: Boolean) {
        close()
        if (picked.isEmpty()) return
        val app = context.applicationContext
        scope.launch {
            try {
                TastePreferences(app).addReasons(picked, q.liked, toNsfw)
                LearnedTaste(app).record(
                    picked,
                    if (q.liked) LearnedTaste.Signal.TOLD_LIKED else LearnedTaste.Signal.TOLD_DISLIKED,
                )
                TasteStore.tell(app, picked, q.liked, toNsfw)
                val what = if (picked.size == 1) "\"${picked.first().replace('_', ' ')}\"" else "${picked.size} tags"
                val taste = if (toNsfw) "NSFW" else "SFW"
                val text = if (q.liked) "Added $what to your $taste likes" else "Added $what to your $taste dislikes"
                withContext(Dispatchers.Main) { Toast.makeText(app, text, Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppErrorLog.log("TastePrompt", "Couldn't save taste: ${e.message}", e)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TastePromptHost() {
    val context = LocalContext.current
    val taste = remember { TastePreferences(context.applicationContext) }
    val prefs = remember { RotatoPreferences(context.applicationContext) }
    DisposableEffect(Unit) {
        TastePrompt.hosts++
        onDispose { TastePrompt.hosts-- }
    }
    LaunchedEffect(Unit) { taste.askWhyEnabled.collect { TastePrompt.autoEnabled = it } }

    val question by TastePrompt.question.collectAsStateWithLifecycle()
    val sfwTiers by taste.sfwTagTiers.collectAsStateWithLifecycle(initialValue = null)
    val nsfwTiers by taste.nsfwTagTiers.collectAsStateWithLifecycle(initialValue = null)
    val nsfwMode by prefs.nsfwMode.collectAsStateWithLifecycle(initialValue = null)
    val nsfwHidden = LocalNsfwHidden.current

    val q = question ?: return
    val sfw = sfwTiers ?: return
    val nsfw = nsfwTiers ?: return
    val nsfwOn = nsfwMode ?: return
    // Like the Taste screen, the NSFW side only exists while NSFW is on.
    val canPickTaste = nsfwOn && !nsfwHidden

    var toNsfw by rememberSaveable(q.id) { mutableStateOf(q.isNsfw && canPickTaste) }
    var picked by rememberSaveable(q.id) { mutableStateOf(listOf<String>()) }

    val chosen = remember(sfw, nsfw, toNsfw) {
        (if (toNsfw) nsfw else sfw).entries.associate { normalizeTag(it.key) to it.value }
    }
    // Never applies from either side, so a Never tag can't be ticked in one and lifted by it.
    val never = remember(sfw, nsfw) {
        (sfw.entries + nsfw.entries).filter { it.value == TagTier.NEVER }.mapTo(HashSet()) { normalizeTag(it.key) }
    }
    val isDone: (String) -> Boolean = { tag ->
        val tier = chosen[normalizeTag(tag)]
        if (q.liked) tier == TagTier.LOVE || tier == TagTier.LIKE else tier == TagTier.DISLIKE
    }
    val isOpen: (String) -> Boolean = { tag -> normalizeTag(tag) !in never && !isDone(tag) }

    // Every tag already has its answer: don't put up a box with nothing to tick.
    val pointless = remember(q.id) { q.auto && q.tags.none(isOpen) }
    if (pointless) {
        LaunchedEffect(q.id) { TastePrompt.close() }
        return
    }

    val toAdd = picked.filter(isOpen)
    AlertDialog(
        onDismissRequest = { TastePrompt.close() },
        title = {
            val these = if (q.several) "these" else "this"
            Text(if (q.liked) "What did you like about $these?" else "What didn't you like about $these?")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (q.liked) Text(
                    "For you will show more of what you tick, and My tags can search for it.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (canPickTaste) {
                    Column {
                        Text("Add to", style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = !toNsfw, onClick = { toNsfw = false }, label = { Text("SFW taste") })
                            FilterChip(selected = toNsfw, onClick = { toNsfw = true }, label = { Text("NSFW taste") })
                        }
                    }
                }
                // Posts can carry dozens of tags: these scroll, the buttons stay put.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                ) {
                    q.tags.forEach { tag ->
                        val blocked = normalizeTag(tag) in never
                        val checked = !blocked && (isDone(tag) || tag in picked)
                        FilterChip(
                            selected = checked,
                            enabled = isOpen(tag),
                            onClick = { picked = if (tag in picked) picked - tag else picked + tag },
                            label = { Text(tag.replace('_', ' ') + if (blocked) " · Never" else "") },
                            leadingIcon = {
                                Icon(
                                    if (checked) Icons.Default.CheckBox else Icons.Default.CheckBoxOutlineBlank,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { TastePrompt.answer(context, q, toAdd, toNsfw) },
                enabled = toAdd.isNotEmpty(),
            ) { Text(if (q.liked) "Add to likes" else "Add to dislikes") }
        },
        dismissButton = {
            TextButton(onClick = { TastePrompt.close() }) { Text("Not now") }
        },
    )
}
