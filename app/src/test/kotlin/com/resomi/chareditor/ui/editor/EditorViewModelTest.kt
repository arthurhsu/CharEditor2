package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.repository.LocalDraftRepository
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
    fun commitDrawnStroke_simplifiesPersistsAndSupportsUndoRedo() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            // Stray 1-point tap is ignored.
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
    fun flushNow_skipsEmptyUnpersistedDraft() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.flushNow()
            advanceUntilIdle()
            assertNull(repo.loadDraft("4E8C"))
        }

    @Test
    fun updateGuides_updatesFlagsAndClampsOpacity() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            vm.updateGuides { it.copy(showJiuGongGe = true, opacity = 0.5f) }
            assertTrue(vm.uiState.value.guides.showJiuGongGe)
            assertEquals(0.5f, vm.uiState.value.guides.opacity, 1e-5f)

            vm.updateGuides { it.copy(opacity = 2.0f) }
            assertEquals(1.0f, vm.uiState.value.guides.opacity, 1e-5f)

            vm.togglePreviewBackground()
            assertTrue(vm.uiState.value.darkPreviewBackground)

            vm.toggleRightPanel(false)
            assertFalse(vm.uiState.value.rightPanelExpanded)
        }
}
