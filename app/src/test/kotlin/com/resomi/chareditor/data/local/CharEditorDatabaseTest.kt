package com.resomi.chareditor.data.local

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.domain.model.CharStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CharEditorDatabaseTest {
    private lateinit var db: CharEditorDatabase

    @Before
    fun setUp() {
        db =
            Room
                .inMemoryDatabaseBuilder(
                    ApplicationProvider.getApplicationContext(),
                    CharEditorDatabase::class.java,
                ).allowMainThreadQueries()
                .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun cachedCharDao_tracksIndexedVsTotalCountsViaTagsCsvIndex() =
        runTest {
            val dao = db.cachedCharDao()
            dao.upsertAll(
                listOf(
                    CachedCharEntity(
                        code = "4E00",
                        text = "一",
                        gitHubBlobSha = "sha1",
                        jsonBody = null,
                        tagsCsv = null,
                        cachedAt = 100L,
                    ),
                    CachedCharEntity(
                        code = "4E8C",
                        text = "二",
                        gitHubBlobSha = "sha2",
                        jsonBody = """{"code":"4E8C","text":"二","glyphs":[{"tags":["楷"],"strokes":[]}]}""",
                        tagsCsv = "楷",
                        cachedAt = 200L,
                    ),
                ),
            )
            assertEquals(1, dao.observeIndexedCount().first())
            assertEquals(2, dao.observeTotalCount().first())
            assertEquals("楷", dao.getByCode("4E8C")?.tagsCsv)
        }

    @Test
    fun wordPriorityDao_replaceAllOrdersByPriorityRank() =
        runTest {
            val dao = db.wordPriorityDao()
            dao.replaceAll(
                listOf(
                    WordPriorityEntity(code = "4E8C", text = "二", priorityRank = 1),
                    WordPriorityEntity(code = "4E00", text = "一", priorityRank = 0),
                ),
            )
            assertEquals(listOf("4E00", "4E8C"), dao.observeAllOrdered().first().map { it.code })
            assertEquals(2, dao.count())

            dao.replaceAll(listOf(WordPriorityEntity(code = "6C38", text = "永", priorityRank = 0)))
            assertEquals(listOf("6C38"), dao.observeAllOrdered().first().map { it.code })
        }

    @Test
    fun prBatchDao_supportsCreatingNullCommitShaCompositePkCoalesceAndCascadeDelete() =
        runTest {
            val dao = db.prBatchDao()
            // Multiple CREATING rows with null commitSha and null prNumber are allowed.
            val batch1 =
                dao.insertBatch(
                    PrBatchEntity(
                        branchName = "chareditor/batch-20261220-100000",
                        commitSha = null,
                        prNumber = null,
                        status = PrBatchStatus.CREATING,
                        createdAt = 1000L,
                    ),
                )
            dao.insertItems(
                listOf(
                    PrBatchItemEntity(
                        batchId = batch1,
                        code = "4E8C",
                        submittedContentSha256 = "hash1",
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                ),
            )
            // Transition to OPEN with PR #10, then MERGED with prNumber = null (COALESCE preserves 10).
            dao.updateBatchStatus(batch1, PrBatchStatus.OPEN, prNumber = 10)
            dao.updateBatchStatus(batch1, PrBatchStatus.MERGED, prNumber = null)
            assertNull(dao.getActiveBatchForCode("4E8C"))

            // Re-submitting 4E8C in a second batch succeeds via composite PK (batchId, code).
            val batch2 =
                dao.insertBatch(
                    PrBatchEntity(
                        branchName = "chareditor/batch-20261220-110000",
                        commitSha = "commit2",
                        prNumber = 11,
                        status = PrBatchStatus.OPEN,
                        createdAt = 2000L,
                    ),
                )
            dao.insertItems(
                listOf(
                    PrBatchItemEntity(
                        batchId = batch2,
                        code = "4E8C",
                        submittedContentSha256 = "hash2",
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                ),
            )
            val active = dao.getActiveBatchForCode("4E8C")
            assertNotNull(active)
            assertEquals(batch2, active!!.batchId)
            assertEquals(1, dao.getPendingCleanupItems(batch2).size)

            dao.updateItemCleanupStatus(batch2, "4E8C", CleanupStatus.DONE)
            assertEquals(0, dao.getPendingCleanupItems(batch2).size)

            // Deleting parent batch cascades to pr_batch_items.
            dao.deleteBatchById(batch1)
            assertEquals(0, dao.getPendingCleanupItems(batch1).size)
        }

    @Test(expected = SQLiteConstraintException::class)
    fun prBatchDao_enforcesUniqueBranchName() =
        runTest {
            val dao = db.prBatchDao()
            val batch =
                PrBatchEntity(
                    branchName = "chareditor/batch-dup",
                    status = PrBatchStatus.CREATING,
                    createdAt = 1L,
                )
            dao.insertBatch(batch)
            dao.insertBatch(batch.copy(commitSha = "c2"))
        }

    @Test(expected = SQLiteConstraintException::class)
    fun prBatchDao_enforcesUniqueNonNullPrNumber() =
        runTest {
            val dao = db.prBatchDao()
            dao.insertBatch(
                PrBatchEntity(
                    branchName = "chareditor/b1",
                    prNumber = 42,
                    status = PrBatchStatus.OPEN,
                    createdAt = 1L,
                ),
            )
            dao.insertBatch(
                PrBatchEntity(
                    branchName = "chareditor/b2",
                    prNumber = 42,
                    status = PrBatchStatus.OPEN,
                    createdAt = 2L,
                ),
            )
        }

    @Test(expected = SQLiteConstraintException::class)
    fun prBatchItem_rejectsOrphanBatchIdForeignKey() =
        runTest {
            db.prBatchDao().insertItems(
                listOf(
                    PrBatchItemEntity(
                        batchId = 9999L,
                        code = "4E8C",
                        submittedContentSha256 = "hash",
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                ),
            )
        }

    @Test(expected = IllegalArgumentException::class)
    fun draftEntity_rejectsPublishedStatus() {
        DraftEntity(
            code = "4E8C",
            text = "二",
            jsonBody = "{}",
            status = CharStatus.PUBLISHED,
            localContentSha256 = "abc",
            dirty = false,
            updatedAt = 0L,
        )
    }

    @Test
    fun databaseConverters_lockPersistedEnumNames() {
        val conv = DatabaseConverters()
        assertEquals("DRAFT", conv.fromCharStatus(CharStatus.DRAFT))
        assertEquals("READY_TO_PUBLISH", conv.fromCharStatus(CharStatus.READY_TO_PUBLISH))
        assertEquals("PR_OPEN", conv.fromCharStatus(CharStatus.PR_OPEN))
        assertEquals(CharStatus.PR_OPEN, conv.toCharStatus("PR_OPEN"))
        assertEquals("CREATING", conv.fromPrBatchStatus(PrBatchStatus.CREATING))
        assertEquals(PrBatchStatus.MERGED, conv.toPrBatchStatus("MERGED"))
        assertEquals("PENDING", conv.fromCleanupStatus(CleanupStatus.PENDING))
        assertEquals(CleanupStatus.DONE, conv.toCleanupStatus("DONE"))
    }
}
