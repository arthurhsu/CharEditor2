package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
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
import com.resomi.chareditor.domain.model.GlyphTag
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

    private fun createViewModel(
        gitHubRawClient: GitHubRawClient =
            object : GitHubRawClient {
                override suspend fun fetchCharacterJson(
                    code: String,
                    ref: String,
                ): GitHubRawFetchResult = GitHubRawFetchResult.NotFound
            },
    ): EditorViewModel {
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    EditorViewModel(
                        draftRepository = repo,
                        gitHubRawClient = gitHubRawClient,
                        ioDispatcher = testDispatcher,
                    ) as T
            }
        return ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
    }

    @Test
    fun startup_doesNotAutoLoadCharacterAndSmartOpenResolvesLocalGitHubOrBlank() =
        runTest(testDispatcher) {
            val savedDraft =
                Character(
                    code = "6C38",
                    text = "永",
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(100, 100), Pt(400, 400)))))),
                )
            repo.saveDraft(savedDraft)

            val remoteChar =
                Character(
                    code = "4E00",
                    text = "一",
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(60, 256), Pt(450, 256)))))),
                )
            val rawClient =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult =
                        if (code == "4E00") {
                            GitHubRawFetchResult.Found(
                                com.resomi.chareditor.domain.codec.CharacterJsonCodec
                                    .encode(remoteChar),
                            )
                        } else {
                            GitHubRawFetchResult.NotFound
                        }
                }

            val vm = createViewModel(gitHubRawClient = rawClient)
            advanceUntilIdle()
            // Startup must not silently open a default character, while still listing local drafts.
            assertFalse(vm.uiState.value.hasSelectedCharacter)
            assertEquals(1, vm.uiState.value.drafts.size)

            // 1. Selecting a character with an existing local draft displays it immediately.
            assertTrue(vm.openOrCreateCharacter("永"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.hasSelectedCharacter)
            assertEquals("6C38", vm.uiState.value.character.code)
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)

            // 2. Selecting a character with an existing GitHub asset displays it automatically.
            assertTrue(vm.openOrCreateCharacter("一"))
            advanceUntilIdle()
            assertEquals("4E00", vm.uiState.value.character.code)
            assertEquals(CharStatus.PUBLISHED, vm.uiState.value.charStatus)
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)

            // 3. Selecting a character with no local or GitHub asset opens blank in Draw mode.
            vm.selectTool(EditorTool.SELECT)
            assertTrue(vm.openOrCreateCharacter("三"))
            advanceUntilIdle()
            assertEquals("4E09", vm.uiState.value.character.code)
            assertEquals(0, vm.uiState.value.activeGlyph.strokes.size)
            assertEquals(EditorTool.DRAW, vm.uiState.value.activeTool)
        }

    @Test
    fun startupPlaceholderIsolation_offlineFallback_andNavigationVersionRaceSafety() =
        runTest(testDispatcher) {
            val savedTwo =
                Character(
                    code = "4E8C",
                    text = "二",
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(40, 100), Pt(200, 100)))))),
                )
            repo.saveDraft(savedTwo)
            val savedSix =
                Character(
                    code = "6C38",
                    text = "永",
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(100, 80), Pt(100, 400)))))),
                )
            repo.saveDraft(savedSix)

            var failRemote = false
            val gate = kotlinx.coroutines.CompletableDeferred<GitHubRawFetchResult>()
            val remoteOne =
                Character(
                    code = "4E00",
                    text = "一",
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(60, 256), Pt(450, 256)))))),
                )
            val rawClient =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult =
                        when {
                            code == "5927" -> gate.await()
                            failRemote -> GitHubRawFetchResult.Error("Offline")
                            code == "4E00" ->
                                GitHubRawFetchResult.Found(
                                    com.resomi.chareditor.domain.codec.CharacterJsonCodec
                                        .encode(remoteOne),
                                )
                            else -> GitHubRawFetchResult.Error("Network unreachable")
                        }
                }

            val vm = createViewModel(gitHubRawClient = rawClient)
            advanceUntilIdle()
            assertFalse(vm.uiState.value.hasSelectedCharacter)

            // Deleting saved draft "4E8C" while unselected must NOT open placeholder "4E8C".
            vm.deleteDraft("4E8C")
            advanceUntilIdle()
            assertFalse(vm.uiState.value.hasSelectedCharacter)
            assertNull(repo.loadDraft("4E8C"))

            // Load remote "一" (4E00), then go offline and re-open "一": must preserve loaded strokes.
            assertTrue(vm.openOrCreateCharacter("一"))
            advanceUntilIdle()
            assertEquals("4E00", vm.uiState.value.character.code)
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)
            failRemote = true
            assertTrue(vm.openOrCreateCharacter("一"))
            advanceUntilIdle()
            assertEquals("4E00", vm.uiState.value.character.code)
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)

            // Offline error for a new character opens blank in DRAW mode with clear notice.
            vm.selectTool(EditorTool.SELECT)
            assertTrue(vm.openOrCreateCharacter("三"))
            advanceUntilIdle()
            assertEquals("4E09", vm.uiState.value.character.code)
            assertEquals(0, vm.uiState.value.activeGlyph.strokes.size)
            assertEquals(EditorTool.DRAW, vm.uiState.value.activeTool)
            assertTrue(
                vm.uiState.value.message
                    .orEmpty()
                    .contains("opened blank"),
            )

            // Rapid navigation: start slow remote load "大" (5927), switch to draft "永" (6C38) -> stale remote discarded.
            assertTrue(vm.openOrCreateCharacter("大"))
            vm.openDraft("6C38")
            advanceUntilIdle()
            assertEquals("6C38", vm.uiState.value.character.code)
            gate.complete(GitHubRawFetchResult.NotFound)
            advanceUntilIdle()
            assertEquals("6C38", vm.uiState.value.character.code)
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

            // Slow finger hesitation cluster during drawing collapses cleanly instead of leaving nearby nodes.
            val slowStroke =
                listOf(
                    Pt(120, 80),
                    Pt(120, 180),
                    Pt(122, 181),
                    Pt(119, 182),
                    Pt(121, 184),
                    Pt(120, 186),
                    Pt(120, 380),
                )
            vm.commitDrawnStroke(slowStroke)
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(120, 80), Pt(120, 380)),
                vm.uiState.value.activeGlyph.strokes[1]
                    .dots,
            )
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

    @Test
    fun simplifySlider_recoversRawDetailShowsGhostCoalescesUndoAndClearsOnManualEdit() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            // Draw a smooth curved arc with 15 raw samples.
            val rawCurve =
                List(15) { i ->
                    val t = i / 14.0
                    val x = (50 + t * 400).toInt()
                    val y = (250 - kotlin.math.sin(t * Math.PI) * 90).toInt()
                    Pt(x, y)
                }
            vm.commitDrawnStroke(rawCurve)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.hasRawDetailRecovery)
            val initialSimplifiedCount =
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size
            assertTrue(initialSimplifiedCount < rawCurve.size)

            // Scrubbing down to 0px recovers raw detail live and exposes ghost overlay without pushing Undo yet.
            vm.previewSimplifyTolerance(0.0)
            assertEquals(
                rawCurve.size,
                vm.uiState.value.displayStrokes[0]
                    .dots.size,
            )
            assertEquals(rawCurve, vm.uiState.value.ghostOverlayDots)
            assertEquals(
                initialSimplifiedCount,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )

            // Scrubbing to 5px then committing produces a single Undo snapshot and keeps raw recovery active.
            vm.previewSimplifyTolerance(5.0)
            val previewCount =
                vm.uiState.value.displayStrokes[0]
                    .dots.size
            assertTrue(previewCount <= initialSimplifiedCount)
            vm.commitSimplifyPreview()
            advanceUntilIdle()
            assertNull(vm.uiState.value.ghostOverlayDots)
            assertEquals(
                previewCount,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )
            assertTrue(vm.uiState.value.hasRawDetailRecovery)

            // Single Undo restores initialSimplifiedCount and clears ephemeral rawDots.
            vm.undo()
            advanceUntilIdle()
            assertEquals(
                initialSimplifiedCount,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )
            assertFalse(vm.uiState.value.hasRawDetailRecovery)

            // Manual node edit also clears ephemeral rawDots on a newly drawn stroke.
            vm.commitDrawnStroke(rawCurve)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.hasRawDetailRecovery)
            vm.insertNodeOnCurve(1, 1, Pt(120, 200))
            advanceUntilIdle()
            assertFalse(vm.uiState.value.hasRawDetailRecovery)

            // Simplifying a stroke with no rawDots promotes its pre-simplify baseline so dragging left recovers it.
            val preSimplifyCount =
                vm.uiState.value.activeGlyph.strokes[1]
                    .dots.size
            vm.selectStroke(1, null)
            assertFalse(vm.uiState.value.hasRawDetailRecovery)
            vm.previewSimplifyTolerance(Double.NaN)
            assertNull(vm.uiState.value.simplifyPreview)
            vm.previewSimplifyTolerance(8.0)
            vm.commitSimplifyPreview()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.hasRawDetailRecovery)
            // Dragging left to 0px recovers preSimplifyCount non-destructively instead of over-simplifying.
            vm.previewSimplifyTolerance(0.0)
            assertEquals(
                preSimplifyCount,
                vm.uiState.value.displayStrokes[1]
                    .dots.size,
            )
            vm.cancelSimplifyPreview()
            assertNull(vm.uiState.value.simplifyPreview)

            // Zero-change commit does not push a duplicate Undo entry.
            val histBeforeNoOp = vm.uiState.value.history
            vm.previewSimplifyTolerance(8.0)
            vm.commitSimplifyPreview()
            assertEquals(histBeforeNoOp, vm.uiState.value.history)

            // Deselecting, switching strokes, or switching characters clears ephemeral rawDots.
            vm.selectStroke(null)
            assertFalse(vm.uiState.value.hasRawDetailRecovery)

            // Dense > 50-point cursive stroke caps its ephemeral raw baseline to <= MAX_STAGE1_POINTS.
            val denseStroke = List(80) { i -> Pt(30 + i * 5, 250 + ((i % 7) * 6)) }
            vm.commitDrawnStroke(denseStroke)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.simplifyBaselinePointCount <= 50)
            assertTrue(vm.openOrCreateCharacter("6C38"))
            advanceUntilIdle()
            assertFalse(vm.uiState.value.hasRawDetailRecovery)
        }

    @Test
    fun pruneSafestPoint_removesLowestErrorInteriorPointAndStopsAtProtectedCorners() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            // Build a 4-point L-corner with one collinear interior point (200, 100) and one 90-deg corner (300, 100).
            vm.commitDrawnStroke(listOf(Pt(100, 100), Pt(300, 100), Pt(300, 300)))
            advanceUntilIdle()
            vm.insertNodeOnCurve(strokeIndex = 0, insertIndex = 1, point = Pt(200, 100))
            advanceUntilIdle()
            assertEquals(
                4,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )

            // First prune removes the collinear point (200, 100), leaving the protected 90-deg corner.
            vm.pruneSafestPoint()
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(100, 100), Pt(300, 100), Pt(300, 300)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )
            assertFalse(vm.uiState.value.hasRawDetailRecovery)

            // Second prune is a no-op because the only remaining interior point is a protected 90-deg corner.
            val histBefore = vm.uiState.value.history
            vm.pruneSafestPoint()
            assertEquals(histBefore, vm.uiState.value.history)
            assertEquals(
                3,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )

            // Undo restores the pruned point cleanly.
            vm.undo()
            advanceUntilIdle()
            assertEquals(
                4,
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots.size,
            )
        }

    @Test
    fun nudgeSelection_movesNodeOrWholeStrokeWithClampingAndCollapseGuard() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.commitDrawnStroke(listOf(Pt(10, 10), Pt(15, 10)))
            advanceUntilIdle()

            // Nudging whole stroke (selectedNodeIndex == null) translates all points and preserves width at border.
            vm.selectStroke(0, null)
            vm.nudgeSelection(dx = -20, dy = 5)
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(0, 15), Pt(5, 15)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )

            // Nudging further left at x=0 is a clean no-op without pushing an extra Undo snapshot.
            val histAtEdge = vm.uiState.value.history
            vm.nudgeSelection(dx = -5, dy = 0)
            assertEquals(histAtEdge, vm.uiState.value.history)

            // Nudging selected node 0 right by +5 onto node 1 (5, 15) is rejected to avoid 1-point collapse.
            vm.selectStroke(0, 0)
            vm.nudgeSelection(dx = 5, dy = 0)
            assertEquals(
                Pt(0, 15),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots[0],
            )
            assertTrue(
                vm.uiState.value.message
                    ?.contains("collapse") == true,
            )

            // Nudging selected node 0 down by +1 moves only node 0 and supports Undo.
            vm.clearMessage()
            vm.nudgeSelection(dx = 0, dy = 1)
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(0, 16), Pt(5, 15)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )
            assertEquals(0, vm.uiState.value.selectedNodeIndex)

            vm.undo()
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(0, 15), Pt(5, 15)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )
        }

    @Test
    fun selectTransform_multiSelectSnapshotTransformNudgeAndDelete() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.commitDrawnStroke(listOf(Pt(100, 150), Pt(200, 150)))
            vm.commitDrawnStroke(listOf(Pt(100, 250), Pt(200, 250)))
            advanceUntilIdle()

            vm.selectTool(EditorTool.SELECT)
            vm.toggleStrokeSelection(0, additive = false)
            vm.toggleStrokeSelection(1, additive = true)
            assertEquals(setOf(0, 1), vm.uiState.value.selectedStrokeIndices)

            // Snapshot transform coalesces multiple previews into 1 Undo entry.
            vm.beginTransform()
            vm.previewTransform(TransformHandle.BODY, 150.0, 200.0, 170.0, 210.0)
            vm.previewTransform(TransformHandle.BODY, 150.0, 200.0, 190.0, 220.0)
            assertEquals(
                listOf(Pt(140, 170), Pt(240, 170)),
                vm.uiState.value.displayStrokes[0]
                    .dots,
            )
            vm.commitTransform()
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(140, 170), Pt(240, 170)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )
            assertEquals(
                listOf(Pt(140, 270), Pt(240, 270)),
                vm.uiState.value.activeGlyph.strokes[1]
                    .dots,
            )

            // Multi-stroke nudge moves both selected strokes together.
            vm.nudgeSelection(dx = 10, dy = -10)
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(150, 160), Pt(250, 160)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )
            assertEquals(
                listOf(Pt(150, 260), Pt(250, 260)),
                vm.uiState.value.activeGlyph.strokes[1]
                    .dots,
            )

            // Concurrent Undo mid-transform invalidates the session.
            vm.beginTransform()
            vm.previewTransform(TransformHandle.BODY, 200.0, 210.0, 250.0, 210.0)
            vm.undo()
            advanceUntilIdle()
            vm.previewTransform(TransformHandle.BODY, 200.0, 210.0, 280.0, 210.0)
            vm.commitTransform()
            assertEquals(
                listOf(Pt(140, 170), Pt(240, 170)),
                vm.uiState.value.activeGlyph.strokes[0]
                    .dots,
            )

            // Deleting multi-selection removes all selected strokes in one Undo step.
            vm.deleteSelectedNodeOrStroke()
            advanceUntilIdle()
            assertTrue(
                vm.uiState.value.activeGlyph.strokes
                    .isEmpty(),
            )
            assertTrue(
                vm.uiState.value.selectedStrokeIndices
                    .isEmpty(),
            )

            // Undo restores strokes; verify additive deselect, cancelTransform, zero-delta no-op, and simplify invalidation.
            vm.undo()
            advanceUntilIdle()
            vm.toggleStrokeSelection(0, additive = false)
            vm.toggleStrokeSelection(1, additive = true)
            vm.toggleStrokeSelection(0, additive = true)
            assertEquals(setOf(1), vm.uiState.value.selectedStrokeIndices)

            // Zero-delta transform commit does not push a duplicate Undo snapshot.
            val histBefore = vm.uiState.value.history
            vm.beginTransform()
            vm.previewTransform(TransformHandle.BODY, 150.0, 250.0, 150.0, 250.0)
            vm.commitTransform()
            assertEquals(histBefore, vm.uiState.value.history)

            // cancelTransform clears preview cleanly; Simplify scrub invalidates activeTransform.
            vm.beginTransform()
            vm.previewTransform(TransformHandle.BODY, 150.0, 250.0, 200.0, 250.0)
            vm.cancelTransform()
            assertNull(vm.uiState.value.activeTransform)
            assertNull(vm.uiState.value.liveDragStrokes)

            vm.beginTransform()
            vm.previewSimplifyTolerance(3.0)
            assertNull(vm.uiState.value.activeTransform)
        }

    @Test
    fun toggleGlyphTag_enforcesCategoryRulesPersistsAndSupportsUndo() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            // Default glyph starts with ["楷"]. Tapping KAI again is a no-op.
            assertEquals(listOf("楷"), vm.uiState.value.activeGlyph.tags)
            val initialHistory = vm.uiState.value.history
            vm.toggleGlyphTag(GlyphTag.KAI)
            assertEquals(initialHistory, vm.uiState.value.history)

            // Switching script style replaces KAI -> XING and persists tagsCsv in Room.
            vm.toggleGlyphTag(GlyphTag.XING)
            advanceUntilIdle()
            assertEquals(listOf("行"), vm.uiState.value.activeGlyph.tags)
            assertEquals("行", db.draftDao().getByCode("4E8C")?.tagsCsv)

            // Variant & quality tags toggle on/off mutually exclusively within each category.
            vm.toggleGlyphTag(GlyphTag.YI)
            vm.toggleGlyphTag(GlyphTag.YOU)
            advanceUntilIdle()
            assertEquals(listOf("行", "異", "優"), vm.uiState.value.activeGlyph.tags)

            vm.toggleGlyphTag(GlyphTag.RI)
            vm.toggleGlyphTag(GlyphTag.YOU)
            advanceUntilIdle()
            assertEquals(listOf("行", "日"), vm.uiState.value.activeGlyph.tags)

            // Undo reverts the last tag toggle cleanly.
            vm.undo()
            advanceUntilIdle()
            assertEquals(listOf("行", "日", "優"), vm.uiState.value.activeGlyph.tags)
        }

    @Test
    fun glyphVariants_addDuplicateSelectDeleteGuardAndUndo() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            // Deleting the last remaining glyph is blocked with a clear message.
            vm.deleteActiveGlyph()
            assertEquals(1, vm.uiState.value.character.glyphs.size)
            assertTrue(
                vm.uiState.value.message
                    ?.contains("last remaining") == true,
            )
            vm.clearMessage()

            // Draw a stroke on #0, then duplicate -> #1 gets a copy and becomes active.
            vm.commitDrawnStroke(listOf(Pt(50, 100), Pt(400, 100)))
            advanceUntilIdle()
            vm.duplicateActiveGlyph()
            advanceUntilIdle()
            assertEquals(2, vm.uiState.value.character.glyphs.size)
            assertEquals(1, vm.uiState.value.activeGlyphIndex)
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)

            // Add an empty #2 variant -> activeGlyphIndex = 2, 0 strokes.
            vm.addGlyph()
            advanceUntilIdle()
            assertEquals(3, vm.uiState.value.character.glyphs.size)
            assertEquals(2, vm.uiState.value.activeGlyphIndex)
            assertTrue(
                vm.uiState.value.activeGlyph.strokes
                    .isEmpty(),
            )

            // Selecting #0 is pure navigation (does not push Undo or clear Redo).
            val undoCountBefore = vm.uiState.value.history.undoCount
            vm.selectGlyph(0)
            assertEquals(0, vm.uiState.value.activeGlyphIndex)
            assertEquals(undoCountBefore, vm.uiState.value.history.undoCount)

            // Deleting #0 leaves 2 glyphs and shifts activeGlyphIndex to 0; Undo restores all 3 glyphs.
            vm.deleteActiveGlyph()
            advanceUntilIdle()
            assertEquals(2, vm.uiState.value.character.glyphs.size)
            assertEquals(0, vm.uiState.value.activeGlyphIndex)

            vm.undo()
            advanceUntilIdle()
            assertEquals(3, vm.uiState.value.character.glyphs.size)
            assertEquals(0, vm.uiState.value.activeGlyphIndex)
        }

    @Test
    fun loadFromGitHub_loadsPublishedCharWithoutCreatingStrayDraftUntilEdited() =
        runTest(testDispatcher) {
            val fixture6c38 =
                requireNotNull(javaClass.classLoader?.getResourceAsStream("fixtures/6C38.json"))
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
            val fakeClient =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult =
                        when (code) {
                            "6C38" -> GitHubRawFetchResult.Found(fixture6c38)
                            "4E00" -> GitHubRawFetchResult.NotFound
                            "4E02" -> GitHubRawFetchResult.Found("{broken")
                            "4E03" -> GitHubRawFetchResult.Found(fixture6c38) // code mismatch
                            else -> GitHubRawFetchResult.Error("HTTP 500")
                        }
                }
            val vm = createViewModel(fakeClient)
            advanceUntilIdle()

            assertFalse(vm.loadFromGitHub("INVALID"))
            assertTrue(vm.loadFromGitHub("永"))
            advanceUntilIdle()

            assertEquals("6C38", vm.uiState.value.character.code)
            assertEquals(CharStatus.PUBLISHED, vm.uiState.value.charStatus)
            assertFalse(vm.uiState.value.isPersistedDraft)
            assertFalse(vm.uiState.value.isLoadingRemote)

            // Flushing or switching away without editing does NOT create a stray local draft.
            vm.flushNow()
            advanceUntilIdle()
            assertNull(repo.loadDraft("6C38"))

            // Editing a loaded GitHub character saves it as a local DRAFT with an extra stroke.
            val upstreamStrokeCount = vm.uiState.value.activeGlyph.strokes.size
            vm.commitDrawnStroke(listOf(Pt(40, 40), Pt(200, 40)))
            advanceUntilIdle()
            assertNotNull(repo.loadDraft("6C38"))
            assertEquals(CharStatus.DRAFT, vm.uiState.value.charStatus)
            assertEquals(upstreamStrokeCount + 1, vm.uiState.value.activeGlyph.strokes.size)

            // Loading upstream over an existing local draft shows PUBLISHED without overwriting local draft,
            // and openDraft("6C38") lets the user return to their edited local draft cleanly.
            assertTrue(vm.loadFromGitHub("6C38"))
            advanceUntilIdle()
            assertEquals(CharStatus.PUBLISHED, vm.uiState.value.charStatus)
            assertFalse(vm.uiState.value.isPersistedDraft)
            assertEquals(upstreamStrokeCount, vm.uiState.value.activeGlyph.strokes.size)

            vm.openDraft("6C38")
            advanceUntilIdle()
            assertEquals(CharStatus.DRAFT, vm.uiState.value.charStatus)
            assertTrue(vm.uiState.value.isPersistedDraft)
            assertEquals(upstreamStrokeCount + 1, vm.uiState.value.activeGlyph.strokes.size)

            // NotFound, invalid JSON, code mismatch, and HTTP Error surface clear messages without crashing.
            vm.clearMessage()
            assertTrue(vm.loadFromGitHub("4E00"))
            advanceUntilIdle()
            assertTrue(
                vm.uiState.value.message
                    ?.contains("not found") == true,
            )

            vm.clearMessage()
            assertTrue(vm.loadFromGitHub("4E02"))
            advanceUntilIdle()
            assertTrue(
                vm.uiState.value.message
                    ?.contains("Invalid GitHub JSON") == true,
            )

            vm.clearMessage()
            assertTrue(vm.loadFromGitHub("4E03"))
            advanceUntilIdle()
            assertTrue(
                vm.uiState.value.message
                    ?.contains("mismatch") == true,
            )

            vm.clearMessage()
            assertTrue(vm.loadFromGitHub("4E01"))
            advanceUntilIdle()
            assertTrue(
                vm.uiState.value.message
                    ?.contains("HTTP 500") == true,
            )

            // Switching characters cancels an in-flight remote load so a late response cannot overwrite it.
            val slowGate = kotlinx.coroutines.CompletableDeferred<GitHubRawFetchResult>()
            viewModelStore.clear()
            val vm2 =
                createViewModel(
                    object : GitHubRawClient {
                        override suspend fun fetchCharacterJson(
                            code: String,
                            ref: String,
                        ): GitHubRawFetchResult = slowGate.await()
                    },
                )
            advanceUntilIdle()
            assertTrue(vm2.loadFromGitHub("6C38"))
            assertTrue(vm2.openOrCreateCharacter("4E00"))
            slowGate.complete(GitHubRawFetchResult.Found(fixture6c38))
            advanceUntilIdle()
            assertEquals("4E00", vm2.uiState.value.character.code)
            assertFalse(vm2.uiState.value.isLoadingRemote)
        }
}
