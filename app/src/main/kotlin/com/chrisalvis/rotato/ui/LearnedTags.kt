package com.chrisalvis.rotato.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.chrisalvis.rotato.data.TasteModel
import kotlin.math.abs
import kotlin.math.roundToInt

private const val MAX_SHOWN = 60

/** What For you has learned, tag by tag, with a way to turn each up or down or have it forgotten. */
internal fun LazyListScope.learnedTags(
    /** Null while it's being worked out. */
    learned: List<TasteModel.Learned>?,
    /** Whether the NSFW side is showing; null hides the choice. */
    nsfwSide: Boolean?,
    onNsfwSide: (Boolean) -> Unit,
    onTune: (String, Float) -> Unit,
    onForget: (String) -> Unit,
    onSwipe: () -> Unit,
) {
    item(key = "learned-head") {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("What For you has learned", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                "Worked out on this phone from what you swipe, like, save and skip, and kept here. " +
                    "+ shows you more of a tag, − less, and the bin forgets it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (nsfwSide != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !nsfwSide, onClick = { onNsfwSide(false) }, label = { Text("SFW") })
                FilterChip(selected = nsfwSide, onClick = { onNsfwSide(true) }, label = { Text("NSFW") })
            }
            if (learned != null && learned.isEmpty()) Text("Nothing yet. Swiping teaches it fastest.")
            Button(onClick = onSwipe) { Text("Swipe to teach it") }
        }
    }
    if (learned == null) return
    section("You like", learned.filter { it.pull > 0f }, onTune, onForget)
    section("You don't", learned.filter { it.pull < 0f }, onTune, onForget)
    section("Set to neutral", learned.filter { it.pull == 0f }, onTune, onForget)
}

private fun LazyListScope.section(title: String, tags: List<TasteModel.Learned>, onTune: (String, Float) -> Unit, onForget: (String) -> Unit) {
    if (tags.isEmpty()) return
    item(key = "learned-$title") {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 16.dp, top = 12.dp))
    }
    items(tags.take(MAX_SHOWN), key = { "tag-${it.tag}" }) { t ->
        val name = t.tag.replace('_', ' ')
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                LinearProgressIndicator(
                    progress = { abs(t.pull) / TasteModel.MAX_PULL },
                    color = if (t.pull < 0f) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(t.why(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { onTune(t.tag, -1f) }, enabled = t.pull > -TasteModel.MAX_PULL) { Icon(Icons.Default.Remove, contentDescription = "Less $name") }
            IconButton(onClick = { onTune(t.tag, 1f) }, enabled = t.pull < TasteModel.MAX_PULL) { Icon(Icons.Default.Add, contentDescription = "More $name") }
            IconButton(onClick = { onForget(t.tag) }) { Icon(Icons.Default.Delete, contentDescription = "Forget $name") }
        }
    }
}

/** Where a tag's place in the list comes from, such as "On 64% of your likes, 4% of everything (16× more)". */
private fun TasteModel.Learned.why(): String {
    val parts = ArrayList<String>()
    val mine = likedShare
    val all = usualShare
    if (mine != null && all != null && all > 0f && mine > 0f) {
        val times = mine / all
        parts += "On ${percent(mine)} of your likes, ${percent(all)} of everything" + if (times >= 1.5f) " (${times.roundToInt()}× more)" else ""
    }
    if (swiped > 0) parts += "Yes on $swipedYes of $swiped swipes"
    if (byHand) parts += "Set by you"
    return parts.ifEmpty { listOf("From what you skipped or ticked") }.joinToString(" · ")
}

private fun percent(share: Float): String = if (share < 0.01f) "under 1%" else "${(share * 100).roundToInt()}%"
