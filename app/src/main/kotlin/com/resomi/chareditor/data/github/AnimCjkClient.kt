package com.resomi.chareditor.data.github

import com.resomi.chareditor.data.IoStreamUtil
import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

sealed interface StrokeGuideFetchResult {
    data class Found(
        val svg: String,
    ) : StrokeGuideFetchResult

    data object NotFound : StrokeGuideFetchResult

    data class Error(
        val message: String,
    ) : StrokeGuideFetchResult
}

interface AnimCjkClient {
    suspend fun fetchStrokeGuideSvg(code: String): StrokeGuideFetchResult
}

/**
 * Zero-PAT read-only client fetching Traditional Chinese (`svgsZhHant`) stroke-order SVGs from
 * `parsimonhi/animCJK`, retrying transient HTTP 429/5xx or network errors, with automatic fallback
 * to `svgsZhHans` on HTTP 404.
 */
class OkHttpAnimCjkClient(
    private val httpClient: OkHttpClient = OkHttpGitHubRawClient.defaultHttpClient(),
    private val rawBaseUrl: String = DEFAULT_ANIMCJK_RAW_BASE_URL,
    private val retryDelayMs: (attempt: Int) -> Long = DEFAULT_RETRY_DELAY_MS,
) : AnimCjkClient {
    override suspend fun fetchStrokeGuideSvg(code: String): StrokeGuideFetchResult {
        val cp = parseValidCjkCodepoint(code) ?: return StrokeGuideFetchResult.Error("Invalid CJK code: $code")
        val base = rawBaseUrl.trimEnd('/')
        val hantUrl = "$base/svgsZhHant/$cp.svg"
        return when (val hantResult = executeGetWithRetries(hantUrl)) {
            is StrokeGuideFetchResult.Found -> hantResult
            is StrokeGuideFetchResult.Error -> hantResult
            StrokeGuideFetchResult.NotFound -> executeGetWithRetries("$base/svgsZhHans/$cp.svg")
        }
    }

    private suspend fun executeGetWithRetries(url: String): StrokeGuideFetchResult {
        var attempt = 0
        while (true) {
            val (result, retryable) = executeSingleGet(url)
            if (!retryable || attempt >= MAX_TRANSIENT_RETRIES) {
                return result
            }
            val backoffMs = retryDelayMs(attempt).coerceAtLeast(0L)
            if (backoffMs > 0L) delay(backoffMs)
            attempt++
        }
    }

    private suspend fun executeSingleGet(url: String): Pair<StrokeGuideFetchResult, Boolean> {
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "image/svg+xml, text/plain")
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
                        val body =
                            response.body
                                ?: return StrokeGuideFetchResult.Error("Empty response body") to true
                        val svg = IoStreamUtil.readBoundedUtf8(body.byteStream(), MAX_SVG_BYTES, coroutineContext)
                        StrokeGuideFetchResult.Found(svg) to false
                    }
                    404 -> StrokeGuideFetchResult.NotFound to false
                    429, 500, 502, 503, 504 -> StrokeGuideFetchResult.Error("HTTP ${response.code}") to true
                    else -> StrokeGuideFetchResult.Error("HTTP ${response.code}") to false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            StrokeGuideFetchResult.Error(e.message ?: "SVG response too large") to false
        } catch (e: IOException) {
            if (!coroutineContext.isActive || call.isCanceled()) {
                throw CancellationException("AnimCJK fetch cancelled", e)
            }
            StrokeGuideFetchResult.Error(e.message ?: "Network error") to true
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun parseValidCjkCodepoint(code: String): Int? {
        val normalized = code.trim().uppercase()
        if (normalized.length != 4) return null
        val cp = normalized.toIntOrNull(16) ?: return null
        return if (cp in Character.MIN_CJK_CODEPOINT..Character.MAX_CJK_CODEPOINT) cp else null
    }

    companion object {
        const val DEFAULT_ANIMCJK_RAW_BASE_URL: String = "https://raw.githubusercontent.com/parsimonhi/animCJK/master"
        private const val USER_AGENT: String = "CharEditor2/2.0"
        private const val MAX_SVG_BYTES: Int = 512 * 1024
        private const val MAX_TRANSIENT_RETRIES: Int = 2
        private val DEFAULT_RETRY_DELAY_MS: (Int) -> Long = { attempt -> if (attempt == 0) 250L else 600L }
    }
}
