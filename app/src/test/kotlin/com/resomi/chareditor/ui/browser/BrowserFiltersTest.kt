package com.resomi.chareditor.ui.browser

import com.resomi.chareditor.data.local.CachedCharSummary
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.data.local.WordPriorityEntity
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.GlyphTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BrowserFiltersTest {
    @Test
    fun computePriorityQueue_excludesDraftsAndCachedWhilePreservingOverallProgress() {
        val priorities =
            listOf(
                WordPriorityEntity(code = "7684", text = "的", priorityRank = 0),
                WordPriorityEntity(code = "4E00", text = "一", priorityRank = 1),
                WordPriorityEntity(code = "6C38", text = "永", priorityRank = 2),
                WordPriorityEntity(code = "4E8C", text = "二", priorityRank = 3),
            )
        val snapshot =
            BrowserFilters.computePriorityQueue(
                priorities = priorities,
                draftCodes = setOf("4E00"),
                cachedCodes = setOf("6C38"),
                query = "4E",
            )
        assertEquals(2, snapshot.completedCount)
        assertEquals(4, snapshot.totalCount)
        assertEquals(listOf("4E8C"), snapshot.missing.map { it.code })
    }

    @Test
    fun pickRandomFromTopN_respectsTopWindowAndAvoidsCurrentCode() {
        val missing =
            listOf(
                WordPriorityEntity(code = "4E00", text = "一", priorityRank = 0),
                WordPriorityEntity(code = "4E8C", text = "二", priorityRank = 1),
                WordPriorityEntity(code = "4E09", text = "三", priorityRank = 2),
            )
        val picked =
            BrowserFilters.pickRandomFromTopN(
                missing = missing,
                topN = 2,
                excludeCode = "4E00",
                random = Random(42),
            )
        assertEquals("4E8C", picked?.code)
        assertNull(BrowserFilters.pickRandomFromTopN(emptyList()))
    }

    @Test
    fun filterCachedChars_supportsCharAndHexQueryAndExcludesUnindexedOnTagFilter() {
        val rows =
            listOf(
                CachedCharSummary(code = "6C38", text = "永", tagsCsv = "楷,優"),
                CachedCharSummary(code = "4E8C", text = "二", tagsCsv = ""),
                CachedCharSummary(code = "4E00", text = "一", tagsCsv = null),
            )
        assertEquals(listOf("6C38"), BrowserFilters.filterCachedChars(rows, query = "U+6c38").map { it.code })
        assertEquals(listOf("4E8C"), BrowserFilters.filterCachedChars(rows, query = "二").map { it.code })
        assertEquals(
            listOf("6C38"),
            BrowserFilters.filterCachedChars(rows, requiredTags = setOf(GlyphTag.KAI)).map { it.code },
        )
        assertTrue(
            BrowserFilters.filterCachedChars(rows, requiredTags = setOf(GlyphTag.XING)).isEmpty(),
        )
    }

    @Test
    fun filterDrafts_matchesAllSelectedTags() {
        val drafts =
            listOf(
                DraftEntity(
                    code = "6C38",
                    text = "永",
                    jsonBody = "{}",
                    tagsCsv = "楷,優",
                    status = CharStatus.DRAFT,
                    localContentSha256 = "sha1",
                    dirty = true,
                    updatedAt = 1L,
                ),
                DraftEntity(
                    code = "4E8C",
                    text = "二",
                    jsonBody = "{}",
                    tagsCsv = "楷",
                    status = CharStatus.READY_TO_PUBLISH,
                    localContentSha256 = "sha2",
                    dirty = true,
                    updatedAt = 2L,
                ),
            )
        assertEquals(
            listOf("6C38"),
            BrowserFilters.filterDrafts(drafts, requiredTags = setOf(GlyphTag.KAI, GlyphTag.YOU)).map { it.code },
        )
    }
}
