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
    val isSyncingIndex: Boolean = false,
    val isSyncingFullZip: Boolean = false,
)

data class BrowserCallbacks(
    val onSyncGitHubIndex: () -> Unit = {},
    val onSyncFullZipIndex: () -> Unit = {},
    val onImportWordListClick: () -> Unit = {},
)

data class PriorityQueueSnapshot(
    val missing: List<WordPriorityEntity>,
    val completedCount: Int,
    val totalCount: Int,
)

/**
 * Pure filtering and priority-queue helpers for [CharacterBrowserPanel].
 */
object BrowserFilters {
    const val DEFAULT_RANDOM_TOP_N: Int = 50

    /**
     * Cross-references frequency-ordered [priorities] against local [draftCodes] and GitHub
     * [cachedCodes], returning overall completion progress and query-filtered missing entries.
     */
    fun computePriorityQueue(
        priorities: List<WordPriorityEntity>,
        draftCodes: Set<String>,
        cachedCodes: Set<String>,
        query: String = "",
    ): PriorityQueueSnapshot {
        val completed = HashSet<String>(draftCodes.size + cachedCodes.size)
        completed.addAll(draftCodes)
        completed.addAll(cachedCodes)

        var completedCount = 0
        val missing = ArrayList<WordPriorityEntity>()
        val normQuery = query.trim()
        for (item in priorities) {
            if (item.code in completed) {
                completedCount++
            } else if (matchesQuery(item.code, item.text, normQuery)) {
                missing.add(item)
            }
        }
        return PriorityQueueSnapshot(
            missing = missing,
            completedCount = completedCount,
            totalCount = priorities.size,
        )
    }

    /**
     * Picks a random character from the top [topN] missing priority entries, avoiding
     * [excludeCode] when alternative candidates exist.
     */
    fun pickRandomFromTopN(
        missing: List<WordPriorityEntity>,
        topN: Int = DEFAULT_RANDOM_TOP_N,
        excludeCode: String? = null,
        random: Random = Random.Default,
    ): WordPriorityEntity? {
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
     * Filters GitHub cached summaries by search [query] and locally indexed [requiredTags].
     * Unindexed entries (`tagsCsv == null`) are excluded whenever [requiredTags] is non-empty.
     */
    fun filterCachedChars(
        cached: List<CachedCharSummary>,
        query: String = "",
        requiredTags: Set<GlyphTag> = emptySet(),
    ): List<CachedCharSummary> {
        val normQuery = query.trim()
        return cached.filter { row ->
            matchesQuery(row.code, row.text, normQuery) &&
                matchesTags(row.tagsCsv, requiredTags)
        }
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
