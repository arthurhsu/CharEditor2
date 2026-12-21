package com.resomi.chareditor.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.resomi.chareditor.domain.model.CharStatus

enum class PrBatchStatus {
    CREATING,
    OPEN,
    MERGED,
    CLOSED,
}

enum class CleanupStatus {
    PENDING,
    DONE,
}

@Entity(
    tableName = "drafts",
    indices = [
        Index(value = ["status"]),
        Index(value = ["updatedAt"]),
    ],
)
data class DraftEntity(
    @PrimaryKey val code: String,
    val text: String,
    val jsonBody: String,
    val tagsCsv: String = "",
    val status: CharStatus,
    val localContentSha256: String,
    val dirty: Boolean,
    val driveFileId: String? = null,
    val remoteSha256: String? = null,
    val updatedAt: Long,
) {
    init {
        require(status != CharStatus.PUBLISHED) {
            "DraftEntity cannot store CharStatus.PUBLISHED (published chars have no draft row)"
        }
    }
}

@Entity(
    tableName = "cached_chars",
    // Index on tagsCsv enables index-only counting of indexed rows (tagsCsv IS NOT NULL).
    indices = [Index(value = ["tagsCsv"])],
)
data class CachedCharEntity(
    @PrimaryKey val code: String,
    val text: String,
    val gitHubBlobSha: String,
    val jsonBody: String? = null,
    val tagsCsv: String? = null,
    val cachedAt: Long,
    @ColumnInfo(defaultValue = "1")
    val hasJson: Boolean = true,
    val assetBlobSha: String? = null,
)

@Entity(
    tableName = "word_priorities",
    indices = [Index(value = ["priorityRank"])],
)
data class WordPriorityEntity(
    @PrimaryKey val code: String,
    val text: String,
    val priorityRank: Int,
)

@Entity(
    tableName = "pr_batches",
    indices = [
        Index(value = ["branchName"], unique = true),
        Index(value = ["prNumber"], unique = true),
        Index(value = ["status"]),
    ],
)
data class PrBatchEntity(
    @PrimaryKey(autoGenerate = true) val batchId: Long = 0L,
    val branchName: String,
    // Null while status == CREATING prior to GitHub commit creation.
    val commitSha: String? = null,
    val prNumber: Int? = null,
    val status: PrBatchStatus,
    val createdAt: Long,
)

@Entity(
    tableName = "pr_batch_items",
    primaryKeys = ["batchId", "code"],
    foreignKeys = [
        ForeignKey(
            entity = PrBatchEntity::class,
            parentColumns = ["batchId"],
            childColumns = ["batchId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["code"])],
)
data class PrBatchItemEntity(
    val batchId: Long,
    val code: String,
    val submittedContentSha256: String,
    val cleanupStatus: CleanupStatus,
)
