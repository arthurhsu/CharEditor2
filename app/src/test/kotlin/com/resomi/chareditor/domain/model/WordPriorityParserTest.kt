package com.resomi.chareditor.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordPriorityParserTest {
    @Test
    fun parse_stripsBomSkipsCommentsDeduplicatesAndFiltersBmpCjk() {
        val raw =
            "\uFEFF" +
                "# Leading comment with 永 should be ignored\n" +
                "  # Indented comment with 一\n" +
                "的一是在, 123 ABC!\n" +
                "不了一人  \t\n" +
                "ExtB: \uD840\uDC00 Boundaries: \u3FFF\u4000\u9FFF\uA000\n"

        val items = WordPriorityParser.parse(raw)
        assertEquals(
            listOf("的", "一", "是", "在", "不", "了", "人", "\u4000", "\u9FFF"),
            items.map { it.text },
        )
        assertEquals(
            listOf("7684", "4E00", "662F", "5728", "4E0D", "4E86", "4EBA", "4000", "9FFF"),
            items.map { it.code },
        )
        assertEquals((0 until items.size).toList(), items.map { it.priorityRank })
    }

    @Test
    fun parse_returnsEmptyForCommentsAndNonCjkOnly() {
        assertTrue(WordPriorityParser.parse("# only comment\nhello 123").isEmpty())
        assertTrue(WordPriorityParser.parse("").isEmpty())
    }
}
