package com.resomi.chareditor.data.github

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

data class PatDiagnosticReport(
    val isValid: Boolean,
    val userLogin: String? = null,
    val hasRepoPush: Boolean = false,
    val hasPullsRead: Boolean = false,
    val summary: String,
)

interface GitHubPatDiagnosticsClient {
    suspend fun testPat(token: String): PatDiagnosticReport
}

/**
 * Verifies a Fine-Grained GitHub PAT against `GET /user`, `GET /repos/arthurhsu/calligraphy`
 * (`permissions.push == true`), and PR read access (`GET /repos/.../pulls?state=open&per_page=1`).
 */
class OkHttpGitHubPatDiagnosticsClient(
    private val httpClient: OkHttpClient = OkHttpGitHubRawClient.defaultHttpClient(),
    private val apiBaseUrl: String = OkHttpGitHubTreesClient.DEFAULT_API_BASE_URL,
    private val owner: String = OkHttpGitHubTreesClient.DEFAULT_OWNER,
    private val repo: String = OkHttpGitHubTreesClient.DEFAULT_REPO,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : GitHubPatDiagnosticsClient {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun testPat(token: String): PatDiagnosticReport =
        withContext(ioDispatcher) {
            val cleanToken = token.trim()
            if (cleanToken.isEmpty() || cleanToken.any { it.code < 0x21 || it.code > 0x7E }) {
                return@withContext PatDiagnosticReport(
                    isValid = false,
                    summary = "Invalid PAT format (empty or contains whitespace/control characters)",
                )
            }
            val apiBase = apiBaseUrl.trimEnd('/')

            // 1. Verify token identity via GET /user.
            val userRes = executeGet("$apiBase/user", cleanToken)
            val login =
                when (userRes) {
                    is GetResult.Ok -> {
                        val dto =
                            try {
                                json.decodeFromString<UserDto>(userRes.body)
                            } catch (_: Exception) {
                                null
                            }
                        dto?.login?.takeIf { it.isNotBlank() }
                            ?: return@withContext PatDiagnosticReport(
                                isValid = false,
                                summary = "Unexpected /user response from GitHub",
                            )
                    }
                    is GetResult.HttpError -> {
                        val msg =
                            if (userRes.code == 401) {
                                "PAT rejected by GitHub (HTTP 401 Unauthorized)"
                            } else {
                                "GET /user failed (HTTP ${userRes.code})"
                            }
                        return@withContext PatDiagnosticReport(isValid = false, summary = msg)
                    }
                    is GetResult.Failure -> {
                        return@withContext PatDiagnosticReport(
                            isValid = false,
                            summary = "Network error checking /user: ${userRes.message}",
                        )
                    }
                }

            // 2. Verify repository access and push permission (Contents: Read & Write).
            val repoRes = executeGet("$apiBase/repos/$owner/$repo", cleanToken)
            val hasPush =
                when (repoRes) {
                    is GetResult.Ok -> {
                        val dto =
                            try {
                                json.decodeFromString<RepoDto>(repoRes.body)
                            } catch (_: Exception) {
                                null
                            }
                        dto?.permissions?.push == true
                    }
                    is GetResult.HttpError -> {
                        return@withContext PatDiagnosticReport(
                            isValid = false,
                            userLogin = login,
                            summary = "Authenticated as @$login, but $owner/$repo returned HTTP ${repoRes.code}",
                        )
                    }
                    is GetResult.Failure -> {
                        return@withContext PatDiagnosticReport(
                            isValid = false,
                            userLogin = login,
                            summary = "Network error checking repo: ${repoRes.message}",
                        )
                    }
                }

            // 3. Verify Pull Requests read access.
            val pullsRes = executeGet("$apiBase/repos/$owner/$repo/pulls?state=open&per_page=1", cleanToken)
            val pullsHttpError = (pullsRes as? GetResult.HttpError)?.code
            val hasPullsRead =
                when (pullsRes) {
                    is GetResult.Ok -> true
                    is GetResult.HttpError -> false
                    is GetResult.Failure -> {
                        return@withContext PatDiagnosticReport(
                            isValid = false,
                            userLogin = login,
                            hasRepoPush = hasPush,
                            summary = "Network error checking pull requests: ${pullsRes.message}",
                        )
                    }
                }

            val allOk = hasPush && hasPullsRead
            val summary =
                when {
                    allOk ->
                        "OK (@$login): authenticated and repo access verified for $owner/$repo. " +
                            "Confirm Fine-Grained PAT grants Contents (Read & Write) and Pull requests (Read & Write)."
                    !hasPush ->
                        "@$login lacks push access on $owner/$repo (grant 'Contents: Read & Write')."
                    pullsHttpError == 403 ->
                        "@$login cannot read PRs on $owner/$repo (HTTP 403; grant 'Pull requests: Read & Write')."
                    else ->
                        "Pull requests check on $owner/$repo returned HTTP $pullsHttpError."
                }
            PatDiagnosticReport(
                isValid = allOk,
                userLogin = login,
                hasRepoPush = hasPush,
                hasPullsRead = hasPullsRead,
                summary = summary,
            )
        }

    private suspend fun executeGet(
        url: String,
        token: String,
    ): GetResult {
        val ctx = currentCoroutineContext()
        val request =
            try {
                Request
                    .Builder()
                    .url(url)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", USER_AGENT)
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
            } catch (e: IllegalArgumentException) {
                return GetResult.Failure(e.message ?: "Invalid request header")
            }

        val call = httpClient.newCall(request)
        val cancelHandle =
            ctx[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
        return try {
            ctx.ensureActive()
            call.execute().use { response ->
                if (response.code == 200) {
                    val stream = response.body?.byteStream() ?: return GetResult.Failure("Empty response body")
                    val body = OkHttpGitHubRawClient.readBoundedUtf8(stream, MAX_RESPONSE_BYTES, ctx)
                    GetResult.Ok(body)
                } else {
                    GetResult.HttpError(response.code)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            GetResult.Failure(e.message ?: "Response too large")
        } catch (e: IOException) {
            if (!ctx.isActive || call.isCanceled()) {
                throw CancellationException("PAT diagnostics request cancelled", e)
            }
            GetResult.Failure(e.message ?: "Network error")
        } finally {
            cancelHandle?.dispose()
        }
    }

    private sealed interface GetResult {
        data class Ok(
            val body: String,
        ) : GetResult

        data class HttpError(
            val code: Int,
        ) : GetResult

        data class Failure(
            val message: String,
        ) : GetResult
    }

    @Serializable
    private data class UserDto(
        val login: String,
    )

    @Serializable
    private data class RepoDto(
        val permissions: RepoPermissionsDto? = null,
    )

    @Serializable
    private data class RepoPermissionsDto(
        val push: Boolean = false,
    )

    companion object {
        private const val USER_AGENT = "CharEditor2/2.0"
        private const val MAX_RESPONSE_BYTES = 512 * 1024
    }
}
