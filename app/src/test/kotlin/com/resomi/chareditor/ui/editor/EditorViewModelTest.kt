package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.CleanupStatus
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.data.local.PrBatchEntity
import com.resomi.chareditor.data.local.PrBatchItemEntity
import com.resomi.chareditor.data.local.PrBatchStatus
import com.resomi.chareditor.data.repository.LocalDraftRepository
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class EditorViewModelTest {
    private val testDispatcher = StandardTestDispatcher()
    private val viewModelStore = ViewModelStore()
    private lateinit var db: CharEditorDatabase
    private lateinit var repo: LocalDraftRepository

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
        repo = LocalDraftRepository(db)
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        db.close()
        Dispatchers.resetMain()
    }

    private fun createViewModel(): EditorViewModel {
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    EditorViewModel(draftRepository = repo, ioDispatcher = testDispatcher) as T
            }
        return ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
    }

    @Test
    fun startup_restoresMostRecentDraftUnlessUserAlreadyInteracted() =
        runTest(testDispatcher) {
            val saved =
                Character(
                    code = "6C38",
                    text = "永",
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(100, 100), Pt(400, 400)))))),
                )
            repo.saveDraft(saved)

            val vm = createViewModel()
            advanceUntilIdle()
            assertEquals("6C38", vm.uiState.value.character.code)
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)

            viewModelStore.clear()
            val vm2 = createViewModel()
            vm2.commitDrawnStroke(listOf(Pt(20, 20), Pt(200, 20)))
            advanceUntilIdle()
            assertEquals("4E8C", vm2.uiState.value.character.code)
            assertEquals(1, vm2.uiState.value.activeGlyph.strokes.size)
        }

    @Test
    fun commitDrawnStroke_simplifiesPersistsAndSupportsUndoRedo() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.commitDrawnStroke(listOf(Pt(100, 100)))
            assertEquals(0, vm.uiState.value.activeGlyph.strokes.size)

            val rawStroke = List(20) { i -> Pt(50 + i * 20, 200) }
            vm.commitDrawnStroke(rawStroke)
            advanceUntilIdle()

            val afterDraw = vm.uiState.value
            assertEquals(1, afterDraw.activeGlyph.strokes.size)
            assertEquals(listOf(Pt(50, 200), Pt(430, 200)), afterDraw.activeGlyph.strokes[0].dots)
            assertTrue(afterDraw.canUndo)
            assertFalse(afterDraw.canRedo)
            assertNotNull(repo.loadDraft(afterDraw.character.code))

            vm.undo()
            advanceUntilIdle()
            assertEquals(0, vm.uiState.value.activeGlyph.strokes.size)
            assertTrue(vm.uiState.value.canRedo)

            vm.redo()
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)
        }

    @Test
    fun openDraft_corruptedRecoveryAndDeleteGuard() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            // Draw on 4E8C, then switch to 6C38 -> auto-flushes 4E8C and resets Undo.
            vm.commitDrawnStroke(listOf(Pt(50, 100), Pt(400, 100)))
            advanceUntilIdle()
            assertTrue(vm.openOrCreateCharacter("6C38"))
            advanceUntilIdle()
            assertEquals("6C38", vm.uiState.value.character.code)
            assertFalse(vm.uiState.value.canUndo)
            assertNotNull(repo.loadDraft("4E8C"))
            assertFalse(vm.openOrCreateCharacter("INVALID"))

            // Open saved 4E8C draft; re-opening active draft does not wipe Undo history.
            vm.openDraft("4E8C")
            advanceUntilIdle()
            assertEquals("4E8C", vm.uiState.value.character.code)
            vm.commitDrawnStroke(listOf(Pt(50, 300), Pt(400, 300)))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.canUndo)
            vm.openDraft("4E8C")
            advanceUntilIdle()
            assertTrue(vm.uiState.value.canUndo)

            // Import golden fixture & export snapshot.
            val fixtureJson =
                requireNotNull(javaClass.classLoader?.getResourceAsStream("fixtures/4E8C.json"))
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
            vm.importJson(fixtureJson)
            advanceUntilIdle()
            val (code, exported) = vm.exportSnapshot()
            assertEquals("4E8C", code)
            assertTrue(exported.contains(""""code":"4E8C""""))

            // Invalid JSON surfaces an error message without crashing.
            vm.clearMessage()
            vm.importJson("{broken")
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.message)

            // Corrupted stored draft surfaces recovery message instead of crashing.
            db.draftDao().upsert(
                DraftEntity(
                    code = "4E00",
                    text = "一",
                    jsonBody = "{corrupt",
                    status = CharStatus.DRAFT,
                    localContentSha256 = "bad",
                    dirty = true,
                    updatedAt = 1L,
                ),
            )
            vm.clearMessage()
            vm.openDraft("4E00")
            advanceUntilIdle()
            assertTrue(
                vm.uiState.value.message
                    ?.contains("corrupted") == true,
            )

            // Active PR blocks deleteDraft with user-facing message.
            val batchId =
                db.prBatchDao().insertBatch(
                    PrBatchEntity(branchName = "chareditor/open", status = PrBatchStatus.OPEN, createdAt = 1L),
                )
            db.prBatchDao().insertItems(
                listOf(
                    PrBatchItemEntity(
                        batchId = batchId,
                        code = "4E8C",
                        submittedContentSha256 = "h",
                        cleanupStatus = CleanupStatus.PENDING,
                    ),
                ),
            )
            vm.clearMessage()
            vm.deleteDraft("4E8C")
            advanceUntilIdle()
            assertNotNull(repo.loadDraft("4E8C"))
            assertTrue(
                vm.uiState.value.message
                    ?.contains("active PR") == true,
            )
        }

    @Test
    fun uiTogglesAndFlushNow_updateStateCleanly() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.flushNow()
            advanceUntilIdle()
            assertNull(repo.loadDraft("4E8C"))

            vm.updateGuides { it.copy(showJiuGongGe = true, opacity = 0.5f) }
            assertTrue(vm.uiState.value.guides.showJiuGongGe)
            assertEquals(0.5f, vm.uiState.value.guides.opacity, 1e-5f)

            vm.togglePreviewBackground()
            assertTrue(vm.uiState.value.darkPreviewBackground)

            vm.toggleRightPanel(false)
            assertFalse(vm.uiState.value.rightPanelExpanded)
        }

    @Test
    fun nodeEdit_dragCoalescesSessionGuardsInsertAndDeleteRules() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            // Draw a 2-point horizontal stroke and enter Node Edit mode.
            vm.commitDrawnStroke(listOf(Pt(100, 200), Pt(400, 200)))
            advanceUntilIdle()
            vm.selectTool(EditorTool.NODES)
            assertEquals(EditorTool.NODES, vm.uiState.value.activeTool)
            assertEquals(0, vm.uiState.value.selectedStrokeIndex)

            // previewMoveNode without beginNodeDrag is ignored (prevents stale gesture mutation).
            vm.previewMoveNode(0, 0, Pt(50, 50))
            assertNull(vm.uiState.value.liveDragStrokes)

            // Dragging a 2-point stroke node onto the other endpoint is rejected instead of collapsing to 1 pt.
            vm.beginNodeDrag(0, 0)
            vm.previewMoveNode(0, 0, Pt(400, 200))
            vm.commitNodeDrag()
            assertEquals(
                Pt(100, 200),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots[0],
            )
            assertTrue(
                vm.uiState.value.message
                    ?.contains("collapse") == true,
            )
            vm.clearMessage()

            // Insert a midpoint node -> now 3 points, selected node = 1.
            vm.insertNodeOnCurve(strokeIndex = 0, insertIndex = 1, point = Pt(250, 220))
            advanceUntilIdle()
            assertEquals(
                3,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )
            assertEquals(1, vm.uiState.value.selectedNodeIndex)
            assertFalse(vm.uiState.value.deletesWholeStrokeOnDelete)

            // Out-of-bounds indices are safely ignored.
            vm.insertNodeOnCurve(strokeIndex = 99, insertIndex = 0, point = Pt(10, 10))
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)

            // Multiple previewMoveNode calls coalesce into a single Undo snapshot on commit (with clamping).
            vm.beginNodeDrag(0, 1)
            vm.previewMoveNode(0, 1, Pt(250, 250))
            vm.previewMoveNode(0, 1, Pt(600, -10))
            assertEquals(
                Pt(511, 0),
                vm.uiState.value.displayStrokes[0]
                    .dots[1],
            )
            vm.previewMoveNode(0, 1, Pt(260, 280))
            assertEquals(
                Pt(250, 220),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots[1],
            )
            vm.commitNodeDrag()
            advanceUntilIdle()
            assertEquals(
                Pt(260, 280),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots[1],
            )

            // Zero-delta drag (back to original point) does not push a duplicate Undo snapshot.
            val historyBefore = vm.uiState.value.history
            vm.beginNodeDrag(0, 1)
            vm.previewMoveNode(0, 1, Pt(280, 280))
            vm.previewMoveNode(0, 1, Pt(260, 280))
            vm.commitNodeDrag()
            assertEquals(historyBefore, vm.uiState.value.history)

            // Concurrent Undo mid-drag invalidates the drag session so late preview/commit cannot overwrite Undo.
            vm.beginNodeDrag(0, 1)
            vm.previewMoveNode(0, 1, Pt(300, 300))
            vm.undo()
            advanceUntilIdle()
            assertEquals(
                Pt(250, 220),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots[1],
            )
            vm.previewMoveNode(0, 1, Pt(320, 320))
            vm.commitNodeDrag()
            assertEquals(
                Pt(250, 220),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots[1],
            )

            // Deleting node 2 from a 3-point stroke leaves 2 points and clamps selectedNodeIndex.
            vm.selectStroke(0, 2)
            vm.deleteSelectedNodeOrStroke()
            advanceUntilIdle()
            assertEquals(
                2,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )
            assertEquals(1, vm.uiState.value.selectedNodeIndex)
            assertTrue(vm.uiState.value.deletesWholeStrokeOnDelete)

            // Deleting when selectedNodeIndex == null removes the whole stroke.
            vm.selectStroke(0, null)
            assertTrue(vm.uiState.value.deletesWholeStrokeOnDelete)
            vm.deleteSelectedNodeOrStroke()
            advanceUntilIdle()
            assertTrue(
                vm.uiState.value.activeGlyph.strokes
                    .isEmpty(),
            )
            assertNull(vm.uiState.value.selectedStrokeIndex)

            // Duplicate-point 3-dot stroke [A, A, B] with B selected marks deletesWholeStrokeOnDelete = true.
            vm.undo()
            advanceUntilIdle()
            vm.insertNodeOnCurve(0, 1, Pt(100, 200))
            advanceUntilIdle()
            vm.selectStroke(0, 2)
            assertTrue(vm.uiState.value.deletesWholeStrokeOnDelete)
            vm.deleteSelectedNodeOrStroke()
            advanceUntilIdle()
            assertTrue(
                vm.uiState.value.activeGlyph.strokes
                    .isEmpty(),
            )
        }
}
