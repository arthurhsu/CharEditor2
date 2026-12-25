package com.resomi.chareditor.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.github.OkHttpGitHubBatchPrClient
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.CleanupStatus
import com.resomi.chareditor.data.local.PrBatchEntity
import com.resomi.chareditor.data.local.PrBatchItemEntity
import com.resomi.chareditor.data.local.PrBatchStatus
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BatchPublishRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var db: CharEditorDatabase
    private lateinit var draftRepo: LocalDraftRepository
    private lateinit var prClient: OkHttpGitHubBatchPrClient
    private lateinit var publishRepo: BatchPublishRepository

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
        draftRepo = LocalDraftRepository(db, clock = { 1_700_000_000_000L })
        prClient = OkHttpGitHubBatchPrClient(apiBaseUrl = server.url("/").toString())
        publishRepo =
            BatchPublishRepository(
                database = db,
                prClient = prClient,
                clock = { 1_700_000_000_000L },
                random = Random(7),
            )
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    private suspend fun queueReadyChar(
        code: String,
        text: String,
        x2: Int = 400,
    ) {
        val ch =
            Character(
                code = code,
                text = text,
                glyphs =
                    listOf(
                        Glyph(
                            tags = listOf("楷"),
                            strokes = listOf(Stroke(listOf(Pt(100, 200), Pt(x2, 200)))),
                        ),
                    ),
            )
        draftRepo.saveDraft(ch)
        assertTrue(draftRepo.setReadyToPublish(code, true))
    }

    @Test
    fun publishReadyBatch_happyPathCreatesAtomicCommitTreeAndConcisePr() =
        runTest {
            queueReadyChar("4E8C", "二")
            queueReadyChar("6C38", "永")

            val masterSha = "1111111111111111111111111111111111111111"
            val baseTreeSha = "2222222222222222222222222222222222222222"
            val blob1Sha = "3333333333333333333333333333333333333333"
            val blob2Sha = "4444444444444444444444444444444444444444"
            val newTreeSha = "5555555555555555555555555555555555555555"
            val commitSha = "6666666666666666666666666666666666666666"

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$masterSha"}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"tree":{"sha":"$baseTreeSha"}}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$blob1Sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$blob2Sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$newTreeSha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$commitSha"}"""))
            // Simulate 422 branch collision on first attempt, then 201 on suffixed branch!
            server.enqueue(MockResponse().setResponseCode(422).setBody("""{"message":"Reference already exists"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"ref":"refs/heads/suffixed"}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(201)
                    .setBody("""{"number":42,"html_url":"https://github.com/arthurhsu/calligraphy/pull/42"}"""),
            )

            val outcome = publishRepo.publishReadyBatch("github_pat_test")
            assertEquals(
                BatchPublishOutcome.Created(
                    prNumber = 42,
                    htmlUrl = "https://github.com/arthurhsu/calligraphy/pull/42",
                    charCount = 2,
                ),
                outcome,
            )

            // Verify requests including data/{firstHex}/{CODE}.json tree paths & Markdown PR body.
            val reqs = List(9) { server.takeRequest() }
            assertEquals("/repos/arthurhsu/calligraphy/git/ref/heads/master", reqs[0].path)
            assertEquals("/repos/arthurhsu/calligraphy/git/commits/$masterSha", reqs[1].path)
            assertEquals("/repos/arthurhsu/calligraphy/git/blobs", reqs[2].path)
            assertEquals("/repos/arthurhsu/calligraphy/git/blobs", reqs[3].path)
            val treeBody = reqs[4].body.readUtf8()
            assertTrue(treeBody.contains("data/4/4E8C.json"))
            assertTrue(treeBody.contains("data/6/6C38.json"))
            val commitJson = Json.parseToJsonElement(reqs[5].body.readUtf8()).jsonObject
            assertEquals(
                "CharEditor add/update 2 chars\n\nCharEditor v2 added/updated the following chars:\n\n二永",
                commitJson["message"]?.jsonPrimitive?.content,
            )
            val prJson = Json.parseToJsonElement(reqs[8].body.readUtf8()).jsonObject
            assertEquals("CharEditor add/update 2 chars", prJson["title"]?.jsonPrimitive?.content)
            assertEquals(
                "CharEditor v2 added/updated the following chars:\n\n二永",
                prJson["body"]?.jsonPrimitive?.content,
            )

            // Verify Room states: batch OPEN (#42), both drafts PR_OPEN.
            assertEquals(CharStatus.PR_OPEN, db.draftDao().getByCode("4E8C")?.status)
            assertEquals(CharStatus.PR_OPEN, db.draftDao().getByCode("6C38")?.status)
            val openBatches = db.prBatchDao().getBatchesByStatuses(listOf(PrBatchStatus.OPEN))
            assertEquals(1, openBatches.size)
            assertEquals(42, openBatches.single().prNumber)
        }

    @Test
    fun publishReadyBatch_deterministic403CleansUpOrphanBranchAndResetsBatch() =
        runTest {
            queueReadyChar("4E8C", "二")
            val sha = "1111111111111111111111111111111111111111"
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$sha"}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"tree":{"sha":"$sha"}}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"ref":"refs/heads/b"}"""))
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"Resource not accessible"}"""))
            server.enqueue(MockResponse().setResponseCode(204)) // DELETE orphan branch

            val outcome = publishRepo.publishReadyBatch("github_pat_no_pr_write")
            assertTrue(outcome is BatchPublishOutcome.Error)
            assertTrue((outcome as BatchPublishOutcome.Error).message.contains("Pull requests: Read & Write"))

            // Verify DELETE branch was sent and draft remains READY_TO_PUBLISH with 0 active batches.
            val reqs = List(8) { server.takeRequest() }
            assertEquals("DELETE", reqs[7].method)
            assertTrue(reqs[7].path.orEmpty().contains("/git/refs/heads/chareditor/batch-"))
            assertEquals(CharStatus.READY_TO_PUBLISH, db.draftDao().getByCode("4E8C")?.status)
            assertTrue(db.prBatchDao().getBatchesByStatuses(listOf(PrBatchStatus.CREATING, PrBatchStatus.OPEN)).isEmpty())
        }

    @Test
    fun publishReadyBatch_recoversCreatingBatchIdempotentlyWithoutDuplicatePr() =
        runTest {
            queueReadyChar("4E8C", "二")
            val sha = "1111111111111111111111111111111111111111"
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$sha"}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"tree":{"sha":"$sha"}}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"ref":"refs/heads/b"}"""))
            // Drop socket on POST /pulls -> uncertain timeout!
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

            val first = publishRepo.publishReadyBatch("github_pat_test")
            assertTrue(first is BatchPublishOutcome.UncertainPendingRecovery)
            assertEquals(1, db.prBatchDao().getBatchesByStatuses(listOf(PrBatchStatus.CREATING)).size)

            // Retry: GitHub actually DID create PR #77 -> recovery attaches #77 without POST /pulls!
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """[{"number":77,"state":"open","merged_at":null,"html_url":"https://github.com/arthurhsu/calligraphy/pull/77"}]""",
                    ),
            )
            val second = publishRepo.publishReadyBatch("github_pat_test")
            assertEquals(
                BatchPublishOutcome.RecoveredExistingPr(
                    prNumber = 77,
                    htmlUrl = "https://github.com/arthurhsu/calligraphy/pull/77",
                    charCount = 1,
                ),
                second,
            )
            assertEquals(CharStatus.PR_OPEN, db.draftDao().getByCode("4E8C")?.status)
        }

    @Test
    fun reconcileBatches_closedUnmergedReturnsToDraftAndMergedCleansHashSafeWithRetry() =
        runTest {
            // 1. Seed a CLOSED-unmerged PR batch for 4E00.
            queueReadyChar("4E00", "一")
            val draft4e00 = requireNotNull(db.draftDao().getByCode("4E00"))
            db.draftDao().upsert(draft4e00.copy(status = CharStatus.PR_OPEN))
            val closedBatchId =
                db.prBatchDao().insertBatch(
                    PrBatchEntity(
                        branchName = "chareditor/batch-closed",
                        commitSha = "1111111",
                        prNumber = 10,
                        status = PrBatchStatus.OPEN,
                        createdAt = 100L,
                    ),
                )
            db.prBatchDao().insertItems(
                listOf(
                    PrBatchItemEntity(
                        batchId = closedBatchId,
                        code = "4E00",
                        submittedContentSha256 = draft4e00.localContentSha256,
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                ),
            )

            // 2. Seed a MERGED PR batch with two chars:
            //    - 4E8C unchanged (local SHA == submitted SHA), initially hits transient error then succeeds on retry.
            //    - 6C38 re-edited AFTER PR submission (local SHA != submitted SHA) -> MUST be preserved as DRAFT!
            queueReadyChar("4E8C", "二")
            val draft4e8c = requireNotNull(db.draftDao().getByCode("4E8C"))
            db.draftDao().upsert(draft4e8c.copy(status = CharStatus.PR_OPEN))

            queueReadyChar("6C38", "永", x2 = 400)
            val submitted6c38Sha = requireNotNull(db.draftDao().getByCode("6C38")).localContentSha256
            // Re-edit 6C38 after PR opened!
            draftRepo.saveDraft(
                Character(
                    code = "6C38",
                    text = "永",
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(100, 200), Pt(450, 200)))))),
                ),
            )

            val mergedBatchId =
                db.prBatchDao().insertBatch(
                    PrBatchEntity(
                        branchName = "chareditor/batch-merged",
                        commitSha = "2222222",
                        prNumber = 20,
                        status = PrBatchStatus.OPEN,
                        createdAt = 200L,
                    ),
                )
            db.prBatchDao().insertItems(
                listOf(
                    PrBatchItemEntity(
                        batchId = mergedBatchId,
                        code = "4E8C",
                        submittedContentSha256 = draft4e8c.localContentSha256,
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                    PrBatchItemEntity(
                        batchId = mergedBatchId,
                        code = "6C38",
                        submittedContentSha256 = submitted6c38Sha,
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                ),
            )

            var failCleanupOnce = true
            val repoWithRetryCleaner =
                BatchPublishRepository(
                    database = db,
                    prClient = prClient,
                    remoteStageCleaner = { _, _, _ ->
                        if (failCleanupOnce) {
                            failCleanupOnce = false
                            RemoteCleanupOutcome.TransientError
                        } else {
                            RemoteCleanupOutcome.DeletedOrUnlinked
                        }
                    },
                    clock = { 2_000L },
                )

            // OPEN batches are ordered DESC by createdAt -> PR #20 (merged) first, then PR #10 (closed).
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"number":20,"state":"closed","merged":true,"html_url":"https://gh/20"}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"number":10,"state":"closed","merged":false,"html_url":"https://gh/10"}"""),
            )

            val s1 = repoWithRetryCleaner.reconcileBatches("github_pat_test")
            assertEquals(1, s1.mergedCount)
            assertEquals(1, s1.closedCount)
            assertEquals(1, s1.preservedReEditedDrafts)
            assertEquals(1, s1.pendingRetries)
            assertEquals(0, s1.cleanedDrafts)

            // 4E00 returned to DRAFT; 6C38 preserved as DRAFT; 4E8C still pending retry.
            assertEquals(CharStatus.DRAFT, db.draftDao().getByCode("4E00")?.status)
            assertEquals(CharStatus.DRAFT, db.draftDao().getByCode("6C38")?.status)
            assertNotNull(db.draftDao().getByCode("4E8C"))
            assertEquals(1, db.prBatchDao().getPendingCleanupItems(mergedBatchId).size)

            // Second reconcile retries 4E8C cleanup with 0 GitHub PR calls needed!
            val s2 = repoWithRetryCleaner.reconcileBatches("github_pat_test")
            assertEquals(1, s2.cleanedDrafts)
            assertEquals(0, s2.pendingRetries)
            assertNull(db.draftDao().getByCode("4E8C"))
            assertTrue(db.prBatchDao().getPendingCleanupItems(mergedBatchId).isEmpty())
        }

    @Test
    fun publishReadyBatch_504GatewayTimeoutKeepsCreatingAndRecoversAlreadyMergedPrWithoutDuplicating() =
        runTest {
            queueReadyChar("4E8C", "二")
            val sha = "1111111111111111111111111111111111111111"
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"$sha"}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"tree":{"sha":"$sha"}}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sha":"$sha"}"""))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"ref":"refs/heads/b"}"""))
            server.enqueue(MockResponse().setResponseCode(504).setBody("""{"message":"Gateway Timeout"}"""))

            val first = publishRepo.publishReadyBatch("github_pat_test")
            assertTrue(first is BatchPublishOutcome.UncertainPendingRecovery)
            // Must NOT delete branch on 504 (only 7 requests sent, no DELETE).
            assertEquals(7, server.requestCount)
            assertEquals(1, db.prBatchDao().getBatchesByStatuses(listOf(PrBatchStatus.CREATING)).size)

            // Suppose PR #88 was created AND already merged before retry!
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """[{"number":88,"state":"closed","merged_at":"2026-12-21T18:00:00Z",""" +
                            """"html_url":"https://github.com/arthurhsu/calligraphy/pull/88"}]""",
                    ),
            )
            val second = publishRepo.publishReadyBatch("github_pat_test")
            assertEquals(
                BatchPublishOutcome.RecoveredExistingPr(
                    prNumber = 88,
                    htmlUrl = "https://github.com/arthurhsu/calligraphy/pull/88",
                    charCount = 1,
                ),
                second,
            )
            // Only 1 additional GET request (state=all), ZERO duplicate POST /pulls, and draft cleaned!
            assertEquals(8, server.requestCount)
            assertNull(db.draftDao().getByCode("4E8C"))
            assertTrue(db.prBatchDao().getBatchesByStatuses(listOf(PrBatchStatus.CREATING, PrBatchStatus.OPEN)).isEmpty())
        }

    @Test
    fun reconcileBatches_rollsBackNullCommitShaAndConfirmedAbsentCreatingBatches() =
        runTest {
            assertEquals(false, publishRepo.hasPendingReconciliation())
            // Seed a crash-interrupted CREATING row (commitSha == null) and a branch-pushed CREATING row with no PR.
            db.prBatchDao().insertBatch(
                PrBatchEntity(
                    branchName = "chareditor/batch-crashed-early",
                    commitSha = null,
                    prNumber = null,
                    status = PrBatchStatus.CREATING,
                    createdAt = 10L,
                ),
            )
            db.prBatchDao().insertBatch(
                PrBatchEntity(
                    branchName = "chareditor/batch-no-pr",
                    commitSha = "1111111111111111111111111111111111111111",
                    prNumber = null,
                    status = PrBatchStatus.CREATING,
                    createdAt = 20L,
                ),
            )
            assertTrue(publishRepo.hasPendingReconciliation())

            server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
            server.enqueue(MockResponse().setResponseCode(204)) // DELETE orphan branch

            val summary = publishRepo.reconcileBatches("github_pat_test")
            assertTrue(summary.errors.isEmpty())
            assertTrue(db.prBatchDao().getBatchesByStatuses(listOf(PrBatchStatus.CREATING)).isEmpty())
            assertEquals(false, publishRepo.hasPendingReconciliation())
        }

    @Test
    fun buildPrTitleAndDescription_formatsCountAndTenCharsPerRowWithNoExtraInfo() {
        fun sampleItems(chars: String): List<BatchPublishRepository.PreparedCharItem> =
            chars.map { ch ->
                BatchPublishRepository.PreparedCharItem(
                    code = "%04X".format(ch.code),
                    text = ch.toString(),
                    canonicalJson = "{}",
                    submittedSha256 = "sha",
                )
            }

        val one = sampleItems("永")
        assertEquals("CharEditor add/update 1 char", BatchPublishRepository.buildPrTitle(one))
        assertEquals(
            "CharEditor v2 added/updated the following chars:\n\n永",
            BatchPublishRepository.buildPrDescription(one),
        )

        val ten = sampleItems("一二三四五六七八九十")
        assertEquals("CharEditor add/update 10 chars", BatchPublishRepository.buildPrTitle(ten))
        assertEquals(
            "CharEditor v2 added/updated the following chars:\n\n一二三四五六七八九十",
            BatchPublishRepository.buildPrDescription(ten),
        )

        val twentyThree = sampleItems("一二三四五六七八九十甲乙丙丁戊己庚辛壬癸子丑寅")
        assertEquals("CharEditor add/update 23 chars", BatchPublishRepository.buildPrTitle(twentyThree))
        assertEquals(
            "CharEditor v2 added/updated the following chars:\n\n" +
                "一二三四五六七八九十\n" +
                "甲乙丙丁戊己庚辛壬癸\n" +
                "子丑寅",
            BatchPublishRepository.buildPrDescription(twentyThree),
        )
    }
}
