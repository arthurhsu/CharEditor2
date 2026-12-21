package com.resomi.chareditor.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.github.OkHttpGitHubRawClient
import com.resomi.chareditor.data.github.OkHttpGitHubTreesClient
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GitHubIndexRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var db: CharEditorDatabase
    private lateinit var repo: GitHubIndexRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val directExecutor = Executor(Runnable::run)
        db =
            Room
                .inMemoryDatabaseBuilder(
                    ApplicationProvider.getApplicationContext(),
                    CharEditorDatabase::class.java,
                ).allowMainThreadQueries()
                .setQueryExecutor(directExecutor)
                .setTransactionExecutor(directExecutor)
                .build()
        val baseUrl = server.url("/").toString()
        val treesClient = OkHttpGitHubTreesClient(apiBaseUrl = baseUrl)
        val rawClient = OkHttpGitHubRawClient(rawBaseUrl = baseUrl)
        repo = GitHubIndexRepository(db, treesClient, rawClient, clock = { 1000L })
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    @Test
    fun syncIndex_twoStepTreesEtag304PreservesCachedTagsAndPinsRawFetchToCommitSha() =
        runTest {
            val commitSha = "1111111111111111111111111111111111111111"
            val dataTreeSha = "2222222222222222222222222222222222222222"
            val bucket4Sha = "4444444444444444444444444444444444444444"
            val bucket6Sha = "6666666666666666666666666666666666666666"

            // Step 0: ref/heads/master
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("ETag", "\"etag-v1\"")
                    .setBody("""{"object":{"sha":"$commitSha"}}"""),
            )
            // Step 1a: root tree
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"data","type":"tree","sha":"$dataTreeSha"}]}"""),
            )
            // Step 1b: data tree -> buckets 4 & 6 (ignores README.md)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"truncated":false,"tree":[""" +
                            """{"path":"4","type":"tree","sha":"$bucket4Sha"},""" +
                            """{"path":"6","type":"tree","sha":"$bucket6Sha"},""" +
                            """{"path":"README.md","type":"blob","sha":"aaaaaaa"}]}""",
                    ),
            )
            // Step 2: bucket 4 & bucket 6
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"4E8C.json","type":"blob","sha":"aaaaaaa4e8c"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"6C38.json","type":"blob","sha":"aaaaaaa6c38"}]}"""),
            )

            val outcome1 = repo.syncIndex()
            assertEquals(IndexSyncOutcome.Synced(totalCount = 2, commitSha = commitSha), outcome1)
            assertEquals(2, repo.observeTotalCount().first())
            assertEquals(0, repo.observeIndexedCount().first())
            assertEquals(commitSha, repo.latestCommitSha)

            // Verify exact two-step non-recursive tree paths (no ?recursive=1).
            val reqPaths = List(5) { server.takeRequest().path }
            assertEquals(
                listOf(
                    "/repos/arthurhsu/calligraphy/git/ref/heads/master",
                    "/repos/arthurhsu/calligraphy/git/trees/$commitSha",
                    "/repos/arthurhsu/calligraphy/git/trees/$dataTreeSha",
                    "/repos/arthurhsu/calligraphy/git/trees/$bucket4Sha",
                    "/repos/arthurhsu/calligraphy/git/trees/$bucket6Sha",
                ),
                reqPaths,
            )

            // Second sync sends If-None-Match and handles 304 without fetching trees.
            server.enqueue(MockResponse().setResponseCode(304))
            assertEquals(IndexSyncOutcome.NotModified, repo.syncIndex())
            val condReq = server.takeRequest()
            assertEquals("\"etag-v1\"", condReq.getHeader("If-None-Match"))

            // Fetch 6C38 pinned to commitSha -> populates jsonBody and tagsCsv.
            val fixture6c38 =
                requireNotNull(javaClass.classLoader?.getResourceAsStream("fixtures/6C38.json"))
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
            server.enqueue(MockResponse().setResponseCode(200).setBody(fixture6c38))
            val fetched = repo.fetchAndCacheCharacter("6C38")
            assertTrue(fetched is CachedFetchOutcome.Success)
            val rawReq = server.takeRequest()
            assertEquals("/$commitSha/data/6/6C38.json", rawReq.path)
            assertEquals(1, repo.observeIndexedCount().first())
            val cached6c38 = db.cachedCharDao().getByCode("6C38")
            assertNotNull(cached6c38?.jsonBody)
            assertNotNull(cached6c38?.tagsCsv)

            // Second fetch hits local Room cache without network request when blob SHA is synced.
            val countBeforeCacheHit = server.requestCount
            val cachedHit = repo.fetchAndCacheCharacter("6C38")
            assertTrue(cachedHit is CachedFetchOutcome.Success)
            assertEquals(countBeforeCacheHit, server.requestCount)

            // Next sync where 6C38 blobSha is UNCHANGED and 4E8C is REMOVED preserves 6C38's cached JSON/tags!
            val commitSha2 = "9999999999999999999999999999999999999999"
            server.enqueue(
                MockResponse().setResponseCode(200).addHeader("ETag", "\"etag-v2\"").setBody("""{"object":{"sha":"$commitSha2"}}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"data","type":"tree","sha":"$dataTreeSha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"6","type":"tree","sha":"$bucket6Sha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"6C38.json","type":"blob","sha":"aaaaaaa6c38"}]}"""),
            )

            val outcome2 = repo.syncIndex()
            assertEquals(IndexSyncOutcome.Synced(totalCount = 1, commitSha = commitSha2), outcome2)
            assertNull(db.cachedCharDao().getByCode("4E8C"))
            assertNotNull(db.cachedCharDao().getByCode("6C38")?.jsonBody)
            assertEquals(1, repo.observeIndexedCount().first())

            // Sync where 6C38 blobSha CHANGES invalidates cached jsonBody and tagsCsv!
            val commitSha3 = "8888888888888888888888888888888888888888"
            server.enqueue(
                MockResponse().setResponseCode(200).addHeader("ETag", "\"etag-v3\"").setBody("""{"object":{"sha":"$commitSha3"}}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"data","type":"tree","sha":"$dataTreeSha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"6","type":"tree","sha":"$bucket6Sha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"6C38.json","type":"blob","sha":"bbbbbbb6c38"}]}"""),
            )
            repeat(4) { server.takeRequest() } // drain outcome2 requests

            val outcome3 = repo.syncIndex(authToken = "github_pat_test")
            assertEquals(IndexSyncOutcome.Synced(totalCount = 1, commitSha = commitSha3), outcome3)
            val authedReq = server.takeRequest()
            assertEquals("Bearer github_pat_test", authedReq.getHeader("Authorization"))
            val invalidated = db.cachedCharDao().getByCode("6C38")
            assertNull(invalidated?.jsonBody)
            assertNull(invalidated?.tagsCsv)
            assertEquals(0, repo.observeIndexedCount().first())
        }

    @Test
    fun fetchAndCacheCharacter_zeroTagsPersistsEmptyCsvAndCountsAsIndexed() =
        runTest {
            val zeroTagJson =
                CharacterJsonCodec.encode(
                    Character(
                        code = "4E00",
                        text = "一",
                        glyphs =
                            listOf(
                                Glyph(
                                    strokes = listOf(Stroke(listOf(Pt(10, 10), Pt(50, 50)))),
                                    tags = emptyList(),
                                ),
                            ),
                    ),
                )
            server.enqueue(MockResponse().setResponseCode(200).setBody(zeroTagJson))

            val outcome = repo.fetchAndCacheCharacter("4E00")
            assertTrue(outcome is CachedFetchOutcome.Success)
            val row = db.cachedCharDao().getByCode("4E00")
            assertEquals("", row?.tagsCsv)
            assertEquals(1, repo.observeIndexedCount().first())
        }

    @Test
    fun syncIndex_reportsRateLimitOn403WithZeroRemaining() =
        runTest {
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .addHeader("X-RateLimit-Remaining", "0"),
            )
            val outcome = repo.syncIndex()
            assertTrue(outcome is IndexSyncOutcome.Error)
            assertTrue((outcome as IndexSyncOutcome.Error).message.contains("rate limit"))
        }

    @Test
    fun syncIndex_rejectsMissingTruncatedField() =
        runTest {
            val commitSha = "1111111111111111111111111111111111111111"
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$commitSha"}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{}"""))

            val outcome = repo.syncIndex()
            assertTrue(outcome is IndexSyncOutcome.Error)
            assertNull(repo.latestCommitSha)
        }

    @Test
    fun syncIndex_handlesMalformedAuthTokenWithoutThrowing() =
        runTest {
            val outcome = repo.syncIndex(authToken = "bad\ntoken")
            assertTrue(outcome is IndexSyncOutcome.Error)
            assertEquals(0, server.requestCount)
        }

    @Test
    fun syncIndex_ignoresNonCanonicalCaseFilenames() =
        runTest {
            val commitSha = "1111111111111111111111111111111111111111"
            val dataTreeSha = "2222222222222222222222222222222222222222"
            val bucket4Sha = "4444444444444444444444444444444444444444"
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$commitSha"}}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"data","type":"tree","sha":"$dataTreeSha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"4","type":"tree","sha":"$bucket4Sha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"truncated":false,"tree":[""" +
                            """{"path":"4E8C.json","type":"blob","sha":"aaaaaaa1111"},""" +
                            """{"path":"4e8c.json","type":"blob","sha":"aaaaaaa2222"},""" +
                            """{"path":"4E8C.JSON","type":"blob","sha":"aaaaaaa3333"}]}""",
                    ),
            )

            val outcome = repo.syncIndex()
            assertEquals(IndexSyncOutcome.Synced(totalCount = 1, commitSha = commitSha), outcome)
            assertEquals(1, repo.observeTotalCount().first())
        }

    @Test
    fun fetchAndCacheCharacter_skipsCacheWriteWhenSyncAdvancesMidFlight() =
        runTest {
            val commitSha1 = "1111111111111111111111111111111111111111"
            val commitSha2 = "9999999999999999999999999999999999999999"
            val dataTreeSha = "2222222222222222222222222222222222222222"
            val bucket4Sha = "4444444444444444444444444444444444444444"
            val baseUrl = server.url("/").toString()
            val treesClient = OkHttpGitHubTreesClient(apiBaseUrl = baseUrl)
            val charJson =
                CharacterJsonCodec.encode(
                    Character(
                        code = "4E00",
                        text = "一",
                        glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(10, 10), Pt(50, 50)))))),
                    ),
                )

            lateinit var raceRepo: GitHubIndexRepository
            val racingRawClient =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult {
                        // Simulate syncIndex advancing to commitSha2 with a new blob SHA mid-flight.
                        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$commitSha2"}}"""))
                        server.enqueue(
                            MockResponse()
                                .setResponseCode(
                                    200,
                                ).setBody("""{"truncated":false,"tree":[{"path":"data","type":"tree","sha":"$dataTreeSha"}]}"""),
                        )
                        server.enqueue(
                            MockResponse()
                                .setResponseCode(
                                    200,
                                ).setBody("""{"truncated":false,"tree":[{"path":"4","type":"tree","sha":"$bucket4Sha"}]}"""),
                        )
                        server.enqueue(
                            MockResponse()
                                .setResponseCode(
                                    200,
                                ).setBody("""{"truncated":false,"tree":[{"path":"4E00.json","type":"blob","sha":"bbbbbbb4e00"}]}"""),
                        )
                        raceRepo.syncIndex()
                        return GitHubRawFetchResult.Found(charJson)
                    }
                }
            raceRepo = GitHubIndexRepository(db, treesClient, racingRawClient, clock = { 1000L })

            // Initial sync at commitSha1 with blob aaaaaaa4e00.
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$commitSha1"}}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"data","type":"tree","sha":"$dataTreeSha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"4","type":"tree","sha":"$bucket4Sha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody("""{"truncated":false,"tree":[{"path":"4E00.json","type":"blob","sha":"aaaaaaa4e00"}]}"""),
            )
            raceRepo.syncIndex()

            val outcome = raceRepo.fetchAndCacheCharacter("4E00")
            assertTrue(outcome is CachedFetchOutcome.Success)
            // Stale JSON from commitSha1 must NOT be written onto commitSha2's blob SHA.
            val row = db.cachedCharDao().getByCode("4E00")
            assertEquals("bbbbbbb4e00", row?.gitHubBlobSha)
            assertNull(row?.jsonBody)
            assertNull(row?.tagsCsv)
        }

    @Test
    fun syncIndex_rejectsTruncatedTreeWithoutCorruptingCache() =
        runTest {
            val commitSha = "1111111111111111111111111111111111111111"
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$commitSha"}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"truncated":true,"tree":[]}"""))

            val outcome = repo.syncIndex()
            assertTrue(outcome is IndexSyncOutcome.Error)
            assertTrue((outcome as IndexSyncOutcome.Error).message.contains("truncated"))
            assertNull(repo.latestCommitSha)
        }
}
