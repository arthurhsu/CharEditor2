package com.resomi.chareditor.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.CleanupStatus
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.data.local.PrBatchEntity
import com.resomi.chareditor.data.local.PrBatchItemEntity
import com.resomi.chareditor.data.local.PrBatchStatus
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalDraftRepositoryTest {
    private lateinit var db: CharEditorDatabase
    private lateinit var repo: LocalDraftRepository
    private var fakeNow = 1_000L

    @Before
    fun setUp() {
        db =
            Room
                .inMemoryDatabaseBuilder(
                    ApplicationProvider.getApplicationContext(),
                    CharEditorDatabase::class.java,
                ).allowMainThreadQueries()
                .build()
        repo = LocalDraftRepository(database = db, clock = { fakeNow })
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun saveDraft_shortCircuitsUnchangedContentAndReEditPreservesPrItemAndDriveMeta() =
        runTest {
            val char =
                Character(
                    code = "4E8C",
                    text = "二",
                    glyphs =
                        listOf(
                            Glyph(
                                tags = listOf("楷", "改"),
                                strokes = listOf(Stroke(listOf(Pt(50, 100), Pt(450, 100)))),
                            ),
                        ),
                )
            val saved = repo.saveDraft(char)
            assertEquals(CharStatus.DRAFT, saved.status)
            assertEquals("楷,改", saved.tagsCsv)
            assertTrue(saved.dirty)
            assertEquals(CharacterJsonCodec.canonicalSha256(char), saved.localContentSha256)
            assertEquals(char, repo.loadDraft("4e8c"))

            // Simulate PR_OPEN + synced Drive metadata + attached PrBatchItemEntity.
            val batchId =
                db.prBatchDao().insertBatch(
                    PrBatchEntity(
                        branchName = "chareditor/batch-open-edit",
                        commitSha = "sha",
                        prNumber = 5,
                        status = PrBatchStatus.OPEN,
                        createdAt = 1_000L,
                    ),
                )
            db.prBatchDao().insertItems(
                listOf(
                    PrBatchItemEntity(
                        batchId = batchId,
                        code = "4E8C",
                        submittedContentSha256 = saved.localContentSha256,
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                ),
            )
            db.draftDao().upsert(
                saved.copy(
                    status = CharStatus.PR_OPEN,
                    dirty = false,
                    driveFileId = "drive-123",
                    remoteSha256 = saved.localContentSha256,
                ),
            )

            // No-op flush with identical content must NOT demote PR_OPEN or mark dirty.
            fakeNow = 1_500L
            val noOp = repo.saveDraft(char)
            assertEquals(CharStatus.PR_OPEN, noOp.status)
            assertFalse(noOp.dirty)
            assertEquals(1_000L, noOp.updatedAt)

            // Actual edit transitions PR_OPEN -> DRAFT (dirty = true) while preserving Drive meta & PR item.
            fakeNow = 2_000L
            val edited =
                char.copy(
                    glyphs =
                        listOf(
                            Glyph(
                                tags = listOf("行"),
                                strokes = listOf(Stroke(listOf(Pt(50, 120), Pt(450, 120)))),
                            ),
                        ),
                )
            val reSaved = repo.saveDraft(edited)
            assertEquals(CharStatus.DRAFT, reSaved.status)
            assertEquals("行", reSaved.tagsCsv)
            assertTrue(reSaved.dirty)
            assertEquals("drive-123", reSaved.driveFileId)
            assertEquals(saved.localContentSha256, reSaved.remoteSha256)
            assertEquals(2_000L, reSaved.updatedAt)
            assertEquals(1, db.prBatchDao().getPendingCleanupItems(batchId).size)
        }

    @Test
    fun setReadyToPublish_andDeleteDraft_enforceStateMachineAndSingleActivePrGuard() =
        runTest {
            val char = Character.createEmpty("一")
            val saved = repo.saveDraft(char)
            assertEquals(0, repo.observeReadyCount().first())

            assertTrue(repo.setReadyToPublish("4E00", true))
            assertEquals(1, repo.observeReadyCount().first())
            assertTrue(repo.setReadyToPublish("4E00", false))
            assertEquals(0, repo.observeReadyCount().first())

            // CREATING PR batch blocks both Mark Ready and deleteDraft.
            val batchId =
                db.prBatchDao().insertBatch(
                    PrBatchEntity(
                        branchName = "chareditor/batch-creating",
                        status = PrBatchStatus.CREATING,
                        createdAt = 100L,
                    ),
                )
            db.prBatchDao().insertItems(
                listOf(
                    PrBatchItemEntity(
                        batchId = batchId,
                        code = "4E00",
                        submittedContentSha256 = saved.localContentSha256,
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                ),
            )
            assertFalse(repo.setReadyToPublish("4E00", true))
            assertFalse(repo.deleteDraft("4E00"))

            // OPEN PR + PR_OPEN draft: neither setReadyToPublish(true) nor setReadyToPublish(false) can mutate it.
            db.prBatchDao().updateBatchStatus(batchId, PrBatchStatus.OPEN, prNumber = 7)
            db.draftDao().upsert(saved.copy(status = CharStatus.PR_OPEN, dirty = false))
            assertFalse(repo.setReadyToPublish("4E00", false))
            assertFalse(repo.setReadyToPublish("4E00", true))
            assertEquals(CharStatus.PR_OPEN, repo.getDraftEntity("4E00")?.status)
            assertFalse(repo.deleteDraft("4E00"))

            // Once CLOSED and returned to DRAFT, both Mark Ready and deleteDraft succeed.
            db.prBatchDao().updateBatchStatus(batchId, PrBatchStatus.CLOSED)
            db.draftDao().upsert(saved.copy(status = CharStatus.DRAFT))
            assertTrue(repo.setReadyToPublish("4E00", true))
            assertEquals(1, repo.observeReadyCount().first())
            assertTrue(repo.deleteDraft("4E00"))
            assertNull(repo.loadDraft("4E00"))

            // Non-existent draft returns false.
            assertFalse(repo.setReadyToPublish("9999", true))
        }

    @Test
    fun importJson_roundTripsGoldenFixture() =
        runTest {
            val fixtureJson =
                requireNotNull(javaClass.classLoader?.getResourceAsStream("fixtures/4E8C.json"))
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }

            val imported = repo.importJson(fixtureJson)
            assertEquals("4E8C", imported.code)
            assertEquals(imported, repo.loadDraft("4E8C"))
            assertEquals("楷", repo.getDraftEntity("4E8C")?.tagsCsv)

            val drafts: List<DraftEntity> = repo.observeDrafts().first()
            assertEquals(1, drafts.size)
        }

    @Test(expected = CorruptedDraftException::class)
    fun loadDraft_throwsCorruptedDraftExceptionOnMalformedStoredJson() =
        runTest {
            db.draftDao().upsert(
                DraftEntity(
                    code = "4E8C",
                    text = "二",
                    jsonBody = "{not valid json",
                    status = CharStatus.DRAFT,
                    localContentSha256 = "bad",
                    dirty = true,
                    updatedAt = 1L,
                ),
            )
            repo.loadDraft("4E8C")
        }
}
