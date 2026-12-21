package com.resomi.chareditor.data.github

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GitHubPatDiagnosticsClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpGitHubPatDiagnosticsClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client =
            OkHttpGitHubPatDiagnosticsClient(
                apiBaseUrl = server.url("/").toString(),
            )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun testPat_validTokenChecksUserRepoPushAndPullsRead() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"login":"arthurhsu"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"permissions":{"push":true}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""[]"""))

            val report = client.testPat("github_pat_ok_123")
            assertTrue(report.isValid)
            assertEquals("arthurhsu", report.userLogin)
            assertTrue(report.hasRepoPush)
            assertTrue(report.hasPullsRead)

            val r1 = server.takeRequest()
            val r2 = server.takeRequest()
            val r3 = server.takeRequest()
            assertEquals("/user", r1.path)
            assertEquals("Bearer github_pat_ok_123", r1.getHeader("Authorization"))
            assertEquals("/repos/arthurhsu/calligraphy", r2.path)
            assertEquals("/repos/arthurhsu/calligraphy/pulls?state=open&per_page=1", r3.path)
        }

    @Test
    fun testPat_401UnauthorizedFailsFast() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(401))

            val report = client.testPat("github_pat_bad")
            assertFalse(report.isValid)
            assertTrue(report.summary.contains("401"))
            assertEquals(1, server.requestCount)
        }

    @Test
    fun testPat_missingPushPermissionReportsActionableRemediation() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"login":"arthurhsu"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"permissions":{"push":false}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""[]"""))

            val report = client.testPat("github_pat_readonly")
            assertFalse(report.isValid)
            assertFalse(report.hasRepoPush)
            assertTrue(report.hasPullsRead)
            assertTrue(report.summary.contains("Contents: Read & Write"))
        }

    @Test
    fun testPat_403PullsReportsMissingPrPermission() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"login":"arthurhsu"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"permissions":{"push":true}}"""))
            server.enqueue(MockResponse().setResponseCode(403))

            val report = client.testPat("github_pat_no_pr")
            assertFalse(report.isValid)
            assertTrue(report.hasRepoPush)
            assertFalse(report.hasPullsRead)
            assertTrue(report.summary.contains("Pull requests"))
        }

    @Test
    fun testPat_rejectsMalformedTokenLocallyWithZeroRequests() =
        runTest {
            val report = client.testPat("bad\ntoken")
            assertFalse(report.isValid)
            assertEquals(0, server.requestCount)
        }
}
