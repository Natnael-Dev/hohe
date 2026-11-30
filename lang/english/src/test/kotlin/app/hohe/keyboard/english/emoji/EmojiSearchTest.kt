package app.hohe.keyboard.english.emoji

import app.hohe.keyboard.english.TestData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiSearchTest {
    private val entries: List<EmojiEntry> by lazy {
        TestData.emojiFile
            .inputStream()
            .use { EmojiData.parse(it) }
            .entries
    }

    @Test
    fun blankQueryReturnsNothing() {
        assertEquals(emptyList<String>(), EmojiSearch.search(entries, "   "))
    }

    @Test
    fun unknownWordReturnsNothing() {
        assertEquals(emptyList<String>(), EmojiSearch.search(entries, "qqqzzzxxx"))
    }

    @Test
    fun prefixOfNameFindsEmoji() {
        val hits = EmojiSearch.search(entries, "hea")
        assertTrue(hits.contains("❤️"))
    }

    @Test
    fun everyWordMustMatch() {
        val hits = EmojiSearch.search(entries, "red heart")
        assertTrue(hits.isNotEmpty())
        // "red" alone matches many emoji; adding "heart" must narrow the list.
        val redOnly = EmojiSearch.search(entries, "red")
        assertTrue(hits.size < redOnly.size)
    }

    @Test
    fun limitIsRespected() {
        assertTrue(EmojiSearch.search(entries, "face", limit = 5).size <= 5)
    }

    @Test
    fun resultsAreDistinct() {
        val hits = EmojiSearch.search(entries, "face")
        assertEquals(hits.size, hits.distinct().size)
    }
}
