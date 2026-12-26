package com.resomi.chareditor.data.github

import com.resomi.chareditor.data.local.FileStrokeGuideStore
import kotlinx.coroutines.test.runTest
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

class AnimCjkClientTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpAnimCjkClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpAnimCjkClient(rawBaseUrl = server.url("/").toString())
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
}
