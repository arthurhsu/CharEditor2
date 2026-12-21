package com.resomi.chareditor.data.github

import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import okhttp3.OkHttpClient
import okhttp3.Request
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

sealed interface GitHubAssetFetchResult {
    data class Found(
        val bytes: ByteArray,
    ) : GitHubAssetFetchResult {
        override fun equals(other: Any?): Boolean = other is Found && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    data object NotFound : GitHubAssetFetchResult

    data class Error(
        val message: String,
    ) : GitHubAssetFetchResult
}

interface GitHubRawClient {
    suspend fun fetchCharacterJson(
        code: String,
        ref: String = DEFAULT_BRANCH,
    ): GitHubRawFetchResult

    suspend fun fetchAssetPng(
        code: String,
        ref: String = DEFAULT_BRANCH,
    ): GitHubAssetFetchResult = GitHubAssetFetchResult.NotFound

    companion object {
        const val DEFAULT_BRANCH: String = "master"
    }
}

/**
 * Zero-PAT read-only client for fetching canonical character JSON files (`data/{firstHex}/{CODE}.json`)
 * and scanned handwriting reference PNGs (`assets/{firstHex}/{CODE}.png`) from `arthurhsu/calligraphy`.
 */
class OkHttpGitHubRawClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val rawBaseUrl: String = DEFAULT_RAW_BASE_URL,
) : GitHubRawClient {
    override suspend fun fetchCharacterJson(
        code: String,
        ref: String,
    ): GitHubRawFetchResult {
        val (normalized, cleanRef) =
            validateCodeAndRef(code, ref)
                ?: return GitHubRawFetchResult.Error(validationErrorMessage(code, ref))
        val url = "${rawBaseUrl.trimEnd('/')}/$cleanRef/data/${normalized[0]}/$normalized.json"
        return when (val bytesResult = executeRawGet(url, acceptHeader = "application/json", maxBytes = MAX_RESPONSE_BYTES)) {
            is RawBytesResult.Found -> GitHubRawFetchResult.Found(bytesResult.bytes.toString(Charsets.UTF_8))
            RawBytesResult.NotFound -> GitHubRawFetchResult.NotFound
            is RawBytesResult.Error -> GitHubRawFetchResult.Error(bytesResult.message)
        }
    }

    override suspend fun fetchAssetPng(
        code: String,
        ref: String,
    ): GitHubAssetFetchResult {
        val (normalized, cleanRef) =
            validateCodeAndRef(code, ref)
                ?: return GitHubAssetFetchResult.Error(validationErrorMessage(code, ref))
        val url = "${rawBaseUrl.trimEnd('/')}/$cleanRef/assets/${normalized[0]}/$normalized.png"
        return when (val bytesResult = executeRawGet(url, acceptHeader = "image/png", maxBytes = MAX_ASSET_BYTES)) {
            is RawBytesResult.Found -> GitHubAssetFetchResult.Found(bytesResult.bytes)
            RawBytesResult.NotFound -> GitHubAssetFetchResult.NotFound
            is RawBytesResult.Error -> GitHubAssetFetchResult.Error(bytesResult.message)
        }
    }

    private suspend fun executeRawGet(
        url: String,
        acceptHeader: String,
        maxBytes: Int,
    ): RawBytesResult {
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", acceptHeader)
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
                        val body = response.body ?: return RawBytesResult.Error("Empty response body")
                        val bytes =
                            com.resomi.chareditor.data.IoStreamUtil
                                .readBoundedBytes(body.byteStream(), maxBytes, coroutineContext)
                        RawBytesResult.Found(bytes)
                    }
                    404 -> RawBytesResult.NotFound
                    else -> RawBytesResult.Error("HTTP ${response.code}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            RawBytesResult.Error(e.message ?: "Response too large")
        } catch (e: IOException) {
            if (!coroutineContext.isActive || call.isCanceled()) {
                throw CancellationException("GitHub raw fetch cancelled", e)
            }
            RawBytesResult.Error(e.message ?: "Network error")
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun validateCodeAndRef(
        code: String,
        ref: String,
    ): Pair<String, String>? {
        val normalized = code.trim().uppercase()
        if (!isValidCjkHexCode(normalized)) return null
        val cleanRef = ref.trim()
        if (cleanRef.isEmpty() ||
            !SAFE_REF_REGEX.matches(cleanRef) ||
            cleanRef.contains("..") ||
            cleanRef.startsWith('/') ||
            cleanRef.endsWith('/')
        ) {
            return null
        }
        return normalized to cleanRef
    }

    private fun validationErrorMessage(
        code: String,
        ref: String,
    ): String {
        val normalized = code.trim().uppercase()
        return if (!isValidCjkHexCode(normalized)) {
            "Invalid CJK code: $code"
        } else {
            "Invalid Git ref"
        }
    }

    private fun isValidCjkHexCode(code: String): Boolean {
        if (code.length != 4) return false
        val cp = code.toIntOrNull(16) ?: return false
        return cp in Character.MIN_CJK_CODEPOINT..Character.MAX_CJK_CODEPOINT
    }

    private sealed interface RawBytesResult {
        data class Found(
            val bytes: ByteArray,
        ) : RawBytesResult

        data object NotFound : RawBytesResult

        data class Error(
            val message: String,
        ) : RawBytesResult
    }

    companion object {
        const val DEFAULT_RAW_BASE_URL: String = "https://raw.githubusercontent.com/arthurhsu/calligraphy"
        private const val USER_AGENT: String = "CharEditor2/2.0"
        private const val MAX_RESPONSE_BYTES: Int = 1024 * 1024
        private const val MAX_ASSET_BYTES: Int = 10 * 1024 * 1024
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
        ): String =
            com.resomi.chareditor.data.IoStreamUtil
                .readBoundedUtf8(input, maxBytes, coroutineContext)
    }
}
