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
    val blobSha: String = "",
    val hasJson: Boolean = blobSha.isNotEmpty(),
    val assetBlobSha: String? = null,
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
 * GitHub Trees API indexer for both `data/{4..9}/{CODE}.json` and scanned handwriting PNGs
 * `assets/{4..9}/{CODE}.png`. Uses a single recursive tree request (`?recursive=1`) when not
 * truncated (2 API calls total, 1 on `304 Not Modified`), and automatically falls back to a
 * non-recursive per-bucket walk (`data/4..9` + `assets/4..9`) if GitHub ever truncates the tree.
 */
class OkHttpGitHubTreesClient(
    private val httpClient: OkHttpClient = OkHttpGitHubRawClient.defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val owner: String = DEFAULT_OWNER,
    private val repo: String = DEFAULT_REPO,
    private val maxRecursiveResponseBytes: Int = DEFAULT_MAX_RECURSIVE_RESPONSE_BYTES,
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
            is HttpGetResult.TooLarge -> return GitHubTreesFetchResult.Error(refResponse.message)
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

                // Fast path: single recursive tree fetch covering both `data/` and `assets/`.
                val recursiveTree = fetchTree(base, commitSha, authToken, recursive = true, allowTruncated = true)
                val merged: Map<String, Pair<String?, String?>> =
                    when (recursiveTree) {
                        is TreeStepResult.Error -> return GitHubTreesFetchResult.Error(recursiveTree.message)
                        is TreeStepResult.Ok -> parseRecursiveEntries(recursiveTree.entries)
                        TreeStepResult.Truncated -> {
                            when (val fallback = fetchNonRecursiveFallback(base, commitSha, authToken)) {
                                is FallbackResult.Ok -> fallback.merged
                                is FallbackResult.Error -> return GitHubTreesFetchResult.Error(fallback.message)
                            }
                        }
                    }

                val entries =
                    merged.entries
                        .sortedBy { it.key }
                        .map { (code, shas) ->
                            val (jsonSha, assetSha) = shas
                            val cp = code.toInt(16)
                            GitHubTreeCharEntry(
                                code = code,
                                text = cp.toChar().toString(),
                                blobSha = jsonSha.orEmpty(),
                                hasJson = jsonSha != null,
                                assetBlobSha = assetSha,
                            )
                        }
                return GitHubTreesFetchResult.Updated(
                    commitSha = commitSha,
                    etag = refResponse.etag,
                    entries = entries,
                )
            }
        }
    }

    private fun parseRecursiveEntries(entries: List<GitTreeEntryDto>): Map<String, Pair<String?, String?>> {
        val merged = LinkedHashMap<String, Pair<String?, String?>>()
        for (item in entries) {
            if (item.type != "blob" || !SHA_REGEX.matches(item.sha)) continue
            val jsonCode = parseRecursivePath(item.path, rootDir = "data", ext = ".json")
            if (jsonCode != null) {
                val prev = merged[jsonCode]
                merged[jsonCode] = item.sha to prev?.second
                continue
            }
            val assetCode = parseRecursivePath(item.path, rootDir = "assets", ext = ".png")
            if (assetCode != null) {
                val prev = merged[assetCode]
                merged[assetCode] = prev?.first to item.sha
            }
        }
        return merged
    }

    private suspend fun fetchNonRecursiveFallback(
        base: String,
        commitSha: String,
        authToken: String?,
    ): FallbackResult {
        val rootTree = fetchTree(base, commitSha, authToken)
        if (rootTree is TreeStepResult.Error) return FallbackResult.Error(rootTree.message)
        if (rootTree !is TreeStepResult.Ok) return FallbackResult.Error("Root tree truncated")

        val merged = LinkedHashMap<String, Pair<String?, String?>>()

        val dataEntry = rootTree.entries.firstOrNull { it.type == "tree" && it.path == "data" }
        if (dataEntry != null) {
            val err =
                collectBucketFiles(base, dataEntry.sha, ".json", authToken) { code, sha ->
                    val prev = merged[code]
                    merged[code] = sha to prev?.second
                }
            if (err != null) return FallbackResult.Error(err)
        }

        val assetsEntry = rootTree.entries.firstOrNull { it.type == "tree" && it.path == "assets" }
        if (assetsEntry != null) {
            val err =
                collectBucketFiles(base, assetsEntry.sha, ".png", authToken) { code, sha ->
                    val prev = merged[code]
                    merged[code] = prev?.first to sha
                }
            if (err != null) return FallbackResult.Error(err)
        }

        return FallbackResult.Ok(merged)
    }

    private suspend fun collectBucketFiles(
        base: String,
        parentTreeSha: String,
        ext: String,
        authToken: String?,
        onEntry: (code: String, blobSha: String) -> Unit,
    ): String? {
        val parentTree = fetchTree(base, parentTreeSha, authToken)
        if (parentTree is TreeStepResult.Error) return parentTree.message
        if (parentTree !is TreeStepResult.Ok) return "GitHub tree response was truncated for $parentTreeSha"

        val bucketEntries =
            parentTree.entries.filter {
                it.type == "tree" && it.path.length == 1 && it.path[0] in '4'..'9'
            }
        for (bucket in bucketEntries) {
            val bucketTree = fetchTree(base, bucket.sha, authToken)
            if (bucketTree is TreeStepResult.Error) return bucketTree.message
            if (bucketTree !is TreeStepResult.Ok) return "GitHub tree response was truncated for ${bucket.sha}"
            val prefix = bucket.path[0]
            for (item in bucketTree.entries) {
                if (item.type != "blob" || !SHA_REGEX.matches(item.sha)) continue
                val code = parseBucketFileCode(item.path, prefix, ext) ?: continue
                onEntry(code, item.sha)
            }
        }
        return null
    }

    private suspend fun fetchTree(
        repoBase: String,
        treeSha: String,
        authToken: String?,
        recursive: Boolean = false,
        allowTruncated: Boolean = false,
    ): TreeStepResult {
        if (!SHA_REGEX.matches(treeSha)) return TreeStepResult.Error("Invalid tree SHA")
        val suffix = if (recursive) "?recursive=1" else ""
        val maxBytes = if (recursive) maxRecursiveResponseBytes else MAX_RESPONSE_BYTES
        val res =
            executeGet(
                url = "$repoBase/git/trees/$treeSha$suffix",
                ifNoneMatchEtag = null,
                authToken = authToken,
                maxResponseBytes = maxBytes,
            )
        return when (res) {
            is HttpGetResult.Ok -> {
                val dto =
                    try {
                        json.decodeFromString<GitTreeDto>(res.body)
                    } catch (e: Exception) {
                        return TreeStepResult.Error("Invalid tree payload: ${e.message ?: "parse error"}")
                    }
                if (dto.truncated) {
                    if (allowTruncated) {
                        TreeStepResult.Truncated
                    } else {
                        TreeStepResult.Error("GitHub tree response was truncated for $treeSha")
                    }
                } else {
                    TreeStepResult.Ok(dto.tree)
                }
            }
            is HttpGetResult.TooLarge -> {
                if (allowTruncated) {
                    TreeStepResult.Truncated
                } else {
                    TreeStepResult.Error(res.message)
                }
            }
            is HttpGetResult.NotModified -> TreeStepResult.Error("Unexpected 304 on tree $treeSha")
            is HttpGetResult.Error -> TreeStepResult.Error(res.message)
        }
    }

    private suspend fun executeGet(
        url: String,
        ifNoneMatchEtag: String?,
        authToken: String?,
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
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
                        val body = OkHttpGitHubRawClient.readBoundedUtf8(bodyStream, maxResponseBytes, ctx)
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
            HttpGetResult.TooLarge(e.message ?: "Response too large")
        } catch (e: IOException) {
            if (!ctx.isActive || call.isCanceled()) {
                throw CancellationException("GitHub API request cancelled", e)
            }
            HttpGetResult.Error(e.message ?: "Network error")
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun parseRecursivePath(
        path: String,
        rootDir: String,
        ext: String,
    ): String? {
        val prefix = "$rootDir/"
        if (!path.startsWith(prefix)) return null
        val rest = path.substring(prefix.length)
        if (rest.length < 3 || rest[1] != '/') return null
        val bucket = rest[0]
        if (bucket !in '4'..'9') return null
        return parseBucketFileCode(rest.substring(2), bucket, ext)
    }

    private fun parseBucketFileCode(
        fileName: String,
        expectedPrefix: Char,
        ext: String,
    ): String? {
        if (fileName.length != 4 + ext.length || !fileName.endsWith(ext)) return null
        val code = fileName.substring(0, 4)
        if (code[0] != expectedPrefix || code.any { it !in '0'..'9' && it !in 'A'..'F' }) return null
        val cp = code.toIntOrNull(16) ?: return null
        return if (cp in Character.MIN_CJK_CODEPOINT..Character.MAX_CJK_CODEPOINT) code else null
    }

    private sealed interface FallbackResult {
        data class Ok(
            val merged: Map<String, Pair<String?, String?>>,
        ) : FallbackResult

        data class Error(
            val message: String,
        ) : FallbackResult
    }

    private sealed interface HttpGetResult {
        data class Ok(
            val body: String,
            val etag: String?,
        ) : HttpGetResult

        data object NotModified : HttpGetResult

        data class TooLarge(
            val message: String,
        ) : HttpGetResult

        data class Error(
            val message: String,
        ) : HttpGetResult
    }

    private sealed interface TreeStepResult {
        data class Ok(
            val entries: List<GitTreeEntryDto>,
        ) : TreeStepResult

        data object Truncated : TreeStepResult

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
        private const val DEFAULT_MAX_RECURSIVE_RESPONSE_BYTES: Int = 12 * 1024 * 1024
        private val SHA_REGEX = Regex("^[0-9a-fA-F]{7,40}$")
    }
}
