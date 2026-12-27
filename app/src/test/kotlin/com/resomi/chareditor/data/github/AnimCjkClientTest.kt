package com.resomi.chareditor.data.github

import com.resomi.chareditor.data.local.FileStrokeGuideStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

class AnimCjkClientTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpAnimCjkClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client =
            OkHttpAnimCjkClient(
                rawBaseUrl = server.url("/").toString(),
                fallbackBaseUrl = null,
                retryDelayMs = { 0L },
            )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun fetchStrokeGuideSvg_prefersZhHantAndFallsBackToZhHansOn404() =
        runTest {
            val sampleSvg = """<svg><path clip-path="url(#z1)" d="M100 500L900 500"/></svg>"""
            // 5B57 == decimal 23383 ("字") -> hits svgsZhHant/23383.svg directly.
            server.enqueue(MockResponse().setResponseCode(200).setBody(sampleSvg))
            val res1 = client.fetchStrokeGuideSvg("5B57")
            assertEquals(StrokeGuideFetchResult.Found(sampleSvg), res1)
            assertEquals("/svgsZhHant/23383.svg", server.takeRequest().path)

            // 4E2D == decimal 20013 ("中"): 404 on ZhHant -> falls back to svgsZhHans/20013.svg.
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(200).setBody(sampleSvg))
            val res2 = client.fetchStrokeGuideSvg("4E2D")
            assertEquals(StrokeGuideFetchResult.Found(sampleSvg), res2)
            assertEquals("/svgsZhHant/20013.svg", server.takeRequest().path)
            assertEquals("/svgsZhHans/20013.svg", server.takeRequest().path)

            // Invalid code fails locally without HTTP request.
            val bad = client.fetchStrokeGuideSvg("ZZZZ")
            assertTrue(bad is StrokeGuideFetchResult.Error)
            assertEquals(3, server.requestCount)
        }

    @Test
    fun fileStrokeGuideStore_persistsAndLoadsCanonicalCodesSafely() {
        val store = FileStrokeGuideStore(tempFolder.newFolder("guides"))
        assertNull(store.loadGuideSvg("5B57"))

        val svg = """<svg><path clip-path="url(#c1)" d="M10 10L90 90"/></svg>"""
        store.saveGuideSvg("5b57", svg)
        assertEquals(svg, store.loadGuideSvg("5B57"))
        assertNull(store.loadGuideSvg("../5B57"))
    }

    @Test
    fun fetchStrokeGuideSvg_retriesTransient503AndSucceeds() =
        runTest {
            val sampleSvg = """<svg><path clip-path="url(#c1)" d="M100 500L900 500"/></svg>"""
            // 50F9 == decimal 20729 ("價"): two transient HTTP 503s then 200.
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(200).setBody(sampleSvg))

            val res = client.fetchStrokeGuideSvg("50F9")
            assertEquals(StrokeGuideFetchResult.Found(sampleSvg), res)
            assertEquals(3, server.requestCount)
            assertEquals("/svgsZhHant/20729.svg", server.takeRequest().path)
        }

    @Test
    fun fetchStrokeGuideSvg_exhaustsTransientRetriesAndDoesNotRetryClient400() =
        runTest {
            // Exhausts 1 initial + 2 retries on HTTP 503 -> returns Error("HTTP 503").
            repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }
            val err503 = client.fetchStrokeGuideSvg("50F9")
            assertEquals(StrokeGuideFetchResult.Error("HTTP 503"), err503)
            assertEquals(3, server.requestCount)

            // Non-retryable HTTP 400 fails immediately without retrying.
            server.enqueue(MockResponse().setResponseCode(400))
            val err400 = client.fetchStrokeGuideSvg("50F9")
            assertEquals(StrokeGuideFetchResult.Error("HTTP 400"), err400)
            assertEquals(4, server.requestCount)
        }

    @Test
    fun fetchStrokeGuideSvg_fallsBackToMirrorWhenPrimaryErrorsAndSkipsRedundantZhHant() =
        runTest {
            val fallbackServer = MockWebServer()
            fallbackServer.start()
            try {
                val mirrorClient =
                    OkHttpAnimCjkClient(
                        rawBaseUrl = server.url("/").toString(),
                        fallbackBaseUrl = fallbackServer.url("/").toString(),
                        retryDelayMs = { 0L },
                    )
                val sampleSvg = """<svg><path clip-path="url(#c1)" d="M100 500L900 500"/></svg>"""

                // 514D == decimal 20813 ("免"): primary exhausts 1 retry (2 attempts) -> fallback serves 200.
                repeat(2) { server.enqueue(MockResponse().setResponseCode(503)) }
                fallbackServer.enqueue(MockResponse().setResponseCode(200).setBody(sampleSvg))
                assertEquals(StrokeGuideFetchResult.Found(sampleSvg), mirrorClient.fetchStrokeGuideSvg("514D"))
                assertEquals(2, server.requestCount)
                assertEquals(1, fallbackServer.requestCount)
                assertEquals("/svgsZhHant/20813.svg", fallbackServer.takeRequest().path)

                // Fallback also falls through from svgsZhHant 404 to svgsZhHans 200.
                repeat(2) { server.enqueue(MockResponse().setResponseCode(503)) }
                fallbackServer.enqueue(MockResponse().setResponseCode(404))
                fallbackServer.enqueue(MockResponse().setResponseCode(200).setBody(sampleSvg))
                assertEquals(StrokeGuideFetchResult.Found(sampleSvg), mirrorClient.fetchStrokeGuideSvg("4E2D"))
                assertEquals("/svgsZhHant/20013.svg", fallbackServer.takeRequest().path)
                assertEquals("/svgsZhHans/20013.svg", fallbackServer.takeRequest().path)

                // Primary ZhHant 404 + ZhHans 503 -> fallback jumps straight to svgsZhHans without re-checking ZhHant.
                server.enqueue(MockResponse().setResponseCode(404))
                repeat(2) { server.enqueue(MockResponse().setResponseCode(503)) }
                fallbackServer.enqueue(MockResponse().setResponseCode(200).setBody(sampleSvg))
                assertEquals(StrokeGuideFetchResult.Found(sampleSvg), mirrorClient.fetchStrokeGuideSvg("5B57"))
                assertEquals("/svgsZhHans/23383.svg", fallbackServer.takeRequest().path)
            } finally {
                fallbackServer.shutdown()
            }
        }

    @Test
    fun fetchStrokeGuideSvg_handlesNotFoundOversizedSvgDuplicateUrlAndDualErrors() =
        runTest {
            val fallbackServer = MockWebServer()
            fallbackServer.start()
            try {
                val mirrorClient =
                    OkHttpAnimCjkClient(
                        rawBaseUrl = server.url("/").toString(),
                        fallbackBaseUrl = fallbackServer.url("/").toString(),
                        retryDelayMs = { 0L },
                    )

                // Primary 404 on both ZhHant and ZhHans -> NotFound without touching fallback.
                server.enqueue(MockResponse().setResponseCode(404))
                server.enqueue(MockResponse().setResponseCode(404))
                assertEquals(StrokeGuideFetchResult.NotFound, mirrorClient.fetchStrokeGuideSvg("514D"))
                assertEquals(2, server.requestCount)
                assertEquals(0, fallbackServer.requestCount)

                // Oversized SVG (>512 KB) fails locally without hitting fallback.
                val oversized = "x".repeat(512 * 1024 + 16)
                server.enqueue(MockResponse().setResponseCode(200).setBody(oversized))
                val sizeErr = mirrorClient.fetchStrokeGuideSvg("514D")
                assertTrue(sizeErr is StrokeGuideFetchResult.Error)
                assertEquals(0, fallbackServer.requestCount)

                // Primary 503 + fallback 404 on both scripts -> NotFound.
                repeat(2) { server.enqueue(MockResponse().setResponseCode(503)) }
                fallbackServer.enqueue(MockResponse().setResponseCode(404))
                fallbackServer.enqueue(MockResponse().setResponseCode(404))
                assertEquals(StrokeGuideFetchResult.NotFound, mirrorClient.fetchStrokeGuideSvg("514D"))

                // Primary 503 (2 attempts) + fallback 502 (1 attempt) -> combined error.
                repeat(2) { server.enqueue(MockResponse().setResponseCode(503)) }
                fallbackServer.enqueue(MockResponse().setResponseCode(502))
                assertEquals(
                    StrokeGuideFetchResult.Error("HTTP 503; fallback: HTTP 502"),
                    mirrorClient.fetchStrokeGuideSvg("514D"),
                )

                // Identical fallbackBaseUrl (modulo trailing slash/whitespace) skips duplicate fallback.
                val baseUrl = server.url("/").toString()
                val sameUrlClient =
                    OkHttpAnimCjkClient(
                        rawBaseUrl = baseUrl,
                        fallbackBaseUrl = "  ${baseUrl.trimEnd('/')}  ",
                        retryDelayMs = { 0L },
                    )
                val beforeCount = server.requestCount
                repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }
                assertEquals(StrokeGuideFetchResult.Error("HTTP 503"), sameUrlClient.fetchStrokeGuideSvg("514D"))
                assertEquals(beforeCount + 3, server.requestCount)
            } finally {
                fallbackServer.shutdown()
            }
        }

    @Test
    fun fetchStrokeGuideSvg_failsOverOnOkHttpCallTimeoutAndRespectsCancellation() =
        runBlocking {
            val fallbackServer = MockWebServer()
            fallbackServer.start()
            try {
                val sampleSvg = """<svg><path clip-path="url(#c1)" d="M100 500L900 500"/></svg>"""
                val shortTimeoutHttp =
                    OkHttpClient
                        .Builder()
                        .callTimeout(400, TimeUnit.MILLISECONDS)
                        .build()
                val timeoutClient =
                    OkHttpAnimCjkClient(
                        httpClient = shortTimeoutHttp,
                        rawBaseUrl = server.url("/").toString(),
                        fallbackBaseUrl = fallbackServer.url("/").toString(),
                        retryDelayMs = { 0L },
                        // Realistic ratio (< 2 * callTimeout): proves immediate failover on first timeout.
                        overallTimeoutMs = 750L,
                    )

                // Primary stalls past OkHttp callTimeout -> fails over after 1 attempt without retrying primary.
                server.enqueue(MockResponse().setBody(sampleSvg).setHeadersDelay(1000, TimeUnit.MILLISECONDS))
                fallbackServer.enqueue(MockResponse().setResponseCode(200).setBody(sampleSvg))
                val res = timeoutClient.fetchStrokeGuideSvg("514D")
                assertEquals(StrokeGuideFetchResult.Found(sampleSvg), res)
                assertEquals(1, server.requestCount)
                assertEquals(1, fallbackServer.requestCount)

                // Overall timeout caps hung hosts cleanly without hanging indefinitely.
                val cappedClient =
                    OkHttpAnimCjkClient(
                        httpClient = OkHttpClient.Builder().callTimeout(2, TimeUnit.SECONDS).build(),
                        rawBaseUrl = server.url("/").toString(),
                        fallbackBaseUrl = fallbackServer.url("/").toString(),
                        retryDelayMs = { 0L },
                        overallTimeoutMs = 200L,
                    )
                server.enqueue(MockResponse().setBody(sampleSvg).setHeadersDelay(1500, TimeUnit.MILLISECONDS))
                val timedOut = cappedClient.fetchStrokeGuideSvg("514D")
                assertEquals(StrokeGuideFetchResult.Error("AnimCJK fetch timed out"), timedOut)

                // External coroutine cancellation must propagate immediately without hitting fallback.
                val beforeFallback = fallbackServer.requestCount
                server.enqueue(MockResponse().setBody(sampleSvg).setHeadersDelay(2000, TimeUnit.MILLISECONDS))
                val deferred =
                    async(Dispatchers.IO) {
                        OkHttpAnimCjkClient(
                            httpClient = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build(),
                            rawBaseUrl = server.url("/").toString(),
                            fallbackBaseUrl = fallbackServer.url("/").toString(),
                            retryDelayMs = { 0L },
                        ).fetchStrokeGuideSvg("514D")
                    }
                delay(80)
                deferred.cancel()
                var cancelled = false
                try {
                    deferred.await()
                } catch (_: CancellationException) {
                    cancelled = true
                }
                assertTrue("Expected CancellationException on cancelled fetch", cancelled)
                assertEquals(beforeFallback, fallbackServer.requestCount)
            } finally {
                fallbackServer.shutdown()
            }
        }
}
