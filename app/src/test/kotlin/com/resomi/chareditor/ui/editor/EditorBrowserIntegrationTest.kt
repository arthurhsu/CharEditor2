package com.resomi.chareditor.ui.editor

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.github.GitHubTreeCharEntry
import com.resomi.chareditor.data.github.GitHubTreesClient
import com.resomi.chareditor.data.github.GitHubTreesFetchResult
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.repository.GitHubIndexRepository
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.data.repository.WordPriorityRepository
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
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
class EditorBrowserIntegrationTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var db: CharEditorDatabase
    private lateinit var draftRepo: LocalDraftRepository
    private lateinit var wordRepo: WordPriorityRepository
    private lateinit var indexRepo: GitHubIndexRepository
    private lateinit var vm: EditorViewModel
    private var requestedRawRef: String? = null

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
        wordRepo = WordPriorityRepository(db)
        val fakeTrees =
            object : GitHubTreesClient {
                override suspend fun fetchIndex(
                    ifNoneMatchEtag: String?,
                    authToken: String?,
                ): GitHubTreesFetchResult =
                    GitHubTreesFetchResult.Updated(
                        commitSha = "1111111111111111111111111111111111111111",
                        etag = "\"etag-1\"",
                        entries =
                            listOf(
                                GitHubTreeCharEntry(code = "6C38", text = "永", blobSha = "aaaaaaa6c38"),
                            ),
                    )
            }
        val char6c38Json =
            CharacterJsonCodec.encode(
                Character(
                    code = "6C38",
                    text = "永",
                    glyphs =
                        listOf(
                            Glyph(
                                tags = listOf(GlyphTag.KAI.label),
                                strokes = listOf(Stroke(listOf(Pt(100, 100), Pt(200, 300)))),
                            ),
                        ),
                ),
            )
        val fakeRaw =
            object : GitHubRawClient {
                override suspend fun fetchCharacterJson(
                    code: String,
                    ref: String,
                ): GitHubRawFetchResult {
                    requestedRawRef = ref
                    return if (code == "6C38") {
                        GitHubRawFetchResult.Found(char6c38Json)
                    } else {
                        GitHubRawFetchResult.NotFound
                    }
                }
            }
        indexRepo =
            GitHubIndexRepository(
                database = db,
                treesClient = fakeTrees,
                rawClient = fakeRaw,
                clock = { 1000L },
                ioDispatcher = testDispatcher,
            )
        vm =
            EditorViewModel(
                draftRepository = draftRepo,
                gitHubRawClient = fakeRaw,
                gitHubIndexRepository = indexRepo,
                wordPriorityRepository = wordRepo,
                ioDispatcher = testDispatcher,
            )
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun syncIndexAndImportWordListAndLoadFromGitHub_updatesBrowserStateAndIndexesTags() =
        runTest(testDispatcher) {
            advanceUntilIdle()

            vm.importWordList("# freq\n的 永 一")
            advanceUntilIdle()
            assertEquals(
                listOf("7684", "6C38", "4E00"),
                vm.uiState.value.browser.priorities
                    .map { it.code },
            )

            vm.syncGitHubIndex()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.browser.isSyncingIndex)
            assertEquals(1, vm.uiState.value.browser.totalGitHubCount)
            assertEquals(0, vm.uiState.value.browser.indexedGitHubCount)

            assertTrue(vm.loadFromGitHub("6C38"))
            advanceUntilIdle()
            assertEquals("1111111111111111111111111111111111111111", requestedRawRef)
            assertEquals("6C38", vm.uiState.value.character.code)
            assertEquals(CharStatus.PUBLISHED, vm.uiState.value.charStatus)
            assertEquals(1, vm.uiState.value.browser.indexedGitHubCount)
            assertEquals(
                "楷",
                vm.uiState.value.browser.cachedChars
                    .single()
                    .tagsCsv,
            )
        }
}
