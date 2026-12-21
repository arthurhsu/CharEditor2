package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.Pt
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
class StrokeListViewModelTest {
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
    fun `moveStroke reorders strokes remaps selection and hidden set and supports undo redo`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            val strokeA = listOf(Pt(40, 60), Pt(200, 60))
            val strokeB = listOf(Pt(60, 180), Pt(220, 180))
            val strokeC = listOf(Pt(80, 320), Pt(260, 320))
            vm.commitDrawnStroke(strokeA)
            vm.commitDrawnStroke(strokeB)
            vm.commitDrawnStroke(strokeC)
            advanceUntilIdle()

            // Hide stroke 0 (A), select stroke 2 (C)
            vm.toggleStrokeVisibility(0)
            vm.selectStrokeFromList(2)
            assertEquals(setOf(0), vm.uiState.value.hiddenStrokeIndices)
            assertEquals(setOf(2), vm.uiState.value.selectedStrokeIndices)

            // Move stroke 2 (C) -> 0: order becomes [C, A, B]
            vm.moveStroke(fromIndex = 2, toIndex = 0)
            advanceUntilIdle()

            val strokes = vm.uiState.value.activeGlyph.strokes
            assertEquals(3, strokes.size)
            assertEquals(80, strokes[0].dots.first().x)
            assertEquals(40, strokes[1].dots.first().x)
            assertEquals(60, strokes[2].dots.first().x)
            assertEquals(setOf(0), vm.uiState.value.selectedStrokeIndices)
            assertEquals(setOf(1), vm.uiState.value.hiddenStrokeIndices)

            // Undo restores [A, B, C] in one step and clears stale hidden indices.
            vm.undo()
            advanceUntilIdle()
            val afterUndo = vm.uiState.value.activeGlyph.strokes
            assertEquals(40, afterUndo[0].dots.first().x)
            assertEquals(60, afterUndo[1].dots.first().x)
            assertEquals(80, afterUndo[2].dots.first().x)
            assertTrue(
                vm.uiState.value.hiddenStrokeIndices
                    .isEmpty(),
            )

            // Redo reapplies [C, A, B].
            vm.redo()
            advanceUntilIdle()
            assertEquals(
                80,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots
                    .first()
                    .x,
            )
        }

    @Test
    fun `hidden stroke visibility is strictly ephemeral deselects hidden stroke and never serializes`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.commitDrawnStroke(listOf(Pt(40, 80), Pt(240, 80)))
            vm.commitDrawnStroke(listOf(Pt(40, 220), Pt(240, 220)))
            advanceUntilIdle()

            val jsonBeforeHide = vm.exportSnapshot().second
            vm.selectStrokeFromList(1)
            assertEquals(setOf(1), vm.uiState.value.selectedStrokeIndices)

            // Hiding the selected stroke removes it from selection.
            vm.toggleStrokeVisibility(1)
            assertEquals(setOf(1), vm.uiState.value.hiddenStrokeIndices)
            assertTrue(
                vm.uiState.value.selectedStrokeIndices
                    .isEmpty(),
            )

            // Exported v1 JSON is byte-for-byte identical (no hidden metadata serialized).
            val jsonWhileHidden = vm.exportSnapshot().second
            assertEquals(jsonBeforeHide, jsonWhileHidden)
            assertFalse(jsonWhileHidden.contains("hidden"))
            val decoded = CharacterJsonCodec.decode(jsonWhileHidden)
            assertEquals(2, decoded.glyphs[0].strokes.size)

            // Selecting a hidden stroke from the list unhides it and selects it.
            vm.selectStrokeFromList(1)
            assertTrue(
                vm.uiState.value.hiddenStrokeIndices
                    .isEmpty(),
            )
            assertEquals(setOf(1), vm.uiState.value.selectedStrokeIndices)

            // Hide stroke 0, then showAllStrokes clears hidden set.
            vm.toggleStrokeVisibility(0)
            assertEquals(setOf(0), vm.uiState.value.hiddenStrokeIndices)
            vm.showAllStrokes()
            assertTrue(
                vm.uiState.value.hiddenStrokeIndices
                    .isEmpty(),
            )
        }

    @Test
    fun `deleting a visible stroke remaps remaining hidden stroke indices`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.commitDrawnStroke(listOf(Pt(40, 60), Pt(200, 60)))
            vm.commitDrawnStroke(listOf(Pt(60, 180), Pt(220, 180)))
            vm.commitDrawnStroke(listOf(Pt(80, 320), Pt(260, 320)))
            advanceUntilIdle()

            // Hide stroke 2, select stroke 0, delete stroke 0 -> hidden stroke shifts from 2 to 1.
            vm.toggleStrokeVisibility(2)
            vm.selectStrokeFromList(0)
            vm.deleteSelectedNodeOrStroke()
            advanceUntilIdle()

            assertEquals(2, vm.uiState.value.activeGlyph.strokes.size)
            assertEquals(setOf(1), vm.uiState.value.hiddenStrokeIndices)
        }

    @Test
    fun `hidden stroke cannot be dragged or have nodes inserted and transient edit blocks reorder`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.commitDrawnStroke(listOf(Pt(40, 60), Pt(200, 60)))
            vm.commitDrawnStroke(listOf(Pt(60, 180), Pt(220, 180)))
            advanceUntilIdle()

            vm.selectTool(EditorTool.NODES)
            vm.toggleStrokeVisibility(0)

            // Hidden stroke 0 must reject node drag and curve insertion.
            val origDots =
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots
            vm.beginNodeDrag(0, 0)
            assertEquals(null, vm.uiState.value.activeNodeDrag)
            vm.insertNodeOnCurve(0, 1, Pt(120, 60))
            assertEquals(
                origDots,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )

            // Active node drag on visible stroke 1 blocks reorder and visibility toggle.
            vm.beginNodeDrag(1, 0)
            assertTrue(vm.uiState.value.isTransientEditActive)
            vm.moveStroke(fromIndex = 1, toIndex = 0)
            vm.toggleStrokeVisibility(1)
            assertEquals(
                60,
                vm.uiState.value.activeGlyph.strokes[1]
                    .dots
                    .first()
                    .x,
            )
            assertEquals(setOf(0), vm.uiState.value.hiddenStrokeIndices)
            vm.cancelNodeDrag()
        }

    @Test
    fun `toggleShowStrokePoints flips ephemeral overlay state without affecting exported JSON`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.commitDrawnStroke(listOf(Pt(40, 80), Pt(240, 80)))
            advanceUntilIdle()
            val jsonBefore = vm.exportSnapshot().second

            assertFalse(vm.uiState.value.showStrokePoints)
            vm.toggleShowStrokePoints()
            assertTrue(vm.uiState.value.showStrokePoints)
            assertEquals(jsonBefore, vm.exportSnapshot().second)

            // Studio display preference persists across character switches.
            assertTrue(vm.openOrCreateCharacter("三"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.showStrokePoints)

            vm.toggleShowStrokePoints()
            assertFalse(vm.uiState.value.showStrokePoints)
        }
}
