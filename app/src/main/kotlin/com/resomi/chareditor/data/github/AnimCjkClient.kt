package com.resomi.chareditor.data.github

import com.resomi.chareditor.data.IoStreamUtil
import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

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
 * `parsimonhi/animCJK`, retrying transient HTTP 429/5xx or network errors, falling back to
 * `svgsZhHans` on HTTP 404, and failing over to `parsimonhi.github.io/animCJK` when the primary
 * host errors or times out.
 */
class OkHttpAnimCjkClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val rawBaseUrl: String = DEFAULT_ANIMCJK_RAW_BASE_URL,
    private val fallbackBaseUrl: String? = DEFAULT_ANIMCJK_FALLBACK_BASE_URL,
    private val retryDelayMs: (attempt: Int) -> Long = DEFAULT_RETRY_DELAY_MS,
    private val overallTimeoutMs: Long = DEFAULT_OVERALL_TIMEOUT_MS,
) : AnimCjkClient {
    private sealed interface GetOutcome {
        data class Found(
            val svg: String,
        ) : GetOutcome

        data object NotFound : GetOutcome

        data class HostError(
            val message: String,
            val retryable: Boolean,
        ) : GetOutcome

        data class LocalError(
            val message: String,
        ) : GetOutcome
    }

    override suspend fun fetchStrokeGuideSvg(code: String): StrokeGuideFetchResult {
        val cp = parseValidCjkCodepoint(code) ?: return StrokeGuideFetchResult.Error("Invalid CJK code: $code")
        val primary = rawBaseUrl.trim().trimEnd('/')
        val fallback = fallbackBaseUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() && it != primary }

        return withTimeoutOrNull(overallTimeoutMs) {
            fetchWithFallback(primary, fallback, cp)
        } ?: StrokeGuideFetchResult.Error("AnimCJK fetch timed out")
    }

    private suspend fun fetchWithFallback(
        primary: String,
        fallback: String?,
        cp: Int,
    ): StrokeGuideFetchResult {
        val primaryRetries = if (fallback != null) MAX_PRIMARY_RETRIES_WITH_FALLBACK else MAX_TRANSIENT_RETRIES
        return when (val hant = executeGetWithRetries("$primary/svgsZhHant/$cp.svg", primaryRetries)) {
            is GetOutcome.Found -> StrokeGuideFetchResult.Found(hant.svg)
            is GetOutcome.LocalError -> StrokeGuideFetchResult.Error(hant.message)
            is GetOutcome.HostError -> {
                if (fallback == null) {
                    StrokeGuideFetchResult.Error(hant.message)
                } else {
                    fetchBothFromFallback(fallback, cp, hant.message)
                }
            }
            GetOutcome.NotFound -> {
                when (val hans = executeGetWithRetries("$primary/svgsZhHans/$cp.svg", primaryRetries)) {
                    is GetOutcome.Found -> StrokeGuideFetchResult.Found(hans.svg)
                    GetOutcome.NotFound -> StrokeGuideFetchResult.NotFound
                    is GetOutcome.LocalError -> StrokeGuideFetchResult.Error(hans.message)
                    is GetOutcome.HostError -> {
                        if (fallback == null) {
                            StrokeGuideFetchResult.Error(hans.message)
                        } else {
                            // svgsZhHant already returned 404 on primary; only fetch svgsZhHans on fallback.
                            toFallbackResult(
                                executeGetWithRetries("$fallback/svgsZhHans/$cp.svg", MAX_FALLBACK_TRANSIENT_RETRIES),
                                hans.message,
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun fetchBothFromFallback(
        fallback: String,
        cp: Int,
        primaryError: String,
    ): StrokeGuideFetchResult {
        val fbHant = executeGetWithRetries("$fallback/svgsZhHant/$cp.svg", MAX_FALLBACK_TRANSIENT_RETRIES)
        val finalOutcome =
            if (fbHant is GetOutcome.NotFound) {
                executeGetWithRetries("$fallback/svgsZhHans/$cp.svg", MAX_FALLBACK_TRANSIENT_RETRIES)
            } else {
                fbHant
            }
        return toFallbackResult(finalOutcome, primaryError)
    }

    private fun toFallbackResult(
        outcome: GetOutcome,
        primaryError: String,
    ): StrokeGuideFetchResult =
        when (outcome) {
            is GetOutcome.Found -> StrokeGuideFetchResult.Found(outcome.svg)
            GetOutcome.NotFound -> StrokeGuideFetchResult.NotFound
            is GetOutcome.HostError -> StrokeGuideFetchResult.Error("$primaryError; fallback: ${outcome.message}")
            is GetOutcome.LocalError -> StrokeGuideFetchResult.Error("$primaryError; fallback: ${outcome.message}")
        }

    private suspend fun executeGetWithRetries(
        url: String,
        maxRetries: Int,
    ): GetOutcome {
        var attempt = 0
        while (true) {
            val outcome = executeSingleGet(url)
            val shouldRetry = outcome is GetOutcome.HostError && outcome.retryable && attempt < maxRetries
            if (!shouldRetry) {
                return outcome
            }
            val backoffMs = retryDelayMs(attempt).coerceAtLeast(0L)
            if (backoffMs > 0L) delay(backoffMs)
            attempt++
        }
    }

    private suspend fun executeSingleGet(url: String): GetOutcome {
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
                                ?: return GetOutcome.HostError("Empty response body", retryable = true)
                        val svg = IoStreamUtil.readBoundedUtf8(body.byteStream(), MAX_SVG_BYTES, coroutineContext)
                        GetOutcome.Found(svg)
                    }
                    404 -> GetOutcome.NotFound
                    429, 500, 502, 503, 504 -> GetOutcome.HostError("HTTP ${response.code}", retryable = true)
                    else -> GetOutcome.HostError("HTTP ${response.code}", retryable = false)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            GetOutcome.LocalError(e.message ?: "SVG response too large")
        } catch (e: IOException) {
            // Only treat as coroutine cancellation when the coroutine itself was cancelled;
            // OkHttp's callTimeout sets call.isCanceled() while coroutineContext is still active.
            // ensureActive() rethrows withTimeoutOrNull's original TimeoutCancellationException.
            coroutineContext.ensureActive()
            // Do not retry DNS failures or timeouts on the same hung host; fail over immediately.
            val retryable = e !is UnknownHostException && e !is InterruptedIOException
            GetOutcome.HostError(e.message ?: "Network error", retryable = retryable)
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
        const val DEFAULT_ANIMCJK_FALLBACK_BASE_URL: String = "https://parsimonhi.github.io/animCJK"
        private const val USER_AGENT: String = "CharEditor2/2.0"
        private const val MAX_SVG_BYTES: Int = 512 * 1024
        private const val MAX_TRANSIENT_RETRIES: Int = 2
        private const val MAX_PRIMARY_RETRIES_WITH_FALLBACK: Int = 1
        private const val MAX_FALLBACK_TRANSIENT_RETRIES: Int = 0
        private const val DEFAULT_OVERALL_TIMEOUT_MS: Long = 9_000L
        private val DEFAULT_RETRY_DELAY_MS: (Int) -> Long = { attempt -> if (attempt == 0) 250L else 600L }

        fun defaultHttpClient(baseClient: OkHttpClient = OkHttpGitHubRawClient.defaultHttpClient()): OkHttpClient =
            baseClient
                .newBuilder()
                .connectTimeout(2_500, TimeUnit.MILLISECONDS)
                .readTimeout(3_500, TimeUnit.MILLISECONDS)
                .callTimeout(4_000, TimeUnit.MILLISECONDS)
                .build()
    }
}
