package com.resomi.chareditor.data.github

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GitHubRawClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpGitHubRawClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpGitHubRawClient(rawBaseUrl = server.url("/").toString())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun fetchCharacterJson_parsesGolden200AndRequestsExpectedPath() =
        runTest {
            val fixture =
                requireNotNull(javaClass.classLoader?.getResourceAsStream("fixtures/6C38.json"))
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
            server.enqueue(MockResponse().setResponseCode(200).setBody(fixture))

            val result = client.fetchCharacterJson("6c38")
            assertTrue(result is GitHubRawFetchResult.Found)
            assertEquals(fixture, (result as GitHubRawFetchResult.Found).json)

            val recorded = server.takeRequest()
            assertEquals("/master/data/6/6C38.json", recorded.path)
        }

    @Test
    fun fetchCharacterJson_handles404HttpErrorsOversizeAndInvalidCode() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(404))
            assertEquals(GitHubRawFetchResult.NotFound, client.fetchCharacterJson("4E8C"))

            server.enqueue(MockResponse().setResponseCode(503))
            val err = client.fetchCharacterJson("4E8C")
            assertTrue(err is GitHubRawFetchResult.Error)
            assertEquals("HTTP 503", (err as GitHubRawFetchResult.Error).message)

            val oversized = "a".repeat(1024 * 1024 + 64)
            server.enqueue(MockResponse().setResponseCode(200).setBody(oversized))
            val sizeErr = client.fetchCharacterJson("4E8C")
            assertTrue(sizeErr is GitHubRawFetchResult.Error)
            assertTrue((sizeErr as GitHubRawFetchResult.Error).message.contains("limit"))

            val invalid = client.fetchCharacterJson("ZZZZ")
            assertTrue(invalid is GitHubRawFetchResult.Error)
            val badRef = client.fetchCharacterJson("4E8C", ref = "../evil")
            assertTrue(badRef is GitHubRawFetchResult.Error)
        }

    @Test
    fun fetchAssetPng_returnsBytesAndHandles404AndValidation() =
        runTest {
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pngBytes)))

            val result = client.fetchAssetPng("4e39", ref = "abc1234")
            assertTrue(result is GitHubAssetFetchResult.Found)
            assertArrayEquals(pngBytes, (result as GitHubAssetFetchResult.Found).bytes)
            assertEquals("/abc1234/assets/4/4E39.png", server.takeRequest().path)

            server.enqueue(MockResponse().setResponseCode(404))
            assertEquals(GitHubAssetFetchResult.NotFound, client.fetchAssetPng("4E8C"))

            assertTrue(client.fetchAssetPng("ZZZZ") is GitHubAssetFetchResult.Error)
            assertTrue(client.fetchAssetPng("4E39", ref = "../evil") is GitHubAssetFetchResult.Error)
        }
}
