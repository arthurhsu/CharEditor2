package com.resomi.chareditor.data.repository

import androidx.room.withTransaction
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.github.GitHubTreesClient
import com.resomi.chareditor.data.github.GitHubTreesFetchResult
import com.resomi.chareditor.data.github.GitHubZipIndexClient
import com.resomi.chareditor.data.github.ZipArchiveDownloadResult
import com.resomi.chareditor.data.github.ZipStreamResult
import com.resomi.chareditor.data.local.CachedCharEntity
import com.resomi.chareditor.data.local.CachedCharSummary
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface IndexSyncOutcome {
    data class Synced(
        val totalCount: Int,
        val commitSha: String,
        val assetOnlyCount: Int = 0,
    ) : IndexSyncOutcome

    data object NotModified : IndexSyncOutcome

    data class Error(
        val message: String,
    ) : IndexSyncOutcome
}

sealed interface CachedFetchOutcome {
    data class Success(
        val character: Character,
    ) : CachedFetchOutcome

    data object NotFound : CachedFetchOutcome

    data class Error(
        val message: String,
    ) : CachedFetchOutcome
}

sealed interface FullZipSyncOutcome {
    data class Synced(
        val indexedCount: Int,
        val totalCount: Int,
        val commitSha: String,
    ) : FullZipSyncOutcome

    data class Error(
        val message: String,
    ) : FullZipSyncOutcome
}

/**
 * Coordinates two-step GitHub Trees API syncing into Room `cached_chars` (preserving already-indexed
 * `jsonBody` and `tagsCsv` when `gitHubBlobSha` is unchanged) and SHA-pinned raw JSON fetches.
 */
class GitHubIndexRepository(
    private val database: CharEditorDatabase,
    private val treesClient: GitHubTreesClient,
    private val rawClient: GitHubRawClient,
    private val zipClient: GitHubZipIndexClient? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val cachedCharDao = database.cachedCharDao()

    // Lock order: syncOpMutex (serializes index/ZIP sync ops) -> cacheStateMutex (short Room/SHA critical sections).
    // Network I/O never holds cacheStateMutex so single-character fetches never stall behind a ZIP download.
    private val syncOpMutex = Mutex()
    private val cacheStateMutex = Mutex()

    @Volatile
    var latestCommitSha: String? = null
        private set

    @Volatile
    var latestRefEtag: String? = null
        private set

    fun observeSummaries(): Flow<List<CachedCharSummary>> = cachedCharDao.observeSummaries()

    fun observeIndexedCount(): Flow<Int> = cachedCharDao.observeIndexedCount()

    fun observeTotalCount(): Flow<Int> = cachedCharDao.observeTotalCount()

    suspend fun getAssetBlobSha(code: String): String? =
        withContext(ioDispatcher) {
            val normalized = code.trim().uppercase()
            cacheStateMutex.withLock {
                cachedCharDao.getByCode(normalized)?.assetBlobSha
            }
        }

    suspend fun syncIndex(authToken: String? = null): IndexSyncOutcome =
        withContext(ioDispatcher) {
            syncOpMutex.withLock {
                syncIndexLocked(authToken)
            }
        }

    /**
     * Ensures the Trees index is synced at the latest `master` commit SHA, downloads the commit-pinned
     * ZIP archive to a validated temp file (outside any SQLite transaction or cacheStateMutex), and
     * batch-upserts all `jsonBody` + `tagsCsv` payloads into Room so local tag filtering reaches 100%.
     */
    suspend fun syncFullLocalTagIndex(authToken: String? = null): FullZipSyncOutcome =
        withContext(ioDispatcher) {
            val client = zipClient ?: return@withContext FullZipSyncOutcome.Error("ZIP sync client not configured")
            syncOpMutex.withLock {
                when (val treeOutcome = syncIndexLocked(authToken)) {
                    is IndexSyncOutcome.Error -> return@withLock FullZipSyncOutcome.Error(treeOutcome.message)
                    is IndexSyncOutcome.Synced, IndexSyncOutcome.NotModified -> Unit
                }
                val commitSha =
                    cacheStateMutex.withLock { latestCommitSha }
                        ?: return@withLock FullZipSyncOutcome.Error("Missing synced GitHub commit SHA")
                val download = client.downloadAndValidateArchive(commitSha)
                val zipFile =
                    when (download) {
                        is ZipArchiveDownloadResult.Error -> return@withLock FullZipSyncOutcome.Error(download.message)
                        is ZipArchiveDownloadResult.Downloaded -> download.zipFile
                    }
                try {
                    val now = clock()
                    val indexedCodes = HashSet<String>()
                    var totalCount = 0
                    cacheStateMutex.withLock {
                        if (latestCommitSha != commitSha) {
                            return@withLock FullZipSyncOutcome.Error("GitHub index changed during ZIP sync; retry")
                        }
                        database.withTransaction {
                            val shaByCode = cachedCharDao.getAllShas().associateBy { it.code }
                            totalCount = shaByCode.values.count { it.hasJson }
                            val streamResult =
                                client.readCharacterBatches(zipFile) { batch ->
                                    val entities =
                                        batch.mapNotNull { entry ->
                                            val existingSha = shaByCode[entry.code] ?: return@mapNotNull null
                                            if (!existingSha.hasJson) return@mapNotNull null
                                            indexedCodes.add(entry.code)
                                            CachedCharEntity(
                                                code = entry.code,
                                                text = entry.text,
                                                gitHubBlobSha = existingSha.gitHubBlobSha,
                                                jsonBody = entry.jsonBody,
                                                tagsCsv = entry.tagsCsv,
                                                cachedAt = now,
                                                hasJson = true,
                                                assetBlobSha = existingSha.assetBlobSha,
                                            )
                                        }
                                    if (entities.isNotEmpty()) {
                                        cachedCharDao.upsertAll(entities)
                                    }
                                }
                            if (streamResult is ZipStreamResult.Error) {
                                throw ZipTransactionAbortException(streamResult.message)
                            }
                        }
                        FullZipSyncOutcome.Synced(
                            indexedCount = indexedCodes.size,
                            totalCount = totalCount,
                            commitSha = commitSha,
                        )
                    }
                } catch (e: ZipTransactionAbortException) {
                    FullZipSyncOutcome.Error(e.message ?: "ZIP sync aborted")
                } finally {
                    zipFile.delete()
                }
            }
        }

    private suspend fun syncIndexLocked(authToken: String?): IndexSyncOutcome {
        val currentEtag = cacheStateMutex.withLock { latestRefEtag }
        return when (val result = treesClient.fetchIndex(ifNoneMatchEtag = currentEtag, authToken = authToken)) {
            GitHubTreesFetchResult.NotModified -> IndexSyncOutcome.NotModified
            is GitHubTreesFetchResult.Error -> IndexSyncOutcome.Error(result.message)
            is GitHubTreesFetchResult.Updated -> {
                val now = clock()
                cacheStateMutex.withLock {
                    database.withTransaction {
                        val existingByCode = cachedCharDao.getAllShas().associateBy { it.code }
                        val freshCodes = HashSet<String>(result.entries.size)
                        val changedOrNew = ArrayList<CachedCharEntity>()
                        val assetOnlyUpdates = ArrayList<Pair<String, String?>>()
                        for (entry in result.entries) {
                            freshCodes.add(entry.code)
                            val prev = existingByCode[entry.code]
                            if (prev != null && prev.hasJson == entry.hasJson && prev.gitHubBlobSha == entry.blobSha) {
                                // JSON blob unchanged: preserve existing jsonBody + tagsCsv and only patch assetBlobSha if needed.
                                if (prev.assetBlobSha != entry.assetBlobSha) {
                                    assetOnlyUpdates.add(entry.code to entry.assetBlobSha)
                                }
                            } else {
                                changedOrNew.add(
                                    CachedCharEntity(
                                        code = entry.code,
                                        text = entry.text,
                                        gitHubBlobSha = entry.blobSha,
                                        jsonBody = null,
                                        tagsCsv = null,
                                        cachedAt = now,
                                        hasJson = entry.hasJson,
                                        assetBlobSha = entry.assetBlobSha,
                                    ),
                                )
                            }
                        }
                        val staleCodes = existingByCode.keys.filter { it !in freshCodes }
                        for (chunk in staleCodes.chunked(DELETE_CHUNK_SIZE)) {
                            cachedCharDao.deleteByCodes(chunk)
                        }
                        if (changedOrNew.isNotEmpty()) {
                            cachedCharDao.upsertAll(changedOrNew)
                        }
                        for ((code, assetSha) in assetOnlyUpdates) {
                            cachedCharDao.updateAssetBlobSha(code = code, assetBlobSha = assetSha, cachedAt = now)
                        }
                    }
                    latestCommitSha = result.commitSha
                    latestRefEtag = result.etag
                }
                val jsonCount = result.entries.count { it.hasJson }
                val assetOnlyCount = result.entries.count { !it.hasJson && !it.assetBlobSha.isNullOrEmpty() }
                IndexSyncOutcome.Synced(
                    totalCount = jsonCount,
                    commitSha = result.commitSha,
                    assetOnlyCount = assetOnlyCount,
                )
            }
        }
    }

    /**
     * Fetches a published character pinned to [latestCommitSha] (bypassing Fastly CDN staleness
     * when synced) and updates Room `cached_chars` with `jsonBody` and non-null `tagsCsv`.
     * Returns the Room-cached character directly when synced and its blob SHA is already cached.
     */
    suspend fun fetchAndCacheCharacter(
        code: String,
        forceRefresh: Boolean = false,
    ): CachedFetchOutcome =
        withContext(ioDispatcher) {
            val normalized = code.trim().uppercase()
            val (syncedSha, existing) =
                cacheStateMutex.withLock {
                    latestCommitSha to cachedCharDao.getByCode(normalized)
                }
            if (!forceRefresh && syncedSha != null && existing != null) {
                if (!existing.hasJson) {
                    // Tree is synced at latestCommitSha and confirms no data/{bucket}/{CODE}.json exists.
                    return@withContext CachedFetchOutcome.NotFound
                }
                if (existing.jsonBody != null && existing.gitHubBlobSha.isNotEmpty()) {
                    val cached =
                        try {
                            CharacterJsonCodec.decode(existing.jsonBody)
                        } catch (_: Exception) {
                            null
                        }
                    if (cached != null && cached.code == normalized) {
                        return@withContext CachedFetchOutcome.Success(cached)
                    }
                }
            }

            val ref = syncedSha ?: GitHubRawClient.DEFAULT_BRANCH
            when (val fetched = rawClient.fetchCharacterJson(normalized, ref = ref)) {
                GitHubRawFetchResult.NotFound -> CachedFetchOutcome.NotFound
                is GitHubRawFetchResult.Error -> {
                    val offlineCached =
                        existing?.jsonBody?.let { cachedJson ->
                            try {
                                CharacterJsonCodec.decode(cachedJson).takeIf { it.code == normalized }
                            } catch (_: Exception) {
                                null
                            }
                        }
                    if (offlineCached != null) {
                        CachedFetchOutcome.Success(offlineCached)
                    } else {
                        CachedFetchOutcome.Error(fetched.message)
                    }
                }
                is GitHubRawFetchResult.Found -> {
                    val decoded =
                        try {
                            CharacterJsonCodec.decode(fetched.json)
                        } catch (e: Exception) {
                            return@withContext CachedFetchOutcome.Error(
                                "Invalid GitHub JSON for $normalized: ${e.message ?: "parse error"}",
                            )
                        }
                    if (decoded.code != normalized) {
                        return@withContext CachedFetchOutcome.Error(
                            "GitHub file mismatch: expected $normalized, got ${decoded.code}",
                        )
                    }
                    // Always persist non-null tagsCsv ("", not null, when zero tags) so tagsCsv IS NOT NULL matches jsonBody.
                    val tagsCsv =
                        decoded.glyphs
                            .flatMap { it.tags }
                            .distinct()
                            .joinToString(",")
                    val expectedBlobSha = existing?.gitHubBlobSha
                    cacheStateMutex.withLock {
                        database.withTransaction {
                            val currentRow = cachedCharDao.getByCode(normalized)
                            val blobToPersist =
                                when {
                                    syncedSha != null -> {
                                        if (latestCommitSha == syncedSha &&
                                            currentRow != null &&
                                            currentRow.hasJson &&
                                            currentRow.gitHubBlobSha == expectedBlobSha
                                        ) {
                                            expectedBlobSha
                                        } else {
                                            null
                                        }
                                    }
                                    latestCommitSha == null -> ""
                                    else -> null
                                }
                            if (blobToPersist != null) {
                                cachedCharDao.upsertAll(
                                    listOf(
                                        CachedCharEntity(
                                            code = decoded.code,
                                            text = decoded.text,
                                            gitHubBlobSha = blobToPersist,
                                            jsonBody = fetched.json,
                                            tagsCsv = tagsCsv,
                                            cachedAt = clock(),
                                            hasJson = true,
                                            assetBlobSha = currentRow?.assetBlobSha,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                    CachedFetchOutcome.Success(decoded)
                }
            }
        }

    private class ZipTransactionAbortException(
        message: String,
    ) : RuntimeException(message)

    companion object {
        private const val DELETE_CHUNK_SIZE: Int = 500
    }
}
