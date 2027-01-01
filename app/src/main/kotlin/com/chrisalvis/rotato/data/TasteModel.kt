package com.chrisalvis.rotato.data

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Works out what the user likes by counting, on the phone: how often a tag is on pictures they
 * liked against how often it's on everything the sites sent. Rainbow on 64% of likes and 4% of
 * posts is a taste; "1girl" on 90% of likes and 85% of posts isn't.
 *
 * Plain counting with no network or Android in it. [TasteStore] keeps one of these for SFW and one
 * for NSFW, since what's common differs so much between them.
 */
class TasteModel {
    /** Posts the sites sent for general searches, and how many of them carried each tag. */
    private var sent = 0f
    private val sentTags = HashMap<String, Float>()
    /** Stands in for the count of a tag too rare to have kept one. */
    private var sentFloor = 0f

    private var liked = 0f
    private val likedTags = HashMap<String, Float>()
    private var disliked = 0f
    private val dislikedTags = HashMap<String, Float>()

    /** Tags the user ticked as the reason they liked (+) or disliked (-) a picture. */
    private val told = HashMap<String, Float>()

    /** Pictures already counted, so saving one and then setting it is one like. */
    private val counted = LinkedHashSet<String>()

    private var cache: Map<String, Taste>? = null

    /** [pull]: above 0 is liked, below is disliked. [share]: how much of the likes carry the tag. */
    data class Taste(val pull: Float, val share: Float)

    /** Posts from a general search, never one for the user's own liked tags: that would hide the taste. */
    fun sent(posts: List<Collection<String>>) {
        posts.forEach { tags ->
            if (tags.isEmpty()) return@forEach
            sent += 1f
            tags.forEach { sentTags[it] = sentOf(it) + 1f }
        }
        // Halving keeps the counts fresh as the sites and the user's sources change.
        if (sent > MAX_SENT) {
            sent /= 2
            sentFloor /= 2
            sentTags.entries.forEach { it.setValue(it.value / 2) }
        }
        if (sentTags.size > MAX_TAGS * 2) {
            val dropped = sentTags.entries.filter { it.key !in likedTags && it.key !in dislikedTags }
                .sortedByDescending { it.value }.drop(MAX_TAGS).map { it.key to it.value }
            dropped.forEach { (tag, n) -> sentTags.remove(tag); sentFloor = maxOf(sentFloor, n) }
        }
        cache = null
    }

    private fun sentOf(tag: String): Float = sentTags[tag] ?: sentFloor

    /** One picture liked or disliked. [key] is the picture; each counts once either way. */
    fun react(key: String, tags: Collection<String>, like: Boolean) {
        if (tags.isEmpty() || !counted.add((if (like) "+" else "-") + key)) return
        while (counted.size > MAX_COUNTED) counted.remove(counted.first())
        val counts = if (like) likedTags else dislikedTags
        if (like) liked += 1f else disliked += 1f
        tags.forEach { counts[it] = (counts[it] ?: 0f) + 1f }
        // Older likes fade so the feed follows changing taste.
        if (like && liked > MAX_REACTIONS) { liked /= 2; likedTags.halve() }
        if (!like && disliked > MAX_REACTIONS) { disliked /= 2; dislikedTags.halve() }
        cache = null
    }

    /** Takes back a like or dislike. Does nothing if it was never counted. */
    fun takeBack(key: String, tags: Collection<String>, like: Boolean) {
        if (!counted.remove((if (like) "+" else "-") + key)) return
        val counts = if (like) likedTags else dislikedTags
        if (like) liked = (liked - 1f).coerceAtLeast(0f) else disliked = (disliked - 1f).coerceAtLeast(0f)
        tags.forEach { tag ->
            val left = (counts[tag] ?: return@forEach) - 1f
            if (left > 0f) counts[tag] = left else counts.remove(tag)
        }
        cache = null
    }

    /** "source:id" of the pictures counted as liked. */
    fun likedKeys(): List<String> = counted.filter { it.startsWith("+") }.map { it.drop(1) }

    private fun HashMap<String, Float>.halve() {
        entries.forEach { it.setValue(it.value / 2) }
        entries.removeAll { it.value < 0.5f }
    }

    fun tell(tags: Collection<String>, like: Boolean) {
        tags.forEach { tag ->
            val now = ((told[tag] ?: 0f) + if (like) TOLD else -TOLD).coerceIn(-MAX_TOLD, MAX_TOLD)
            if (now == 0f) told.remove(tag) else told[tag] = now
        }
        cache = null
    }

    /** Every tag that stands out. Tags about as common in the likes as anywhere are left out. */
    fun tastes(): Map<String, Taste> = cache ?: buildMap {
        (likedTags.keys + dislikedTags.keys + told.keys).forEach { tag ->
            val pull = (lift(tag, likedTags, liked) - lift(tag, dislikedTags, disliked) + (told[tag] ?: 0f))
                .coerceIn(-MAX_PULL, MAX_PULL)
            if (pull in -MIN_PULL..MIN_PULL) return@forEach
            val share = if (liked > 0f) (likedTags[tag] ?: 0f) / liked else 0f
            // A ticked tag gets room in the feed before there are many likes to measure it by.
            put(tag, Taste(pull, if ((told[tag] ?: 0f) > 0f) maxOf(share, TOLD_SHARE) else share))
        }
    }.also { cache = it }

    /**
     * How many times more often [tag] is on these pictures than on everything sent, as a log, or 0
     * when that isn't clear yet. The low end of the likely range is used, so two umbrellas in a
     * hundred likes don't count as a taste for umbrellas.
     */
    private fun lift(tag: String, counts: Map<String, Float>, total: Float): Float {
        val n = counts[tag] ?: return 0f
        if (n < MIN_COUNT || sent < MIN_SENT) return 0f
        val p = (n / total).coerceAtMost(1f)
        val z2 = Z * Z
        val low = (p + z2 / (2 * total) - Z * sqrt(p * (1 - p) / total + z2 / (4 * total * total))) / (1 + z2 / total)
        val usual = (sentOf(tag) + 1f) / (sent + 1f)
        return if (low <= usual) 0f else ln(low / usual).coerceAtMost(MAX_LIFT)
    }

    fun clear() {
        sent = 0f; sentTags.clear(); sentFloor = 0f
        liked = 0f; likedTags.clear()
        disliked = 0f; dislikedTags.clear()
        told.clear(); counted.clear()
        cache = null
    }

    fun toJson(): JSONObject = JSONObject().apply {
        fun counts(m: Map<String, Float>) = JSONObject().also { o -> m.forEach { (k, v) -> o.put(k, v.toDouble()) } }
        put("sent", sent.toDouble()); put("sentTags", counts(sentTags)); put("sentFloor", sentFloor.toDouble())
        put("liked", liked.toDouble()); put("likedTags", counts(likedTags))
        put("disliked", disliked.toDouble()); put("dislikedTags", counts(dislikedTags))
        put("told", counts(told))
        put("counted", JSONArray(counted.toList()))
    }

    companion object {
        private const val MAX_SENT = 20_000f
        private const val MAX_TAGS = 5_000
        private const val MAX_REACTIONS = 600f
        private const val MAX_COUNTED = 3_000
        /** Posts to have seen before "more often than usual" means anything. */
        private const val MIN_SENT = 60f
        private const val MIN_COUNT = 3f
        /** 95% sure, one-sided. */
        private const val Z = 1.64f
        private const val MAX_LIFT = 3f
        private const val MIN_PULL = 0.3f
        private const val MAX_PULL = 4f
        private const val TOLD = 1.5f
        private const val MAX_TOLD = 3f
        private const val TOLD_SHARE = 0.15f

        /** Most of a batch picked for taste; the rest stays a random mix, so there's always something new. */
        const val TASTE_PART = 0.6f
        /** Most of a batch any one tag can take, however strong the taste for it. */
        private const val MAX_TAG_PART = 0.4f
        /** Chance a post that fits the dislikes is passed over. */
        private const val PASS_OVER = 0.75

        /** How well a post fits. Only its strongest few tags count, so a 60-tag post has no head start. */
        fun score(tags: Collection<String>, tastes: Map<String, Taste>): Float {
            if (tastes.isEmpty()) return 0f
            val pulls = tags.mapNotNull { tastes[it]?.pull }.sortedDescending()
            return pulls.filter { it > 0 }.take(3).sum() + pulls.filter { it < 0 }.takeLast(3).sum()
        }

        /**
         * Which of [pool]'s posts (given as their tags) to show for taste in a batch of [size].
         * Each tag's room follows its share of the likes, up to [MAX_TAG_PART]. Returns indices.
         */
        fun pick(pool: List<Collection<String>>, size: Int, tastes: Map<String, Taste>, random: Random = Random): List<Int> {
            if (tastes.values.none { it.pull > 0 }) return emptyList()
            val want = (size * TASTE_PART).toInt()
            val used = HashMap<String, Int>()
            val picked = ArrayList<Int>()
            // Noise keeps the same few top scorers from leading every time.
            val order = pool.indices.map { it to score(pool[it], tastes) }.filter { it.second > 0f }
                .map { (i, s) -> i to s - ln(-ln(random.nextDouble().coerceIn(1e-12, 1 - 1e-12))) }
                .sortedByDescending { it.second }
            for ((i, _) in order) {
                if (picked.size >= want) break
                // Counted under its most-liked tag: "rainbow" rather than "multicolored background".
                val (tag, taste) = pool[i].mapNotNull { t -> tastes[t]?.takeIf { it.pull > 0 }?.let { t to it } }
                    .maxByOrNull { it.second.share } ?: continue
                val room = ceil(size * taste.share.coerceAtMost(MAX_TAG_PART)).toInt().coerceAtLeast(1)
                val now = used[tag] ?: 0
                if (now >= room) continue
                used[tag] = now + 1
                picked += i
            }
            return picked
        }

        /** Whether a post drawn at random should be passed over because it fits the dislikes. */
        fun passOver(tags: Collection<String>, tastes: Map<String, Taste>, random: Random = Random): Boolean =
            score(tags, tastes) < 0f && random.nextDouble() < PASS_OVER

        fun fromJson(o: JSONObject): TasteModel = TasteModel().apply {
            fun counts(key: String, into: HashMap<String, Float>) {
                val m = o.optJSONObject(key) ?: return
                m.keys().forEach { k -> into[k] = m.optDouble(k, 0.0).toFloat() }
            }
            sent = o.optDouble("sent", 0.0).toFloat(); counts("sentTags", sentTags)
            sentFloor = o.optDouble("sentFloor", 0.0).toFloat()
            liked = o.optDouble("liked", 0.0).toFloat(); counts("likedTags", likedTags)
            disliked = o.optDouble("disliked", 0.0).toFloat(); counts("dislikedTags", dislikedTags)
            counts("told", told)
            o.optJSONArray("counted")?.let { a -> for (i in 0 until a.length()) counted += a.optString(i) }
        }
    }
}
