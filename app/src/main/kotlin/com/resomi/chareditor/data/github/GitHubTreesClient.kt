package com.resomi.chareditor.data.github

import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

data class GitHubTreeCharEntry(
    val code: String,
    val text: String,
    val blobSha: String,
)

sealed interface GitHubTreesFetchResult {
    data class Updated(
        val commitSha: String,
        val etag: String?,
        val entries: List<GitHubTreeCharEntry>,
    ) : GitHubTreesFetchResult

    data object NotModified : GitHubTreesFetchResult

    data class Error(
        val message: String,
    ) : GitHubTreesFetchResult
}

interface GitHubTreesClient {
    suspend fun fetchIndex(
        ifNoneMatchEtag: String? = null,
        authToken: String? = null,
    ): GitHubTreesFetchResult
}

/**
 * Two-step non-recursive GitHub Trees API indexer (`master` -> `data` -> `data/4..9`).
 * Verifies `truncated == false` on every tree response and supports `ETag` / `304 Not Modified`.
 */
class OkHttpGitHubTreesClient(
    private val httpClient: OkHttpClient = OkHttpGitHubRawClient.defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val owner: String = DEFAULT_OWNER,
    private val repo: String = DEFAULT_REPO,
) : GitHubTreesClient {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun fetchIndex(
        ifNoneMatchEtag: String?,
        authToken: String?,
    ): GitHubTreesFetchResult {
        val base = "${apiBaseUrl.trimEnd('/')}/repos/$owner/$repo"
        val refResponse =
            executeGet(
                url = "$base/git/ref/heads/master",
                ifNoneMatchEtag = ifNoneMatchEtag,
                authToken = authToken,
            )
        when (refResponse) {
            is HttpGetResult.NotModified -> return GitHubTreesFetchResult.NotModified
            is HttpGetResult.Error -> return GitHubTreesFetchResult.Error(refResponse.message)
            is HttpGetResult.Ok -> {
                val parsedRef =
                    try {
                        json.decodeFromString<GitRefDto>(refResponse.body)
                    } catch (e: Exception) {
                        return GitHubTreesFetchResult.Error("Invalid ref payload: ${e.message ?: "parse error"}")
                    }
                val commitSha = parsedRef.`object`.sha
                if (!SHA_REGEX.matches(commitSha)) {
                    return GitHubTreesFetchResult.Error("Invalid master commit SHA")
                }

                // Step 1a: Root tree -> locate `data` subtree.
                val rootTree = fetchTree(base, commitSha, authToken)
                if (rootTree is TreeStepResult.Error) return GitHubTreesFetchResult.Error(rootTree.message)
                val dataEntry =
                    (rootTree as TreeStepResult.Ok).entries.firstOrNull {
                        it.type == "tree" && it.path == "data"
                    } ?: return GitHubTreesFetchResult.Updated(commitSha, refResponse.etag, emptyList())

                // Step 1b: `data` tree -> locate buckets `4`..`9`.
                val dataTree = fetchTree(base, dataEntry.sha, authToken)
                if (dataTree is TreeStepResult.Error) return GitHubTreesFetchResult.Error(dataTree.message)
                val bucketEntries =
                    (dataTree as TreeStepResult.Ok).entries.filter {
                        it.type == "tree" && it.path.length == 1 && it.path[0] in '4'..'9'
                    }

                // Step 2: Each bucket `data/4`..`data/9` (max 4,096 BMP files each, non-recursive).
                val allChars = mutableListOf<GitHubTreeCharEntry>()
                for (bucket in bucketEntries) {
                    val bucketTree = fetchTree(base, bucket.sha, authToken)
                    if (bucketTree is TreeStepResult.Error) {
                        return GitHubTreesFetchResult.Error(bucketTree.message)
                    }
                    val prefix = bucket.path[0]
                    for (item in (bucketTree as TreeStepResult.Ok).entries) {
                        if (item.type != "blob" || !SHA_REGEX.matches(item.sha)) continue
                        val code = parseBucketJsonCode(item.path, prefix) ?: continue
                        val cp = code.toInt(16)
                        allChars.add(
                            GitHubTreeCharEntry(
                                code = code,
                                text = cp.toChar().toString(),
                                blobSha = item.sha,
                            ),
                        )
                    }
                }
                return GitHubTreesFetchResult.Updated(
                    commitSha = commitSha,
                    etag = refResponse.etag,
                    entries = allChars.sortedBy { it.code },
                )
            }
        }
    }

    private suspend fun fetchTree(
        repoBase: String,
        treeSha: String,
        authToken: String?,
    ): TreeStepResult {
        if (!SHA_REGEX.matches(treeSha)) return TreeStepResult.Error("Invalid tree SHA")
        val res = executeGet(url = "$repoBase/git/trees/$treeSha", ifNoneMatchEtag = null, authToken = authToken)
        return when (res) {
            is HttpGetResult.Ok -> {
                val dto =
                    try {
                        json.decodeFromString<GitTreeDto>(res.body)
                    } catch (e: Exception) {
                        return TreeStepResult.Error("Invalid tree payload: ${e.message ?: "parse error"}")
                    }
                if (dto.truncated) {
                    return TreeStepResult.Error("GitHub tree response was truncated for $treeSha")
                }
                TreeStepResult.Ok(dto.tree)
            }
            is HttpGetResult.NotModified -> TreeStepResult.Error("Unexpected 304 on tree $treeSha")
            is HttpGetResult.Error -> TreeStepResult.Error(res.message)
        }
    }

    private suspend fun executeGet(
        url: String,
        ifNoneMatchEtag: String?,
        authToken: String?,
    ): HttpGetResult {
        val ctx = currentCoroutineContext()
        val request =
            try {
                val builder =
                    Request
                        .Builder()
                        .url(url)
                        .header("Accept", "application/vnd.github+json")
                        .header("X-GitHub-Api-Version", "2022-11-28")
                        .header("User-Agent", USER_AGENT)
                        .get()
                val cleanEtag = ifNoneMatchEtag?.trim()
                if (!cleanEtag.isNullOrEmpty()) {
                    builder.header("If-None-Match", cleanEtag)
                }
                val cleanToken = authToken?.trim()
                if (!cleanToken.isNullOrEmpty()) {
                    builder.header("Authorization", "Bearer $cleanToken")
                }
                builder.build()
            } catch (e: IllegalArgumentException) {
                return HttpGetResult.Error(e.message ?: "Invalid request header")
            }

        val call = httpClient.newCall(request)
        val cancelHandle =
            ctx[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }

        return try {
            ctx.ensureActive()
            call.execute().use { response ->
                when (response.code) {
                    200 -> {
                        val bodyStream = response.body?.byteStream() ?: return HttpGetResult.Error("Empty response body")
                        val body = OkHttpGitHubRawClient.readBoundedUtf8(bodyStream, MAX_RESPONSE_BYTES, ctx)
                        HttpGetResult.Ok(body = body, etag = response.header("ETag"))
                    }
                    304 -> HttpGetResult.NotModified
                    403 -> {
                        if (response.header("X-RateLimit-Remaining") == "0") {
                            HttpGetResult.Error("GitHub API rate limit exceeded (HTTP 403)")
                        } else {
                            HttpGetResult.Error("HTTP 403")
                        }
                    }
                    else -> HttpGetResult.Error("HTTP ${response.code}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            HttpGetResult.Error(e.message ?: "Response too large")
        } catch (e: IOException) {
            if (!ctx.isActive || call.isCanceled()) {
                throw CancellationException("GitHub API request cancelled", e)
            }
            HttpGetResult.Error(e.message ?: "Network error")
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun parseBucketJsonCode(
        fileName: String,
        expectedPrefix: Char,
    ): String? {
        if (fileName.length != 9 || !fileName.endsWith(".json")) return null
        val code = fileName.substring(0, 4)
        if (code[0] != expectedPrefix || code.any { it !in '0'..'9' && it !in 'A'..'F' }) return null
        val cp = code.toIntOrNull(16) ?: return null
        return if (cp in Character.MIN_CJK_CODEPOINT..Character.MAX_CJK_CODEPOINT) code else null
    }

    private sealed interface HttpGetResult {
        data class Ok(
            val body: String,
            val etag: String?,
        ) : HttpGetResult

        data object NotModified : HttpGetResult

        data class Error(
            val message: String,
        ) : HttpGetResult
    }

    private sealed interface TreeStepResult {
        data class Ok(
            val entries: List<GitTreeEntryDto>,
        ) : TreeStepResult

        data class Error(
            val message: String,
        ) : TreeStepResult
    }

    @Serializable
    private data class GitRefDto(
        val `object`: GitRefObjectDto,
    )

    @Serializable
    private data class GitRefObjectDto(
        val sha: String,
    )

    @Serializable
    private data class GitTreeDto(
        val truncated: Boolean,
        val tree: List<GitTreeEntryDto>,
    )

    @Serializable
    private data class GitTreeEntryDto(
        val path: String,
        val type: String,
        val sha: String,
    )

    companion object {
        const val DEFAULT_API_BASE_URL: String = "https://api.github.com"
        const val DEFAULT_OWNER: String = "arthurhsu"
        const val DEFAULT_REPO: String = "calligraphy"
        private const val USER_AGENT: String = "CharEditor2/2.0"
        private const val MAX_RESPONSE_BYTES: Int = 4 * 1024 * 1024
        private val SHA_REGEX = Regex("^[0-9a-fA-F]{7,40}$")
    }
}
