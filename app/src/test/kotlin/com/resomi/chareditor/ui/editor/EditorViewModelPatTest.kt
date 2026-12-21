package com.resomi.chareditor.ui.editor

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.github.GitHubPatDiagnosticsClient
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.github.GitHubTreesClient
import com.resomi.chareditor.data.github.GitHubTreesFetchResult
import com.resomi.chareditor.data.github.PatDiagnosticReport
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.GitHubPatStore
import com.resomi.chareditor.data.local.PatReadResult
import com.resomi.chareditor.data.repository.GitHubIndexRepository
import com.resomi.chareditor.data.repository.LocalDraftRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class EditorViewModelPatTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var db: CharEditorDatabase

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
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun saveTestDismissCancelAndClearPat_behavesCleanly() =
        runTest(testDispatcher) {
            val hasPat = MutableStateFlow(false)
            var stored: String? = null
            val fakePatStore =
                object : GitHubPatStore {
                    override val hasPatFlow = hasPat

                    override suspend fun readPat(): PatReadResult = stored?.let { PatReadResult.Present(it) } ?: PatReadResult.Missing

                    override suspend fun savePat(token: String) {
                        stored = token.trim()
                        hasPat.value = true
                    }

                    override suspend fun clearPat() {
                        stored = null
                        hasPat.value = false
                    }
                }
            var pendingReport = CompletableDeferred<PatDiagnosticReport>()
            val fakeDiag =
                object : GitHubPatDiagnosticsClient {
                    override suspend fun testPat(token: String): PatDiagnosticReport = pendingReport.await()
                }
            val vm =
                EditorViewModel(
                    draftRepository = LocalDraftRepository(db),
                    patStore = fakePatStore,
                    patDiagnosticsClient = fakeDiag,
                    ioDispatcher = testDispatcher,
                )
            advanceUntilIdle()

            vm.saveGitHubPat("github_pat_secret")
            advanceUntilIdle()
            assertTrue(vm.uiState.value.settings.hasGitHubPat)
            assertEquals("GitHub PAT saved (encrypted)", vm.uiState.value.settings.statusMessage)

            // Start in-flight test, then dismiss dialog before completion -> must cancel & leave diagnostic null.
            vm.testGitHubPat()
            runCurrent()
            assertTrue(vm.uiState.value.settings.isTestingPat)
            vm.clearPatDiagnostic()
            pendingReport.complete(PatDiagnosticReport(isValid = true, userLogin = "stale", summary = "stale"))
            advanceUntilIdle()
            assertFalse(vm.uiState.value.settings.isTestingPat)
            assertNull(vm.uiState.value.settings.patDiagnostic)

            // Fresh test completes cleanly.
            pendingReport = CompletableDeferred()
            vm.testGitHubPat()
            runCurrent()
            pendingReport.complete(PatDiagnosticReport(isValid = true, userLogin = "arthurhsu", summary = "OK"))
            advanceUntilIdle()
            assertEquals(
                "arthurhsu",
                vm.uiState.value.settings.patDiagnostic
                    ?.userLogin,
            )

            vm.clearGitHubPat()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.settings.hasGitHubPat)
            assertNull(vm.uiState.value.settings.patDiagnostic)
        }

    @Test
    fun syncGitHubIndex_preservesClearedInvalidNoticeInCombinedMessage() =
        runTest(testDispatcher) {
            val fakePatStore =
                object : GitHubPatStore {
                    override val hasPatFlow = MutableStateFlow(false)

                    override suspend fun readPat(): PatReadResult = PatReadResult.ClearedInvalid("Keystore key invalidated")

                    override suspend fun savePat(token: String) = Unit

                    override suspend fun clearPat() = Unit
                }
            val fakeTrees =
                object : GitHubTreesClient {
                    override suspend fun fetchIndex(
                        ifNoneMatchEtag: String?,
                        authToken: String?,
                    ): GitHubTreesFetchResult = GitHubTreesFetchResult.NotModified
                }
            val fakeRaw =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult = GitHubRawFetchResult.NotFound
                }
            val indexRepo = GitHubIndexRepository(db, fakeTrees, fakeRaw, ioDispatcher = testDispatcher)
            val vm =
                EditorViewModel(
                    draftRepository = LocalDraftRepository(db),
                    gitHubIndexRepository = indexRepo,
                    patStore = fakePatStore,
                    ioDispatcher = testDispatcher,
                )
            advanceUntilIdle()

            vm.syncGitHubIndex()
            advanceUntilIdle()
            val msg =
                vm.uiState.value.message
                    .orEmpty()
            assertTrue(msg.contains("Keystore key invalidated"))
            assertTrue(msg.contains("up to date"))
        }
}
