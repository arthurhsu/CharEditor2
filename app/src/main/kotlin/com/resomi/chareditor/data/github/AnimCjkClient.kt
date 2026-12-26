package com.resomi.chareditor.data.github

import com.resomi.chareditor.data.IoStreamUtil
import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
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
 * `parsimonhi/animcjk`, with automatic fallback to `svgsZhHans` on HTTP 404.
 */
class OkHttpAnimCjkClient(
    private val httpClient: OkHttpClient = OkHttpGitHubRawClient.defaultHttpClient(),
    private val rawBaseUrl: String = DEFAULT_ANIMCJK_RAW_BASE_URL,
) : AnimCjkClient {
    override suspend fun fetchStrokeGuideSvg(code: String): StrokeGuideFetchResult {
        val cp = parseValidCjkCodepoint(code) ?: return StrokeGuideFetchResult.Error("Invalid CJK code: $code")
        val base = rawBaseUrl.trimEnd('/')
        val hantUrl = "$base/svgsZhHant/$cp.svg"
        return when (val hantResult = executeGet(hantUrl)) {
            is StrokeGuideFetchResult.Found -> hantResult
            is StrokeGuideFetchResult.Error -> hantResult
            StrokeGuideFetchResult.NotFound -> executeGet("$base/svgsZhHans/$cp.svg")
        }
    }

    private suspend fun executeGet(url: String): StrokeGuideFetchResult {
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
                        val body = response.body ?: return StrokeGuideFetchResult.Error("Empty response body")
                        val svg = IoStreamUtil.readBoundedUtf8(body.byteStream(), MAX_SVG_BYTES, coroutineContext)
                        StrokeGuideFetchResult.Found(svg)
                    }
                    404 -> StrokeGuideFetchResult.NotFound
                    else -> StrokeGuideFetchResult.Error("HTTP ${response.code}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            StrokeGuideFetchResult.Error(e.message ?: "SVG response too large")
        } catch (e: IOException) {
            if (!coroutineContext.isActive || call.isCanceled()) {
                throw CancellationException("AnimCJK fetch cancelled", e)
            }
            StrokeGuideFetchResult.Error(e.message ?: "Network error")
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
        const val DEFAULT_ANIMCJK_RAW_BASE_URL: String = "https://raw.githubusercontent.com/parsimonhi/animcjk/master"
        private const val USER_AGENT: String = "CharEditor2/2.0"
        private const val MAX_SVG_BYTES: Int = 512 * 1024
    }
}
