package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.github.AnimCjkClient
import com.resomi.chareditor.data.github.GitHubAssetFetchResult
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.github.StrokeGuideFetchResult
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.FileStrokeGuideStore
import com.resomi.chareditor.data.local.FileUnderlayStore
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.domain.math.BinaryInkMask
import com.resomi.chareditor.domain.model.Pt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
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

    private fun createViewModel(
        remoteAssets: Map<String, GitHubAssetFetchResult> = emptyMap(),
        onAssetRequested: (String) -> Unit = {},
    ): EditorViewModel {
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

                                override suspend fun fetchAssetPng(
                                    code: String,
                                    ref: String,
                                ): GitHubAssetFetchResult {
                                    onAssetRequested(code)
                                    return remoteAssets[code] ?: GitHubAssetFetchResult.NotFound
                                }
                            },
                        underlayStore = underlayStore,
                        ioDispatcher = testDispatcher,
                    ) as T
            }
        return ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
    }

    @Test
    fun `opening character auto loads scanned PNG caches locally and respects clear plus reload`() =
        runTest(testDispatcher) {
            val requestedCodes = mutableListOf<String>()
            val scanBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            val vm =
                createViewModel(
                    remoteAssets = mapOf("4E39" to GitHubAssetFetchResult.Found(scanBytes)),
                    onAssetRequested = { requestedCodes.add(it) },
                )
            advanceUntilIdle()

            // Actions are ignored before any character is selected.
            vm.reloadUnderlayScan()
            advanceUntilIdle()
            assertTrue(requestedCodes.isEmpty())

            // Opening 4E39 auto-fetches assets/4/4E39.png and activates underlay immediately.
            assertTrue(vm.openOrCreateCharacter("4E39"))
            advanceUntilIdle()
            val afterOpen = vm.uiState.value
            assertTrue(afterOpen.underlay.enabled)
            assertTrue(afterOpen.underlay.isEffectivelyActive)
            assertFalse(afterOpen.underlay.isLoadingScan)
            assertNotNull(afterOpen.underlay.photoPath)
            assertTrue(afterOpen.underlay.photoPath!!.endsWith("4E39.img"))
            assertEquals(listOf("4E39"), requestedCodes)

            // Underlay never leaks into exported JSON.
            vm.commitDrawnStroke(listOf(Pt(60, 120), Pt(240, 120)))
            advanceUntilIdle()
            val exportedJson = vm.exportSnapshot().second
            assertFalse(exportedJson.contains("underlay"))
            assertFalse(exportedJson.contains("4E39.img"))

            // Customize framing then switch to a character without a scan (6C38).
            vm.updateUnderlay { it.copy(scale = 1.5f, offsetX = 48f, offsetY = -32f) }
            assertTrue(vm.openOrCreateCharacter("永"))
            advanceUntilIdle()
            assertEquals("6C38", vm.uiState.value.character.code)
            assertNull(vm.uiState.value.underlay.photoPath)
            assertFalse(vm.uiState.value.underlay.isEffectivelyActive)
            assertTrue(vm.uiState.value.underlay.enabled)
            assertEquals(UnderlayConfig.DEFAULT_SCALE, vm.uiState.value.underlay.scale, 1e-5f)
            assertEquals(0f, vm.uiState.value.underlay.offsetX, 1e-5f)
            assertEquals(0f, vm.uiState.value.underlay.offsetY, 1e-5f)
            assertEquals(listOf("4E39", "6C38"), requestedCodes)

            // Switching back to 4E39 uses the local cache without re-fetching from GitHub.
            assertTrue(vm.openOrCreateCharacter("4E39"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.underlay.isEffectivelyActive)
            assertEquals(listOf("4E39", "6C38"), requestedCodes)

            // Clearing photo deletes cache and suppresses automatic re-download on reopen.
            vm.clearUnderlayPhoto()
            advanceUntilIdle()
            assertNull(vm.uiState.value.underlay.photoPath)
            assertNull(underlayStore.photoFileFor("4E39"))

            assertTrue(vm.openOrCreateCharacter("永"))
            advanceUntilIdle()
            assertTrue(vm.openOrCreateCharacter("4E39"))
            advanceUntilIdle()
            assertNull(vm.uiState.value.underlay.photoPath)
            assertEquals(listOf("4E39", "6C38"), requestedCodes)

            // Explicit Reload Scan re-fetches and restores the underlay.
            vm.reloadUnderlayScan()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.underlay.isEffectivelyActive)
            assertNotNull(underlayStore.photoFileFor("4E39"))
            assertEquals(listOf("4E39", "6C38", "4E39"), requestedCodes)
        }

    @Test
    fun `updateUnderlay clamps out of range and non finite values while preserving photo metadata`() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            advanceUntilIdle()

            assertTrue(vm.openOrCreateCharacter("二"))
            advanceUntilIdle()

            vm.importUnderlayPhoto { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            advanceUntilIdle()
            val savedPath = vm.uiState.value.underlay.photoPath
            val savedVersion = vm.uiState.value.underlay.photoVersion
            assertNotNull(savedPath)

            vm.updateUnderlay {
                it.copy(
                    enabled = false,
                    opacity = Float.NaN,
                    scale = 99f,
                    offsetX = -999f,
                    offsetY = 999f,
                    photoPath = "/evil/path",
                    photoVersion = 0L,
                    isLoadingScan = true,
                )
            }

            val updated = vm.uiState.value.underlay
            assertFalse(updated.enabled)
            assertFalse(updated.isEffectivelyActive)
            assertFalse(updated.isLoadingScan)
            assertEquals(UnderlayConfig.DEFAULT_OPACITY, updated.opacity, 1e-5f)
            assertEquals(UnderlayConfig.MAX_SCALE, updated.scale, 1e-5f)
            assertEquals(-UnderlayConfig.MAX_OFFSET, updated.offsetX, 1e-5f)
            assertEquals(UnderlayConfig.MAX_OFFSET, updated.offsetY, 1e-5f)
            assertEquals(savedPath, updated.photoPath)
            assertEquals(savedVersion, updated.photoVersion)
        }

    @Test
    fun `disabled underlay skips remote auto fetch until re enabled`() =
        runTest(testDispatcher) {
            val requestedCodes = mutableListOf<String>()
            val scanBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            val vm =
                createViewModel(
                    remoteAssets = mapOf("4E39" to GitHubAssetFetchResult.Found(scanBytes)),
                    onAssetRequested = { requestedCodes.add(it) },
                )
            advanceUntilIdle()

            vm.updateUnderlay { it.copy(enabled = false) }
            assertTrue(vm.openOrCreateCharacter("4E39"))
            advanceUntilIdle()

            assertTrue(requestedCodes.isEmpty())
            assertNull(vm.uiState.value.underlay.photoPath)
            assertFalse(vm.uiState.value.underlay.isLoadingScan)

            // Re-enabling triggers on-demand fetch of the scanned PNG.
            vm.updateUnderlay { it.copy(enabled = true) }
            advanceUntilIdle()

            assertEquals(listOf("4E39"), requestedCodes)
            assertTrue(vm.uiState.value.underlay.isEffectivelyActive)
            assertNotNull(vm.uiState.value.underlay.photoPath)
        }

    @Test
    fun `failed photo import while scan fetch is in flight resets isLoadingScan`() =
        runTest(testDispatcher) {
            val gate = CompletableDeferred<GitHubAssetFetchResult>()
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

                                    override suspend fun fetchAssetPng(
                                        code: String,
                                        ref: String,
                                    ): GitHubAssetFetchResult = gate.await()
                                },
                            underlayStore = underlayStore,
                            ioDispatcher = testDispatcher,
                        ) as T
                }
            val vm = ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
            advanceUntilIdle()

            assertTrue(vm.openOrCreateCharacter("4E39"))
            runCurrent()
            assertTrue(vm.uiState.value.underlay.isLoadingScan)

            // Import fails (null stream) while remote scan was in flight -> isLoadingScan MUST clear.
            vm.importUnderlayPhoto { null }
            advanceUntilIdle()

            assertFalse(vm.uiState.value.underlay.isLoadingScan)
            assertTrue(
                vm.uiState.value.message
                    ?.contains("Reference photo failed") == true,
            )
            gate.complete(GitHubAssetFetchResult.NotFound)
        }

    @Test
    fun `auto fetch network failure surfaces snackbar error and retry restores underlay`() =
        runTest(testDispatcher) {
            val scanBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            var offline = true
            val requestedCodes = mutableListOf<String>()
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

                                    override suspend fun fetchAssetPng(
                                        code: String,
                                        ref: String,
                                    ): GitHubAssetFetchResult {
                                        requestedCodes.add(code)
                                        return when {
                                            code == "6C38" -> GitHubAssetFetchResult.NotFound
                                            offline -> GitHubAssetFetchResult.Error("No network connection")
                                            else -> GitHubAssetFetchResult.Found(scanBytes)
                                        }
                                    }
                                },
                            underlayStore = underlayStore,
                            ioDispatcher = testDispatcher,
                        ) as T
                }
            val vm = ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
            advanceUntilIdle()

            // Offline auto-fetch on 4E39 surfaces a clear error message instead of failing silently.
            assertTrue(vm.openOrCreateCharacter("4E39"))
            advanceUntilIdle()
            val errMsg = vm.uiState.value.message
            assertNotNull(errMsg)
            assertTrue("Expected underlay error message, got $errMsg", errMsg!!.contains("Cannot load underlay"))
            assertTrue(errMsg.contains("No network connection"))
            assertEquals(errMsg, vm.uiState.value.underlay.loadErrorMessage)
            assertNull(vm.uiState.value.underlay.photoPath)

            // Switching to another char clears the stale underlay error message; 404 NotFound stays silent.
            assertTrue(vm.openOrCreateCharacter("永"))
            advanceUntilIdle()
            assertNull(vm.uiState.value.underlay.loadErrorMessage)
            assertNull(vm.uiState.value.message)

            // Reopening 4E39 while still offline retries (not permanently marked missing) and notifies again.
            assertTrue(vm.openOrCreateCharacter("4E39"))
            advanceUntilIdle()
            val firstRetryErr = vm.uiState.value.underlay.loadErrorMessage
            val firstRetryVersion = vm.uiState.value.underlay.loadErrorVersion
            assertNotNull(firstRetryErr)
            assertEquals(firstRetryErr, vm.uiState.value.message)

            // Retrying while still offline bumps loadErrorVersion even for the identical error string.
            vm.reloadUnderlayScan()
            advanceUntilIdle()
            assertEquals(firstRetryErr, vm.uiState.value.underlay.loadErrorMessage)
            assertEquals(firstRetryErr, vm.uiState.value.message)
            assertTrue(vm.uiState.value.underlay.loadErrorVersion > firstRetryVersion)

            // Restoring network and retrying loads the underlay and clears loadErrorMessage.
            offline = false
            vm.clearMessage()
            vm.reloadUnderlayScan()
            advanceUntilIdle()
            assertNull(vm.uiState.value.underlay.loadErrorMessage)
            assertTrue(vm.uiState.value.underlay.isEffectivelyActive)
            assertNotNull(vm.uiState.value.underlay.photoPath)

            // Offline force-reload with an existing underlay keeps photoPath and does not bump photoVersion.
            val loadedPhotoPath = vm.uiState.value.underlay.photoPath
            val loadedPhotoVersion = vm.uiState.value.underlay.photoVersion
            offline = true
            vm.reloadUnderlayScan()
            advanceUntilIdle()
            assertEquals(loadedPhotoPath, vm.uiState.value.underlay.photoPath)
            assertEquals(loadedPhotoVersion, vm.uiState.value.underlay.photoVersion)
            assertNotNull(vm.uiState.value.underlay.loadErrorMessage)
            assertEquals(listOf("4E39", "6C38", "4E39", "4E39", "4E39", "4E39"), requestedCodes)
        }

    @Test
    fun `auto fetch invalid PNG decode error surfaces retryable underlay error`() =
        runTest(testDispatcher) {
            val strictStore = FileUnderlayStore(tempFolder.newFolder("strict-underlays"), validateImageBounds = { false })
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

                                    override suspend fun fetchAssetPng(
                                        code: String,
                                        ref: String,
                                    ): GitHubAssetFetchResult = GitHubAssetFetchResult.Found(byteArrayOf(1, 2, 3))
                                },
                            underlayStore = strictStore,
                            ioDispatcher = testDispatcher,
                        ) as T
                }
            val vm = ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
            advanceUntilIdle()

            assertTrue(vm.openOrCreateCharacter("4E39"))
            advanceUntilIdle()
            val errMsg = vm.uiState.value.message
            assertNotNull(errMsg)
            assertTrue("Expected decode error message, got $errMsg", errMsg!!.contains("Scanned PNG invalid"))
            assertEquals(errMsg, vm.uiState.value.underlay.loadErrorMessage)
            assertTrue(vm.uiState.value.underlay.loadErrorVersion > 0L)
            assertNull(vm.uiState.value.underlay.photoPath)
        }

    @Test
    fun `autoTraceUnderlay commits traced strokes in single undo step and clears hidden indices`() =
        runTest(testDispatcher) {
            val scanBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            val maskW = 160
            val maskH = 160
            val maskInk = BooleanArray(maskW * maskH)
            for (y in 76..84) {
                for (x in 25..135) {
                    maskInk[y * maskW + x] = true
                }
            }
            val fakeMask = BinaryInkMask(maskW, maskH, maskInk)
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

                                    override suspend fun fetchAssetPng(
                                        code: String,
                                        ref: String,
                                    ): GitHubAssetFetchResult = GitHubAssetFetchResult.Found(scanBytes)
                                },
                            underlayStore = underlayStore,
                            inkMaskExtractor = { fakeMask },
                            ioDispatcher = testDispatcher,
                        ) as T
                }
            val vm = ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
            advanceUntilIdle()

            assertTrue(vm.openOrCreateCharacter("一"))
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.underlay.photoPath)

            // Draw a temporary stroke and hide it so we also verify replacement + Undo + hidden reset.
            vm.commitDrawnStroke(listOf(Pt(40, 40), Pt(120, 40)))
            vm.toggleStrokeVisibility(0)
            advanceUntilIdle()
            assertEquals(setOf(0), vm.uiState.value.hiddenStrokeIndices)

            vm.autoTraceUnderlay()
            advanceUntilIdle()
            val traced = vm.uiState.value
            assertFalse(traced.underlay.isAutoTracing)
            assertEquals(1, traced.activeGlyph.strokes.size)
            assertTrue(traced.hiddenStrokeIndices.isEmpty())
            assertTrue(traced.message.orEmpty().contains("Auto-traced 1 stroke"))
            val tracedStroke = traced.activeGlyph.strokes.single()
            assertTrue("Expected horizontal stroke near y=256, got ${tracedStroke.dots}", tracedStroke.dots.first().y in 240..272)

            // Single Undo restores the prior stroke cleanly.
            vm.undo()
            advanceUntilIdle()
            assertEquals(
                listOf(Pt(40, 40), Pt(120, 40)),
                vm.uiState.value.activeGlyph.strokes
                    .single()
                    .dots,
            )
        }

    @Test
    fun `autoTraceUnderlay cancels cleanly on glyph deletion and reports blank mask without mutating glyph`() =
        runTest(testDispatcher) {
            val scanBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            var returnBlankMask = false
            val validMask =
                BinaryInkMask(
                    120,
                    120,
                    BooleanArray(120 * 120).apply {
                        for (y in 56..64) {
                            for (x in 20..100) this[y * 120 + x] = true
                        }
                    },
                )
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

                                    override suspend fun fetchAssetPng(
                                        code: String,
                                        ref: String,
                                    ): GitHubAssetFetchResult = GitHubAssetFetchResult.Found(scanBytes)
                                },
                            underlayStore = underlayStore,
                            inkMaskExtractor = {
                                if (returnBlankMask) BinaryInkMask(64, 64, BooleanArray(64 * 64)) else validMask
                            },
                            ioDispatcher = testDispatcher,
                        ) as T
                }
            val vm = ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
            advanceUntilIdle()

            assertTrue(vm.openOrCreateCharacter("一"))
            advanceUntilIdle()

            // Create Glyph 1 with a stroke, switch back to empty Glyph 0, start trace, then delete Glyph 0.
            vm.addGlyph()
            vm.commitDrawnStroke(listOf(Pt(60, 80), Pt(300, 80)))
            vm.selectGlyph(0)
            advanceUntilIdle()

            vm.autoTraceUnderlay()
            assertTrue(vm.uiState.value.underlay.isAutoTracing)
            vm.deleteActiveGlyph()
            advanceUntilIdle()

            // Surviving Glyph 1 (now index 0) must keep its original stroke untouched and clear isAutoTracing.
            assertFalse(vm.uiState.value.underlay.isAutoTracing)
            assertEquals(1, vm.uiState.value.character.glyphs.size)
            assertEquals(
                listOf(Pt(60, 80), Pt(300, 80)),
                vm.uiState.value.activeGlyph.strokes
                    .single()
                    .dots,
            )

            // Blank mask leaves strokes intact and shows clear message.
            returnBlankMask = true
            vm.autoTraceUnderlay()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.underlay.isAutoTracing)
            assertTrue(
                vm.uiState.value.message
                    .orEmpty()
                    .contains("No ink strokes detected"),
            )
            assertEquals(
                listOf(Pt(60, 80), Pt(300, 80)),
                vm.uiState.value.activeGlyph.strokes
                    .single()
                    .dots,
            )
        }

    @Test
    fun `autoTraceUnderlay fetches and caches AnimCJK guide and falls back offline cleanly`() =
        runTest(testDispatcher) {
            val scanBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            // Closed rectangle "口" (53E3) mask.
            val w = 160
            val h = 160
            val ink = BooleanArray(w * h)
            for (x in 40..120) {
                for (t in -3..3) {
                    ink[(40 + t) * w + x] = true
                    ink[(120 + t) * w + x] = true
                }
            }
            for (y in 40..120) {
                for (t in -3..3) {
                    ink[y * w + (40 + t)] = true
                    ink[y * w + (120 + t)] = true
                }
            }
            val kouMask = BinaryInkMask(w, h, ink)
            val kouSvg =
                """
                <svg viewBox="0 0 1024 1024">
                <path clip-path="url(#c1)" d="M250 250L250 750"/>
                <path clip-path="url(#c2)" d="M250 250L750 250L750 750"/>
                <path clip-path="url(#c3)" d="M250 750L750 750"/>
                </svg>
                """.trimIndent()
            val guideStore = FileStrokeGuideStore(tempFolder.newFolder("stroke-guides"))
            var guideFetchCalls = 0
            var offlineGuide = false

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

                                    override suspend fun fetchAssetPng(
                                        code: String,
                                        ref: String,
                                    ): GitHubAssetFetchResult = GitHubAssetFetchResult.Found(scanBytes)
                                },
                            underlayStore = underlayStore,
                            animCjkClient =
                                object : AnimCjkClient {
                                    override suspend fun fetchStrokeGuideSvg(code: String): StrokeGuideFetchResult {
                                        guideFetchCalls++
                                        return if (offlineGuide) {
                                            StrokeGuideFetchResult.Error("Offline")
                                        } else {
                                            StrokeGuideFetchResult.Found(kouSvg)
                                        }
                                    }
                                },
                            strokeGuideStore = guideStore,
                            inkMaskExtractor = { kouMask },
                            ioDispatcher = testDispatcher,
                        ) as T
                }
            val vm = ViewModelProvider(viewModelStore, factory)[EditorViewModel::class.java]
            advanceUntilIdle()

            // First trace while online fetches AnimCJK guide, splits 口 into 3 strokes, and caches SVG on disk.
            assertTrue(vm.openOrCreateCharacter("口"))
            advanceUntilIdle()
            vm.autoTraceUnderlay()
            advanceUntilIdle()

            assertEquals(1, guideFetchCalls)
            assertEquals(3, vm.uiState.value.activeGlyph.strokes.size)
            assertTrue(
                vm.uiState.value.message
                    .orEmpty()
                    .contains("with stroke order"),
            )
            assertNotNull(guideStore.loadGuideSvg("53E3"))

            // Second trace while offline uses cached SVG without hitting network again!
            offlineGuide = true
            vm.autoTraceUnderlay()
            advanceUntilIdle()
            assertEquals(1, guideFetchCalls)
            assertEquals(3, vm.uiState.value.activeGlyph.strokes.size)
            assertTrue(
                vm.uiState.value.message
                    .orEmpty()
                    .contains("with stroke order"),
            )

            // Uncached char while offline falls back cleanly to heuristic skeletonization (no crash/failure).
            assertTrue(vm.openOrCreateCharacter("一"))
            advanceUntilIdle()
            vm.autoTraceUnderlay()
            advanceUntilIdle()
            assertEquals(2, guideFetchCalls)
            assertTrue(
                vm.uiState.value.activeGlyph.strokes
                    .isNotEmpty(),
            )
            assertFalse(
                vm.uiState.value.message
                    .orEmpty()
                    .contains("with stroke order"),
            )
        }
}
