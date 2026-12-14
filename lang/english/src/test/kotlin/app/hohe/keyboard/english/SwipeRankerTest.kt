package app.hohe.keyboard.english

import app.hohe.keyboard.core.engine.SwipeTrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** QWERTY letter centres in key widths (one key = 100 px), with the usual row offsets. */
private val QWERTY: Map<Char, Pair<Float, Float>> =
    buildMap {
        "qwertyuiop".forEachIndexed { i, c -> put(c, (i * 100f) to 0f) }
        "asdfghjkl".forEachIndexed { i, c -> put(c, (50f + i * 100f) to 100f) }
        "zxcvbnm".forEachIndexed { i, c -> put(c, (150f + i * 100f) to 200f) }
    }

/** A trace that goes straight through the centres of [word], with [samples] points per segment. */
private fun idealTrace(
    word: String,
    samples: Int = 6,
    jitter: Float = 0f,
    seed: Int = 1,
): SwipeTrace {
    val rnd = Random(seed)
    val xs = ArrayList<Float>()
    val ys = ArrayList<Float>()
    val centres = word.map { QWERTY.getValue(it) }
    for (i in 0 until centres.size - 1) {
        val (ax, ay) = centres[i]
        val (bx, by) = centres[i + 1]
        for (s in 0 until samples) {
            val t = s.toFloat() / samples
            xs += ax + (bx - ax) * t + (rnd.nextFloat() * 2 - 1) * jitter
            ys += ay + (by - ay) * t + (rnd.nextFloat() * 2 - 1) * jitter
        }
    }
    val (lx, ly) = centres.last()
    xs += lx + (rnd.nextFloat() * 2 - 1) * jitter
    ys += ly + (rnd.nextFloat() * 2 - 1) * jitter
    return SwipeTrace(xs.toFloatArray(), ys.toFloatArray(), QWERTY, 100f)
}

class SwipeRankerTest {
    private val dict = TestData.dictionary

    private fun isSubsequence(
        word: String,
        path: String,
    ): Boolean {
        var i = 0
        for (c in path) if (i < word.length && word[i] == c) i++
        return i == word.length
    }

    @Test
    fun straightHToIReadsHThenI() {
        // Passing near j and u on the way is real; the letters must still start with h and end with i.
        val letters = SwipeRanker.letters(idealTrace("hi", samples = 4))
        assertTrue("letters $letters", letters.startsWith("h") && letters.endsWith("i"))
    }

    @Test
    fun fastSwipeStillReadsEveryLetter() {
        // Only one sample per segment: the reader must interpolate so no word letter is lost.
        val letters = SwipeRanker.letters(idealTrace("quick", samples = 1))
        assertTrue("letters $letters", isSubsequence("quick", letters))
    }

    @Test
    fun shapeBreaksTiesBetweenSameFrequencyWords() {
        val trace = idealTrace("hi", samples = 6)
        val ranked = SwipeRanker.rank(trace, listOf("ho", "hi", "hu"), { 100 }, 3)
        assertEquals("hi", ranked.first())
    }

    @Test
    fun idealSwipesDecodeToTheirWord() {
        for (word in listOf("hi", "the", "hello", "there", "quick")) {
            val best = TestDictEngine.swipe(dict, idealTrace(word))
            assertEquals("ideal swipe for $word", word, best)
        }
    }

    @Test
    fun jitteredSwipesStillDecodeToTheirWord() {
        for ((i, word) in listOf("hi", "the", "hello", "there", "quick").withIndex()) {
            val trace = idealTrace(word, samples = 5, jitter = 12f, seed = i + 7)
            val best = TestDictEngine.swipe(dict, trace)
            assertEquals("jittered swipe for $word", word, best)
        }
    }

    @Test
    fun resultsAreRealWordsOnly() {
        val results = TestDictEngine.swipeAll(dict, idealTrace("hello"), 5)
        assertTrue(results.isNotEmpty())
        for (w in results) assertTrue("$w is not a lexicon word", dict.frequency(w) > 0)
    }
}

/** Runs the production engine path (SwipeRanker over the dictionary pool) without the Android stack. */
private object TestDictEngine {
    fun swipe(
        d: app.hohe.keyboard.english.EnglishDictionary,
        trace: SwipeTrace,
    ): String? = swipeAll(d, trace, 1).firstOrNull()

    fun swipeAll(
        d: app.hohe.keyboard.english.EnglishDictionary,
        trace: SwipeTrace,
        max: Int,
    ): List<String> {
        val letters = SwipeRanker.letters(trace)
        val pool = d.swipeCandidates(letters, HoheEnglishEngine.SWIPE_POOL)
        return SwipeRanker.rank(trace, pool, d::frequency, max)
    }
}
