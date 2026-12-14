package app.hohe.keyboard.english

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeCandidatesTest {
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
    fun shortPathsGiveNoCandidates() {
        assertEquals(emptyList<String>(), dict.swipeCandidates("", 3))
        assertEquals(emptyList<String>(), dict.swipeCandidates("a", 3))
    }

    @Test
    fun resultsStartWithFirstLetterAndFollowThePathInOrder() {
        val path = "qwertyuiop"
        val results = dict.swipeCandidates(path, 5)
        for (w in results) {
            assertEquals('q', w[0])
            assertTrue("$w is not in path order", isSubsequence(w, path))
            assertTrue("$w is not a lexicon word", dict.frequency(w) > 0)
        }
    }

    @Test
    fun respectsMaxAndHasNoDuplicates() {
        val results = dict.swipeCandidates("asdfghjkl", 3)
        assertTrue(results.size <= 3)
        assertEquals(results.size, results.toSet().size)
    }

    @Test
    fun aTracedCommonWordIsFound() {
        // "the": t, h, e cross in order on the QWERTY rows, with extra letters between them.
        val results = dict.swipeCandidates("tyuhgfdsae", 10)
        assertTrue("expected 'the' in $results", results.contains("the"))
    }

    @Test
    fun exactMatchOutranksDoubledLookalike() {
        // "thee" needs a reused e, "the" uses the path exactly; "the" must come first.
        assertEquals("the", dict.swipeCandidates("the", 5).first())
    }

    @Test
    fun doubledLetterWordIsFoundFromSingleKeyEntry() {
        // A swipe over "hello" records h, e, l, o once each; the doubled l must still decode.
        val results = dict.swipeCandidates("helo", 10)
        assertEquals("hello", results.first())
    }

    @Test
    fun longerWordOutranksShortFrequentPrefix() {
        val results = dict.swipeCandidates("tyuhgfdsae", 10)
        assertTrue(results.isNotEmpty())
        assertTrue("first result ${results.first()} should be at least 3 letters", results.first().length >= 3)
    }
}
