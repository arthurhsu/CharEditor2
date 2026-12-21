package com.resomi.chareditor.data.github

import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed interface GitHubRawFetchResult {
    data class Found(
        val json: String,
    ) : GitHubRawFetchResult

    data object NotFound : GitHubRawFetchResult

    data class Error(
        val message: String,
    ) : GitHubRawFetchResult
}

interface GitHubRawClient {
    suspend fun fetchCharacterJson(
        code: String,
        ref: String = DEFAULT_BRANCH,
    ): GitHubRawFetchResult

    companion object {
        const val DEFAULT_BRANCH: String = "master"
    }
}

/**
 * Zero-PAT read-only client for fetching canonical character JSON files from
 * `arthurhsu/calligraphy` (`data/{firstHex}/{CODE}.json`).
 */
class OkHttpGitHubRawClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val rawBaseUrl: String = DEFAULT_RAW_BASE_URL,
) : GitHubRawClient {
    override suspend fun fetchCharacterJson(
        code: String,
        ref: String,
    ): GitHubRawFetchResult {
        val normalized = code.trim().uppercase()
        if (!isValidCjkHexCode(normalized)) {
            return GitHubRawFetchResult.Error("Invalid CJK code: $code")
        }
        val cleanRef = ref.trim()
        if (cleanRef.isEmpty() ||
            !SAFE_REF_REGEX.matches(cleanRef) ||
            cleanRef.contains("..") ||
            cleanRef.startsWith('/') ||
            cleanRef.endsWith('/')
        ) {
            return GitHubRawFetchResult.Error("Invalid Git ref")
        }
        val url = "${rawBaseUrl.trimEnd('/')}/$cleanRef/data/${normalized[0]}/$normalized.json"
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .get()
                .build()

        val call = httpClient.newCall(request)
        val coroutineContext = currentCoroutineContext()
        val cancelHandle =
            coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }

        return try {
            coroutineContext.ensureActive()
            call.execute().use { response ->
                when (response.code) {
                    200 -> {
                        val body = response.body ?: return GitHubRawFetchResult.Error("Empty response body")
                        val text = readBoundedUtf8(body.byteStream(), MAX_RESPONSE_BYTES, coroutineContext)
                        GitHubRawFetchResult.Found(text)
                    }
                    404 -> GitHubRawFetchResult.NotFound
                    else -> GitHubRawFetchResult.Error("HTTP ${response.code}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            GitHubRawFetchResult.Error(e.message ?: "Response too large")
        } catch (e: IOException) {
            if (!coroutineContext.isActive || call.isCanceled()) {
                throw CancellationException("GitHub raw fetch cancelled", e)
            }
            GitHubRawFetchResult.Error(e.message ?: "Network error")
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun isValidCjkHexCode(code: String): Boolean {
        if (code.length != 4) return false
        val cp = code.toIntOrNull(16) ?: return false
        return cp in Character.MIN_CJK_CODEPOINT..Character.MAX_CJK_CODEPOINT
    }

    companion object {
        const val DEFAULT_RAW_BASE_URL: String = "https://raw.githubusercontent.com/arthurhsu/calligraphy"
        private const val USER_AGENT: String = "CharEditor2/2.0"
        private const val MAX_RESPONSE_BYTES: Int = 1024 * 1024
        private val SAFE_REF_REGEX = Regex("^[A-Za-z0-9._/-]{1,128}$")

        fun defaultHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()

        internal fun readBoundedUtf8(
            input: java.io.InputStream,
            maxBytes: Int,
            coroutineContext: kotlin.coroutines.CoroutineContext,
        ): String {
            val buffer = ByteArray(8 * 1024)
            val output = ByteArrayOutputStream()
            var total = 0
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read == -1) break
                total += read
                require(total <= maxBytes) { "Response exceeds ${maxBytes / 1024} KB limit" }
                output.write(buffer, 0, read)
            }
            return output.toString(Charsets.UTF_8.name())
        }
    }
}
