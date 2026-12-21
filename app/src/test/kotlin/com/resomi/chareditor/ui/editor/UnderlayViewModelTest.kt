package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.FileUnderlayStore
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.Executor

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnderlayViewModelTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val viewModelStore = ViewModelStore()
    private lateinit var db: CharEditorDatabase
    private lateinit var repo: LocalDraftRepository
    private lateinit var underlayStore: FileUnderlayStore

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
        underlayStore = FileUnderlayStore(tempFolder.newFolder("underlays"), validateImageBounds = { true })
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
                    EditorViewModel(
                        draftRepository = repo,
                        gitHubRawClient =
                            object : GitHubRawClient {
                                override suspend fun fetchCharacterJson(
                                    code: String,
                                    ref: String,
                                ): GitHubRawFetchResult = GitHubRawFetchResult.NotFound
                            },
                        underlayStore = underlayStore,
                        ioDispatcher = testDispatcher,
                    ) as T
            }
        return ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
    }

    @Test
    fun `photo underlay is scoped per character never leaks into JSON and reloads on switch`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()
            assertEquals("4E8C", vm.uiState.value.character.code)

            vm.commitDrawnStroke(listOf(Pt(60, 120), Pt(240, 120)))
            advanceUntilIdle()
            val jsonBeforeUnderlay = vm.exportSnapshot().second

            vm.importUnderlayPhoto { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }
            advanceUntilIdle()

            val stateAfterImport = vm.uiState.value
            assertEquals(UnderlayMode.PHOTO, stateAfterImport.underlay.mode)
            assertNotNull(stateAfterImport.underlay.photoPath)
            assertTrue(stateAfterImport.underlay.photoPath!!.endsWith("4E8C.img"))

            // Underlay never serializes into character JSON.
            val jsonWithUnderlay = vm.exportSnapshot().second
            assertEquals(jsonBeforeUnderlay, jsonWithUnderlay)
            assertFalse(jsonWithUnderlay.contains("underlay"))

            // Customize framing on 4E8C before switching away.
            vm.updateUnderlay { it.copy(scale = 1.5f, offsetX = 48f, offsetY = -32f) }

            // Switching to a photo-less character clears photoPath, exits PHOTO mode, and resets framing.
            assertTrue(vm.openOrCreateCharacter("永"))
            advanceUntilIdle()
            assertEquals("6C38", vm.uiState.value.character.code)
            assertNull(vm.uiState.value.underlay.photoPath)
            assertEquals(UnderlayMode.NONE, vm.uiState.value.underlay.mode)
            assertEquals(UnderlayConfig.DEFAULT_SCALE, vm.uiState.value.underlay.scale, 1e-5f)
            assertEquals(0f, vm.uiState.value.underlay.offsetX, 1e-5f)
            assertEquals(0f, vm.uiState.value.underlay.offsetY, 1e-5f)

            // Cannot force PHOTO mode when photoPath is null.
            vm.updateUnderlay { it.copy(mode = UnderlayMode.PHOTO) }
            assertEquals(UnderlayMode.NONE, vm.uiState.value.underlay.mode)

            // Switching back to 4E8C reloads its persisted photo from filesDir/underlays/.
            assertTrue(vm.openOrCreateCharacter("二"))
            advanceUntilIdle()
            assertEquals("4E8C", vm.uiState.value.character.code)
            assertTrue(
                vm.uiState.value.underlay.photoPath!!
                    .endsWith("4E8C.img"),
            )
            vm.updateUnderlay { it.copy(mode = UnderlayMode.PHOTO) }
            assertEquals(UnderlayMode.PHOTO, vm.uiState.value.underlay.mode)

            // Clearing photo removes file and exits PHOTO mode.
            vm.clearUnderlayPhoto()
            advanceUntilIdle()
            assertNull(vm.uiState.value.underlay.photoPath)
            assertEquals(UnderlayMode.NONE, vm.uiState.value.underlay.mode)
            assertNull(underlayStore.photoFileFor("4E8C"))
        }

    @Test
    fun `updateUnderlay clamps out of range and non finite values while preserving photo metadata`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            vm.importUnderlayPhoto { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            advanceUntilIdle()
            val savedPath = vm.uiState.value.underlay.photoPath
            val savedVersion = vm.uiState.value.underlay.photoVersion

            vm.updateUnderlay {
                it.copy(
                    mode = UnderlayMode.SYSTEM_FONT,
                    opacity = Float.NaN,
                    scale = 99f,
                    offsetX = -999f,
                    offsetY = 999f,
                    photoPath = "/evil/path",
                    photoVersion = 0L,
                )
            }

            val updated = vm.uiState.value.underlay
            assertEquals(UnderlayMode.SYSTEM_FONT, updated.mode)
            assertEquals(UnderlayConfig.DEFAULT_OPACITY, updated.opacity, 1e-5f)
            assertEquals(UnderlayConfig.MAX_SCALE, updated.scale, 1e-5f)
            assertEquals(-UnderlayConfig.MAX_OFFSET, updated.offsetX, 1e-5f)
            assertEquals(UnderlayConfig.MAX_OFFSET, updated.offsetY, 1e-5f)
            assertEquals(savedPath, updated.photoPath)
            assertEquals(savedVersion, updated.photoVersion)
        }
}
