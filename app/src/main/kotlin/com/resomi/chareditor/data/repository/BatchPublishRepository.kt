package com.resomi.chareditor.data.repository

import androidx.room.withTransaction
import com.resomi.chareditor.data.github.CreatePrResult
import com.resomi.chareditor.data.github.CreateRefResult
import com.resomi.chareditor.data.github.GitHubApiResult
import com.resomi.chareditor.data.github.GitHubBatchPrClient
import com.resomi.chareditor.data.github.GitTreeBlobSpec
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.CleanupStatus
import com.resomi.chareditor.data.local.PrBatchEntity
import com.resomi.chareditor.data.local.PrBatchItemEntity
import com.resomi.chareditor.data.local.PrBatchStatus
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.CharStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.random.Random

sealed interface RemoteCleanupOutcome {
    /** Remote Drive file was deleted (or already absent/trashed, or Drive is unlinked). */
    data object DeletedOrUnlinked : RemoteCleanupOutcome

    /** Remote Drive file has a newer SHA-256 than what was submitted in the PR. */
    data object RemoteModified : RemoteCleanupOutcome

    /** Transient offline/network error — keep `cleanupStatus = PENDING` to retry later. */
    data object TransientError : RemoteCleanupOutcome
}

fun interface RemoteStageCleaner {
    suspend fun verifyAndDeleteIfHashMatches(
        code: String,
        driveFileId: String?,
        submittedSha256: String,
    ): RemoteCleanupOutcome
}

sealed interface BatchPublishOutcome {
    data class Created(
        val prNumber: Int,
        val htmlUrl: String,
        val charCount: Int,
    ) : BatchPublishOutcome

    data class RecoveredExistingPr(
        val prNumber: Int,
        val htmlUrl: String,
        val charCount: Int,
    ) : BatchPublishOutcome

    data class UncertainPendingRecovery(
        val branchName: String,
        val message: String,
    ) : BatchPublishOutcome

    data class Error(
        val message: String,
    ) : BatchPublishOutcome
}

data class ReconcileSummary(
    val mergedCount: Int = 0,
    val closedCount: Int = 0,
    val recoveredCount: Int = 0,
    val cleanedDrafts: Int = 0,
    val preservedReEditedDrafts: Int = 0,
    val pendingRetries: Int = 0,
    val errors: List<String> = emptyList(),
)

/**
 * Orchestrates idempotent multi-character GitHub Batch PR publishing and post-merge/close
 * reconciliation against Room (`drafts`, `pr_batches`, `pr_batch_items`).
 */
class BatchPublishRepository(
    private val database: CharEditorDatabase,
    private val prClient: GitHubBatchPrClient,
    private val remoteStageCleaner: RemoteStageCleaner = RemoteStageCleaner { _, _, _ -> RemoteCleanupOutcome.DeletedOrUnlinked },
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val draftDao = database.draftDao()
    private val cachedCharDao = database.cachedCharDao()
    private val prBatchDao = database.prBatchDao()
    private val publishMutex = Mutex()

    fun observeActiveBatches(): Flow<List<PrBatchEntity>> = prBatchDao.observeActiveBatches()

    /**
     * Fast Room-only check indicating whether any `CREATING`, `OPEN`, or pending-cleanup
     * `MERGED` PR batch needs reconciliation (avoids Keystore/network work when idle).
     */
    suspend fun hasPendingReconciliation(): Boolean =
        withContext(ioDispatcher) {
            val active = prBatchDao.getBatchesByStatuses(listOf(PrBatchStatus.CREATING, PrBatchStatus.OPEN))
            if (active.isNotEmpty()) return@withContext true
            val merged = prBatchDao.getBatchesByStatuses(listOf(PrBatchStatus.MERGED))
            merged.any { prBatchDao.getPendingCleanupItems(it.batchId).isNotEmpty() }
        }

    /**
     * Publishes all eligible `READY_TO_PUBLISH` drafts in one atomic Git Data API commit & PR.
     * First recovers any interrupted `CREATING` batch so timeouts never create duplicate PRs.
     */
    suspend fun publishReadyBatch(token: String): BatchPublishOutcome =
        withContext(ioDispatcher) {
            publishMutex.withLock {
                // Step 0: Recover any pending CREATING batch before starting a new batch.
                val creatingBatches = prBatchDao.getBatchesByStatuses(listOf(PrBatchStatus.CREATING))
                for (pending in creatingBatches) {
                    when (val recovered = recoverCreatingBatchLocked(pending, token)) {
                        is RecoveryStep.AttachedOpen ->
                            return@withLock BatchPublishOutcome.RecoveredExistingPr(
                                prNumber = recovered.prNumber,
                                htmlUrl = recovered.htmlUrl,
                                charCount = recovered.charCount,
                            )
                        is RecoveryStep.ResolvedMerged ->
                            return@withLock BatchPublishOutcome.RecoveredExistingPr(
                                prNumber = recovered.prNumber,
                                htmlUrl = recovered.htmlUrl,
                                charCount = recovered.charCount,
                            )
                        RecoveryStep.CleanedUpOrClosed -> Unit
                        is RecoveryStep.Failed ->
                            return@withLock BatchPublishOutcome.Error(
                                "Could not verify prior batch ${pending.branchName}: ${recovered.message}",
                            )
                    }
                }

                // Step 1: Atomically snapshot eligible READY_TO_PUBLISH drafts and persist CREATING batch.
                val prepared = prepareBatchTransaction()
                if (prepared is PrepareResult.Error) {
                    return@withLock BatchPublishOutcome.Error(prepared.message)
                }
                val batch = (prepared as PrepareResult.Ready)

                // Step 2: Read master HEAD + base tree SHA.
                val head =
                    when (val headRes = prClient.getMasterHead(token)) {
                        is GitHubApiResult.Ok -> headRes.value
                        is GitHubApiResult.HttpError -> {
                            rollbackCreatingBatch(batch.batchId)
                            return@withLock BatchPublishOutcome.Error("Failed reading master HEAD: ${headRes.message}")
                        }
                        is GitHubApiResult.NetworkError -> {
                            rollbackCreatingBatch(batch.batchId)
                            return@withLock BatchPublishOutcome.Error("Network error reading master HEAD: ${headRes.message}")
                        }
                    }

                // Step 3: Upload one Git blob per character.
                val treeEntries = ArrayList<GitTreeBlobSpec>(batch.items.size)
                for (item in batch.items) {
                    when (val blobRes = prClient.createBlob(token, item.canonicalJson)) {
                        is GitHubApiResult.Ok -> {
                            treeEntries.add(
                                GitTreeBlobSpec(
                                    path = "data/${item.code[0]}/${item.code}.json",
                                    blobSha = blobRes.value,
                                ),
                            )
                        }
                        is GitHubApiResult.HttpError -> {
                            rollbackCreatingBatch(batch.batchId)
                            return@withLock BatchPublishOutcome.Error("Failed uploading ${item.code}: ${blobRes.message}")
                        }
                        is GitHubApiResult.NetworkError -> {
                            rollbackCreatingBatch(batch.batchId)
                            return@withLock BatchPublishOutcome.Error(
                                "Network error uploading ${item.code}: ${blobRes.message}",
                            )
                        }
                    }
                }

                // Step 4: Create one Git tree touching only data/{firstHex}/{CODE}.json.
                val newTreeSha =
                    when (val treeRes = prClient.createTree(token, head.baseTreeSha, treeEntries)) {
                        is GitHubApiResult.Ok -> treeRes.value
                        is GitHubApiResult.HttpError -> {
                            rollbackCreatingBatch(batch.batchId)
                            return@withLock BatchPublishOutcome.Error("Failed creating Git tree: ${treeRes.message}")
                        }
                        is GitHubApiResult.NetworkError -> {
                            rollbackCreatingBatch(batch.batchId)
                            return@withLock BatchPublishOutcome.Error("Network error creating Git tree: ${treeRes.message}")
                        }
                    }

                // Step 5: Create single commit on master.
                val commitMessage = buildCommitMessage(batch.items)
                val commitSha =
                    when (val commitRes = prClient.createCommit(token, commitMessage, newTreeSha, head.commitSha)) {
                        is GitHubApiResult.Ok -> commitRes.value
                        is GitHubApiResult.HttpError -> {
                            rollbackCreatingBatch(batch.batchId)
                            return@withLock BatchPublishOutcome.Error("Failed creating commit: ${commitRes.message}")
                        }
                        is GitHubApiResult.NetworkError -> {
                            rollbackCreatingBatch(batch.batchId)
                            return@withLock BatchPublishOutcome.Error("Network error creating commit: ${commitRes.message}")
                        }
                    }

                // Step 6: Create branch ref (appending a 4-hex suffix on 422 collision).
                var activeBranch = batch.branchName
                var branchCreated = false
                for (attempt in 0..MAX_BRANCH_COLLISION_RETRIES) {
                    prBatchDao.updateBatchBranchAndCommit(batch.batchId, activeBranch, commitSha)
                    when (val refRes = prClient.createBranchRef(token, activeBranch, commitSha)) {
                        CreateRefResult.Created -> {
                            branchCreated = true
                            break
                        }
                        CreateRefResult.AlreadyExists422 -> {
                            activeBranch = allocateUniqueBranchName(batch.branchName, forceSuffix = true)
                        }
                        is CreateRefResult.Error -> {
                            rollbackCreatingBatch(batch.batchId)
                            val hint =
                                if (refRes.httpCode == 403) {
                                    " (grant 'Contents: Read & Write' on your Fine-Grained PAT)"
                                } else {
                                    ""
                                }
                            return@withLock BatchPublishOutcome.Error("Failed creating branch: ${refRes.message}$hint")
                        }
                    }
                }
                if (!branchCreated) {
                    rollbackCreatingBatch(batch.batchId)
                    return@withLock BatchPublishOutcome.Error("Could not allocate unique PR branch name after retries")
                }

                // Step 7: Open Pull Request against master with Markdown summary table.
                val prTitle = buildPrTitle(batch.items)
                val prBody = buildPrMarkdownBody(batch.items)
                when (val prRes = prClient.createPullRequest(token, prTitle, activeBranch, "master", prBody)) {
                    is CreatePrResult.Created -> {
                        markBatchOpenAndTransitionDrafts(
                            batchId = batch.batchId,
                            prNumber = prRes.pr.number,
                            submittedShaByCode = batch.items.associate { it.code to it.submittedSha256 },
                        )
                        BatchPublishOutcome.Created(
                            prNumber = prRes.pr.number,
                            htmlUrl = prRes.pr.htmlUrl,
                            charCount = batch.items.size,
                        )
                    }
                    is CreatePrResult.DeterministicFailure -> {
                        // Deterministic failure (e.g. 403 missing Pull requests: Write): clean up orphan branch.
                        prClient.deleteBranchRef(token, activeBranch)
                        rollbackCreatingBatch(batch.batchId)
                        val hint =
                            if (prRes.httpCode == 403) {
                                " — grant 'Pull requests: Read & Write' on your Fine-Grained PAT"
                            } else {
                                ""
                            }
                        BatchPublishOutcome.Error("Failed creating PR: ${prRes.message}$hint")
                    }
                    is CreatePrResult.UncertainFailure -> {
                        // Timeout / dropped socket: keep CREATING row so retry attaches any already-created PR.
                        BatchPublishOutcome.UncertainPendingRecovery(
                            branchName = activeBranch,
                            message =
                                "PR creation timed out (${prRes.message}). " +
                                    "Retry Create PR or Refresh Status to safely attach without duplicating.",
                        )
                    }
                }
            }
        }

    /**
     * Reconciles `CREATING`, `OPEN`, and pending-cleanup `MERGED` PR batches against GitHub.
     */
    suspend fun reconcileBatches(token: String?): ReconcileSummary =
        withContext(ioDispatcher) {
            publishMutex.withLock {
                var mergedCount = 0
                var closedCount = 0
                var recoveredCount = 0
                var cleanedDrafts = 0
                var preservedReEdited = 0
                var pendingRetries = 0
                val errors = mutableListOf<String>()

                // 1. Check CREATING batches via state=all (open, already merged, closed, or absent).
                val creating = prBatchDao.getBatchesByStatuses(listOf(PrBatchStatus.CREATING))
                for (batch in creating) {
                    if (batch.commitSha == null) {
                        rollbackCreatingBatch(batch.batchId)
                        continue
                    }
                    when (val findRes = prClient.findPullRequestByHead(token, batch.branchName)) {
                        is GitHubApiResult.Ok -> {
                            val pr = findRes.value
                            when {
                                pr == null -> {
                                    if (!token.isNullOrBlank()) {
                                        prClient.deleteBranchRef(token, batch.branchName)
                                    }
                                    rollbackCreatingBatch(batch.batchId)
                                }
                                pr.merged -> {
                                    prBatchDao.updateBatchStatus(batch.batchId, PrBatchStatus.MERGED, pr.number)
                                    mergedCount++
                                }
                                pr.state.equals("closed", ignoreCase = true) -> {
                                    handleClosedUnmergedBatch(batch.batchId, pr.number)
                                    closedCount++
                                }
                                else -> {
                                    val items = prBatchDao.getItemsForBatch(batch.batchId)
                                    markBatchOpenAndTransitionDrafts(
                                        batchId = batch.batchId,
                                        prNumber = pr.number,
                                        submittedShaByCode = items.associate { it.code to it.submittedContentSha256 },
                                    )
                                    recoveredCount++
                                }
                            }
                        }
                        is GitHubApiResult.HttpError -> errors.add("Batch ${batch.branchName}: ${findRes.message}")
                        is GitHubApiResult.NetworkError -> errors.add("Batch ${batch.branchName}: ${findRes.message}")
                    }
                }

                // 2. Poll OPEN batches via GET /pulls/{prNumber}.
                val openBatches = prBatchDao.getBatchesByStatuses(listOf(PrBatchStatus.OPEN))
                for (batch in openBatches) {
                    val prNum = batch.prNumber ?: continue
                    when (val stateRes = prClient.getPullRequest(token, prNum)) {
                        is GitHubApiResult.Ok -> {
                            val pr = stateRes.value
                            when {
                                pr.merged -> {
                                    prBatchDao.updateBatchStatus(batch.batchId, PrBatchStatus.MERGED, prNum)
                                    mergedCount++
                                }
                                pr.state.equals("closed", ignoreCase = true) -> {
                                    handleClosedUnmergedBatch(batch.batchId, prNum)
                                    closedCount++
                                }
                            }
                        }
                        is GitHubApiResult.HttpError -> errors.add("PR #$prNum: ${stateRes.message}")
                        is GitHubApiResult.NetworkError -> errors.add("PR #$prNum: ${stateRes.message}")
                    }
                }

                // 3. Process pending cleanup items for all MERGED batches (including retries from offline).
                val mergedBatches = prBatchDao.getBatchesByStatuses(listOf(PrBatchStatus.MERGED))
                for (batch in mergedBatches) {
                    val stats = cleanupMergedBatchLocked(batch.batchId)
                    cleanedDrafts += stats.cleanedDrafts
                    preservedReEdited += stats.preservedReEdited
                    pendingRetries += stats.pendingRetries
                }

                ReconcileSummary(
                    mergedCount = mergedCount,
                    closedCount = closedCount,
                    recoveredCount = recoveredCount,
                    cleanedDrafts = cleanedDrafts,
                    preservedReEditedDrafts = preservedReEdited,
                    pendingRetries = pendingRetries,
                    errors = errors,
                )
            }
        }

    private suspend fun cleanupMergedBatchLocked(batchId: Long): CleanupStats {
        var cleanedDrafts = 0
        var preservedReEdited = 0
        var pendingRetries = 0
        val pendingItems = prBatchDao.getPendingCleanupItems(batchId)
        for (item in pendingItems) {
            val draft = draftDao.getByCode(item.code)
            if (draft == null) {
                prBatchDao.updateItemCleanupStatus(batchId, item.code, CleanupStatus.DONE)
                continue
            }
            if (draft.localContentSha256 != item.submittedContentSha256) {
                // User re-edited locally after PR submission: keep newer edit safely as DRAFT.
                database.withTransaction {
                    val latest = draftDao.getByCode(item.code)
                    if (latest != null && latest.status == CharStatus.PR_OPEN) {
                        draftDao.upsert(latest.copy(status = CharStatus.DRAFT, updatedAt = clock()))
                    }
                    prBatchDao.updateItemCleanupStatus(batchId, item.code, CleanupStatus.DONE)
                }
                preservedReEdited++
                continue
            }
            when (
                remoteStageCleaner.verifyAndDeleteIfHashMatches(
                    code = item.code,
                    driveFileId = draft.driveFileId,
                    submittedSha256 = item.submittedContentSha256,
                )
            ) {
                RemoteCleanupOutcome.DeletedOrUnlinked -> {
                    val deletedLocal =
                        database.withTransaction {
                            val latest = draftDao.getByCode(item.code)
                            val stillMatches =
                                latest != null && latest.localContentSha256 == item.submittedContentSha256
                            if (stillMatches) {
                                draftDao.deleteByCode(item.code)
                            }
                            prBatchDao.updateItemCleanupStatus(batchId, item.code, CleanupStatus.DONE)
                            stillMatches
                        }
                    if (deletedLocal) cleanedDrafts++ else preservedReEdited++
                }
                RemoteCleanupOutcome.RemoteModified -> {
                    database.withTransaction {
                        val latest = draftDao.getByCode(item.code)
                        if (latest != null && latest.status == CharStatus.PR_OPEN) {
                            draftDao.upsert(latest.copy(status = CharStatus.DRAFT, updatedAt = clock()))
                        }
                        prBatchDao.updateItemCleanupStatus(batchId, item.code, CleanupStatus.DONE)
                    }
                    preservedReEdited++
                }
                RemoteCleanupOutcome.TransientError -> {
                    // Leave cleanupStatus = PENDING to retry on next foreground/manual refresh.
                    pendingRetries++
                }
            }
        }
        return CleanupStats(cleanedDrafts, preservedReEdited, pendingRetries)
    }

    private suspend fun recoverCreatingBatchLocked(
        pending: PrBatchEntity,
        token: String,
    ): RecoveryStep {
        if (pending.commitSha == null) {
            rollbackCreatingBatch(pending.batchId)
            return RecoveryStep.CleanedUpOrClosed
        }
        return when (val findRes = prClient.findPullRequestByHead(token, pending.branchName)) {
            is GitHubApiResult.Ok -> {
                val existingPr = findRes.value
                when {
                    existingPr == null -> {
                        prClient.deleteBranchRef(token, pending.branchName)
                        rollbackCreatingBatch(pending.batchId)
                        RecoveryStep.CleanedUpOrClosed
                    }
                    existingPr.merged -> {
                        val items = prBatchDao.getItemsForBatch(pending.batchId)
                        prBatchDao.updateBatchStatus(pending.batchId, PrBatchStatus.MERGED, existingPr.number)
                        cleanupMergedBatchLocked(pending.batchId)
                        RecoveryStep.ResolvedMerged(existingPr.number, existingPr.htmlUrl, items.size)
                    }
                    existingPr.state.equals("closed", ignoreCase = true) -> {
                        handleClosedUnmergedBatch(pending.batchId, existingPr.number)
                        RecoveryStep.CleanedUpOrClosed
                    }
                    else -> {
                        val items = prBatchDao.getItemsForBatch(pending.batchId)
                        markBatchOpenAndTransitionDrafts(
                            batchId = pending.batchId,
                            prNumber = existingPr.number,
                            submittedShaByCode = items.associate { it.code to it.submittedContentSha256 },
                        )
                        RecoveryStep.AttachedOpen(existingPr.number, existingPr.htmlUrl, items.size)
                    }
                }
            }
            is GitHubApiResult.HttpError -> RecoveryStep.Failed(findRes.message)
            is GitHubApiResult.NetworkError -> RecoveryStep.Failed(findRes.message)
        }
    }

    private suspend fun prepareBatchTransaction(): PrepareResult =
        database.withTransaction {
            val readyDrafts = draftDao.getByStatus(CharStatus.READY_TO_PUBLISH)
            if (readyDrafts.isEmpty()) {
                return@withTransaction PrepareResult.Error("No characters are marked Ready to Publish")
            }
            val preparedItems = ArrayList<PreparedCharItem>(readyDrafts.size)
            for (draft in readyDrafts) {
                if (prBatchDao.getActiveBatchForCode(draft.code) != null) {
                    continue
                }
                val decoded =
                    try {
                        CharacterJsonCodec.decode(draft.jsonBody)
                    } catch (_: Exception) {
                        return@withTransaction PrepareResult.Error(
                            "Draft ${draft.text} (${draft.code}) has corrupted JSON; fix or unmark before publishing",
                        )
                    }
                if (decoded.code != draft.code) {
                    return@withTransaction PrepareResult.Error(
                        "Draft ${draft.code} has mismatched code ${decoded.code}; fix before publishing",
                    )
                }
                val totalStrokes = decoded.glyphs.sumOf { it.strokes.size }
                if (totalStrokes == 0) {
                    return@withTransaction PrepareResult.Error(
                        "Draft ${draft.text} (${draft.code}) has 0 strokes; unmark or draw strokes first",
                    )
                }
                val totalPoints = decoded.glyphs.sumOf { g -> g.strokes.sumOf { it.dots.size } }
                val canonical = CharacterJsonCodec.encode(decoded)
                val sha256 = CharacterJsonCodec.sha256Hex(canonical.toByteArray(Charsets.UTF_8))
                val existsOnGitHub = cachedCharDao.getByCode(draft.code) != null
                preparedItems.add(
                    PreparedCharItem(
                        code = draft.code,
                        text = draft.text,
                        canonicalJson = canonical,
                        submittedSha256 = sha256,
                        glyphCount = decoded.glyphs.size,
                        tagsLabel = draft.tagsCsv.ifBlank { "-" },
                        strokeCount = totalStrokes,
                        pointCount = totalPoints,
                        isUpdated = existsOnGitHub,
                    ),
                )
            }
            if (preparedItems.isEmpty()) {
                return@withTransaction PrepareResult.Error("All ready characters already belong to an active PR")
            }
            val now = clock()
            val branchName = allocateUniqueBranchName(formatBranchName(now), forceSuffix = false)
            val batchId =
                prBatchDao.insertBatch(
                    PrBatchEntity(
                        branchName = branchName,
                        commitSha = null,
                        prNumber = null,
                        status = PrBatchStatus.CREATING,
                        createdAt = now,
                    ),
                )
            prBatchDao.insertItems(
                preparedItems.map { item ->
                    PrBatchItemEntity(
                        batchId = batchId,
                        code = item.code,
                        submittedContentSha256 = item.submittedSha256,
                        cleanupStatus = CleanupStatus.PENDING,
                    )
                },
            )
            PrepareResult.Ready(batchId = batchId, branchName = branchName, items = preparedItems)
        }

    private suspend fun rollbackCreatingBatch(batchId: Long) {
        database.withTransaction {
            prBatchDao.deleteBatchById(batchId)
        }
    }

    private suspend fun markBatchOpenAndTransitionDrafts(
        batchId: Long,
        prNumber: Int,
        submittedShaByCode: Map<String, String>,
    ) {
        val now = clock()
        database.withTransaction {
            prBatchDao.updateBatchStatus(batchId, PrBatchStatus.OPEN, prNumber)
            for ((code, submittedSha) in submittedShaByCode) {
                val draft = draftDao.getByCode(code) ?: continue
                if (draft.status == CharStatus.READY_TO_PUBLISH && draft.localContentSha256 == submittedSha) {
                    draftDao.upsert(draft.copy(status = CharStatus.PR_OPEN, updatedAt = now))
                }
            }
        }
    }

    private suspend fun handleClosedUnmergedBatch(
        batchId: Long,
        prNumber: Int? = null,
    ) {
        val now = clock()
        database.withTransaction {
            val items = prBatchDao.getItemsForBatch(batchId)
            prBatchDao.updateBatchStatus(batchId, PrBatchStatus.CLOSED, prNumber)
            for (item in items) {
                prBatchDao.updateItemCleanupStatus(batchId, item.code, CleanupStatus.DONE)
                val draft = draftDao.getByCode(item.code) ?: continue
                if (draft.status == CharStatus.PR_OPEN) {
                    draftDao.upsert(draft.copy(status = CharStatus.DRAFT, updatedAt = now))
                }
            }
        }
    }

    private suspend fun allocateUniqueBranchName(
        baseName: String,
        forceSuffix: Boolean,
    ): String {
        if (!forceSuffix && prBatchDao.countByBranchName(baseName) == 0) {
            return baseName
        }
        repeat(16) {
            val suffix = random.nextInt(0x10000).toString(16).padStart(4, '0')
            val candidate = "$baseName-$suffix"
            if (prBatchDao.countByBranchName(candidate) == 0) {
                return candidate
            }
        }
        return "$baseName-${clock().toString(16)}"
    }

    private fun formatBranchName(epochMillis: Long): String {
        val stamp = BRANCH_TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(epochMillis))
        return "chareditor/batch-$stamp"
    }

    private fun buildCommitMessage(items: List<PreparedCharItem>): String {
        val charsPreview = items.take(8).joinToString("") { it.text }
        val ellipsis = if (items.size > 8) "..." else ""
        return "Add/update ${items.size} characters ($charsPreview$ellipsis)"
    }

    private fun buildPrTitle(items: List<PreparedCharItem>): String {
        val charsPreview = items.take(10).joinToString("") { it.text }
        val ellipsis = if (items.size > 10) "…" else ""
        return "CharEditor2 batch (${items.size} chars): $charsPreview$ellipsis"
    }

    private sealed interface PrepareResult {
        data class Ready(
            val batchId: Long,
            val branchName: String,
            val items: List<PreparedCharItem>,
        ) : PrepareResult

        data class Error(
            val message: String,
        ) : PrepareResult
    }

    private data class CleanupStats(
        val cleanedDrafts: Int,
        val preservedReEdited: Int,
        val pendingRetries: Int,
    )

    private sealed interface RecoveryStep {
        data class AttachedOpen(
            val prNumber: Int,
            val htmlUrl: String,
            val charCount: Int,
        ) : RecoveryStep

        data class ResolvedMerged(
            val prNumber: Int,
            val htmlUrl: String,
            val charCount: Int,
        ) : RecoveryStep

        data object CleanedUpOrClosed : RecoveryStep

        data class Failed(
            val message: String,
        ) : RecoveryStep
    }

    internal data class PreparedCharItem(
        val code: String,
        val text: String,
        val canonicalJson: String,
        val submittedSha256: String,
        val glyphCount: Int,
        val tagsLabel: String,
        val strokeCount: Int,
        val pointCount: Int,
        val isUpdated: Boolean,
    )

    companion object {
        private const val MAX_BRANCH_COLLISION_RETRIES = 3
        private val BRANCH_TIMESTAMP_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

        internal fun buildPrMarkdownBody(items: List<PreparedCharItem>): String =
            buildString {
                appendLine("Published ${items.size} character(s) from **CharEditor v2**.")
                appendLine()
                appendLine("| Code | Char | Glyphs | Tags | Strokes | Points | New/Updated |")
                appendLine("|---|---|---|---|---|---|---|")
                for (item in items) {
                    val status = if (item.isUpdated) "Updated" else "New"
                    val safeTags =
                        item.tagsLabel
                            .replace("|", "/")
                            .replace("\r", " ")
                            .replace("\n", " ")
                    appendLine(
                        "| `${item.code}` | ${item.text} | ${item.glyphCount} | $safeTags | " +
                            "${item.strokeCount} | ${item.pointCount} | $status |",
                    )
                }
                appendLine()
                appendLine("Preview site after merge: https://arthurhsu.github.io/calligraphy")
            }
    }
}
