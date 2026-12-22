package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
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
class PowerToolsTest {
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
    fun `findStrokesIntersectingRect matches dots curve crossings and skips hidden strokes`() {
        // Stroke 0: crosses horizontally from x=40..400 at y=200 (endpoints outside central box 150..250).
        val s0 = Stroke(listOf(Pt(40, 200), Pt(400, 200)))
        // Stroke 1: sits completely outside box at y=420.
        val s1 = Stroke(listOf(Pt(40, 420), Pt(400, 420)))
        // Stroke 2: dot inside box.
        val s2 = Stroke(listOf(Pt(180, 180), Pt(220, 240)))

        val rect = CanvasRect.fromPoints(150.0, 150.0, 250.0, 250.0)
        assertEquals(
            setOf(0, 2),
            SelectTransformMath.findStrokesIntersectingRect(listOf(s0, s1, s2), rect),
        )
        assertEquals(
            setOf(2),
            SelectTransformMath.findStrokesIntersectingRect(listOf(s0, s1, s2), rect, excludedStrokeIndices = setOf(0)),
        )
    }

    @Test
    fun `selectStrokesByLasso supports replacement Shift additive union and ignores hidden strokes`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.commitDrawnStroke(listOf(Pt(50, 100), Pt(150, 100)))
            vm.commitDrawnStroke(listOf(Pt(50, 200), Pt(150, 200)))
            vm.commitDrawnStroke(listOf(Pt(50, 300), Pt(150, 300)))
            advanceUntilIdle()

            vm.toggleStrokeVisibility(1)
            vm.selectStrokesByLasso(setOf(0, 1), additive = false)
            assertEquals(setOf(0), vm.uiState.value.selectedStrokeIndices)

            vm.selectStrokesByLasso(setOf(2), additive = true)
            assertEquals(setOf(0, 2), vm.uiState.value.selectedStrokeIndices)

            vm.selectStrokesByLasso(emptySet(), additive = false)
            assertTrue(
                vm.uiState.value.selectedStrokeIndices
                    .isEmpty(),
            )
        }

    @Test
    fun `optimizeAllStrokesInGlyph simplifies multiple strokes in one Undo snapshot`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            // Import a character containing dense collinear strokes; hide stroke 2 to ensure protection.
            val dense1 = Stroke((0..10).map { Pt(60 + it * 20, 120) })
            val dense2 = Stroke((0..10).map { Pt(60 + it * 20, 300) })
            val denseHidden = Stroke((0..10).map { Pt(60 + it * 20, 420) })
            val rawChar =
                Character(
                    text = "三",
                    code = Character.codeFor("三"),
                    glyphs = listOf(Glyph(strokes = listOf(dense1, dense2, denseHidden))),
                )
            vm.importJson(CharacterJsonCodec.encode(rawChar))
            advanceUntilIdle()

            vm.toggleStrokeVisibility(2)
            vm.optimizeAllStrokesInGlyph(tolerance = 2.5)
            advanceUntilIdle()

            assertEquals(
                2,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )
            assertEquals(
                2,
                vm.uiState.value.activeGlyph.strokes[1]
                    .dots.size,
            )
            assertEquals(
                11,
                vm.uiState.value.activeGlyph.strokes[2]
                    .dots.size,
            )
            assertEquals(0.0, vm.uiState.value.simplifyTolerance, 1e-9)
            assertTrue(
                vm.uiState.value.message
                    .orEmpty()
                    .contains("Optimized 2 stroke(s)"),
            )

            // Single Undo restores both dense strokes at once.
            vm.undo()
            advanceUntilIdle()
            assertEquals(
                11,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )
            assertEquals(
                11,
                vm.uiState.value.activeGlyph.strokes[1]
                    .dots.size,
            )
        }

    @Test
    fun `applyNumericTransform composes scale rotate translate in one pass without phantom border shifts`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            // Near-left-edge stroke: 200% scale alone would cross x=0 (-40..160), but combined with dx=+100
            // in one affine pass it lands cleanly at 60..260 without a phantom +40 border shift.
            val nearEdge = Stroke(listOf(Pt(10, 200), Pt(110, 200)))
            val rawChar =
                Character(
                    text = "一",
                    code = Character.codeFor("一"),
                    glyphs = listOf(Glyph(strokes = listOf(nearEdge))),
                )
            vm.importJson(CharacterJsonCodec.encode(rawChar))
            advanceUntilIdle()

            vm.selectStroke(0)
            // Invalid inputs must be ignored without pushing undo history.
            vm.applyNumericTransform(dx = 10, dy = 0, scaleXPercent = 0.0, scaleYPercent = 100.0, rotateDegrees = 0.0)
            vm.applyNumericTransform(dx = 10, dy = 0, scaleXPercent = Double.NaN, scaleYPercent = 100.0, rotateDegrees = 0.0)
            assertEquals(
                nearEdge.dots,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )

            vm.applyNumericTransform(dx = 100, dy = 0, scaleXPercent = 200.0, scaleYPercent = 100.0, rotateDegrees = 0.0)
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(60, 200), Pt(260, 200)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )

            // Rotate 90° clockwise around center (160, 200) -> (160, 100)..(160, 300), plus dy=+10 -> (160, 110)..(160, 310).
            vm.applyNumericTransform(dx = 0, dy = 10, scaleXPercent = 100.0, scaleYPercent = 100.0, rotateDegrees = 90.0)
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(160, 110), Pt(160, 310)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )

            // Single Undo restores pre-rotation coordinates.
            vm.undo()
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(60, 200), Pt(260, 200)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )
        }

    @Test
    fun `selectAllStrokes and whole glyph fallback move enlarge and shrink visible strokes`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            val stroke0 = Stroke(listOf(Pt(100, 150), Pt(300, 150)))
            val stroke1 = Stroke(listOf(Pt(100, 250), Pt(300, 250)))
            val hiddenStroke = Stroke(listOf(Pt(400, 400), Pt(450, 450)))
            val rawChar =
                Character(
                    text = "三",
                    code = Character.codeFor("三"),
                    glyphs = listOf(Glyph(strokes = listOf(stroke0, stroke1, hiddenStroke))),
                )
            vm.importJson(CharacterJsonCodec.encode(rawChar))
            advanceUntilIdle()

            // Hide stroke 2 and clear selection -> whole-glyph fallback transforms strokes 0 & 1 only.
            vm.toggleStrokeVisibility(2)
            vm.selectStroke(null)
            assertEquals(emptySet<Int>(), vm.uiState.value.selectedStrokeIndices)

            vm.nudgeSelection(dx = 10, dy = -5, fallbackToWholeGlyph = true)
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(110, 145), Pt(310, 145)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )
            assertEquals(
                listOf(Pt(110, 245), Pt(310, 245)),
                vm.uiState.value.activeGlyph.strokes[1]
                    .dots,
            )
            assertEquals(
                hiddenStroke.dots,
                vm.uiState.value.activeGlyph.strokes[2]
                    .dots,
            )
            assertEquals(emptySet<Int>(), vm.uiState.value.selectedStrokeIndices)

            // Whole-glyph enlarge (110%) scales strokes 0 & 1 around their shared center (210, 195).
            vm.applyNumericTransform(
                dx = 0,
                dy = 0,
                scaleXPercent = 110.0,
                scaleYPercent = 110.0,
                rotateDegrees = 0.0,
                fallbackToWholeGlyph = true,
            )
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(100, 140), Pt(320, 140)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )
            assertEquals(
                listOf(Pt(100, 250), Pt(320, 250)),
                vm.uiState.value.activeGlyph.strokes[1]
                    .dots,
            )
            assertEquals(
                hiddenStroke.dots,
                vm.uiState.value.activeGlyph.strokes[2]
                    .dots,
            )

            // Select All selects visible strokes (0 & 1) and enters Select tool for canvas handles.
            vm.selectTool(EditorTool.DRAW)
            vm.selectAllStrokes()
            assertEquals(EditorTool.SELECT, vm.uiState.value.activeTool)
            assertEquals(setOf(0, 1), vm.uiState.value.selectedStrokeIndices)
        }
}
