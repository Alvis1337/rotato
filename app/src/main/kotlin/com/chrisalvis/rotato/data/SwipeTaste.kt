package com.chrisalvis.rotato.data

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Learns from the Swipe screen, where every picture gets a yes or a no.
 *
 * [TasteModel]'s counting compares likes with what the sites send. That's fair for likes picked out
 * of a general mix, but the Swipe screen chooses what it shows: once it shows rainbows often, many
 * likes are rainbows whether or not they're liked more than the rest. So swipes are fitted together
 * instead (a logistic regression): each tag gets the pull that best explains the yeses and noes,
 * given the other tags on the same pictures. Credit goes to "rainbow" rather than to everything
 * that happened to be next to it.
 *
 * Common tags say little and count for little ([weightOf]), and a tag needs several swipes that
 * agree before it pulls much. No network or Android in here.
 */
class SwipeTaste {
    private class Swipe(val key: String, val tags: List<String>, val like: Boolean)

    /** Oldest first. Kept whole, so undoing a swipe or forgetting a tag is exact. */
    private val log = ArrayDeque<Swipe>()

    val size: Int get() = log.size

    /** What the swipes say. [spread] is how unsure each [pull] still is. */
    class Fit(private val pulls: Map<String, Double>, private val spreads: Map<String, Double>) {
        fun pull(tag: String): Double = pulls[tag] ?: 0.0
        fun spread(tag: String): Double = spreads[tag] ?: PRIOR_SPREAD
        val tags: Set<String> get() = pulls.keys
    }

    fun add(key: String, tags: Collection<String>, like: Boolean): Boolean {
        if (tags.isEmpty() || has(key)) return false
        log.addLast(Swipe(key, tags.distinct(), like))
        while (log.size > MAX_SWIPES) log.removeFirst()
        return true
    }

    fun has(key: String): Boolean = log.any { it.key == key }
    fun keys(): List<String> = log.map { it.key }
    fun remove(key: String, like: Boolean): Boolean = log.removeAll { it.key == key && it.like == like }
    fun likedKeys(): List<String> = log.filter { it.like }.map { it.key }

    fun forget(tag: String) {
        for (i in log.indices) {
            val s = log[i]
            if (tag in s.tags) log[i] = Swipe(s.key, s.tags - tag, s.like)
        }
    }

    fun clear() = log.clear()

    /** How many of the swiped pictures with [tag] were liked, out of how many. */
    fun tally(): Map<String, Pair<Int, Int>> {
        val out = HashMap<String, Pair<Int, Int>>()
        log.forEach { s ->
            s.tags.forEach { t ->
                val (yes, all) = out[t] ?: (0 to 0)
                out[t] = (if (s.like) yes + 1 else yes) to all + 1
            }
        }
        return out
    }

    /** [usual]: how much of everything the sites send carries a tag, 0 to 1. */
    fun fit(usual: (String) -> Float): Fit {
        if (log.isEmpty()) return Fit(emptyMap(), emptyMap())
        val n = log.size
        val ids = HashMap<String, Int>()
        val names = ArrayList<String>()
        val rows = ArrayList<MutableList<Int>>()
        log.forEachIndexed { i, s ->
            s.tags.forEach { t ->
                val id = ids.getOrPut(t) { names += t; rows += ArrayList<Int>(); names.size - 1 }
                rows[id] += i
            }
        }
        val x = DoubleArray(names.size) { weightOf(usual(names[it])) }
        val w = DoubleArray(names.size)
        val curve = DoubleArray(names.size)
        val y = DoubleArray(n) { if (log[it].like) 1.0 else 0.0 }
        // Older swipes fade, so changing taste shows.
        val counts = DoubleArray(n) { exp(ln(0.5) * (n - 1 - it) / HALF_LIFE) }
        val sum = DoubleArray(n)
        var base = 0.0
        val order = names.indices.filter { x[it] > 0.0 }.sortedByDescending { rows[it].size }
        repeat(PASSES) {
            // One Newton step at a time: the starting point, then each tag given all the others.
            var g = -base / BASE_VARIANCE
            var h = 1 / BASE_VARIANCE
            for (i in 0 until n) { val p = sigmoid(sum[i]); g += counts[i] * (y[i] - p); h += counts[i] * p * (1 - p) }
            val step = (g / h).coerceIn(-1.0, 1.0)
            base += step
            for (i in 0 until n) sum[i] += step
            for (t in order) {
                var gt = -w[t] / PRIOR_VARIANCE
                var ht = 1 / PRIOR_VARIANCE
                for (i in rows[t]) {
                    val p = sigmoid(sum[i])
                    gt += counts[i] * (y[i] - p) * x[t]
                    ht += counts[i] * p * (1 - p) * x[t] * x[t]
                }
                val d = (gt / ht).coerceIn(-1.0, 1.0)
                w[t] += d
                curve[t] = ht
                for (i in rows[t]) sum[i] += d * x[t]
            }
        }
        return Fit(
            order.associate { names[it] to w[it] },
            order.associate { names[it] to 1 / sqrt(curve[it]) },
        )
    }

    fun toJson(): JSONObject {
        // Tags repeat across swipes, so each is written once and pointed at.
        val ids = LinkedHashMap<String, Int>()
        val swipes = JSONArray()
        log.forEach { s ->
            swipes.put(JSONObject().put("k", s.key).put("y", s.like).put("t", JSONArray(s.tags.map { ids.getOrPut(it) { ids.size } })))
        }
        return JSONObject().put("tags", JSONArray(ids.keys.toList())).put("swipes", swipes)
    }

    companion object {
        /** Enough to know someone by; the file stays small and fitting takes a few milliseconds. */
        private const val MAX_SWIPES = 600
        private const val HALF_LIFE = 300.0
        private const val PASSES = 12
        /** Before any swipes, a tag's pull is thought to be 0, give or take this. */
        private const val PRIOR_VARIANCE = 0.35
        private val PRIOR_SPREAD = sqrt(PRIOR_VARIANCE)
        private const val BASE_VARIANCE = 4.0

        private fun sigmoid(v: Double) = 1 / (1 + exp(-v))

        /** 1 for a tag on 2% of pictures or fewer, falling to 0 for one that's on all of them. */
        fun weightOf(usual: Float): Double =
            (ln(usual.coerceIn(1e-6f, 1f).toDouble()) / ln(0.02)).coerceIn(0.0, 1.0)

        /** Swipes at which finding things out gives way to showing what fits. */
        private const val LEARN_FIRST = 25.0
        private const val LEARN_PULL = 3.0
        private const val KNOWN_PART = 0.5
        /** One picture in this many is drawn blind, so the screen can't close in on a few tags. */
        private const val BLIND_EVERY = 8

        /**
         * Which of [pool] (given as their tags) to show next, or -1 when it's empty.
         *
         * Two things are added up. What fits, by each tag's pull so far. And what teaches: pictures
         * whose tags are still unknown and common enough to come up again. The second leads at
         * first and fades. Pictures like the [recent] ones wait their turn.
         */
        fun next(
            pool: List<Collection<String>>,
            swipes: Int,
            fit: Fit,
            usual: (String) -> Float,
            /** What's known from saves and likes elsewhere, as [TasteModel.Taste.pull]. */
            known: (String) -> Float = { 0f },
            recent: List<Collection<String>> = emptyList(),
            random: Random = Random,
        ): Int {
            if (pool.isEmpty()) return -1
            if (random.nextInt(BLIND_EVERY) == 0) return random.nextInt(pool.size)
            val seen = recent.flatten().groupingBy { it }.eachCount()
            val learn = LEARN_PULL * LEARN_FIRST / (LEARN_FIRST + swipes)
            // Per tag: what fits, what teaches, how recently it was up.
            val worth = HashMap<String, DoubleArray>()
            val scores = pool.map { tags ->
                val sum = DoubleArray(3)
                tags.forEach { t ->
                    val v = worth.getOrPut(t) {
                        val common = usual(t)
                        val x = weightOf(common)
                        val unsure = fit.spread(t) * fit.spread(t) / PRIOR_VARIANCE
                        doubleArrayOf(x * fit.pull(t) + known(t) * KNOWN_PART, x * x * unsure * sqrt(common.toDouble()), x * (seen[t] ?: 0))
                    }
                    for (i in 0..2) sum[i] += v[i]
                }
                sum
            }
            val topTaught = scores.maxOf { it[1] }.coerceAtLeast(1e-9)
            // Worked out once per picture, so the noise stays put while they're compared.
            val totals = scores.map { (fits, taught, repeats) ->
                fits.coerceIn(-4.0, 4.0) + learn * taught / topTaught - 0.1 * repeats.coerceAtMost(8.0) + random.nextDouble() * 0.3
            }
            return totals.indices.maxBy { totals[it] }
        }

        fun fromJson(o: JSONObject): SwipeTaste = SwipeTaste().apply {
            val tags = o.optJSONArray("tags") ?: return@apply
            val swipes = o.optJSONArray("swipes") ?: return@apply
            for (i in 0 until swipes.length()) {
                val s = swipes.optJSONObject(i) ?: continue
                val ts = s.optJSONArray("t") ?: continue
                log.addLast(Swipe(s.optString("k"), List(ts.length()) { tags.optString(ts.optInt(it)) }, s.optBoolean("y")))
            }
        }
    }
}
