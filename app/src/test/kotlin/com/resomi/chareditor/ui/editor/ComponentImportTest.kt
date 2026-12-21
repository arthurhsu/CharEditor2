package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlinx.coroutines.CompletableDeferred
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
class ComponentImportTest {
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

    private fun createViewModel(rawClient: GitHubRawClient): EditorViewModel {
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    EditorViewModel(
                        draftRepository = repo,
                        gitHubRawClient = rawClient,
                        ioDispatcher = testDispatcher,
                    ) as T
            }
        return ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
    }

    @Test
    fun `loads component from GitHub inserts selected strokes into non-empty glyph pre-selected in SELECT mode`() =
        runTest(testDispatcher) {
            // Prepare a remote GitHub source character "木" (6728) with 4 strokes.
            val woodStrokes =
                listOf(
                    Stroke(listOf(Pt(80, 160), Pt(420, 160))),
                    Stroke(listOf(Pt(250, 60), Pt(250, 460))),
                    Stroke(listOf(Pt(250, 180), Pt(100, 380))),
                    Stroke(listOf(Pt(250, 180), Pt(400, 380))),
                )
            val woodChar =
                Character(
                    text = "木",
                    code = "6728",
                    glyphs = listOf(Glyph(tags = listOf("楷"), strokes = woodStrokes)),
                )
            val rawClient =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult =
                        if (code == "6728") {
                            GitHubRawFetchResult.Found(CharacterJsonCodec.encode(woodChar))
                        } else {
                            GitHubRawFetchResult.NotFound
                        }
                }
            val vm = createViewModel(rawClient)
            advanceUntilIdle()

            // Start with 1 existing stroke on active character "二" (non-empty glyph).
            vm.commitDrawnStroke(listOf(Pt(40, 80), Pt(200, 80)))
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)
            assertEquals(EditorTool.DRAW, vm.uiState.value.activeTool)

            // Open Component Import dialog and load "木" from GitHub without altering the active character.
            vm.openComponentImportDialog()
            assertTrue(vm.uiState.value.componentImport.isOpen)
            vm.loadComponentSourceCharacter("木", preferLocalDraft = true)
            advanceUntilIdle()

            val loadedState = vm.uiState.value.componentImport
            assertFalse(loadedState.isLoading)
            assertEquals("6728", loadedState.sourceCharacter?.code)
            assertEquals("GitHub", loadedState.sourceOrigin)
            assertEquals("4E8C", vm.uiState.value.character.code)

            // Insert subset of 2 strokes (strokes #0 and #1 of 木) into the non-empty active glyph.
            vm.insertComponentStrokes(listOf(woodStrokes[0], woodStrokes[1]))
            advanceUntilIdle()

            val afterInsert = vm.uiState.value
            assertFalse(afterInsert.componentImport.isOpen)
            assertEquals(EditorTool.SELECT, afterInsert.activeTool)
            assertEquals(3, afterInsert.activeGlyph.strokes.size)
            assertEquals(setOf(1, 2), afterInsert.selectedStrokeIndices)

            // Single Undo removes both inserted component strokes cleanly.
            vm.undo()
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.activeGlyph.strokes.size)
        }

    @Test
    fun `prefers local draft when available and reports invalid input cleanly`() =
        runTest(testDispatcher) {
            val localDraft =
                Character(
                    text = "氵",
                    code = Character.codeFor("氵"),
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(60, 80), Pt(90, 120)))))),
                )
            repo.saveDraft(localDraft)

            val failingRaw =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult = GitHubRawFetchResult.NotFound
                }
            val vm = createViewModel(failingRaw)
            advanceUntilIdle()
            assertTrue(vm.openOrCreateCharacter("二"))
            advanceUntilIdle()

            vm.openComponentImportDialog()
            vm.loadComponentSourceCharacter("invalid", preferLocalDraft = true)
            assertNotNull(vm.uiState.value.componentImport.errorMessage)

            vm.loadComponentSourceCharacter("氵", preferLocalDraft = true)
            advanceUntilIdle()
            assertEquals("Local Draft", vm.uiState.value.componentImport.sourceOrigin)
            assertEquals(
                localDraft.code,
                vm.uiState.value.componentImport.sourceCharacter
                    ?.code,
            )
            assertNull(vm.uiState.value.componentImport.errorMessage)

            vm.dismissComponentImportDialog()
            assertFalse(vm.uiState.value.componentImport.isOpen)
        }

    @Test
    fun `loads live unsaved active character cancels stale fetch on invalid input and preserves hidden strokes`() =
        runTest(testDispatcher) {
            val gate = CompletableDeferred<GitHubRawFetchResult>()
            val slowRaw =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult = gate.await()
                }
            val vm = createViewModel(slowRaw)
            advanceUntilIdle()

            // Draw a live stroke on "二" (4E8C) and hide it before opening the dialog.
            vm.commitDrawnStroke(listOf(Pt(40, 80), Pt(200, 80)))
            vm.toggleStrokeVisibility(0)
            assertEquals(setOf(0), vm.uiState.value.hiddenStrokeIndices)

            // Loading the currently open character returns its live unsaved snapshot immediately.
            vm.openComponentImportDialog()
            vm.loadComponentSourceCharacter("二", preferLocalDraft = true)
            val liveState = vm.uiState.value.componentImport
            assertEquals("Current Editor", liveState.sourceOrigin)
            assertEquals(
                1,
                liveState.sourceCharacter
                    ?.glyphs
                    ?.first()
                    ?.strokes
                    ?.size,
            )
            assertEquals(1L, liveState.sourceLoadId)

            // Start a slow remote fetch, then submit invalid input -> must cancel stale fetch.
            vm.loadComponentSourceCharacter("木", preferLocalDraft = false)
            assertTrue(vm.uiState.value.componentImport.isLoading)
            vm.loadComponentSourceCharacter("not-valid", preferLocalDraft = true)
            assertFalse(vm.uiState.value.componentImport.isLoading)
            assertNotNull(vm.uiState.value.componentImport.errorMessage)

            // Completing the stale deferred must not overwrite the invalid-input error state.
            val woodChar =
                Character(
                    text = "木",
                    code = "6728",
                    glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(100, 100), Pt(300, 100)))))),
                )
            gate.complete(GitHubRawFetchResult.Found(CharacterJsonCodec.encode(woodChar)))
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.componentImport.errorMessage)
            assertEquals(
                "4E8C",
                vm.uiState.value.componentImport.sourceCharacter
                    ?.code,
            )

            // Inserting strokes preserves existing hidden stroke 0 and pre-selects inserted stroke 1.
            vm.insertComponentStrokes(listOf(Stroke(listOf(Pt(120, 240), Pt(320, 240)))))
            advanceUntilIdle()
            assertEquals(setOf(0), vm.uiState.value.hiddenStrokeIndices)
            assertEquals(setOf(1), vm.uiState.value.selectedStrokeIndices)
            assertEquals(EditorTool.SELECT, vm.uiState.value.activeTool)
        }
}
