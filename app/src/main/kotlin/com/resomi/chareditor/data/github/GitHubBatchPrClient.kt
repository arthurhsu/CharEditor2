package com.resomi.chareditor.data.github

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder

data class MasterHeadInfo(
    val commitSha: String,
    val baseTreeSha: String,
)

data class GitTreeBlobSpec(
    val path: String,
    val blobSha: String,
)

data class PullRequestInfo(
    val number: Int,
    val htmlUrl: String,
)

data class PullRequestStateInfo(
    val number: Int,
    val state: String,
    val merged: Boolean,
    val htmlUrl: String,
)

sealed interface GitHubApiResult<out T> {
    data class Ok<T>(
        val value: T,
    ) : GitHubApiResult<T>

    data class HttpError(
        val code: Int,
        val message: String,
    ) : GitHubApiResult<Nothing>

    data class NetworkError(
        val message: String,
    ) : GitHubApiResult<Nothing>
}

sealed interface CreateRefResult {
    data object Created : CreateRefResult

    data object AlreadyExists422 : CreateRefResult

    data class Error(
        val httpCode: Int?,
        val message: String,
    ) : CreateRefResult
}

sealed interface CreatePrResult {
    data class Created(
        val pr: PullRequestInfo,
    ) : CreatePrResult

    /** Deterministic client failure where no PR was created (e.g., 403 missing scope, 422). */
    data class DeterministicFailure(
        val httpCode: Int,
        val message: String,
    ) : CreatePrResult

    /** Uncertain failure (timeout / IO drop) where GitHub may have already created the PR. */
    data class UncertainFailure(
        val message: String,
    ) : CreatePrResult
}

interface GitHubBatchPrClient {
    suspend fun getMasterHead(token: String): GitHubApiResult<MasterHeadInfo>

    suspend fun createBlob(
        token: String,
        utf8Content: String,
    ): GitHubApiResult<String>

    suspend fun createTree(
        token: String,
        baseTreeSha: String,
        entries: List<GitTreeBlobSpec>,
    ): GitHubApiResult<String>

    suspend fun createCommit(
        token: String,
        message: String,
        treeSha: String,
        parentSha: String,
    ): GitHubApiResult<String>

    suspend fun createBranchRef(
        token: String,
        branchName: String,
        commitSha: String,
    ): CreateRefResult

    suspend fun deleteBranchRef(
        token: String,
        branchName: String,
    ): Boolean

    suspend fun createPullRequest(
        token: String,
        title: String,
        headBranch: String,
        baseBranch: String,
        body: String,
    ): CreatePrResult

    suspend fun findPullRequestByHead(
        token: String?,
        branchName: String,
    ): GitHubApiResult<PullRequestStateInfo?>

    suspend fun getPullRequest(
        token: String?,
        prNumber: Int,
    ): GitHubApiResult<PullRequestStateInfo>
}

/**
 * GitHub Git Data API + Pull Requests client for atomic multi-character batch PRs against
 * `arthurhsu/calligraphy` (`master`).
 */
class OkHttpGitHubBatchPrClient(
    private val httpClient: OkHttpClient = OkHttpGitHubRawClient.defaultHttpClient(),
    private val apiBaseUrl: String = OkHttpGitHubTreesClient.DEFAULT_API_BASE_URL,
    private val owner: String = OkHttpGitHubTreesClient.DEFAULT_OWNER,
    private val repo: String = OkHttpGitHubTreesClient.DEFAULT_REPO,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : GitHubBatchPrClient {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    private val repoBase: String get() = "${apiBaseUrl.trimEnd('/')}/repos/$owner/$repo"

    override suspend fun getMasterHead(token: String): GitHubApiResult<MasterHeadInfo> =
        withContext(ioDispatcher) {
            val refRes = executeJson("GET", "$repoBase/git/ref/heads/master", token, null)
            val commitSha =
                when (refRes) {
                    is HttpOutcome.Ok -> {
                        val dto =
                            try {
                                json.decodeFromString<GitRefDto>(refRes.body)
                            } catch (e: Exception) {
                                return@withContext GitHubApiResult.HttpError(
                                    refRes.code,
                                    "Invalid master ref payload: ${e.message ?: "parse error"}",
                                )
                            }
                        dto.`object`.sha
                    }
                    is HttpOutcome.HttpError -> return@withContext GitHubApiResult.HttpError(refRes.code, refRes.message)
                    is HttpOutcome.NetworkError -> return@withContext GitHubApiResult.NetworkError(refRes.message)
                }
            if (!SHA_REGEX.matches(commitSha)) {
                return@withContext GitHubApiResult.HttpError(200, "Invalid master commit SHA")
            }

            val commitRes = executeJson("GET", "$repoBase/git/commits/$commitSha", token, null)
            when (commitRes) {
                is HttpOutcome.Ok -> {
                    val dto =
                        try {
                            json.decodeFromString<GitCommitDto>(commitRes.body)
                        } catch (e: Exception) {
                            return@withContext GitHubApiResult.HttpError(
                                commitRes.code,
                                "Invalid commit payload: ${e.message ?: "parse error"}",
                            )
                        }
                    if (!SHA_REGEX.matches(dto.tree.sha)) {
                        return@withContext GitHubApiResult.HttpError(200, "Invalid base tree SHA")
                    }
                    GitHubApiResult.Ok(MasterHeadInfo(commitSha = commitSha, baseTreeSha = dto.tree.sha))
                }
                is HttpOutcome.HttpError -> GitHubApiResult.HttpError(commitRes.code, commitRes.message)
                is HttpOutcome.NetworkError -> GitHubApiResult.NetworkError(commitRes.message)
            }
        }

    override suspend fun createBlob(
        token: String,
        utf8Content: String,
    ): GitHubApiResult<String> =
        withContext(ioDispatcher) {
            val payload = json.encodeToString(CreateBlobRequest(content = utf8Content, encoding = "utf-8"))
            parseShaResponse(executeJson("POST", "$repoBase/git/blobs", token, payload), "blob")
        }

    override suspend fun createTree(
        token: String,
        baseTreeSha: String,
        entries: List<GitTreeBlobSpec>,
    ): GitHubApiResult<String> =
        withContext(ioDispatcher) {
            val payload =
                json.encodeToString(
                    CreateTreeRequest(
                        baseTree = baseTreeSha,
                        tree =
                            entries.map {
                                CreateTreeEntry(
                                    path = it.path,
                                    mode = "100644",
                                    type = "blob",
                                    sha = it.blobSha,
                                )
                            },
                    ),
                )
            parseShaResponse(executeJson("POST", "$repoBase/git/trees", token, payload), "tree")
        }

    override suspend fun createCommit(
        token: String,
        message: String,
        treeSha: String,
        parentSha: String,
    ): GitHubApiResult<String> =
        withContext(ioDispatcher) {
            val payload =
                json.encodeToString(
                    CreateCommitRequest(
                        message = message,
                        tree = treeSha,
                        parents = listOf(parentSha),
                    ),
                )
            parseShaResponse(executeJson("POST", "$repoBase/git/commits", token, payload), "commit")
        }

    override suspend fun createBranchRef(
        token: String,
        branchName: String,
        commitSha: String,
    ): CreateRefResult =
        withContext(ioDispatcher) {
            val payload =
                json.encodeToString(
                    CreateRefRequest(
                        ref = "refs/heads/$branchName",
                        sha = commitSha,
                    ),
                )
            when (val res = executeJson("POST", "$repoBase/git/refs", token, payload)) {
                is HttpOutcome.Ok -> CreateRefResult.Created
                is HttpOutcome.HttpError ->
                    if (res.code == 422 && res.message.contains("already exists", ignoreCase = true)) {
                        CreateRefResult.AlreadyExists422
                    } else {
                        CreateRefResult.Error(res.code, res.message)
                    }
                is HttpOutcome.NetworkError -> CreateRefResult.Error(null, res.message)
            }
        }

    override suspend fun deleteBranchRef(
        token: String,
        branchName: String,
    ): Boolean =
        withContext(ioDispatcher) {
            val res = executeJson("DELETE", "$repoBase/git/refs/heads/$branchName", token, null)
            when (res) {
                is HttpOutcome.Ok -> true
                is HttpOutcome.HttpError -> res.code == 404 || res.code == 422
                is HttpOutcome.NetworkError -> false
            }
        }

    override suspend fun createPullRequest(
        token: String,
        title: String,
        headBranch: String,
        baseBranch: String,
        body: String,
    ): CreatePrResult =
        withContext(ioDispatcher) {
            val payload =
                json.encodeToString(
                    CreatePrRequest(
                        title = title,
                        head = headBranch,
                        base = baseBranch,
                        body = body,
                    ),
                )
            when (val res = executeJson("POST", "$repoBase/pulls", token, payload)) {
                is HttpOutcome.Ok -> {
                    val dto =
                        try {
                            json.decodeFromString<PrDto>(res.body)
                        } catch (e: Exception) {
                            return@withContext CreatePrResult.UncertainFailure(
                                "Invalid PR response: ${e.message ?: "parse error"}",
                            )
                        }
                    CreatePrResult.Created(PullRequestInfo(number = dto.number, htmlUrl = dto.htmlUrl))
                }
                is HttpOutcome.HttpError ->
                    if (res.code in 400..499 && res.code != 408) {
                        CreatePrResult.DeterministicFailure(res.code, res.message)
                    } else {
                        CreatePrResult.UncertainFailure(res.message)
                    }
                is HttpOutcome.NetworkError -> CreatePrResult.UncertainFailure(res.message)
            }
        }

    override suspend fun findPullRequestByHead(
        token: String?,
        branchName: String,
    ): GitHubApiResult<PullRequestStateInfo?> =
        withContext(ioDispatcher) {
            val encodedHead = URLEncoder.encode("$owner:$branchName", Charsets.UTF_8.name())
            val url = "$repoBase/pulls?head=$encodedHead&state=all&per_page=1"
            when (val res = executeJson("GET", url, token, null)) {
                is HttpOutcome.Ok -> {
                    val list =
                        try {
                            json.decodeFromString<List<PrStateDto>>(res.body)
                        } catch (e: Exception) {
                            return@withContext GitHubApiResult.HttpError(
                                res.code,
                                "Invalid PR list payload: ${e.message ?: "parse error"}",
                            )
                        }
                    val first = list.firstOrNull()
                    GitHubApiResult.Ok(
                        first?.let {
                            PullRequestStateInfo(
                                number = it.number,
                                state = it.state,
                                merged = it.merged || !it.mergedAt.isNullOrBlank(),
                                htmlUrl = it.htmlUrl,
                            )
                        },
                    )
                }
                is HttpOutcome.HttpError -> GitHubApiResult.HttpError(res.code, res.message)
                is HttpOutcome.NetworkError -> GitHubApiResult.NetworkError(res.message)
            }
        }

    override suspend fun getPullRequest(
        token: String?,
        prNumber: Int,
    ): GitHubApiResult<PullRequestStateInfo> =
        withContext(ioDispatcher) {
            when (val res = executeJson("GET", "$repoBase/pulls/$prNumber", token, null)) {
                is HttpOutcome.Ok -> {
                    val dto =
                        try {
                            json.decodeFromString<PrStateDto>(res.body)
                        } catch (e: Exception) {
                            return@withContext GitHubApiResult.HttpError(
                                res.code,
                                "Invalid PR status payload: ${e.message ?: "parse error"}",
                            )
                        }
                    GitHubApiResult.Ok(
                        PullRequestStateInfo(
                            number = dto.number,
                            state = dto.state,
                            merged = dto.merged || !dto.mergedAt.isNullOrBlank(),
                            htmlUrl = dto.htmlUrl,
                        ),
                    )
                }
                is HttpOutcome.HttpError -> GitHubApiResult.HttpError(res.code, res.message)
                is HttpOutcome.NetworkError -> GitHubApiResult.NetworkError(res.message)
            }
        }

    private fun parseShaResponse(
        res: HttpOutcome,
        kind: String,
    ): GitHubApiResult<String> =
        when (res) {
            is HttpOutcome.Ok -> {
                val dto =
                    try {
                        json.decodeFromString<ShaDto>(res.body)
                    } catch (e: Exception) {
                        return GitHubApiResult.HttpError(
                            res.code,
                            "Invalid $kind response: ${e.message ?: "parse error"}",
                        )
                    }
                if (!SHA_REGEX.matches(dto.sha)) {
                    GitHubApiResult.HttpError(res.code, "Invalid $kind SHA returned by GitHub")
                } else {
                    GitHubApiResult.Ok(dto.sha)
                }
            }
            is HttpOutcome.HttpError -> GitHubApiResult.HttpError(res.code, res.message)
            is HttpOutcome.NetworkError -> GitHubApiResult.NetworkError(res.message)
        }

    private suspend fun executeJson(
        method: String,
        url: String,
        token: String?,
        jsonBody: String?,
    ): HttpOutcome {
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
                val cleanToken = token?.trim()
                if (!cleanToken.isNullOrEmpty()) {
                    builder.header("Authorization", "Bearer $cleanToken")
                }
                when (method) {
                    "GET" -> builder.get()
                    "POST" -> builder.post((jsonBody ?: "{}").toRequestBody(JSON_MEDIA_TYPE))
                    "DELETE" -> builder.delete()
                    else -> error("Unsupported HTTP method: $method")
                }
                builder.build()
            } catch (e: IllegalArgumentException) {
                return HttpOutcome.NetworkError(e.message ?: "Invalid request")
            }

        val call = httpClient.newCall(request)
        val cancelHandle =
            ctx[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
        return try {
            ctx.ensureActive()
            call.execute().use { response ->
                val bodyText =
                    response.body
                        ?.byteStream()
                        ?.let { stream ->
                            OkHttpGitHubRawClient.readBoundedUtf8(stream, MAX_RESPONSE_BYTES, ctx)
                        }.orEmpty()
                if (response.code in 200..299) {
                    HttpOutcome.Ok(response.code, bodyText)
                } else {
                    val apiMsg =
                        try {
                            json.decodeFromString<ApiErrorDto>(bodyText).message
                        } catch (_: Exception) {
                            null
                        }
                    val detail = if (!apiMsg.isNullOrBlank()) "HTTP ${response.code}: $apiMsg" else "HTTP ${response.code}"
                    HttpOutcome.HttpError(response.code, detail)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            HttpOutcome.NetworkError(e.message ?: "Response too large")
        } catch (e: IOException) {
            if (!ctx.isActive || call.isCanceled()) {
                throw CancellationException("GitHub batch PR request cancelled", e)
            }
            HttpOutcome.NetworkError(e.message ?: "Network error")
        } finally {
            cancelHandle?.dispose()
        }
    }

    private sealed interface HttpOutcome {
        data class Ok(
            val code: Int,
            val body: String,
        ) : HttpOutcome

        data class HttpError(
            val code: Int,
            val message: String,
        ) : HttpOutcome

        data class NetworkError(
            val message: String,
        ) : HttpOutcome
    }

    @Serializable
    private data class GitRefDto(
        val `object`: ShaDto,
    )

    @Serializable
    private data class GitCommitDto(
        val tree: ShaDto,
    )

    @Serializable
    private data class ShaDto(
        val sha: String,
    )

    @Serializable
    private data class CreateBlobRequest(
        val content: String,
        val encoding: String,
    )

    @Serializable
    private data class CreateTreeRequest(
        @SerialName("base_tree") val baseTree: String,
        val tree: List<CreateTreeEntry>,
    )

    @Serializable
    private data class CreateTreeEntry(
        val path: String,
        val mode: String,
        val type: String,
        val sha: String,
    )

    @Serializable
    private data class CreateCommitRequest(
        val message: String,
        val tree: String,
        val parents: List<String>,
    )

    @Serializable
    private data class CreateRefRequest(
        val ref: String,
        val sha: String,
    )

    @Serializable
    private data class CreatePrRequest(
        val title: String,
        val head: String,
        val base: String,
        val body: String,
    )

    @Serializable
    private data class PrDto(
        val number: Int,
        @SerialName("html_url") val htmlUrl: String,
    )

    @Serializable
    private data class PrStateDto(
        val number: Int,
        val state: String,
        val merged: Boolean = false,
        @SerialName("merged_at") val mergedAt: String? = null,
        @SerialName("html_url") val htmlUrl: String,
    )

    @Serializable
    private data class ApiErrorDto(
        val message: String? = null,
    )

    companion object {
        private const val USER_AGENT = "CharEditor2/2.0"
        private const val MAX_RESPONSE_BYTES = 1024 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val SHA_REGEX = Regex("^[0-9a-fA-F]{7,40}$")
    }
}
