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
    fun computePriorityQueue_prioritizesScannedPngsWithoutJsonBeforePlainWordList() {
        val priorities =
            listOf(
                WordPriorityEntity(code = "7684", text = "的", priorityRank = 0),
                WordPriorityEntity(code = "4E00", text = "一", priorityRank = 1),
                WordPriorityEntity(code = "6C38", text = "永", priorityRank = 2),
                WordPriorityEntity(code = "4E8C", text = "二", priorityRank = 3),
                WordPriorityEntity(code = "4E39", text = "丹", priorityRank = 4),
            )
        val cachedChars =
            listOf(
                // Published JSON (completed)
                CachedCharSummary(code = "6C38", text = "永", tagsCsv = "楷", hasJson = true, assetBlobSha = "png6c38"),
                // Scanned PNG only, also in word.txt (Tier 1)
                CachedCharSummary(code = "4E39", text = "丹", tagsCsv = null, hasJson = false, assetBlobSha = "png4e39"),
                // Scanned PNG only, NOT in word.txt (Tier 2)
                CachedCharSummary(code = "4E4E", text = "乎", tagsCsv = null, hasJson = false, assetBlobSha = "png4e4e"),
                // Scanned PNG only, but already has a local draft (excluded from pending)
                CachedCharSummary(code = "4E00", text = "一", tagsCsv = null, hasJson = false, assetBlobSha = "png4e00"),
            )
        val snapshot =
            BrowserFilters.computePriorityQueue(
                priorities = priorities,
                draftCodes = setOf("4E00"),
                cachedChars = cachedChars,
            )

        assertEquals(2, snapshot.completedCount)
        assertEquals(5, snapshot.totalCount)
        assertEquals(2, snapshot.pendingScanCount)
        assertEquals(listOf("4E39", "4E4E", "7684", "4E8C"), snapshot.missing.map { it.code })
        assertEquals(listOf(true, true, false, false), snapshot.missing.map { it.hasAssetPng })
        assertEquals(listOf(4, null, 0, 3), snapshot.missing.map { it.priorityRank })

        // Query filtering preserves overall counts while narrowing missing rows.
        val filtered =
            BrowserFilters.computePriorityQueue(
                priorities = priorities,
                draftCodes = setOf("4E00"),
                cachedChars = cachedChars,
                query = "4E",
            )
        assertEquals(2, filtered.completedCount)
        assertEquals(2, filtered.pendingScanCount)
        assertEquals(listOf("4E39", "4E4E", "4E8C"), filtered.missing.map { it.code })
    }

    @Test
    fun computePriorityQueue_listsScannedPngsEvenWithoutWordListImported() {
        val cachedChars =
            listOf(
                CachedCharSummary(code = "4E00", text = "一", tagsCsv = "楷", hasJson = true, assetBlobSha = "png1"),
                CachedCharSummary(code = "4E39", text = "丹", tagsCsv = null, hasJson = false, assetBlobSha = "png2"),
                CachedCharSummary(code = "4E4E", text = "乎", tagsCsv = null, hasJson = false, assetBlobSha = "png3"),
            )
        val snapshot =
            BrowserFilters.computePriorityQueue(
                priorities = emptyList(),
                draftCodes = setOf("4E4E"),
                cachedChars = cachedChars,
            )

        assertEquals(0, snapshot.totalCount)
        assertEquals(1, snapshot.pendingScanCount)
        assertEquals(listOf("4E39"), snapshot.missing.map { it.code })
        assertTrue(snapshot.missing.single().hasAssetPng)
    }

    @Test
    fun pickRandomFromTopN_respectsTopWindowAndAvoidsCurrentCode() {
        val missing =
            listOf(
                PriorityQueueItem(code = "4E00", text = "一", priorityRank = 0, hasAssetPng = true),
                PriorityQueueItem(code = "4E8C", text = "二", priorityRank = 1, hasAssetPng = true),
                PriorityQueueItem(code = "4E09", text = "三", priorityRank = 2, hasAssetPng = false),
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
    fun filterCachedChars_ordersPngOnlyFirstSupportsQueryAndExcludesUnindexedOnTagFilter() {
        val rows =
            listOf(
                CachedCharSummary(code = "4E00", text = "一", tagsCsv = null, hasJson = true, assetBlobSha = "png4e00"),
                CachedCharSummary(code = "4E39", text = "丹", tagsCsv = null, hasJson = false, assetBlobSha = "png4e39"),
                CachedCharSummary(code = "4E8C", text = "二", tagsCsv = "", hasJson = true),
                CachedCharSummary(code = "6C38", text = "永", tagsCsv = "楷,優", hasJson = true),
            )
        // PNG-only rows surface before published JSON rows.
        assertEquals(listOf("4E39", "4E00", "4E8C", "6C38"), BrowserFilters.filterCachedChars(rows).map { it.code })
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
