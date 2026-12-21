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
import org.junit.Assert.assertFalse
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
    fun syncIndex_recursiveTreesIndexesJsonAndAssetsPreservesCachedTagsAndPinsRawFetch() =
        runTest {
            val commitSha = "1111111111111111111111111111111111111111"

            // Step 0: ref/heads/master
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("ETag", "\"etag-v1\"")
                    .setBody("""{"object":{"sha":"$commitSha"}}"""),
            )
            // Step 1: recursive tree containing both data/*.json and assets/*.png (including PNG-only 4E39)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"truncated":false,"tree":[""" +
                            """{"path":"data/4/4E8C.json","type":"blob","sha":"aaaaaaa4e8c"},""" +
                            """{"path":"data/6/6C38.json","type":"blob","sha":"aaaaaaa6c38"},""" +
                            """{"path":"assets/6/6C38.png","type":"blob","sha":"ccccccc6c38"},""" +
                            """{"path":"assets/4/4E39.png","type":"blob","sha":"ccccccc4e39"},""" +
                            """{"path":"assets/blank.png","type":"blob","sha":"ddddddd0000"}]}""",
                    ),
            )

            val outcome1 = repo.syncIndex()
            assertEquals(IndexSyncOutcome.Synced(totalCount = 2, commitSha = commitSha, assetOnlyCount = 1), outcome1)
            assertEquals(2, repo.observeTotalCount().first())
            assertEquals(0, repo.observeIndexedCount().first())
            assertEquals(commitSha, repo.latestCommitSha)

            val pngOnlyRow = db.cachedCharDao().getByCode("4E39")
            assertNotNull(pngOnlyRow)
            assertFalse(pngOnlyRow!!.hasJson)
            assertEquals("ccccccc4e39", pngOnlyRow.assetBlobSha)

            // Verify fast 2-request recursive tree path.
            val reqPaths = List(2) { server.takeRequest().path }
            assertEquals(
                listOf(
                    "/repos/arthurhsu/calligraphy/git/ref/heads/master",
                    "/repos/arthurhsu/calligraphy/git/trees/$commitSha?recursive=1",
                ),
                reqPaths,
            )

            // PNG-only character returns NotFound immediately without hitting raw JSON network.
            val reqCountBeforePngOnly = server.requestCount
            assertEquals(CachedFetchOutcome.NotFound, repo.fetchAndCacheCharacter("4E39"))
            assertEquals(reqCountBeforePngOnly, server.requestCount)

            // Second sync sends If-None-Match and handles 304 without fetching trees.
            server.enqueue(MockResponse().setResponseCode(304))
            assertEquals(IndexSyncOutcome.NotModified, repo.syncIndex())
            val condReq = server.takeRequest()
            assertEquals("\"etag-v1\"", condReq.getHeader("If-None-Match"))

            // Fetch 6C38 pinned to commitSha -> populates jsonBody and tagsCsv while preserving assetBlobSha.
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
            assertEquals("ccccccc6c38", cached6c38?.assetBlobSha)

            // Second fetch hits local Room cache without network request when blob SHA is synced.
            val countBeforeCacheHit = server.requestCount
            val cachedHit = repo.fetchAndCacheCharacter("6C38")
            assertTrue(cachedHit is CachedFetchOutcome.Success)
            assertEquals(countBeforeCacheHit, server.requestCount)

            // Next sync where 6C38 JSON blobSha is UNCHANGED but assetBlobSha CHANGES preserves jsonBody/tags!
            val commitSha2 = "9999999999999999999999999999999999999999"
            server.enqueue(
                MockResponse().setResponseCode(200).addHeader("ETag", "\"etag-v2\"").setBody("""{"object":{"sha":"$commitSha2"}}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"truncated":false,"tree":[""" +
                            """{"path":"data/6/6C38.json","type":"blob","sha":"aaaaaaa6c38"},""" +
                            """{"path":"assets/6/6C38.png","type":"blob","sha":"eeeeeee6c38"}]}""",
                    ),
            )

            val outcome2 = repo.syncIndex()
            assertEquals(IndexSyncOutcome.Synced(totalCount = 1, commitSha = commitSha2, assetOnlyCount = 0), outcome2)
            assertNull(db.cachedCharDao().getByCode("4E8C"))
            assertNull(db.cachedCharDao().getByCode("4E39"))
            val preserved6c38 = db.cachedCharDao().getByCode("6C38")
            assertNotNull(preserved6c38?.jsonBody)
            assertEquals("eeeeeee6c38", preserved6c38?.assetBlobSha)
            assertEquals(1, repo.observeIndexedCount().first())

            // Sync where 6C38 JSON blobSha CHANGES invalidates cached jsonBody and tagsCsv!
            val commitSha3 = "8888888888888888888888888888888888888888"
            server.enqueue(
                MockResponse().setResponseCode(200).addHeader("ETag", "\"etag-v3\"").setBody("""{"object":{"sha":"$commitSha3"}}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"data/6/6C38.json","type":"blob","sha":"bbbbbbb6c38"}]}"""),
            )
            repeat(2) { server.takeRequest() } // drain outcome2 requests

            val outcome3 = repo.syncIndex(authToken = "github_pat_test")
            assertEquals(IndexSyncOutcome.Synced(totalCount = 1, commitSha = commitSha3, assetOnlyCount = 0), outcome3)
            val authedReq = server.takeRequest()
            assertEquals("Bearer github_pat_test", authedReq.getHeader("Authorization"))
            val invalidated = db.cachedCharDao().getByCode("6C38")
            assertNull(invalidated?.jsonBody)
            assertNull(invalidated?.tagsCsv)
            assertNull(invalidated?.assetBlobSha)
            assertEquals(0, repo.observeIndexedCount().first())
        }

    @Test
    fun syncIndex_fallsBackToNonRecursiveBucketsWhenRecursiveTreeIsTruncated() =
        runTest {
            val commitSha = "1111111111111111111111111111111111111111"
            val dataTreeSha = "2222222222222222222222222222222222222222"
            val assetsTreeSha = "3333333333333333333333333333333333333333"
            val dataBucket4Sha = "4444444444444444444444444444444444444444"
            val assetsBucket4Sha = "5555555555555555555555555555555555555555"

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$commitSha"}}"""))
            // Recursive tree returns truncated=true -> triggers non-recursive fallback!
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"truncated":true,"tree":[]}"""))
            // Fallback root tree
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"truncated":false,"tree":[""" +
                            """{"path":"data","type":"tree","sha":"$dataTreeSha"},""" +
                            """{"path":"assets","type":"tree","sha":"$assetsTreeSha"}]}""",
                    ),
            )
            // data tree -> bucket 4
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"4","type":"tree","sha":"$dataBucket4Sha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"4E8C.json","type":"blob","sha":"aaaaaaa4e8c"}]}"""),
            )
            // assets tree -> bucket 4
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"4","type":"tree","sha":"$assetsBucket4Sha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"4E39.png","type":"blob","sha":"ccccccc4e39"}]}"""),
            )

            val outcome = repo.syncIndex()
            assertEquals(IndexSyncOutcome.Synced(totalCount = 1, commitSha = commitSha, assetOnlyCount = 1), outcome)
            assertTrue(db.cachedCharDao().getByCode("4E8C")!!.hasJson)
            assertFalse(db.cachedCharDao().getByCode("4E39")!!.hasJson)
            assertEquals("ccccccc4e39", db.cachedCharDao().getByCode("4E39")!!.assetBlobSha)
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
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$commitSha"}}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"truncated":false,"tree":[""" +
                            """{"path":"data/4/4E8C.json","type":"blob","sha":"aaaaaaa1111"},""" +
                            """{"path":"data/4/4e8c.json","type":"blob","sha":"aaaaaaa2222"},""" +
                            """{"path":"data/4/4E8C.JSON","type":"blob","sha":"aaaaaaa3333"},""" +
                            """{"path":"assets/4/4E39.png","type":"blob","sha":"bbbbbbb1111"},""" +
                            """{"path":"assets/4/4e39.png","type":"blob","sha":"bbbbbbb2222"}]}""",
                    ),
            )

            val outcome = repo.syncIndex()
            assertEquals(IndexSyncOutcome.Synced(totalCount = 1, commitSha = commitSha, assetOnlyCount = 1), outcome)
            assertEquals(1, repo.observeTotalCount().first())
        }

    @Test
    fun fetchAndCacheCharacter_skipsCacheWriteWhenSyncAdvancesMidFlight() =
        runTest {
            val commitSha1 = "1111111111111111111111111111111111111111"
            val commitSha2 = "9999999999999999999999999999999999999999"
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
                                .setResponseCode(200)
                                .setBody(
                                    """{"truncated":false,"tree":[{"path":"data/4/4E00.json","type":"blob","sha":"bbbbbbb4e00"}]}""",
                                ),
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
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"data/4/4E00.json","type":"blob","sha":"aaaaaaa4e00"}]}"""),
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
    fun syncIndex_rejectsTruncatedFallbackSubtreeWithoutCorruptingCache() =
        runTest {
            val commitSha = "1111111111111111111111111111111111111111"
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$commitSha"}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"truncated":true,"tree":[]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"truncated":true,"tree":[]}"""))

            val outcome = repo.syncIndex()
            assertTrue(outcome is IndexSyncOutcome.Error)
            assertTrue((outcome as IndexSyncOutcome.Error).message.contains("truncated"))
            assertNull(repo.latestCommitSha)
        }

    @Test
    fun syncIndex_fallsBackToNonRecursiveBucketsWhenRecursivePayloadExceedsCap() =
        runTest {
            val commitSha = "1111111111111111111111111111111111111111"
            val assetsTreeSha = "3333333333333333333333333333333333333333"
            val assetsBucket4Sha = "5555555555555555555555555555555555555555"
            val baseUrl = server.url("/").toString()
            val cappedClient =
                OkHttpGitHubTreesClient(
                    apiBaseUrl = baseUrl,
                    maxRecursiveResponseBytes = 64,
                )
            val cappedRepo = GitHubIndexRepository(db, cappedClient, OkHttpGitHubRawClient(rawBaseUrl = baseUrl), clock = { 1000L })

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$commitSha"}}"""))
            // Oversize recursive response (> 64 bytes) -> must fall back to non-recursive walk!
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"truncated":false,"tree":[""" + " ".repeat(128) + """]}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"assets","type":"tree","sha":"$assetsTreeSha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"4","type":"tree","sha":"$assetsBucket4Sha"}]}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"truncated":false,"tree":[{"path":"4E39.png","type":"blob","sha":"ccccccc4e39"}]}"""),
            )

            val outcome = cappedRepo.syncIndex()
            assertEquals(IndexSyncOutcome.Synced(totalCount = 0, commitSha = commitSha, assetOnlyCount = 1), outcome)
            assertEquals("ccccccc4e39", cappedRepo.getAssetBlobSha("4E39"))
        }
}
