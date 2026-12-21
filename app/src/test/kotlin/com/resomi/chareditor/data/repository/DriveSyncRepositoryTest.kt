package com.resomi.chareditor.data.repository

import android.content.Intent
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.drive.DriveTokenProvider
import com.resomi.chareditor.data.drive.DriveTokenResult
import com.resomi.chareditor.data.drive.OkHttpDriveRestClient
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.DataStoreAppPrefsStore
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.CharStatus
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveSyncRepositoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: CharEditorDatabase
    private lateinit var draftRepo: LocalDraftRepository
    private lateinit var wordRepo: WordPriorityRepository
    private lateinit var driveClient: OkHttpDriveRestClient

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
        draftRepo = LocalDraftRepository(db, clock = { 1000L })
        wordRepo = WordPriorityRepository(db)
        val baseUrl = server.url("/").toString()
        driveClient = OkHttpDriveRestClient(apiBaseUrl = baseUrl, uploadBaseUrl = baseUrl)
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    private fun fakeTokenProvider(token: String = "drive_access_token"): DriveTokenProvider =
        object : DriveTokenProvider {
            override suspend fun acquireAccessToken(allowConsentIntent: Boolean): DriveTokenResult = DriveTokenResult.Token(token)

            override fun extractTokenFromConsentResult(data: Intent?): String? = token
        }

    private fun sampleChar(
        code: String,
        text: String,
        x2: Int = 400,
    ): Character =
        Character(
            code = code,
            text = text,
            glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(100, 200), Pt(x2, 200)))))),
        )

    @Test
    fun syncStage_persistsStageFolderIdPushesDirtyPullsRemoteDropsDeletedCleanAndImportsWordTxt() =
        runTest {
            val prefsStore =
                DataStoreAppPrefsStore(
                    PreferenceDataStoreFactory.create(
                        scope = backgroundScope,
                        produceFile = { File(tempFolder.root, "prefs_sync.preferences_pb") },
                    ),
                )
            val syncRepo =
                DriveSyncRepository(
                    database = db,
                    driveClient = driveClient,
                    prefsStore = prefsStore,
                    wordPriorityRepository = wordRepo,
                    tokenProvider = fakeTokenProvider(),
                    clock = { 2000L },
                )

            // Seed 1 dirty local draft (4E8C) to push, and 1 clean synced draft (4E00) deleted on Drive.
            val local4e8c = draftRepo.saveDraft(sampleChar("4E8C", "二"))
            val clean4e00 = draftRepo.saveDraft(sampleChar("4E00", "一"))
            db.draftDao().upsert(clean4e00.copy(dirty = false, driveFileId = "deleted-remote-id", remoteSha256 = "oldsha"))

            val remote6c38Json = CharacterJsonCodec.encode(sampleChar("6C38", "永"))
            val remote6c38Sha = CharacterJsonCodec.sha256Hex(remote6c38Json.toByteArray(Charsets.UTF_8))

            // 1. Folder lookup/create: CharEditor (not found -> create), stage (not found -> create).
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"files":[]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"root-1","name":"CharEditor"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"files":[]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"stage-1","name":"stage"}"""))
            // 2. listChildren(stage-1) returns 6C38.json only (4E00.json was deleted remotely!).
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"files":[{"id":"file-6c38","name":"6C38.json","sha256Checksum":"$remote6c38Sha"}]}"""),
            )
            // 3. Download 6C38.json
            server.enqueue(MockResponse().setResponseCode(200).setBody(remote6c38Json))
            // 4. Upload 4E8C.json (multipart createFile)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"id":"file-4e8c","name":"4E8C.json","sha256Checksum":"${local4e8c.localContentSha256}"}""",
                    ),
            )
            // 5. word.txt lookup & download
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"files":[{"id":"word-1","name":"word.txt"}]}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("# top\n的 一 永"))

            val report = syncRepo.syncStage("tok")
            assertNull(report.errorMessage)
            assertEquals(1, report.pulledCount)
            assertEquals(1, report.pushedCount)
            assertEquals(1, report.droppedDeletedCount)
            assertEquals(3, report.wordListImportedCount)
            assertTrue(report.conflicts.isEmpty())

            // Persisted folder IDs saved; 4E00 dropped (non-resurrection); 6C38 pulled; 4E8C clean!
            assertEquals("stage-1", prefsStore.getDrivePrefs().stageFolderId)
            assertNull(db.draftDao().getByCode("4E00"))
            assertNotNull(db.draftDao().getByCode("6C38"))
            assertFalse(db.draftDao().getByCode("4E8C")!!.dirty)
            assertEquals("file-4e8c", db.draftDao().getByCode("4E8C")!!.driveFileId)
            assertEquals(3, wordRepo.observePriorities().first().size)
        }

    @Test
    fun syncStage_detectsSha256ConflictAndResolvesKeepLocalOrUseDrive() =
        runTest {
            val prefsStore =
                DataStoreAppPrefsStore(
                    PreferenceDataStoreFactory.create(
                        scope = backgroundScope,
                        produceFile = { File(tempFolder.root, "prefs_conflict.preferences_pb") },
                    ),
                )
            prefsStore.updateDriveFolderIds(rootFolderId = "root-1", stageFolderId = "stage-1")
            val syncRepo =
                DriveSyncRepository(
                    database = db,
                    driveClient = driveClient,
                    prefsStore = prefsStore,
                    wordPriorityRepository = wordRepo,
                    clock = { 3000L },
                )

            // Dirty local draft with old remoteSha256 "base-sha".
            val localDraft = draftRepo.saveDraft(sampleChar("6C38", "永", x2 = 420))
            db.draftDao().upsert(localDraft.copy(driveFileId = "file-6c38", remoteSha256 = "base-sha", dirty = true))

            val remoteCharJson = CharacterJsonCodec.encode(sampleChar("6C38", "永", x2 = 350))
            val remoteNewSha = CharacterJsonCodec.sha256Hex(remoteCharJson.toByteArray(Charsets.UTF_8))

            // Verify cached stage-1 -> listChildren shows remoteNewSha != base-sha -> conflict!
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"stage-1","name":"stage","trashed":false}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"files":[{"id":"file-6c38","name":"6C38.json","sha256Checksum":"$remoteNewSha"}]}"""),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"files":[]}""")) // no word.txt

            val report = syncRepo.syncStage("tok")
            assertEquals(1, report.conflicts.size)
            val conflict = report.conflicts.single()
            assertEquals("6C38", conflict.code)
            assertTrue(db.draftDao().getByCode("6C38")!!.dirty)

            // Resolve with USE_DRIVE -> downloads remote version and marks clean.
            server.enqueue(MockResponse().setResponseCode(200).setBody(remoteCharJson))
            assertNull(syncRepo.resolveConflict("tok", conflict, DriveConflictChoice.USE_DRIVE))
            val updated = db.draftDao().getByCode("6C38")!!
            assertFalse(updated.dirty)
            assertEquals(remoteNewSha, updated.remoteSha256)
            assertEquals(CharStatus.DRAFT, updated.status)
        }

    @Test
    fun verifyAndDeleteIfHashMatches_liveChecksSha256AndTrashedBeforeDeleting() =
        runTest {
            val prefsStore =
                DataStoreAppPrefsStore(
                    PreferenceDataStoreFactory.create(
                        scope = backgroundScope,
                        produceFile = { File(tempFolder.root, "prefs_cleanup.preferences_pb") },
                    ),
                )
            prefsStore.setDriveLinked(true)
            val syncRepo =
                DriveSyncRepository(
                    database = db,
                    driveClient = driveClient,
                    prefsStore = prefsStore,
                    wordPriorityRepository = wordRepo,
                    tokenProvider = fakeTokenProvider(),
                )

            // 1. Live SHA matches -> deletes remote file -> DeletedOrUnlinked.
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"id":"f1","name":"4E8C.json","sha256Checksum":"abc123","trashed":false}"""),
            )
            server.enqueue(MockResponse().setResponseCode(204))
            assertEquals(
                RemoteCleanupOutcome.DeletedOrUnlinked,
                syncRepo.verifyAndDeleteIfHashMatches("4E8C", "f1", "abc123"),
            )

            // 2. Live SHA differs -> does NOT delete -> RemoteModified!
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"id":"f2","name":"6C38.json","sha256Checksum":"newer999","trashed":false}"""),
            )
            val reqsBefore = server.requestCount
            assertEquals(
                RemoteCleanupOutcome.RemoteModified,
                syncRepo.verifyAndDeleteIfHashMatches("6C38", "f2", "abc123"),
            )
            assertEquals(reqsBefore + 1, server.requestCount) // no DELETE sent

            // 3. Remote trashed -> treated as already deleted.
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"id":"f3","name":"4E00.json","sha256Checksum":"xyz","trashed":true}"""),
            )
            assertEquals(
                RemoteCleanupOutcome.DeletedOrUnlinked,
                syncRepo.verifyAndDeleteIfHashMatches("4E00", "f3", "abc123"),
            )

            // 4. Server 500 -> TransientError (keeps cleanupStatus = PENDING for retry).
            server.enqueue(MockResponse().setResponseCode(500))
            assertEquals(
                RemoteCleanupOutcome.TransientError,
                syncRepo.verifyAndDeleteIfHashMatches("4E09", "f4", "abc123"),
            )
        }

    @Test
    fun keepLocalConflict_unlinkDrive_remoteDelete_andTransientFolderError_behaveSafely() =
        runTest {
            val prefsStore =
                DataStoreAppPrefsStore(
                    PreferenceDataStoreFactory.create(
                        scope = backgroundScope,
                        produceFile = { File(tempFolder.root, "prefs_safety.preferences_pb") },
                    ),
                )
            prefsStore.setDriveLinked(true)
            prefsStore.updateDriveFolderIds(rootFolderId = "root-1", stageFolderId = "stage-1")
            val syncRepo =
                DriveSyncRepository(
                    database = db,
                    driveClient = driveClient,
                    prefsStore = prefsStore,
                    wordPriorityRepository = wordRepo,
                    tokenProvider = fakeTokenProvider(),
                    clock = { 4000L },
                )

            // 1. Transient 500 verifying stageFolderId fails fast without creating duplicate folders.
            server.enqueue(MockResponse().setResponseCode(500))
            val errReport = syncRepo.syncStage("tok")
            assertNotNull(errReport.errorMessage)
            assertEquals(1, server.requestCount)

            // 2. KEEP_LOCAL conflict resolution pushes local draft and clears dirty.
            val localDraft = draftRepo.saveDraft(sampleChar("4E8C", "二", x2 = 460))
            db.draftDao().upsert(localDraft.copy(driveFileId = "file-4e8c", remoteSha256 = "old-sha", dirty = true))
            val conflict =
                DriveConflictItem(
                    code = "4E8C",
                    text = "二",
                    localSha256 = localDraft.localContentSha256,
                    remoteFileId = "file-4e8c",
                    remoteSha256 = "other-device-sha",
                )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"id":"file-4e8c","name":"4E8C.json","sha256Checksum":"${localDraft.localContentSha256}"}""",
                    ),
            )
            assertNull(syncRepo.resolveConflict("tok", conflict, DriveConflictChoice.KEEP_LOCAL))
            assertFalse(db.draftDao().getByCode("4E8C")!!.dirty)

            // 3. deleteRemoteStageFileIfLinked deletes remote file online (and blocks on offline 500).
            server.enqueue(MockResponse().setResponseCode(500))
            assertNotNull(syncRepo.deleteRemoteStageFileIfLinked("4E8C"))
            server.enqueue(MockResponse().setResponseCode(204))
            assertNull(syncRepo.deleteRemoteStageFileIfLinked("4E8C"))

            // 4. unlinkDrive clears driveFileId/remoteSha256 and sets dirty=true so re-link never wipes drafts.
            syncRepo.unlinkDrive()
            assertFalse(syncRepo.isLinked())
            val afterUnlink = db.draftDao().getByCode("4E8C")!!
            assertNull(afterUnlink.driveFileId)
            assertNull(afterUnlink.remoteSha256)
            assertTrue(afterUnlink.dirty)
        }
}
