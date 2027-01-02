package com.chrisalvis.rotato.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Made-up pictures only: a few common tags, some rarer ones, and two that always come together. */
class SwipeTasteTest {
    private val random = Random(7)

    private fun picture(): List<String> = buildList {
        if (random.nextFloat() < 0.8f) add("1girl")
        if (random.nextFloat() < 0.5f) add("long_hair")
        if (random.nextFloat() < 0.1f) { add("rainbow"); add("sky") } else if (random.nextFloat() < 0.15f) add("sky")
        if (random.nextFloat() < 0.1f) add("umbrella")
        if (random.nextFloat() < 0.1f) add("cat")
        add("artist_${random.nextInt(500)}")
    }

    private fun model() = TasteModel().apply { sent(List(1000) { picture() }) }

    /** Someone who says yes to rainbows and no to everything else. */
    private fun TasteModel.swipeRainbows(n: Int) {
        repeat(n) { i -> picture().let { swipe("a:$i", it, "rainbow" in it) } }
    }

    private fun TasteModel.pullOf(tag: String) = tastes()[tag]?.pull ?: 0f

    @Test fun findsTheTagThatMattersNotTheOnesAroundIt() {
        val m = model().apply { swipeRainbows(80) }
        assertEquals("rainbow", m.learned().first().tag)
        assertTrue(m.pullOf("rainbow") > m.pullOf("sky"))
        assertEquals(0f, m.pullOf("1girl"), 0.3f)
    }

    @Test fun undoIsExact() {
        val m = model().apply { swipeRainbows(40) }
        val before = m.tastes()
        m.swipe("b:1", listOf("rainbow", "cat"), like = false)
        m.unswipe("b:1")
        assertEquals(before, m.tastes())
        assertEquals(40, m.swipeCount)
    }

    @Test fun aPictureCountsOnce() {
        val m = model()
        m.swipe("a:1", listOf("cat"), like = true)
        m.swipe("a:1", listOf("cat"), like = false)
        assertEquals(1, m.swipeCount)
        assertEquals(listOf("a:1"), m.likedKeys())
        m.takeBack("a:1", listOf("cat"), like = true)
        assertEquals(0, m.swipeCount)
    }

    @Test fun turningDownAndForgettingWork() {
        val m = model().apply { swipeRainbows(80) }
        val was = m.pullOf("rainbow")
        m.tune("rainbow", 1f)
        assertEquals(was + 1f, m.pullOf("rainbow"), 0.01f)
        repeat(8) { m.tune("rainbow", -1f) }
        assertEquals(-4f, m.pullOf("rainbow"), 0.01f)
        m.tune("rainbow", 1f)
        assertEquals(-3f, m.pullOf("rainbow"), 0.01f)
        m.forget("rainbow")
        assertFalse(m.learned().any { it.tag == "rainbow" })
    }

    @Test fun showsMoreOfWhatIsLiked() {
        val m = model().apply { swipeRainbows(80) }
        val picked = List(60) { List(60) { picture() }.let { it[m.nextSwipe(it, emptyList(), random)] } }
        assertTrue("${picked.count { "rainbow" in it }}", picked.count { "rainbow" in it } > 30)
    }

    @Test fun anEmptyPoolHasNothingToShow() {
        assertEquals(-1, model().nextSwipe(emptyList(), emptyList(), random))
    }
}
