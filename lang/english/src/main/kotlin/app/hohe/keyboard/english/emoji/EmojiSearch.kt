package app.hohe.keyboard.english.emoji

/**
 * Offline emoji search over the bundled CLDR English names and keywords.
 *
 * Every query word must match the start of some word in an emoji's name or keywords
 * (so "red heart" finds ❤️ and "hea" finds it too). Name matches rank above keyword
 * matches. Ties keep catalogue order, so results are stable between keystrokes.
 */
object EmojiSearch {
    const val DEFAULT_LIMIT: Int = 48

    fun search(
        entries: List<EmojiEntry>,
        query: String,
        limit: Int = DEFAULT_LIMIT,
    ): List<String> {
        val terms =
            query
                .trim()
                .lowercase()
                .split(' ')
                .filter { it.isNotEmpty() }
        if (terms.isEmpty() || limit <= 0) return emptyList()

        val scored = ArrayList<Pair<Int, String>>()
        for (entry in entries) {
            val nameWords = words(entry.nameEn)
            val keywordWords = entry.en.drop(1).flatMap { words(it) }
            var score = 0
            var allMatch = true
            for (term in terms) {
                when {
                    nameWords.any { it.startsWith(term) } -> score += NAME_HIT
                    keywordWords.any { it.startsWith(term) } -> score += KEYWORD_HIT
                    else -> {
                        allMatch = false
                        break
                    }
                }
            }
            if (allMatch) scored.add(score to entry.emoji)
        }
        // Stable sort: higher score first, catalogue order kept for equal scores.
        return scored
            .sortedByDescending { it.first }
            .map { it.second }
            .distinct()
            .take(limit)
    }

    private fun words(text: String): List<String> = text.lowercase().split(' ', '-', '_', ':', ',', '&').filter { it.isNotEmpty() }

    private const val NAME_HIT = 2
    private const val KEYWORD_HIT = 1
}
