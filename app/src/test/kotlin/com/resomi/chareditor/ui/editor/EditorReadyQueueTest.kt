package com.resomi.chareditor.ui.editor

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.CleanupStatus
import com.resomi.chareditor.data.local.PrBatchEntity
import com.resomi.chareditor.data.local.PrBatchItemEntity
import com.resomi.chareditor.data.local.PrBatchStatus
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EditorReadyQueueTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var db: CharEditorDatabase
    private lateinit var draftRepo: LocalDraftRepository
    private lateinit var vm: EditorViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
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
        draftRepo = LocalDraftRepository(db)
        vm =
            EditorViewModel(
                draftRepository = draftRepo,
                gitHubRawClient =
                    object : GitHubRawClient {
                        override suspend fun fetchCharacterJson(
                            code: String,
                            ref: String,
                        ): GitHubRawFetchResult = GitHubRawFetchResult.NotFound
                    },
                ioDispatcher = testDispatcher,
            )
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun toggleCurrentReady_blocksEmptyDraftThenQueuesAndRevertsOnEdit() =
        runTest(testDispatcher) {
            vm.openOrCreateCharacter("二")
            advanceUntilIdle()
            assertFalse(vm.uiState.value.canMarkCurrentReady)
            vm.toggleCurrentReady()
            advanceUntilIdle()
            assertEquals(0, vm.uiState.value.readyCount)
            assertTrue(
                vm.uiState.value.message
                    .orEmpty()
                    .contains("stroke"),
            )

            // Draw a stroke -> can mark ready.
            vm.commitDrawnStroke(listOf(Pt(100, 200), Pt(400, 200)))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.canMarkCurrentReady)

            vm.toggleCurrentReady()
            advanceUntilIdle()
            assertEquals(CharStatus.READY_TO_PUBLISH, vm.uiState.value.charStatus)
            assertEquals(1, vm.uiState.value.readyCount)

            // Subsequent edit automatically returns draft to DRAFT and removes it from ready queue.
            vm.commitDrawnStroke(listOf(Pt(100, 350), Pt(400, 350)))
            advanceUntilIdle()
            assertEquals(CharStatus.DRAFT, vm.uiState.value.charStatus)
            assertEquals(0, vm.uiState.value.readyCount)

            // Mark ready again, then unmark via setDraftReady.
            vm.toggleCurrentReady()
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.readyCount)

            vm.setDraftReady(vm.uiState.value.character.code, false)
            advanceUntilIdle()
            assertEquals(CharStatus.DRAFT, vm.uiState.value.charStatus)
            assertEquals(0, vm.uiState.value.readyCount)
        }

    @Test
    fun toggleCurrentReady_enforcesSingleActivePrGuard() =
        runTest(testDispatcher) {
            advanceUntilIdle()
            vm.commitDrawnStroke(listOf(Pt(100, 200), Pt(400, 200)))
            advanceUntilIdle()
            val code = vm.uiState.value.character.code

            // Attach an OPEN PR batch referencing this character.
            val batchId =
                db.prBatchDao().insertBatch(
                    PrBatchEntity(
                        branchName = "chareditor/batch-20261221-100000",
                        status = PrBatchStatus.OPEN,
                        prNumber = 42,
                        createdAt = 1000L,
                    ),
                )
            db.prBatchDao().insertItems(
                listOf(
                    PrBatchItemEntity(
                        batchId = batchId,
                        code = code,
                        submittedContentSha256 = "abc123",
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                ),
            )

            vm.toggleCurrentReady()
            advanceUntilIdle()
            assertEquals(CharStatus.DRAFT, vm.uiState.value.charStatus)
            assertEquals(0, vm.uiState.value.readyCount)
            assertTrue(
                vm.uiState.value.message
                    .orEmpty()
                    .contains("active PR"),
            )
        }

    @Test
    fun setDraftReadyFalse_preservesUneditedRemotePublishedViewOfSameCode() =
        runTest(testDispatcher) {
            val remoteChar =
                Character(
                    code = "6C38",
                    text = "永",
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(50, 50), Pt(450, 450)))))),
                )
            val remoteJson = CharacterJsonCodec.encode(remoteChar)
            val fakeRaw =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult = GitHubRawFetchResult.Found(remoteJson)
                }
            val remoteVm = EditorViewModel(draftRepository = draftRepo, gitHubRawClient = fakeRaw, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            // Create and mark a local draft for 6C38 as READY_TO_PUBLISH.
            remoteVm.openOrCreateCharacter("6C38")
            advanceUntilIdle()
            remoteVm.commitDrawnStroke(listOf(Pt(100, 100), Pt(200, 200)))
            advanceUntilIdle()
            remoteVm.toggleCurrentReady()
            advanceUntilIdle()
            assertEquals(1, remoteVm.uiState.value.readyCount)

            // Now view the unedited upstream GitHub copy of 6C38.
            remoteVm.loadFromGitHub("6C38")
            advanceUntilIdle()
            assertEquals(CharStatus.PUBLISHED, remoteVm.uiState.value.charStatus)
            assertFalse(remoteVm.uiState.value.isPersistedDraft)

            // Unmarking 6C38 from the PR queue must NOT overwrite the remote PUBLISHED view.
            remoteVm.setDraftReady("6C38", false)
            advanceUntilIdle()
            assertEquals(0, remoteVm.uiState.value.readyCount)
            assertEquals(CharStatus.PUBLISHED, remoteVm.uiState.value.charStatus)
            assertFalse(remoteVm.uiState.value.isPersistedDraft)
            assertFalse(remoteVm.uiState.value.canMarkCurrentReady)

            // User can still switch back to their local draft cleanly.
            remoteVm.openDraft("6C38")
            advanceUntilIdle()
            assertEquals(CharStatus.DRAFT, remoteVm.uiState.value.charStatus)
            assertTrue(remoteVm.uiState.value.isPersistedDraft)
        }
}
