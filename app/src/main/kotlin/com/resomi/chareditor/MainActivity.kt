package com.resomi.chareditor

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.resomi.chareditor.ui.browser.BrowserCallbacks
import com.resomi.chareditor.ui.browser.ComponentImportCallbacks
import com.resomi.chareditor.ui.browser.PublishQueueCallbacks
import com.resomi.chareditor.ui.editor.EditorScreen
import com.resomi.chareditor.ui.editor.EditorViewModel
import com.resomi.chareditor.ui.editor.PowerToolsCallbacks
import com.resomi.chareditor.ui.editor.UnderlayCallbacks
import com.resomi.chareditor.ui.panels.StrokeListCallbacks
import com.resomi.chareditor.ui.settings.DriveSyncCallbacks
import com.resomi.chareditor.ui.settings.SettingsCallbacks
import com.resomi.chareditor.ui.theme.CharEditorTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class MainActivity : ComponentActivity() {
    private val editorViewModel: EditorViewModel by viewModels {
        (application as CharEditorApplication).container.editorViewModelFactory()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CharEditorTheme {
                val uiState by editorViewModel.uiState.collectAsStateWithLifecycle()

                val importLauncher =
                    rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.OpenDocument(),
                    ) { uri ->
                        if (uri != null) importFromUri(uri)
                    }

                val exportLauncher =
                    rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.CreateDocument("application/json"),
                    ) { uri ->
                        if (uri != null) exportToUri(uri)
                    }

                val wordListLauncher =
                    rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.OpenDocument(),
                    ) { uri ->
                        if (uri != null) importWordListFromUri(uri)
                    }

                val appContentResolver = applicationContext.contentResolver
                val underlayPhotoLauncher =
                    rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.PickVisualMedia(),
                    ) { uri ->
                        if (uri != null) {
                            editorViewModel.importUnderlayPhoto { appContentResolver.openInputStream(uri) }
                        }
                    }

                val driveConsentLauncher =
                    rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.StartIntentSenderForResult(),
                    ) { result ->
                        editorViewModel.onDriveConsentActivityResult(
                            ok = result.resultCode == RESULT_OK,
                            data = result.data,
                        )
                    }

                LaunchedEffect(Unit) {
                    editorViewModel.syncGitHubIndexOnLaunch()
                }

                val pendingConsent = uiState.drive.pendingConsentIntent
                LaunchedEffect(pendingConsent) {
                    if (pendingConsent != null) {
                        editorViewModel.consumeDriveConsentIntent()
                        runCatching {
                            driveConsentLauncher.launch(IntentSenderRequest.Builder(pendingConsent).build())
                        }.onFailure { err ->
                            editorViewModel.onDriveConsentLaunchFailed(err.message)
                        }
                    }
                }

                EditorScreen(
                    uiState = uiState,
                    onSelectTool = editorViewModel::selectTool,
                    onUndo = editorViewModel::undo,
                    onRedo = editorViewModel::redo,
                    onUpdateViewport = editorViewModel::updateViewport,
                    onResetViewport = editorViewModel::resetViewport,
                    onStrokeCommitted = editorViewModel::commitDrawnStroke,
                    onSelectStroke = editorViewModel::selectStroke,
                    onToggleStrokeSelection = editorViewModel::toggleStrokeSelection,
                    onBeginTransform = editorViewModel::beginTransform,
                    onPreviewTransform = editorViewModel::previewTransform,
                    onCommitTransform = editorViewModel::commitTransform,
                    onCancelTransform = editorViewModel::cancelTransform,
                    onBeginNodeDrag = editorViewModel::beginNodeDrag,
                    onPreviewMoveNode = editorViewModel::previewMoveNode,
                    onCommitNodeDrag = editorViewModel::commitNodeDrag,
                    onCancelNodeDrag = editorViewModel::cancelNodeDrag,
                    onInsertNodeOnCurve = editorViewModel::insertNodeOnCurve,
                    onDeleteSelectedNodeOrStroke = editorViewModel::deleteSelectedNodeOrStroke,
                    onPreviewSimplify = editorViewModel::previewSimplifyTolerance,
                    onCommitSimplify = editorViewModel::commitSimplifyPreview,
                    onCancelSimplify = editorViewModel::cancelSimplifyPreview,
                    onPruneSafestPoint = editorViewModel::pruneSafestPoint,
                    onNudgeSelection = { dx, dy ->
                        editorViewModel.nudgeSelection(dx, dy, fallbackToWholeGlyph = true)
                    },
                    onToggleGlyphTag = editorViewModel::toggleGlyphTag,
                    onSelectGlyph = editorViewModel::selectGlyph,
                    onAddGlyph = editorViewModel::addGlyph,
                    onDuplicateGlyph = editorViewModel::duplicateActiveGlyph,
                    onDeleteGlyph = editorViewModel::deleteActiveGlyph,
                    onUpdateGuides = editorViewModel::updateGuides,
                    onToggleShowStrokePoints = editorViewModel::toggleShowStrokePoints,
                    onTogglePreviewBackground = editorViewModel::togglePreviewBackground,
                    onToggleRightPanel = editorViewModel::toggleRightPanel,
                    onOpenOrCreateCharacter = editorViewModel::openOrCreateCharacter,
                    onLoadFromGitHub = editorViewModel::loadFromGitHub,
                    onOpenDraft = editorViewModel::openDraft,
                    onDeleteDraft = editorViewModel::deleteDraft,
                    onImportJsonClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                    onExportJsonClick = { exportLauncher.launch("${uiState.character.code}.json") },
                    onMessageShown = editorViewModel::clearMessage,
                    browserCallbacks =
                        BrowserCallbacks(
                            onSyncGitHubIndex = { editorViewModel.syncGitHubIndex(silent = false) },
                            onSyncFullZipIndex = editorViewModel::syncFullGitHubZipIndex,
                            onImportWordListClick = { wordListLauncher.launch(arrayOf("text/plain", "*/*")) },
                        ),
                    settingsCallbacks =
                        SettingsCallbacks(
                            onSavePat = editorViewModel::saveGitHubPat,
                            onClearPat = editorViewModel::clearGitHubPat,
                            onTestPat = editorViewModel::testGitHubPat,
                            onClearPatDiagnostic = editorViewModel::clearPatDiagnostic,
                        ),
                    publishQueueCallbacks =
                        PublishQueueCallbacks(
                            onToggleCurrentReady = editorViewModel::toggleCurrentReady,
                            onSetDraftReady = editorViewModel::setDraftReady,
                            onCreatePr = editorViewModel::publishReadyBatch,
                            onRefreshPrStatus = { editorViewModel.reconcilePrBatches(silentIfIdle = false) },
                            onClearPublishStatus = editorViewModel::clearPublishStatus,
                        ),
                    driveSyncCallbacks =
                        DriveSyncCallbacks(
                            onLinkOrSyncDrive = { editorViewModel.requestDriveSync(interactive = true) },
                            onUnlinkDrive = editorViewModel::unlinkDrive,
                            onResolveConflict = editorViewModel::resolveDriveConflict,
                            onDismissConflicts = editorViewModel::dismissDriveConflicts,
                        ),
                    strokeListCallbacks =
                        StrokeListCallbacks(
                            onSelectStroke = editorViewModel::selectStrokeFromList,
                            onToggleVisibility = editorViewModel::toggleStrokeVisibility,
                            onShowAllStrokes = editorViewModel::showAllStrokes,
                            onMoveStroke = editorViewModel::moveStroke,
                        ),
                    underlayCallbacks =
                        UnderlayCallbacks(
                            onUpdateUnderlay = editorViewModel::updateUnderlay,
                            onReloadScanClick = editorViewModel::reloadUnderlayScan,
                            onPickPhotoClick = {
                                underlayPhotoLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                            onClearPhoto = editorViewModel::clearUnderlayPhoto,
                            onAutoTraceClick = editorViewModel::autoTraceUnderlay,
                        ),
                    powerToolsCallbacks =
                        PowerToolsCallbacks(
                            onSelectStrokesByLasso = editorViewModel::selectStrokesByLasso,
                            onSelectAllStrokes = editorViewModel::selectAllStrokes,
                            onOptimizeAllStrokes = { editorViewModel.optimizeAllStrokesInGlyph() },
                            onApplyNumericTransform = { dx, dy, sx, sy, rot ->
                                editorViewModel.applyNumericTransform(
                                    dx = dx,
                                    dy = dy,
                                    scaleXPercent = sx,
                                    scaleYPercent = sy,
                                    rotateDegrees = rot,
                                    fallbackToWholeGlyph = true,
                                )
                            },
                        ),
                    componentImportCallbacks =
                        ComponentImportCallbacks(
                            onOpenDialog = editorViewModel::openComponentImportDialog,
                            onDismissDialog = editorViewModel::dismissComponentImportDialog,
                            onLoadSourceCharacter = editorViewModel::loadComponentSourceCharacter,
                            onInsertStrokes = editorViewModel::insertComponentStrokes,
                        ),
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        editorViewModel.onAppForeground()
    }

    override fun onStop() {
        super.onStop()
        editorViewModel.flushNow()
    }

    private fun importFromUri(uri: Uri) {
        lifecycleScope.launch {
            val result =
                try {
                    withContext(Dispatchers.IO) { readBoundedUtf8(uri, MAX_IMPORT_BYTES) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    editorViewModel.showMessage("Import failed: ${e.message ?: "I/O error"}")
                    return@launch
                }
            if (result == null) {
                editorViewModel.showMessage("Could not read selected file")
                return@launch
            }
            editorViewModel.importJson(result)
        }
    }

    private fun importWordListFromUri(uri: Uri) {
        lifecycleScope.launch {
            val result =
                try {
                    withContext(Dispatchers.IO) { readBoundedUtf8(uri, MAX_WORD_LIST_BYTES) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    editorViewModel.showMessage("word.txt import failed: ${e.message ?: "I/O error"}")
                    return@launch
                }
            if (result == null) {
                editorViewModel.showMessage("Could not read selected word.txt file")
                return@launch
            }
            editorViewModel.importWordList(result)
        }
    }

    private fun exportToUri(uri: Uri) {
        val (code, json) = editorViewModel.exportSnapshot()
        lifecycleScope.launch {
            val wrote =
                try {
                    withContext(Dispatchers.IO) {
                        val stream = contentResolver.openOutputStream(uri, "wt") ?: return@withContext false
                        stream.use { out ->
                            out.write(json.toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                        true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    editorViewModel.showMessage("Export failed: ${e.message ?: "I/O error"}")
                    return@launch
                }
            if (wrote) {
                editorViewModel.showMessage("Exported $code.json")
            } else {
                editorViewModel.showMessage("Export failed: could not open destination")
            }
        }
    }

    private fun readBoundedUtf8(
        uri: Uri,
        maxBytes: Int,
    ): String? {
        val stream = contentResolver.openInputStream(uri) ?: return null
        return stream.use { input ->
            val buffer = ByteArray(8 * 1024)
            val output = ByteArrayOutputStream()
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                total += read
                require(total <= maxBytes) { "File exceeds ${maxBytes / 1024} KB limit" }
                output.write(buffer, 0, read)
            }
            output.toString(Charsets.UTF_8.name())
        }
    }

    companion object {
        private const val MAX_IMPORT_BYTES: Int = 1024 * 1024
        private const val MAX_WORD_LIST_BYTES: Int = 2 * 1024 * 1024
    }
}
