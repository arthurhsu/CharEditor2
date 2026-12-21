package com.resomi.chareditor.data.local

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.domain.model.CharStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CharEditorDatabaseTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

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
                    CachedCharEntity(
                        code = "4E39",
                        text = "丹",
                        gitHubBlobSha = "",
                        jsonBody = null,
                        tagsCsv = null,
                        cachedAt = 300L,
                        hasJson = false,
                        assetBlobSha = "pngSha1",
                    ),
                ),
            )
            assertEquals(1, dao.observeIndexedCount().first())
            assertEquals(2, dao.observeTotalCount().first())
            assertEquals("楷", dao.getByCode("4E8C")?.tagsCsv)
            val summaries = dao.observeSummaries().first()
            assertEquals(3, summaries.size)
            val pngOnly = summaries.first { it.code == "4E39" }
            assertEquals(false, pngOnly.hasJson)
            assertEquals(true, pngOnly.hasAssetPng)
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

    @Test
    fun migration1To2_preservesDraftsAndExistingCachedJsonRows() =
        runTest {
            val dbFile = tempFolder.newFile("legacy-v1.db")
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
                sqlite.execSQL(
                    "CREATE TABLE `drafts` (`code` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                        "`jsonBody` TEXT NOT NULL, `tagsCsv` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                        "`localContentSha256` TEXT NOT NULL, `dirty` INTEGER NOT NULL, " +
                        "`driveFileId` TEXT, `remoteSha256` TEXT, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`code`))",
                )
                sqlite.execSQL("CREATE INDEX `index_drafts_status` ON `drafts` (`status`)")
                sqlite.execSQL("CREATE INDEX `index_drafts_updatedAt` ON `drafts` (`updatedAt`)")
                sqlite.execSQL(
                    "CREATE TABLE `cached_chars` (`code` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                        "`gitHubBlobSha` TEXT NOT NULL, `jsonBody` TEXT, `tagsCsv` TEXT, " +
                        "`cachedAt` INTEGER NOT NULL, PRIMARY KEY(`code`))",
                )
                sqlite.execSQL("CREATE INDEX `index_cached_chars_tagsCsv` ON `cached_chars` (`tagsCsv`)")
                sqlite.execSQL(
                    "CREATE TABLE `word_priorities` (`code` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                        "`priorityRank` INTEGER NOT NULL, PRIMARY KEY(`code`))",
                )
                sqlite.execSQL("CREATE INDEX `index_word_priorities_priorityRank` ON `word_priorities` (`priorityRank`)")
                sqlite.execSQL(
                    "CREATE TABLE `pr_batches` (`batchId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`branchName` TEXT NOT NULL, `commitSha` TEXT, `prNumber` INTEGER, " +
                        "`status` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)",
                )
                sqlite.execSQL("CREATE UNIQUE INDEX `index_pr_batches_branchName` ON `pr_batches` (`branchName`)")
                sqlite.execSQL("CREATE UNIQUE INDEX `index_pr_batches_prNumber` ON `pr_batches` (`prNumber`)")
                sqlite.execSQL("CREATE INDEX `index_pr_batches_status` ON `pr_batches` (`status`)")
                sqlite.execSQL(
                    "CREATE TABLE `pr_batch_items` (`batchId` INTEGER NOT NULL, `code` TEXT NOT NULL, " +
                        "`submittedContentSha256` TEXT NOT NULL, `cleanupStatus` TEXT NOT NULL, " +
                        "PRIMARY KEY(`batchId`, `code`), " +
                        "FOREIGN KEY(`batchId`) REFERENCES `pr_batches`(`batchId`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                sqlite.execSQL("CREATE INDEX `index_pr_batch_items_code` ON `pr_batch_items` (`code`)")
                sqlite.execSQL(
                    "INSERT INTO `drafts` VALUES " +
                        "('4E8C','二','{}','楷','DRAFT','sha1',1,NULL,NULL,100)",
                )
                sqlite.execSQL(
                    "INSERT INTO `cached_chars` VALUES ('6C38','永','blob6c38','{}','楷',200)",
                )
                sqlite.version = 1
            }

            val migrated =
                Room
                    .databaseBuilder(
                        ApplicationProvider.getApplicationContext(),
                        CharEditorDatabase::class.java,
                        dbFile.absolutePath,
                    ).addMigrations(CharEditorDatabase.MIGRATION_1_2)
                    .allowMainThreadQueries()
                    .build()
            try {
                val draft = migrated.draftDao().getByCode("4E8C")
                assertNotNull(draft)
                assertEquals("二", draft!!.text)

                val cached = migrated.cachedCharDao().getByCode("6C38")
                assertNotNull(cached)
                assertTrue(cached!!.hasJson)
                assertNull(cached.assetBlobSha)
                assertEquals("楷", cached.tagsCsv)
            } finally {
                migrated.close()
            }
        }
}
