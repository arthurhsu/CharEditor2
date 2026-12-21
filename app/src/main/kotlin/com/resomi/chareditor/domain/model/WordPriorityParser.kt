package com.resomi.chareditor.domain.model

data class WordPriorityItem(
    val code: String,
    val text: String,
    val priorityRank: Int,
)

/**
 * Pure-Kotlin parser for `word.txt` frequency lists:
 * strips an optional UTF-8 BOM, skips `#` comment lines and non-CJK text/whitespace,
 * and returns distinct BMP CJK characters (`U+4000..U+9FFF`) in first-appearance order
 * with 0-based [WordPriorityItem.priorityRank].
 */
object WordPriorityParser {
    private const val UTF8_BOM: Char = '\uFEFF'

    fun parse(rawText: String): List<WordPriorityItem> {
        val cleaned = if (rawText.startsWith(UTF8_BOM)) rawText.substring(1) else rawText
        val seen = HashSet<Int>()
        val results = mutableListOf<WordPriorityItem>()

        cleaned.lineSequence().forEach { line ->
            val trimmed = line.trimStart()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) return@forEach

            var i = 0
            while (i < line.length) {
                val cp = line.codePointAt(i)
                val step = java.lang.Character.charCount(cp)
                if (cp in Character.MIN_CJK_CODEPOINT..Character.MAX_CJK_CODEPOINT && seen.add(cp)) {
                    val ch = cp.toChar().toString()
                    results.add(
                        WordPriorityItem(
                            code = Character.codeFor(ch),
                            text = ch,
                            priorityRank = results.size,
                        ),
                    )
                }
                i += step
            }
        }
        return results
    }
}
