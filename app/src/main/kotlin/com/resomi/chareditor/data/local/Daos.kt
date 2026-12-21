package com.resomi.chareditor.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.resomi.chareditor.domain.model.CharStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface DraftDao {
    @Query("SELECT * FROM drafts ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<DraftEntity>>

    @Query("SELECT COUNT(*) FROM drafts WHERE status = :readyStatus")
    fun observeReadyCount(readyStatus: CharStatus = CharStatus.READY_TO_PUBLISH): Flow<Int>

    @Query("SELECT * FROM drafts WHERE code = :code")
    suspend fun getByCode(code: String): DraftEntity?

    @Query("SELECT * FROM drafts WHERE status = :status ORDER BY updatedAt ASC")
    suspend fun getByStatus(status: CharStatus): List<DraftEntity>

    @Upsert
    suspend fun upsert(draft: DraftEntity)

    @Query("DELETE FROM drafts WHERE code = :code")
    suspend fun deleteByCode(code: String)

    @Query("UPDATE drafts SET driveFileId = NULL, remoteSha256 = NULL, dirty = 1")
    suspend fun clearAllDriveSyncMetadata()
}

data class CachedCharSha(
    val code: String,
    val gitHubBlobSha: String,
    val hasJson: Boolean = true,
    val assetBlobSha: String? = null,
)

data class CachedCharSummary(
    val code: String,
    val text: String,
    val tagsCsv: String?,
    val hasJson: Boolean = true,
    val assetBlobSha: String? = null,
) {
    val hasAssetPng: Boolean
        get() = !assetBlobSha.isNullOrEmpty()
}

@Dao
interface CachedCharDao {
    @Query("SELECT code, text, tagsCsv, hasJson, assetBlobSha FROM cached_chars ORDER BY code ASC")
    fun observeSummaries(): Flow<List<CachedCharSummary>>

    @Query("SELECT code, gitHubBlobSha, hasJson, assetBlobSha FROM cached_chars")
    suspend fun getAllShas(): List<CachedCharSha>

    @Query("SELECT COUNT(*) FROM cached_chars WHERE hasJson = 1 AND tagsCsv IS NOT NULL")
    fun observeIndexedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM cached_chars WHERE hasJson = 1")
    fun observeTotalCount(): Flow<Int>

    @Query("SELECT * FROM cached_chars WHERE code = :code")
    suspend fun getByCode(code: String): CachedCharEntity?

    @Upsert
    suspend fun upsertAll(items: List<CachedCharEntity>)

    @Query("UPDATE cached_chars SET assetBlobSha = :assetBlobSha, cachedAt = :cachedAt WHERE code = :code")
    suspend fun updateAssetBlobSha(
        code: String,
        assetBlobSha: String?,
        cachedAt: Long,
    )

    @Query("DELETE FROM cached_chars WHERE code IN (:codes)")
    suspend fun deleteByCodes(codes: List<String>)
}

@Dao
interface WordPriorityDao {
    @Query("SELECT * FROM word_priorities ORDER BY priorityRank ASC")
    fun observeAllOrdered(): Flow<List<WordPriorityEntity>>

    @Query("SELECT COUNT(*) FROM word_priorities")
    suspend fun count(): Int

    @Query("DELETE FROM word_priorities")
    suspend fun clearAll()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<WordPriorityEntity>)

    @Transaction
    suspend fun replaceAll(items: List<WordPriorityEntity>) {
        clearAll()
        if (items.isNotEmpty()) {
            insertAll(items)
        }
    }
}

@Dao
interface PrBatchDao {
    @Query("SELECT * FROM pr_batches WHERE status IN (:activeStatuses) ORDER BY createdAt DESC, batchId DESC")
    fun observeActiveBatches(
        activeStatuses: List<PrBatchStatus> = listOf(PrBatchStatus.CREATING, PrBatchStatus.OPEN),
    ): Flow<List<PrBatchEntity>>

    @Query("SELECT * FROM pr_batches WHERE status IN (:statuses) ORDER BY createdAt DESC, batchId DESC")
    suspend fun getBatchesByStatuses(statuses: List<PrBatchStatus>): List<PrBatchEntity>

    @Query("SELECT * FROM pr_batch_items WHERE batchId = :batchId")
    suspend fun getItemsForBatch(batchId: Long): List<PrBatchItemEntity>

    @Query("SELECT COUNT(*) FROM pr_batches WHERE branchName = :branchName")
    suspend fun countByBranchName(branchName: String): Int

    @Query(
        """
        SELECT b.* FROM pr_batches b
        INNER JOIN pr_batch_items i ON b.batchId = i.batchId
        WHERE i.code = :code AND b.status IN (:activeStatuses)
        ORDER BY b.createdAt DESC, b.batchId DESC
        LIMIT 1
        """,
    )
    suspend fun getActiveBatchForCode(
        code: String,
        activeStatuses: List<PrBatchStatus> = listOf(PrBatchStatus.CREATING, PrBatchStatus.OPEN),
    ): PrBatchEntity?

    @Query("SELECT * FROM pr_batch_items WHERE batchId = :batchId AND cleanupStatus = :pending")
    suspend fun getPendingCleanupItems(
        batchId: Long,
        pending: CleanupStatus = CleanupStatus.PENDING,
    ): List<PrBatchItemEntity>

    @Insert
    suspend fun insertBatch(batch: PrBatchEntity): Long

    @Insert
    suspend fun insertItems(items: List<PrBatchItemEntity>)

    @Query("UPDATE pr_batches SET branchName = :branchName, commitSha = COALESCE(:commitSha, commitSha) WHERE batchId = :batchId")
    suspend fun updateBatchBranchAndCommit(
        batchId: Long,
        branchName: String,
        commitSha: String? = null,
    )

    @Query("UPDATE pr_batches SET status = :status, prNumber = COALESCE(:prNumber, prNumber) WHERE batchId = :batchId")
    suspend fun updateBatchStatus(
        batchId: Long,
        status: PrBatchStatus,
        prNumber: Int? = null,
    )

    @Query("UPDATE pr_batch_items SET cleanupStatus = :cleanupStatus WHERE batchId = :batchId AND code = :code")
    suspend fun updateItemCleanupStatus(
        batchId: Long,
        code: String,
        cleanupStatus: CleanupStatus,
    )

    @Query("DELETE FROM pr_batches WHERE batchId = :batchId")
    suspend fun deleteBatchById(batchId: Long)
}
