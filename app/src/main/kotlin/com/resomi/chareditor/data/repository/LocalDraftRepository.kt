package com.resomi.chareditor.data.repository

import androidx.room.withTransaction
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.flow.Flow

class CorruptedDraftException(
    val code: String,
    cause: Throwable? = null,
    message: String = "Stored draft JSON for $code is corrupted",
) : IllegalStateException(message, cause)

/**
 * Local-first repository for saving, loading, importing, deleting, and queueing character drafts.
 */
class LocalDraftRepository(
    private val database: CharEditorDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val draftDao = database.draftDao()
    private val prBatchDao = database.prBatchDao()

    fun observeDrafts(): Flow<List<DraftEntity>> = draftDao.observeAll()

    fun observeReadyCount(): Flow<Int> = draftDao.observeReadyCount()

    suspend fun getDraftEntity(code: String): DraftEntity? = draftDao.getByCode(code.trim().uppercase())

    suspend fun hasActivePr(code: String): Boolean = prBatchDao.getActiveBatchForCode(code.trim().uppercase()) != null

    /**
     * Loads and decodes the stored draft for [code]. Throws [CorruptedDraftException] if stored JSON
     * cannot be decoded or its embedded code mismatches [code].
     */
    suspend fun loadDraft(code: String): Character? {
        val normalized = code.trim().uppercase()
        val entity = draftDao.getByCode(normalized) ?: return null
        val decoded =
            try {
                CharacterJsonCodec.decode(entity.jsonBody)
            } catch (e: Exception) {
                throw CorruptedDraftException(code = entity.code, cause = e)
            }
        if (decoded.code != entity.code) {
            throw CorruptedDraftException(
                code = entity.code,
                message = "Stored draft code mismatch: expected ${entity.code}, got ${decoded.code}",
            )
        }
        return decoded
    }

    /**
     * Persists [character] as a local `DRAFT` (`dirty = true`) while preserving existing Drive
     * sync metadata (`driveFileId`, `remoteSha256`) and any open `PrBatchItemEntity` records.
     * Short-circuits without mutating status or `dirty` when canonical content is unchanged.
     */
    suspend fun saveDraft(character: Character): DraftEntity {
        val canonicalJson = CharacterJsonCodec.encode(character)
        val sha256 = CharacterJsonCodec.sha256Hex(canonicalJson.toByteArray(Charsets.UTF_8))
        val tagsCsv =
            character.glyphs
                .flatMap { it.tags }
                .distinct()
                .joinToString(",")
        return database.withTransaction {
            val existing = draftDao.getByCode(character.code)
            if (existing != null && existing.localContentSha256 == sha256) {
                return@withTransaction existing
            }
            val updated =
                DraftEntity(
                    code = character.code,
                    text = character.text,
                    jsonBody = canonicalJson,
                    tagsCsv = tagsCsv,
                    status = CharStatus.DRAFT,
                    localContentSha256 = sha256,
                    dirty = true,
                    driveFileId = existing?.driveFileId,
                    remoteSha256 = existing?.remoteSha256,
                    updatedAt = clock(),
                )
            draftDao.upsert(updated)
            updated
        }
    }

    /**
     * Transitions a local draft strictly between `DRAFT` and `READY_TO_PUBLISH`.
     * Rejects (`false`) missing drafts, `PR_OPEN` drafts, and (when [ready] is `true`) any
     * character already referenced by an active (`CREATING` or `OPEN`) PR batch.
     */
    suspend fun setReadyToPublish(
        code: String,
        ready: Boolean,
    ): Boolean {
        val normalized = code.trim().uppercase()
        return database.withTransaction {
            val existing = draftDao.getByCode(normalized) ?: return@withTransaction false
            if (existing.status != CharStatus.DRAFT && existing.status != CharStatus.READY_TO_PUBLISH) {
                return@withTransaction false
            }
            if (ready && prBatchDao.getActiveBatchForCode(normalized) != null) {
                return@withTransaction false
            }
            val nextStatus = if (ready) CharStatus.READY_TO_PUBLISH else CharStatus.DRAFT
            if (existing.status == nextStatus) return@withTransaction true
            draftDao.upsert(
                existing.copy(
                    status = nextStatus,
                    updatedAt = clock(),
                ),
            )
            true
        }
    }

    /**
     * Deletes a local draft unless it belongs to an active (`CREATING` or `OPEN`) PR batch.
     * Note: Phase 3C Drive sync deletes remote `stage/` files online prior to clearing local rows.
     */
    suspend fun deleteDraft(code: String): Boolean {
        val normalized = code.trim().uppercase()
        return database.withTransaction {
            if (prBatchDao.getActiveBatchForCode(normalized) != null) {
                return@withTransaction false
            }
            draftDao.deleteByCode(normalized)
            true
        }
    }

    suspend fun importJson(rawJson: String): Character {
        val decoded = CharacterJsonCodec.decode(rawJson)
        saveDraft(decoded)
        return decoded
    }
}
