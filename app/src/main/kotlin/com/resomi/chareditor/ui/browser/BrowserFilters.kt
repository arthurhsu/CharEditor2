package com.resomi.chareditor.ui.browser

import com.resomi.chareditor.data.local.CachedCharSummary
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.data.local.WordPriorityEntity
import com.resomi.chareditor.domain.model.GlyphTag
import kotlin.random.Random

enum class BrowserTab {
    PRIORITY,
    DRAFTS,
    GITHUB,
}

data class BrowserUiState(
    val priorities: List<WordPriorityEntity> = emptyList(),
    val cachedChars: List<CachedCharSummary> = emptyList(),
    val indexedGitHubCount: Int = 0,
    val totalGitHubCount: Int = 0,
    val assetOnlyGitHubCount: Int = 0,
    val isSyncingIndex: Boolean = false,
    val isSyncingFullZip: Boolean = false,
)

data class BrowserCallbacks(
    val onSyncGitHubIndex: () -> Unit = {},
    val onSyncFullZipIndex: () -> Unit = {},
    val onImportWordListClick: () -> Unit = {},
)

data class PriorityQueueItem(
    val code: String,
    val text: String,
    val priorityRank: Int?,
    val hasAssetPng: Boolean,
)

data class PriorityQueueSnapshot(
    val missing: List<PriorityQueueItem>,
    val pendingScanCount: Int,
    val completedCount: Int,
    val totalCount: Int,
)

/**
 * Pure filtering and priority-queue helpers for [CharacterBrowserPanel].
 */
object BrowserFilters {
    const val DEFAULT_RANDOM_TOP_N: Int = 50

    /**
     * Cross-references scanned handwriting PNGs (`assets/`), frequency-ordered [priorities]
     * (`word.txt`), local [draftCodes], and published GitHub JSON characters (`hasJson == true`).
     *
     * Prioritizes characters that ALREADY have a scanned PNG without JSON data so the artist can
     * trace them first:
     * 1. Has scanned PNG, missing JSON/draft, present in `word.txt` (by `priorityRank` ASC)
     * 2. Has scanned PNG, missing JSON/draft, not in `word.txt` (by Unicode `code` ASC)
     * 3. No scanned PNG, missing JSON/draft, present in `word.txt` (by `priorityRank` ASC)
     */
    fun computePriorityQueue(
        priorities: List<WordPriorityEntity>,
        draftCodes: Set<String>,
        cachedChars: List<CachedCharSummary>,
        query: String = "",
    ): PriorityQueueSnapshot {
        val publishedJsonCodes = HashSet<String>()
        val pendingScanChars = ArrayList<CachedCharSummary>()
        val assetPngCodes = HashSet<String>()
        for (row in cachedChars) {
            if (row.hasJson) {
                publishedJsonCodes.add(row.code)
            }
            if (row.hasAssetPng) {
                assetPngCodes.add(row.code)
                if (!row.hasJson && row.code !in draftCodes) {
                    pendingScanChars.add(row)
                }
            }
        }

        val completed = HashSet<String>(draftCodes.size + publishedJsonCodes.size)
        completed.addAll(draftCodes)
        completed.addAll(publishedJsonCodes)

        var completedCount = 0
        val normQuery = query.trim()
        val priorityCodes = HashSet<String>(priorities.size)
        val tier1ScanPriority = ArrayList<PriorityQueueItem>()
        val tier3PlainPriority = ArrayList<PriorityQueueItem>()

        for (item in priorities) {
            priorityCodes.add(item.code)
            if (item.code in completed) {
                completedCount++
            } else if (matchesQuery(item.code, item.text, normQuery)) {
                val hasScan = item.code in assetPngCodes
                val queueItem =
                    PriorityQueueItem(
                        code = item.code,
                        text = item.text,
                        priorityRank = item.priorityRank,
                        hasAssetPng = hasScan,
                    )
                if (hasScan) {
                    tier1ScanPriority.add(queueItem)
                } else {
                    tier3PlainPriority.add(queueItem)
                }
            }
        }

        val tier2ScanExtra = ArrayList<PriorityQueueItem>()
        for (scan in pendingScanChars) {
            if (scan.code !in priorityCodes && matchesQuery(scan.code, scan.text, normQuery)) {
                tier2ScanExtra.add(
                    PriorityQueueItem(
                        code = scan.code,
                        text = scan.text,
                        priorityRank = null,
                        hasAssetPng = true,
                    ),
                )
            }
        }

        tier2ScanExtra.sortBy { it.code }
        val missing = ArrayList<PriorityQueueItem>(tier1ScanPriority.size + tier2ScanExtra.size + tier3PlainPriority.size)
        missing.addAll(tier1ScanPriority)
        missing.addAll(tier2ScanExtra)
        missing.addAll(tier3PlainPriority)

        return PriorityQueueSnapshot(
            missing = missing,
            pendingScanCount = pendingScanChars.size,
            completedCount = completedCount,
            totalCount = priorities.size,
        )
    }

    /**
     * Picks a random character from the top [topN] missing priority entries, avoiding
     * [excludeCode] when alternative candidates exist.
     */
    fun pickRandomFromTopN(
        missing: List<PriorityQueueItem>,
        topN: Int = DEFAULT_RANDOM_TOP_N,
        excludeCode: String? = null,
        random: Random = Random.Default,
    ): PriorityQueueItem? {
        if (missing.isEmpty()) return null
        val window = missing.take(topN.coerceAtLeast(1))
        val pool =
            if (excludeCode != null && window.size > 1) {
                window.filter { it.code != excludeCode }.ifEmpty { window }
            } else {
                window
            }
        return pool[random.nextInt(pool.size)]
    }

    /**
     * Filters local drafts by search [query] (CJK character or hex code) and [requiredTags].
     */
    fun filterDrafts(
        drafts: List<DraftEntity>,
        query: String = "",
        requiredTags: Set<GlyphTag> = emptySet(),
    ): List<DraftEntity> {
        val normQuery = query.trim()
        return drafts.filter { draft ->
            matchesQuery(draft.code, draft.text, normQuery) &&
                matchesTags(draft.tagsCsv, requiredTags)
        }
    }

    /**
     * Filters GitHub cached summaries by search [query] and locally indexed [requiredTags],
     * ordering scanned-PNG-only entries (`hasAssetPng && !hasJson`) first so they can be traced
     * before editing existing JSON characters.
     */
    fun filterCachedChars(
        cached: List<CachedCharSummary>,
        query: String = "",
        requiredTags: Set<GlyphTag> = emptySet(),
    ): List<CachedCharSummary> {
        val normQuery = query.trim()
        val scanOnly = ArrayList<CachedCharSummary>()
        val published = ArrayList<CachedCharSummary>()
        for (row in cached) {
            if (!matchesQuery(row.code, row.text, normQuery)) continue
            if (!matchesTags(row.tagsCsv, requiredTags)) continue
            if (!row.hasJson && row.hasAssetPng) {
                scanOnly.add(row)
            } else {
                published.add(row)
            }
        }
        return scanOnly + published
    }

    internal fun matchesQuery(
        code: String,
        text: String,
        normalizedQuery: String,
    ): Boolean {
        if (normalizedQuery.isEmpty()) return true
        if (text.contains(normalizedQuery)) return true
        val hexQuery =
            when {
                normalizedQuery.startsWith("U+", ignoreCase = true) -> normalizedQuery.drop(2)
                normalizedQuery.startsWith("0x", ignoreCase = true) -> normalizedQuery.drop(2)
                else -> normalizedQuery
            }
        return hexQuery.isNotEmpty() && code.contains(hexQuery, ignoreCase = true)
    }

    private fun matchesTags(
        tagsCsv: String?,
        requiredTags: Set<GlyphTag>,
    ): Boolean {
        if (requiredTags.isEmpty()) return true
        if (tagsCsv.isNullOrEmpty()) return false
        val present =
            tagsCsv
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        return requiredTags.all { it.label in present }
    }
}
