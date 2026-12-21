package com.resomi.chareditor.data.repository

import androidx.room.withTransaction
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.github.GitHubTreesClient
import com.resomi.chareditor.data.github.GitHubTreesFetchResult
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

/**
 * Coordinates two-step GitHub Trees API syncing into Room `cached_chars` (preserving already-indexed
 * `jsonBody` and `tagsCsv` when `gitHubBlobSha` is unchanged) and SHA-pinned raw JSON fetches.
 */
class GitHubIndexRepository(
    private val database: CharEditorDatabase,
    private val treesClient: GitHubTreesClient,
    private val rawClient: GitHubRawClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val cachedCharDao = database.cachedCharDao()
    private val syncMutex = Mutex()

    @Volatile
    var latestCommitSha: String? = null
        private set

    @Volatile
    var latestRefEtag: String? = null
        private set

    fun observeSummaries(): Flow<List<CachedCharSummary>> = cachedCharDao.observeSummaries()

    fun observeIndexedCount(): Flow<Int> = cachedCharDao.observeIndexedCount()

    fun observeTotalCount(): Flow<Int> = cachedCharDao.observeTotalCount()

    suspend fun syncIndex(authToken: String? = null): IndexSyncOutcome =
        withContext(ioDispatcher) {
            syncMutex.withLock {
                when (val result = treesClient.fetchIndex(ifNoneMatchEtag = latestRefEtag, authToken = authToken)) {
                    GitHubTreesFetchResult.NotModified -> IndexSyncOutcome.NotModified
                    is GitHubTreesFetchResult.Error -> IndexSyncOutcome.Error(result.message)
                    is GitHubTreesFetchResult.Updated -> {
                        val now = clock()
                        database.withTransaction {
                            val existingShaByCode = cachedCharDao.getAllShas().associate { it.code to it.gitHubBlobSha }
                            val freshCodes = HashSet<String>(result.entries.size)
                            val changedOrNew =
                                result.entries.mapNotNull { entry ->
                                    freshCodes.add(entry.code)
                                    val prevSha = existingShaByCode[entry.code]
                                    if (prevSha != null && prevSha == entry.blobSha) {
                                        // Blob unchanged: leave existing row (jsonBody + tagsCsv) untouched in SQLite.
                                        null
                                    } else {
                                        CachedCharEntity(
                                            code = entry.code,
                                            text = entry.text,
                                            gitHubBlobSha = entry.blobSha,
                                            jsonBody = null,
                                            tagsCsv = null,
                                            cachedAt = now,
                                        )
                                    }
                                }
                            val staleCodes = existingShaByCode.keys.filter { it !in freshCodes }
                            for (chunk in staleCodes.chunked(DELETE_CHUNK_SIZE)) {
                                cachedCharDao.deleteByCodes(chunk)
                            }
                            if (changedOrNew.isNotEmpty()) {
                                cachedCharDao.upsertAll(changedOrNew)
                            }
                        }
                        latestCommitSha = result.commitSha
                        latestRefEtag = result.etag
                        IndexSyncOutcome.Synced(totalCount = result.entries.size, commitSha = result.commitSha)
                    }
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
                syncMutex.withLock {
                    latestCommitSha to cachedCharDao.getByCode(normalized)
                }
            if (!forceRefresh && syncedSha != null && existing?.jsonBody != null && existing.gitHubBlobSha.isNotEmpty()) {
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

            val ref = syncedSha ?: GitHubRawClient.DEFAULT_BRANCH
            when (val fetched = rawClient.fetchCharacterJson(normalized, ref = ref)) {
                GitHubRawFetchResult.NotFound -> CachedFetchOutcome.NotFound
                is GitHubRawFetchResult.Error -> CachedFetchOutcome.Error(fetched.message)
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
                    syncMutex.withLock {
                        database.withTransaction {
                            val currentRow = cachedCharDao.getByCode(normalized)
                            val blobToPersist =
                                when {
                                    syncedSha != null -> {
                                        if (latestCommitSha == syncedSha &&
                                            currentRow != null &&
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

    companion object {
        private const val DELETE_CHUNK_SIZE: Int = 500
    }
}
