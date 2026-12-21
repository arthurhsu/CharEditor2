package com.resomi.chareditor.data.repository

import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.WordPriorityEntity
import com.resomi.chareditor.domain.model.WordPriorityParser
import kotlinx.coroutines.flow.Flow

/**
 * Local Room store for frequency-ranked `word.txt` characters.
 */
class WordPriorityRepository(
    database: CharEditorDatabase,
) {
    private val dao = database.wordPriorityDao()

    fun observePriorities(): Flow<List<WordPriorityEntity>> = dao.observeAllOrdered()

    suspend fun count(): Int = dao.count()

    /**
     * Parses [rawText] and atomically replaces the stored priority queue.
     * Throws [IllegalArgumentException] without wiping existing entries when [rawText]
     * contains no valid BMP CJK characters (`U+4000..U+9FFF`).
     */
    suspend fun importFromText(rawText: String): Int {
        val parsed = WordPriorityParser.parse(rawText)
        require(parsed.isNotEmpty()) { "word.txt contains no valid CJK characters (U+4000-U+9FFF)" }
        val entities =
            parsed.map { item ->
                WordPriorityEntity(
                    code = item.code,
                    text = item.text,
                    priorityRank = item.priorityRank,
                )
            }
        dao.replaceAll(entities)
        return entities.size
    }
}
