package com.resomi.chareditor.ui.editor

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.GlyphTag
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.ui.browser.BrowserCallbacks
import com.resomi.chareditor.ui.browser.CharacterBrowserPanel
import com.resomi.chareditor.ui.browser.ComponentImportCallbacks
import com.resomi.chareditor.ui.browser.ComponentImportDialog
import com.resomi.chareditor.ui.browser.OpenCharDialog
import com.resomi.chareditor.ui.browser.PublishQueueCallbacks
import com.resomi.chareditor.ui.browser.PublishQueueDialog
import com.resomi.chareditor.ui.panels.GlyphVariantBar
import com.resomi.chareditor.ui.panels.NudgePad
import com.resomi.chareditor.ui.panels.NumericTransformDialog
import com.resomi.chareditor.ui.panels.PreviewStrip
import com.resomi.chareditor.ui.panels.SimplifyBar
import com.resomi.chareditor.ui.panels.StrokeListCallbacks
import com.resomi.chareditor.ui.panels.StrokeListPanel
import com.resomi.chareditor.ui.panels.TagPanel
import com.resomi.chareditor.ui.settings.DriveConflictDialog
import com.resomi.chareditor.ui.settings.DriveSyncCallbacks
import com.resomi.chareditor.ui.settings.SettingsCallbacks
import com.resomi.chareditor.ui.settings.SettingsDialog
import kotlin.math.roundToInt

private val COMPACT_WIDTH_BREAKPOINT = 600.dp
private val RAIL_BUTTON_PADDING = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
private const val PALM_RELEASE_GRACE_MS = 220L

/**
 * Non-recomposing touch guard shared between [CalligraphyCanvas] and [RightStudioPanel] so active
 * canvas gestures and a brief palm-lift grace window synchronously block accidental right-panel taps.
 */
private class CanvasTouchGuard {
    private var active: Boolean = false
    private var lastReleaseUptimeMs: Long = Long.MIN_VALUE

    fun setActive(
        isActive: Boolean,
        uptimeMs: Long = SystemClock.uptimeMillis(),
    ) {
        active = isActive
        if (!isActive) {
            lastReleaseUptimeMs = uptimeMs
        }
    }

    fun reset() {
        active = false
        lastReleaseUptimeMs = Long.MIN_VALUE
    }

    fun isBlocked(nowUptimeMs: Long): Boolean {
        if (active) return true
        val last = lastReleaseUptimeMs
        return last != Long.MIN_VALUE && (nowUptimeMs - last) in 0L..PALM_RELEASE_GRACE_MS
    }
}

/**
 * Core Tablet & Android Desktop Draw studio with Left Rail and guaranteed-square 512x512 stage.
 */
@Composable
fun EditorScreen(
    uiState: EditorUiState,
    onSelectTool: (EditorTool) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onUpdateViewport: ((CanvasViewport) -> CanvasViewport) -> Unit,
    onResetViewport: () -> Unit,
    onStrokeCommitted: (List<Pt>) -> Unit,
    onSelectStroke: (Int?, Int?) -> Unit,
    onToggleStrokeSelection: (Int, Boolean) -> Unit,
    onBeginTransform: () -> Unit,
    onPreviewTransform: (TransformHandle, Double, Double, Double, Double) -> Unit,
    onCommitTransform: () -> Unit,
    onCancelTransform: () -> Unit,
    onBeginNodeDrag: (Int, Int) -> Unit,
    onPreviewMoveNode: (Int, Int, Pt) -> Unit,
    onCommitNodeDrag: () -> Unit,
    onCancelNodeDrag: () -> Unit,
    onInsertNodeOnCurve: (Int, Int, Pt) -> Unit,
    onDeleteSelectedNodeOrStroke: () -> Unit,
    onPreviewSimplify: (Double) -> Unit,
    onCommitSimplify: () -> Unit,
    onCancelSimplify: () -> Unit,
    onPruneSafestPoint: () -> Unit,
    onNudgeSelection: (Int, Int) -> Unit,
    onToggleGlyphTag: (GlyphTag) -> Unit,
    onSelectGlyph: (Int) -> Unit,
    onAddGlyph: () -> Unit,
    onDuplicateGlyph: () -> Unit,
    onDeleteGlyph: () -> Unit,
    onUpdateGuides: ((GuideConfig) -> GuideConfig) -> Unit,
    onToggleShowStrokePoints: () -> Unit = {},
    onTogglePreviewBackground: () -> Unit,
    onToggleRightPanel: (Boolean?) -> Unit,
    onOpenOrCreateCharacter: (String) -> Boolean,
    onLoadFromGitHub: (String) -> Boolean,
    onOpenDraft: (String) -> Unit,
    onDeleteDraft: (String) -> Unit,
    onImportJsonClick: () -> Unit,
    onExportJsonClick: () -> Unit,
    onMessageShown: () -> Unit,
    modifier: Modifier = Modifier,
    browserCallbacks: BrowserCallbacks = BrowserCallbacks(),
    settingsCallbacks: SettingsCallbacks = SettingsCallbacks(),
    publishQueueCallbacks: PublishQueueCallbacks = PublishQueueCallbacks(),
    driveSyncCallbacks: DriveSyncCallbacks = DriveSyncCallbacks(),
    strokeListCallbacks: StrokeListCallbacks = StrokeListCallbacks(),
    underlayCallbacks: UnderlayCallbacks = UnderlayCallbacks(),
    powerToolsCallbacks: PowerToolsCallbacks = PowerToolsCallbacks(),
    componentImportCallbacks: ComponentImportCallbacks = ComponentImportCallbacks(),
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val rootFocusRequester = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var showOpenDialog by rememberSaveable { mutableStateOf(!uiState.hasSelectedCharacter) }
    var showSettingsDialog by rememberSaveable { mutableStateOf(false) }
    var showPublishQueueDialog by rememberSaveable { mutableStateOf(false) }
    var showNumericTransformDialog by rememberSaveable { mutableStateOf(false) }
    var compactPanelOpen by rememberSaveable { mutableStateOf(false) }
    var rightPanelTab by rememberSaveable {
        mutableStateOf(if (uiState.hasSelectedCharacter) RightPanelTab.INSPECT else RightPanelTab.BROWSER)
    }
    var isBrowserSearchFocused by remember { mutableStateOf(false) }
    var isSpacePanPressed by remember { mutableStateOf(false) }
    val canvasTouchGuard = remember { CanvasTouchGuard() }
    val currentSelectedCode = if (uiState.hasSelectedCharacter) uiState.character.code else null
    var lastObservedCharCode by rememberSaveable { mutableStateOf(currentSelectedCode) }

    val hasVisibleStrokes =
        uiState.hasSelectedCharacter &&
            uiState.activeGlyph.strokes.indices
                .any { it !in uiState.hiddenStrokeIndices }
    val hasConflictDialog = uiState.drive.pendingConflicts.isNotEmpty()
    val numericTransformOpen = showNumericTransformDialog && hasVisibleStrokes
    val componentImportOpen = uiState.componentImport.isOpen
    val suppressTextKeys =
        !uiState.hasSelectedCharacter ||
            showOpenDialog ||
            showSettingsDialog ||
            showPublishQueueDialog ||
            numericTransformOpen ||
            componentImportOpen ||
            hasConflictDialog ||
            isBrowserSearchFocused

    LaunchedEffect(currentSelectedCode) {
        if (currentSelectedCode != null && currentSelectedCode != lastObservedCharCode) {
            lastObservedCharCode = currentSelectedCode
            showOpenDialog = false
            compactPanelOpen = false
            if (rightPanelTab == RightPanelTab.BROWSER) {
                rightPanelTab = RightPanelTab.INSPECT
            }
        } else if (currentSelectedCode == null) {
            lastObservedCharCode = null
        }
    }

    LaunchedEffect(uiState.hasSelectedCharacter) {
        if (!uiState.hasSelectedCharacter) {
            canvasTouchGuard.reset()
        }
    }

    val leaveBrowserPanel = {
        if (rightPanelTab == RightPanelTab.BROWSER) {
            rightPanelTab = RightPanelTab.INSPECT
        }
        compactPanelOpen = false
    }
    val openOrCreateChar: (String) -> Boolean = { raw ->
        val parsedCode = parseCjkCharacterInput(raw)?.let(Character::codeFor)
        onOpenOrCreateCharacter(raw).also { accepted ->
            if (accepted && parsedCode != null && parsedCode == currentSelectedCode) {
                leaveBrowserPanel()
            }
        }
    }
    val loadCharFromGitHub: (String) -> Boolean = { raw ->
        val parsedCode = parseCjkCharacterInput(raw)?.let(Character::codeFor)
        onLoadFromGitHub(raw).also { accepted ->
            if (accepted && parsedCode != null && parsedCode == currentSelectedCode) {
                leaveBrowserPanel()
            }
        }
    }
    val openCharDraft: (String) -> Unit = { code ->
        onOpenDraft(code)
        if (code.trim().uppercase() == currentSelectedCode) {
            leaveBrowserPanel()
        }
    }

    LaunchedEffect(hasVisibleStrokes) {
        if (!hasVisibleStrokes) {
            showNumericTransformDialog = false
        }
    }

    LaunchedEffect(windowFocused, suppressTextKeys) {
        if (!windowFocused || suppressTextKeys) {
            isSpacePanPressed = false
        } else {
            rootFocusRequester.requestFocus()
        }
    }

    val latestUnderlayLoadError by rememberUpdatedState(uiState.underlay.loadErrorMessage)
    val latestOnReloadScanClick by rememberUpdatedState(underlayCallbacks.onReloadScanClick)
    val latestOnMessageShown by rememberUpdatedState(onMessageShown)
    val underlayRetryKey =
        if (uiState.message != null && uiState.message == uiState.underlay.loadErrorMessage) {
            uiState.underlay.loadErrorVersion
        } else {
            0L
        }

    LaunchedEffect(uiState.message, underlayRetryKey) {
        val msg = uiState.message ?: return@LaunchedEffect
        val offerUnderlayRetry = msg == latestUnderlayLoadError
        val result =
            snackbarHostState.showSnackbar(
                message = msg,
                actionLabel = if (offerUnderlayRetry) "Retry" else null,
                duration = if (offerUnderlayRetry) SnackbarDuration.Long else SnackbarDuration.Short,
            )
        latestOnMessageShown()
        if (result == SnackbarResult.ActionPerformed && offerUnderlayRetry && msg == latestUnderlayLoadError) {
            latestOnReloadScanClick()
        }
    }

    Scaffold(
        modifier =
            modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .onPreviewKeyEvent { keyEvent ->
                    val shortcut =
                        DesktopKeys.resolve(
                            event = keyEvent,
                            suppressTextEditingKeys = suppressTextKeys,
                            hasSelection = uiState.selectedStrokeIndices.isNotEmpty(),
                        ) ?: return@onPreviewKeyEvent false
                    when (shortcut) {
                        DesktopShortcut.Undo -> onUndo()
                        DesktopShortcut.Redo -> onRedo()
                        is DesktopShortcut.SelectTool -> onSelectTool(shortcut.tool)
                        is DesktopShortcut.Nudge -> onNudgeSelection(shortcut.dx, shortcut.dy)
                        DesktopShortcut.DeleteSelection -> onDeleteSelectedNodeOrStroke()
                        DesktopShortcut.SelectAll -> powerToolsCallbacks.onSelectAllStrokes()
                        DesktopShortcut.ResetZoom -> onResetViewport()
                        is DesktopShortcut.SpacePan -> {
                            val wasActive = isSpacePanPressed
                            isSpacePanPressed = shortcut.active
                            return@onPreviewKeyEvent shortcut.active || wasActive
                        }
                    }
                    true
                }.focusRequester(rootFocusRequester)
                .focusable(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
        ) {
            val isCompactWidth = maxWidth < COMPACT_WIDTH_BREAKPOINT
            val panelVisible = if (isCompactWidth) compactPanelOpen else uiState.rightPanelExpanded
            val togglePanel = {
                if (isCompactWidth) {
                    compactPanelOpen = !compactPanelOpen
                } else {
                    onToggleRightPanel(null)
                }
            }

            Box(modifier = Modifier.fillMaxSize()) {
                Row(modifier = Modifier.fillMaxSize()) {
                    LeftStudioRail(
                        uiState = uiState,
                        onSelectTool = onSelectTool,
                        onUndo = onUndo,
                        onRedo = onRedo,
                        onUpdateGuides = onUpdateGuides,
                        onToggleShowStrokePoints = onToggleShowStrokePoints,
                        underlayCallbacks = underlayCallbacks,
                        onOpenChars = { showOpenDialog = true },
                        onToggleReady = publishQueueCallbacks.onToggleCurrentReady,
                        onOpenPublishQueue = { showPublishQueueDialog = true },
                        onSyncNow =
                            if (uiState.drive.isLinked) {
                                driveSyncCallbacks.onLinkOrSyncDrive
                            } else {
                                onExportJsonClick
                            },
                        onOpenSettings = { showSettingsDialog = true },
                    )

                    VerticalDivider()

                    CenterCanvasStage(
                        uiState = uiState,
                        panelVisible = panelVisible,
                        highlightSelectionInDrawMode = panelVisible && rightPanelTab == RightPanelTab.STROKES,
                        isSpacePanPressed = isSpacePanPressed,
                        onOpenCharPicker = { showOpenDialog = true },
                        onOpenBrowserTab = {
                            rightPanelTab = RightPanelTab.BROWSER
                            if (isCompactWidth) {
                                compactPanelOpen = true
                            } else if (!uiState.rightPanelExpanded) {
                                onToggleRightPanel(true)
                            }
                        },
                        onUpdateViewport = onUpdateViewport,
                        onResetViewport = onResetViewport,
                        onStrokeCommitted = onStrokeCommitted,
                        onSelectStroke = onSelectStroke,
                        onToggleStrokeSelection = onToggleStrokeSelection,
                        onBeginTransform = onBeginTransform,
                        onPreviewTransform = onPreviewTransform,
                        onCommitTransform = onCommitTransform,
                        onCancelTransform = onCancelTransform,
                        onBeginNodeDrag = onBeginNodeDrag,
                        onPreviewMoveNode = onPreviewMoveNode,
                        onCommitNodeDrag = onCommitNodeDrag,
                        onCancelNodeDrag = onCancelNodeDrag,
                        onInsertNodeOnCurve = onInsertNodeOnCurve,
                        onDeleteSelectedNodeOrStroke = onDeleteSelectedNodeOrStroke,
                        onSelectStrokesByLasso = powerToolsCallbacks.onSelectStrokesByLasso,
                        onSelectAllStrokes = powerToolsCallbacks.onSelectAllStrokes,
                        onOpenNumericTransform = { showNumericTransformDialog = true },
                        onShowAllStrokes = strokeListCallbacks.onShowAllStrokes,
                        onToggleRightPanel = togglePanel,
                        onCanvasGestureActiveChanged = { active ->
                            canvasTouchGuard.setActive(active)
                            if (active) leaveBrowserPanel()
                        },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )

                    if (!isCompactWidth && uiState.rightPanelExpanded) {
                        VerticalDivider()
                        RightStudioPanel(
                            uiState = uiState,
                            activeTab = rightPanelTab,
                            touchGuard = canvasTouchGuard,
                            onSelectTab = { rightPanelTab = it },
                            onAutoTraceUnderlay = underlayCallbacks.onAutoTraceClick,
                            onPreviewSimplify = onPreviewSimplify,
                            onCommitSimplify = onCommitSimplify,
                            onCancelSimplify = onCancelSimplify,
                            onPruneSafestPoint = onPruneSafestPoint,
                            onOptimizeAllStrokes = powerToolsCallbacks.onOptimizeAllStrokes,
                            onSelectAllStrokes = powerToolsCallbacks.onSelectAllStrokes,
                            onNudgeSelection = onNudgeSelection,
                            onApplyNumericTransform = powerToolsCallbacks.onApplyNumericTransform,
                            onOpenNumericTransform = { showNumericTransformDialog = true },
                            onToggleGlyphTag = onToggleGlyphTag,
                            onSelectGlyph = onSelectGlyph,
                            onAddGlyph = onAddGlyph,
                            onDuplicateGlyph = onDuplicateGlyph,
                            onDeleteGlyph = onDeleteGlyph,
                            onToggleBackground = onTogglePreviewBackground,
                            onOpenOrCreateCharacter = openOrCreateChar,
                            onLoadFromGitHub = loadCharFromGitHub,
                            onOpenDraft = openCharDraft,
                            onDeleteDraft = onDeleteDraft,
                            browserCallbacks = browserCallbacks,
                            strokeListCallbacks = strokeListCallbacks,
                            onBrowserSearchFocusChanged = { isBrowserSearchFocused = it },
                            onImportComponent = componentImportCallbacks.onOpenDialog,
                            onImportJson = onImportJsonClick,
                            onExportJson = onExportJsonClick,
                            onCollapse = { onToggleRightPanel(false) },
                            modifier = Modifier.width(300.dp).fillMaxHeight(),
                        )
                    }
                }

                if (isCompactWidth && compactPanelOpen) {
                    Surface(
                        tonalElevation = 6.dp,
                        shadowElevation = 8.dp,
                        modifier = Modifier.align(Alignment.CenterEnd).width(300.dp).fillMaxHeight(),
                    ) {
                        RightStudioPanel(
                            uiState = uiState,
                            activeTab = rightPanelTab,
                            touchGuard = canvasTouchGuard,
                            onSelectTab = { rightPanelTab = it },
                            onAutoTraceUnderlay = underlayCallbacks.onAutoTraceClick,
                            onPreviewSimplify = onPreviewSimplify,
                            onCommitSimplify = onCommitSimplify,
                            onCancelSimplify = onCancelSimplify,
                            onPruneSafestPoint = onPruneSafestPoint,
                            onOptimizeAllStrokes = powerToolsCallbacks.onOptimizeAllStrokes,
                            onSelectAllStrokes = powerToolsCallbacks.onSelectAllStrokes,
                            onNudgeSelection = onNudgeSelection,
                            onApplyNumericTransform = powerToolsCallbacks.onApplyNumericTransform,
                            onOpenNumericTransform = { showNumericTransformDialog = true },
                            onToggleGlyphTag = onToggleGlyphTag,
                            onSelectGlyph = onSelectGlyph,
                            onAddGlyph = onAddGlyph,
                            onDuplicateGlyph = onDuplicateGlyph,
                            onDeleteGlyph = onDeleteGlyph,
                            onToggleBackground = onTogglePreviewBackground,
                            onOpenOrCreateCharacter = openOrCreateChar,
                            onLoadFromGitHub = loadCharFromGitHub,
                            onOpenDraft = openCharDraft,
                            onDeleteDraft = onDeleteDraft,
                            browserCallbacks = browserCallbacks,
                            strokeListCallbacks = strokeListCallbacks,
                            onBrowserSearchFocusChanged = { isBrowserSearchFocused = it },
                            onImportComponent = componentImportCallbacks.onOpenDialog,
                            onImportJson = onImportJsonClick,
                            onExportJson = onExportJsonClick,
                            onCollapse = { compactPanelOpen = false },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }

    if (showOpenDialog) {
        OpenCharDialog(
            drafts = uiState.drafts,
            currentCode = if (uiState.hasSelectedCharacter) uiState.character.code else null,
            isLoadingRemote = uiState.isLoadingRemote,
            onOpenOrCreate = openOrCreateChar,
            onLoadFromGitHub = loadCharFromGitHub,
            onOpenDraft = openCharDraft,
            onDeleteDraft = onDeleteDraft,
            onDismiss = { showOpenDialog = false },
        )
    }

    if (showSettingsDialog) {
        SettingsDialog(
            settingsState = uiState.settings,
            driveState = uiState.drive,
            callbacks = settingsCallbacks,
            driveCallbacks = driveSyncCallbacks,
            onDismiss = { showSettingsDialog = false },
        )
    }

    if (hasConflictDialog) {
        DriveConflictDialog(
            conflicts = uiState.drive.pendingConflicts,
            isBusy = uiState.drive.isSyncing,
            onResolve = driveSyncCallbacks.onResolveConflict,
            onDismiss = driveSyncCallbacks.onDismissConflicts,
        )
    }

    if (showPublishQueueDialog) {
        PublishQueueDialog(
            readyDrafts = uiState.readyDrafts,
            publishState = uiState.publish,
            hasGitHubPat = uiState.settings.hasGitHubPat,
            onOpenDraft = openCharDraft,
            onUnmarkReady = { code -> publishQueueCallbacks.onSetDraftReady(code, false) },
            onCreatePr = publishQueueCallbacks.onCreatePr,
            onRefreshPrStatus = publishQueueCallbacks.onRefreshPrStatus,
            onDismiss = {
                publishQueueCallbacks.onClearPublishStatus()
                showPublishQueueDialog = false
            },
        )
    }

    if (numericTransformOpen) {
        NumericTransformDialog(
            selectedCount = uiState.selectedStrokeIndices.size,
            hasHiddenStrokes = uiState.hiddenStrokeIndices.isNotEmpty(),
            onApply = powerToolsCallbacks.onApplyNumericTransform,
            onDismiss = { showNumericTransformDialog = false },
        )
    }

    if (componentImportOpen) {
        ComponentImportDialog(
            state = uiState.componentImport,
            drafts = uiState.drafts,
            cachedChars = uiState.browser.cachedChars,
            darkPreviewBackground = uiState.darkPreviewBackground,
            callbacks = componentImportCallbacks,
        )
    }
}

@Composable
private fun LeftStudioRail(
    uiState: EditorUiState,
    onSelectTool: (EditorTool) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onUpdateGuides: ((GuideConfig) -> GuideConfig) -> Unit,
    onToggleShowStrokePoints: () -> Unit,
    underlayCallbacks: UnderlayCallbacks,
    onOpenChars: () -> Unit,
    onToggleReady: () -> Unit,
    onOpenPublishQueue: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var guidesMenuExpanded by remember { mutableStateOf(false) }
    var underlayMenuExpanded by remember { mutableStateOf(false) }
    val hasChar = uiState.hasSelectedCharacter

    Column(
        modifier =
            Modifier
                .width(104.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surface)
                .verticalScroll(rememberScrollState())
                .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RailToolButton(
            label = "Draw",
            selected = hasChar && uiState.activeTool == EditorTool.DRAW,
            enabled = hasChar,
            onClick = { onSelectTool(EditorTool.DRAW) },
        )
        RailToolButton(
            label = "Select",
            selected = hasChar && uiState.activeTool == EditorTool.SELECT,
            enabled = hasChar,
            onClick = { onSelectTool(EditorTool.SELECT) },
        )
        RailToolButton(
            label = "Nodes",
            selected = hasChar && uiState.activeTool == EditorTool.NODES,
            enabled = hasChar,
            onClick = { onSelectTool(EditorTool.NODES) },
        )

        HorizontalDivider()

        OutlinedButton(
            onClick = onUndo,
            enabled = hasChar && uiState.canUndo,
            contentPadding = RAIL_BUTTON_PADDING,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Undo", maxLines = 1)
        }
        OutlinedButton(
            onClick = onRedo,
            enabled = hasChar && uiState.canRedo,
            contentPadding = RAIL_BUTTON_PADDING,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Redo", maxLines = 1)
        }

        Box(modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { guidesMenuExpanded = true },
                enabled = hasChar,
                contentPadding = RAIL_BUTTON_PADDING,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Guides", maxLines = 1)
            }
            DropdownMenu(
                expanded = guidesMenuExpanded,
                onDismissRequest = { guidesMenuExpanded = false },
            ) {
                GuideControlsMenuContent(
                    guides = uiState.guides,
                    onUpdateGuides = onUpdateGuides,
                )
            }
        }

        Box(modifier = Modifier.fillMaxWidth()) {
            RailToolButton(
                label = "Trace",
                selected = hasChar && uiState.underlay.isEffectivelyActive,
                enabled = hasChar,
                onClick = { underlayMenuExpanded = true },
            )
            DropdownMenu(
                expanded = underlayMenuExpanded,
                onDismissRequest = { underlayMenuExpanded = false },
            ) {
                UnderlayControlsMenuContent(
                    underlay = uiState.underlay,
                    characterText = uiState.character.text,
                    existingStrokeCount = uiState.activeGlyph.strokes.size,
                    canAutoTrace = !uiState.isTransientEditActive,
                    callbacks = underlayCallbacks,
                    onDismiss = { underlayMenuExpanded = false },
                )
            }
        }

        RailToolButton(
            label = "Points",
            selected = hasChar && uiState.showStrokePoints,
            enabled = hasChar,
            onClick = onToggleShowStrokePoints,
        )

        HorizontalDivider()

        RailToolButton(
            label = "Chars",
            selected = !hasChar,
            onClick = onOpenChars,
        )
        val isReady = hasChar && uiState.charStatus == CharStatus.READY_TO_PUBLISH
        if (isReady) {
            Button(
                onClick = onToggleReady,
                enabled = uiState.canToggleReady,
                contentPadding = RAIL_BUTTON_PADDING,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Ready ✓", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        } else {
            OutlinedButton(
                onClick = onToggleReady,
                enabled = uiState.canToggleReady,
                contentPadding = RAIL_BUTTON_PADDING,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Ready", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
        OutlinedButton(
            onClick = onOpenPublishQueue,
            contentPadding = RAIL_BUTTON_PADDING,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "PR (${uiState.readyCount})",
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
        }
        OutlinedButton(
            onClick = onSyncNow,
            enabled = if (uiState.drive.isLinked) !uiState.drive.isSyncing else hasChar,
            contentPadding = RAIL_BUTTON_PADDING,
            modifier = Modifier.fillMaxWidth(),
        ) {
            val syncLabel =
                when {
                    uiState.drive.isSyncing -> "Syncing"
                    uiState.drive.isLinked -> "Sync"
                    else -> "Export"
                }
            Text(syncLabel, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
        OutlinedButton(
            onClick = onOpenSettings,
            contentPadding = RAIL_BUTTON_PADDING,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (uiState.settings.hasGitHubPat) "PAT ✓" else "Settings", maxLines = 1)
        }
    }
}

@Composable
private fun RailToolButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
) {
    if (selected) {
        Button(
            onClick = onClick,
            enabled = enabled,
            contentPadding = RAIL_BUTTON_PADDING,
            modifier = modifier,
        ) {
            Text(label, maxLines = 1)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            contentPadding = RAIL_BUTTON_PADDING,
            modifier = modifier,
        ) {
            Text(label, maxLines = 1)
        }
    }
}

@Composable
private fun GuideControlsMenuContent(
    guides: GuideConfig,
    onUpdateGuides: ((GuideConfig) -> GuideConfig) -> Unit,
) {
    Column(
        modifier = Modifier.width(220.dp).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("Canvas Guides", style = MaterialTheme.typography.titleSmall)
        GuideCheckboxRow(
            label = "米字格 (Mi-Zi-Ge)",
            checked = guides.showMiZiGe,
            onCheckedChange = { checked -> onUpdateGuides { it.copy(showMiZiGe = checked) } },
        )
        GuideCheckboxRow(
            label = "九宮格 (Jiu-Gong-Ge)",
            checked = guides.showJiuGongGe,
            onCheckedChange = { checked -> onUpdateGuides { it.copy(showJiuGongGe = checked) } },
        )
        GuideCheckboxRow(
            label = "Concentric Boxes",
            checked = guides.showConcentricBoxes,
            onCheckedChange = { checked -> onUpdateGuides { it.copy(showConcentricBoxes = checked) } },
        )
        Text(
            text = "Opacity ${(guides.opacity * 100).roundToInt()}%",
            style = MaterialTheme.typography.labelSmall,
        )
        Slider(
            value = guides.opacity,
            onValueChange = { value -> onUpdateGuides { it.copy(opacity = value) } },
            valueRange = 0.05f..0.9f,
        )
    }
}

@Composable
private fun GuideCheckboxRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(text = label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun UnderlayControlsMenuContent(
    underlay: UnderlayConfig,
    characterText: String,
    existingStrokeCount: Int,
    canAutoTrace: Boolean,
    callbacks: UnderlayCallbacks,
    onDismiss: () -> Unit,
) {
    var confirmReplaceExisting by remember(underlay.photoPath, existingStrokeCount) { mutableStateOf(false) }

    Column(
        modifier = Modifier.width(264.dp).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("Scanned Underlay ($characterText)", style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PanelTabButton(
                label = "Off",
                selected = !underlay.enabled,
                onClick = { callbacks.onUpdateUnderlay { it.copy(enabled = false) } },
                modifier = Modifier.weight(1f),
            )
            PanelTabButton(
                label = "Show",
                selected = underlay.enabled,
                onClick = { callbacks.onUpdateUnderlay { it.copy(enabled = true) } },
                modifier = Modifier.weight(1f),
            )
        }

        if (underlay.isLoadingScan) {
            Text(
                text = "Loading scanned PNG from GitHub...",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (underlay.loadErrorMessage != null) {
            Text(
                text = underlay.loadErrorMessage,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else if (underlay.photoPath == null) {
            Text(
                text = "No reference image loaded for $characterText.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = callbacks.onReloadScanClick,
                enabled = !underlay.isLoadingScan,
                contentPadding = RAIL_BUTTON_PADDING,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = "Reload Scan",
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = {
                    onDismiss()
                    callbacks.onPickPhotoClick()
                },
                contentPadding = RAIL_BUTTON_PADDING,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = if (underlay.photoPath != null) "Pick Local" else "Pick Photo",
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (underlay.isEffectivelyActive) {
            if (confirmReplaceExisting && existingStrokeCount > 0) {
                Text(
                    text = "Replace $existingStrokeCount existing stroke(s) with auto-traced strokes?",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = {
                            confirmReplaceExisting = false
                            onDismiss()
                            callbacks.onAutoTraceClick()
                        },
                        enabled = canAutoTrace && !underlay.isAutoTracing && !underlay.isLoadingScan,
                        contentPadding = RAIL_BUTTON_PADDING,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Replace", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { confirmReplaceExisting = false },
                        contentPadding = RAIL_BUTTON_PADDING,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Cancel", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            } else {
                Button(
                    onClick = {
                        if (existingStrokeCount > 0) {
                            confirmReplaceExisting = true
                        } else {
                            onDismiss()
                            callbacks.onAutoTraceClick()
                        }
                    },
                    enabled = canAutoTrace && !underlay.isAutoTracing && !underlay.isLoadingScan,
                    contentPadding = RAIL_BUTTON_PADDING,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (underlay.isAutoTracing) "Auto-Tracing..." else "Auto-Trace Strokes",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }
        }

        if (underlay.isEffectivelyActive) {
            Text(
                text = "Opacity ${(underlay.opacity * 100).roundToInt()}%",
                style = MaterialTheme.typography.labelSmall,
            )
            Slider(
                value = underlay.opacity,
                onValueChange = { value -> callbacks.onUpdateUnderlay { it.copy(opacity = value) } },
                valueRange = UnderlayConfig.MIN_OPACITY..UnderlayConfig.MAX_OPACITY,
            )

            Text(
                text = "Scale ${(underlay.scale * 100).roundToInt()}%",
                style = MaterialTheme.typography.labelSmall,
            )
            Slider(
                value = underlay.scale,
                onValueChange = { value -> callbacks.onUpdateUnderlay { it.copy(scale = value) } },
                valueRange = UnderlayConfig.MIN_SCALE..UnderlayConfig.MAX_SCALE,
            )

            Text(
                text = "Offset X ${underlay.offsetX.roundToInt()}",
                style = MaterialTheme.typography.labelSmall,
            )
            Slider(
                value = underlay.offsetX,
                onValueChange = { value -> callbacks.onUpdateUnderlay { it.copy(offsetX = value) } },
                valueRange = -UnderlayConfig.MAX_OFFSET..UnderlayConfig.MAX_OFFSET,
            )

            Text(
                text = "Offset Y ${underlay.offsetY.roundToInt()}",
                style = MaterialTheme.typography.labelSmall,
            )
            Slider(
                value = underlay.offsetY,
                onValueChange = { value -> callbacks.onUpdateUnderlay { it.copy(offsetY = value) } },
                valueRange = -UnderlayConfig.MAX_OFFSET..UnderlayConfig.MAX_OFFSET,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = callbacks.onClearPhoto,
                    contentPadding = RAIL_BUTTON_PADDING,
                ) {
                    Text(
                        text = "Clear",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                TextButton(
                    onClick = {
                        callbacks.onUpdateUnderlay {
                            it.copy(
                                scale = UnderlayConfig.DEFAULT_SCALE,
                                offsetX = 0f,
                                offsetY = 0f,
                            )
                        }
                    },
                    contentPadding = RAIL_BUTTON_PADDING,
                ) {
                    Text(
                        text = "Reset Position",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        } else if (underlay.photoPath != null) {
            TextButton(
                onClick = callbacks.onClearPhoto,
                contentPadding = RAIL_BUTTON_PADDING,
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(
                    text = "Clear",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun CenterCanvasStage(
    uiState: EditorUiState,
    panelVisible: Boolean,
    highlightSelectionInDrawMode: Boolean,
    isSpacePanPressed: Boolean,
    onOpenCharPicker: () -> Unit,
    onOpenBrowserTab: () -> Unit,
    onUpdateViewport: ((CanvasViewport) -> CanvasViewport) -> Unit,
    onResetViewport: () -> Unit,
    onStrokeCommitted: (List<Pt>) -> Unit,
    onSelectStroke: (Int?, Int?) -> Unit,
    onToggleStrokeSelection: (Int, Boolean) -> Unit,
    onBeginTransform: () -> Unit,
    onPreviewTransform: (TransformHandle, Double, Double, Double, Double) -> Unit,
    onCommitTransform: () -> Unit,
    onCancelTransform: () -> Unit,
    onBeginNodeDrag: (Int, Int) -> Unit,
    onPreviewMoveNode: (Int, Int, Pt) -> Unit,
    onCommitNodeDrag: () -> Unit,
    onCancelNodeDrag: () -> Unit,
    onInsertNodeOnCurve: (Int, Int, Pt) -> Unit,
    onDeleteSelectedNodeOrStroke: () -> Unit,
    onSelectStrokesByLasso: (Set<Int>, Boolean) -> Unit,
    onSelectAllStrokes: () -> Unit,
    onOpenNumericTransform: () -> Unit,
    onShowAllStrokes: () -> Unit,
    onToggleRightPanel: () -> Unit,
    onCanvasGestureActiveChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.background(MaterialTheme.colorScheme.background).padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val stageHeader =
                if (uiState.hasSelectedCharacter) {
                    "${uiState.character.text}  ${uiState.character.code}"
                } else {
                    "No character selected"
                }
            Text(
                text = stageHeader,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (uiState.hasSelectedCharacter && uiState.hiddenStrokeIndices.isNotEmpty()) {
                    TextButton(
                        onClick = onShowAllStrokes,
                        enabled = !uiState.isTransientEditActive,
                    ) {
                        Text("${uiState.hiddenStrokeIndices.size} hidden")
                    }
                }
                if (uiState.hasSelectedCharacter) {
                    TextButton(
                        onClick = onResetViewport,
                        enabled = uiState.viewport.zoom > 1.01f,
                    ) {
                        Text("${(uiState.viewport.zoom * 100).roundToInt()}%")
                    }
                }
                TextButton(onClick = onToggleRightPanel) {
                    Text(if (panelVisible) "Hide Panel" else "Show Panel")
                }
            }
        }

        if (!uiState.hasSelectedCharacter) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    color = StudioPalette.PaperLight,
                    tonalElevation = 1.dp,
                    shadowElevation = 2.dp,
                    modifier = Modifier.padding(16.dp).widthIn(max = 340.dp).fillMaxWidth(),
                ) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = if (uiState.isLoadingRemote) "Loading Character..." else "Select a Character",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text =
                                "Choose a character from the dialog or Browser panel. " +
                                    "Existing drafts and GitHub assets load automatically; " +
                                    "new characters open blank and ready to draw.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = onOpenCharPicker,
                                enabled = !uiState.isLoadingRemote,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Choose Character", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                onClick = onOpenBrowserTab,
                                enabled = !uiState.isLoadingRemote,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Browse", maxLines = 1)
                            }
                        }
                    }
                }
            }
            return
        }

        when (uiState.activeTool) {
            EditorTool.NODES ->
                NodeEditContextBar(
                    uiState = uiState,
                    onDeleteSelectedNodeOrStroke = onDeleteSelectedNodeOrStroke,
                )
            EditorTool.SELECT -> {
                val visibleCount =
                    uiState.activeGlyph.strokes.indices
                        .count { it !in uiState.hiddenStrokeIndices }
                SelectContextBar(
                    selectedCount = uiState.selectedStrokeIndices.size,
                    visibleCount = visibleCount,
                    hasHiddenStrokes = uiState.hiddenStrokeIndices.isNotEmpty(),
                    enabled = !uiState.isTransientEditActive,
                    onSelectAll = onSelectAllStrokes,
                    onOpenNumericTransform = onOpenNumericTransform,
                    onDeleteSelected = onDeleteSelectedNodeOrStroke,
                )
            }
            EditorTool.DRAW -> Unit
        }

        BoxWithConstraints(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            val stageSide = minOf(maxWidth, maxHeight)
            CalligraphyCanvas(
                strokes = uiState.displayStrokes,
                activeTool = uiState.activeTool,
                selectedStrokeIndices = uiState.selectedStrokeIndices,
                selectedNodeIndex = uiState.selectedNodeIndex,
                selectedStrokesBounds = uiState.selectedStrokesBounds,
                isNodeDragActive = uiState.activeNodeDrag != null,
                isSpacePanPressed = isSpacePanPressed,
                ghostOverlayDots = uiState.ghostOverlayDots,
                guides = uiState.guides,
                viewport = uiState.viewport,
                onUpdateViewport = onUpdateViewport,
                onStrokeCommitted = onStrokeCommitted,
                onSelectStroke = onSelectStroke,
                onToggleStrokeSelection = onToggleStrokeSelection,
                onBeginTransform = onBeginTransform,
                onPreviewTransform = onPreviewTransform,
                onCommitTransform = onCommitTransform,
                onCancelTransform = onCancelTransform,
                onBeginNodeDrag = onBeginNodeDrag,
                onPreviewMoveNode = onPreviewMoveNode,
                onCommitNodeDrag = onCommitNodeDrag,
                onCancelNodeDrag = onCancelNodeDrag,
                onInsertNodeOnCurve = onInsertNodeOnCurve,
                underlay = uiState.underlay,
                showStrokePoints = uiState.showStrokePoints,
                hiddenStrokeIndices = uiState.hiddenStrokeIndices,
                alwaysHighlightSelection = highlightSelectionInDrawMode,
                onSelectStrokesByLasso = onSelectStrokesByLasso,
                onCanvasGestureActiveChanged = onCanvasGestureActiveChanged,
                modifier = Modifier.size(stageSide),
            )
        }
    }
}

@Composable
private fun SelectContextBar(
    selectedCount: Int,
    visibleCount: Int,
    hasHiddenStrokes: Boolean,
    enabled: Boolean,
    onSelectAll: () -> Unit,
    onOpenNumericTransform: () -> Unit,
    onDeleteSelected: () -> Unit,
) {
    val allLabel = if (hasHiddenStrokes) "Visible ($selectedCount)" else "Whole glyph ($selectedCount)"
    val statusText =
        when {
            visibleCount == 0 -> "Draw strokes first to select or transform"
            selectedCount == 0 -> "Tap stroke, drag lasso, or tap All"
            selectedCount == visibleCount && visibleCount > 1 -> "$allLabel · Drag box or handles"
            selectedCount == 1 -> "1 stroke selected · Drag box or handles"
            else -> "$selectedCount strokes selected · Drag box or handles"
        }
    Row(
        modifier = Modifier.fillMaxWidth().height(48.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (visibleCount > 0 && selectedCount < visibleCount) {
                TextButton(
                    onClick = onSelectAll,
                    enabled = enabled,
                    contentPadding = RAIL_BUTTON_PADDING,
                    modifier = Modifier.defaultMinSize(minWidth = 1.dp),
                ) {
                    Text("All", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                }
            }
            if (visibleCount > 0) {
                TextButton(
                    onClick = onOpenNumericTransform,
                    enabled = enabled,
                    contentPadding = RAIL_BUTTON_PADDING,
                    modifier = Modifier.defaultMinSize(minWidth = 1.dp),
                ) {
                    Text("Exact...", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                }
            }
            if (selectedCount > 0) {
                TextButton(
                    onClick = onDeleteSelected,
                    enabled = enabled,
                    contentPadding = RAIL_BUTTON_PADDING,
                    modifier = Modifier.defaultMinSize(minWidth = 1.dp),
                ) {
                    Text(
                        text = if (selectedCount == 1) "Delete" else "Del ($selectedCount)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun NodeEditContextBar(
    uiState: EditorUiState,
    onDeleteSelectedNodeOrStroke: () -> Unit,
) {
    val selectedStroke = uiState.selectedStroke
    val selectedNode = uiState.selectedNode
    val statusText =
        when {
            selectedStroke == null -> "Tap a stroke to edit its nodes"
            selectedNode != null ->
                "Stroke #${(uiState.selectedStrokeIndex ?: 0) + 1} · " +
                    "Node #${(uiState.selectedNodeIndex ?: 0) + 1} (${selectedNode.x}, ${selectedNode.y})"
            else ->
                "Stroke #${(uiState.selectedStrokeIndex ?: 0) + 1} (${selectedStroke.dots.size} pts) · " +
                    "Drag a node or tap curve to insert"
        }

    Row(
        modifier = Modifier.fillMaxWidth().height(48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selectedStroke != null) {
            TextButton(onClick = onDeleteSelectedNodeOrStroke) {
                Text(
                    text = if (uiState.deletesWholeStrokeOnDelete) "Delete Stroke" else "Delete Node",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun RightStudioPanel(
    uiState: EditorUiState,
    activeTab: RightPanelTab,
    touchGuard: CanvasTouchGuard,
    onSelectTab: (RightPanelTab) -> Unit,
    onAutoTraceUnderlay: () -> Unit,
    onPreviewSimplify: (Double) -> Unit,
    onCommitSimplify: () -> Unit,
    onCancelSimplify: () -> Unit,
    onPruneSafestPoint: () -> Unit,
    onOptimizeAllStrokes: () -> Unit,
    onSelectAllStrokes: () -> Unit,
    onNudgeSelection: (Int, Int) -> Unit,
    onApplyNumericTransform: (Int, Int, Double, Double, Double) -> Unit,
    onOpenNumericTransform: () -> Unit,
    onToggleGlyphTag: (GlyphTag) -> Unit,
    onSelectGlyph: (Int) -> Unit,
    onAddGlyph: () -> Unit,
    onDuplicateGlyph: () -> Unit,
    onDeleteGlyph: () -> Unit,
    onToggleBackground: () -> Unit,
    onOpenOrCreateCharacter: (String) -> Boolean,
    onLoadFromGitHub: (String) -> Boolean,
    onOpenDraft: (String) -> Unit,
    onDeleteDraft: (String) -> Unit,
    browserCallbacks: BrowserCallbacks,
    strokeListCallbacks: StrokeListCallbacks,
    onBrowserSearchFocusChanged: (Boolean) -> Unit,
    onImportComponent: () -> Unit,
    onImportJson: () -> Unit,
    onExportJson: () -> Unit,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier =
            modifier.pointerInput(touchGuard) {
                val blockedPointerIds = mutableSetOf<PointerId>()
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val blockedNow = touchGuard.isBlocked(SystemClock.uptimeMillis())
                        for (change in event.changes) {
                            if (blockedNow) {
                                if (change.pressed) {
                                    blockedPointerIds.add(change.id)
                                } else {
                                    blockedPointerIds.remove(change.id)
                                }
                                change.consume()
                            } else if (change.id in blockedPointerIds) {
                                change.consume()
                                if (!change.pressed) {
                                    blockedPointerIds.remove(change.id)
                                }
                            }
                        }
                    }
                }
            },
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text =
                        if (uiState.hasSelectedCharacter) {
                            "${uiState.character.text} ${uiState.character.code}"
                        } else {
                            "CharEditor"
                        },
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (uiState.hasSelectedCharacter) {
                    AssistChip(
                        onClick = {},
                        enabled = false,
                        label = { Text(uiState.charStatus.displayLabel(), maxLines = 1) },
                    )
                }
                TextButton(onClick = onCollapse) {
                    Text("×")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PanelTabButton(
                    label = "Inspect",
                    selected = activeTab == RightPanelTab.INSPECT,
                    onClick = { onSelectTab(RightPanelTab.INSPECT) },
                    modifier = Modifier.weight(1f),
                )
                PanelTabButton(
                    label = "Strokes",
                    selected = activeTab == RightPanelTab.STROKES,
                    onClick = { onSelectTab(RightPanelTab.STROKES) },
                    modifier = Modifier.weight(1f),
                )
                PanelTabButton(
                    label = "Browser",
                    selected = activeTab == RightPanelTab.BROWSER,
                    onClick = { onSelectTab(RightPanelTab.BROWSER) },
                    modifier = Modifier.weight(1f),
                )
            }

            HorizontalDivider()

            when (activeTab) {
                RightPanelTab.INSPECT ->
                    if (!uiState.hasSelectedCharacter) {
                        Box(
                            modifier = Modifier.weight(1f).fillMaxWidth().padding(16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Select a character to inspect previews, optimize points, or edit tags.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        Column(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
                                    .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            val isTransientPreview = uiState.isTransientEditActive
                            GlyphVariantBar(
                                glyphs = uiState.character.glyphs,
                                activeGlyphIndex = uiState.activeGlyphIndex,
                                enabled = !isTransientPreview,
                                onSelectGlyph = onSelectGlyph,
                                onAddGlyph = onAddGlyph,
                                onDuplicateGlyph = onDuplicateGlyph,
                                onDeleteGlyph = onDeleteGlyph,
                            )

                            HorizontalDivider()

                            PreviewStrip(
                                strokes = uiState.displayStrokes,
                                darkBackground = uiState.darkPreviewBackground,
                                onToggleBackground = onToggleBackground,
                            )

                            HorizontalDivider()

                            val selectedStroke = uiState.selectedStroke
                            val selectedCount = uiState.selectedStrokeIndices.size
                            val visibleStrokeCount =
                                uiState.activeGlyph.strokes.indices
                                    .count { it !in uiState.hiddenStrokeIndices }
                            if (selectedStroke != null) {
                                SimplifyBar(
                                    baselinePointCount = uiState.simplifyBaselinePointCount,
                                    currentStrokeDots = selectedStroke.dots,
                                    maxErrorPx = uiState.effectiveSimplifyError,
                                    tolerance = uiState.effectiveSimplifyTolerance,
                                    hasRawDetailRecovery = uiState.hasRawDetailRecovery,
                                    isTransientPreview = isTransientPreview,
                                    onToleranceChange = onPreviewSimplify,
                                    onToleranceCommit = onCommitSimplify,
                                    onCancelPreview = onCancelSimplify,
                                    onPruneSafestPoint = onPruneSafestPoint,
                                )

                                HorizontalDivider()
                            }

                            if (visibleStrokeCount > 0) {
                                val hasHidden = uiState.hiddenStrokeIndices.isNotEmpty()
                                val wholeTargetNoun = if (hasHidden) "Visible Strokes" else "Whole Glyph"
                                val isNodeTarget = selectedStroke != null && uiState.selectedNode != null
                                val targetLabel =
                                    when {
                                        isNodeTarget -> "Nudge Node #${(uiState.selectedNodeIndex ?: 0) + 1}"
                                        selectedStroke != null -> "Stroke #${(uiState.selectedStrokeIndex ?: 0) + 1}"
                                        selectedCount > 1 ->
                                            if (selectedCount == visibleStrokeCount) {
                                                "$wholeTargetNoun ($selectedCount)"
                                            } else {
                                                "$selectedCount Strokes"
                                            }
                                        else -> wholeTargetNoun
                                    }
                                NudgePad(
                                    targetLabel = targetLabel,
                                    enabled = !isTransientPreview,
                                    onNudge = onNudgeSelection,
                                    onScale =
                                        if (isNodeTarget) {
                                            null
                                        } else {
                                            { pct -> onApplyNumericTransform(0, 0, pct, pct, 0.0) }
                                        },
                                    onRotate =
                                        if (isNodeTarget) {
                                            null
                                        } else {
                                            { deg -> onApplyNumericTransform(0, 0, 100.0, 100.0, deg) }
                                        },
                                    onOpenNumericTransform = if (isNodeTarget) null else onOpenNumericTransform,
                                )
                                if (selectedCount < visibleStrokeCount || uiState.activeTool != EditorTool.SELECT) {
                                    OutlinedButton(
                                        onClick = onSelectAllStrokes,
                                        enabled = !isTransientPreview,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = "Select $wholeTargetNoun on Canvas",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            } else {
                                Text(
                                    text = "Draw a stroke to optimize points or transform",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (uiState.activeGlyph.strokes.isEmpty() && uiState.underlay.isEffectivelyActive) {
                                    Button(
                                        onClick = onAutoTraceUnderlay,
                                        enabled =
                                            !isTransientPreview && !uiState.underlay.isAutoTracing && !uiState.underlay.isLoadingScan,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = if (uiState.underlay.isAutoTracing) "Auto-Tracing..." else "Auto-Trace Underlay",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }

                            if (uiState.activeGlyph.strokes.isNotEmpty()) {
                                val hasOptimizableVisible =
                                    uiState.activeGlyph.strokes.indices.any { idx ->
                                        idx !in uiState.hiddenStrokeIndices &&
                                            uiState.activeGlyph.strokes[idx]
                                                .dots.size > 2
                                    }
                                val optimizeLabel =
                                    if (uiState.hiddenStrokeIndices.isEmpty()) {
                                        "Optimize All Strokes"
                                    } else {
                                        "Optimize Visible Strokes"
                                    }
                                OutlinedButton(
                                    onClick = onOptimizeAllStrokes,
                                    enabled = !isTransientPreview && hasOptimizableVisible,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(optimizeLabel, maxLines = 1)
                                }
                            }

                            HorizontalDivider()

                            TagPanel(
                                tags = uiState.activeGlyph.tags,
                                enabled = !isTransientPreview,
                                onToggleTag = onToggleGlyphTag,
                            )

                            HorizontalDivider()

                            OutlinedButton(
                                onClick = onImportComponent,
                                enabled = !isTransientPreview,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Import Component / Radical", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = onImportJson,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Import JSON", maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = onExportJson,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Export JSON", maxLines = 1)
                                }
                            }
                        }
                    }
                RightPanelTab.STROKES ->
                    if (!uiState.hasSelectedCharacter) {
                        Box(
                            modifier = Modifier.weight(1f).fillMaxWidth().padding(16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Select a character to view or reorder strokes.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        StrokeListPanel(
                            strokes = uiState.displayStrokes,
                            selectedStrokeIndices = uiState.selectedStrokeIndices,
                            hiddenStrokeIndices = uiState.hiddenStrokeIndices,
                            darkBackground = uiState.darkPreviewBackground,
                            enabled = !uiState.isTransientEditActive,
                            callbacks = strokeListCallbacks,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        )
                    }
                RightPanelTab.BROWSER ->
                    CharacterBrowserPanel(
                        browserState = uiState.browser,
                        drafts = uiState.drafts,
                        currentCode = if (uiState.hasSelectedCharacter) uiState.character.code else "",
                        isLoadingRemote = uiState.isLoadingRemote,
                        onOpenOrCreateCharacter = onOpenOrCreateCharacter,
                        onLoadFromGitHub = onLoadFromGitHub,
                        onOpenDraft = onOpenDraft,
                        onDeleteDraft = onDeleteDraft,
                        onSyncGitHubIndex = browserCallbacks.onSyncGitHubIndex,
                        onSyncFullZipIndex = browserCallbacks.onSyncFullZipIndex,
                        onImportWordListClick = browserCallbacks.onImportWordListClick,
                        onSearchFocusChanged = onBrowserSearchFocusChanged,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
            }
        }
    }
}

@Composable
private fun PanelTabButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val padding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
    if (selected) {
        Button(
            onClick = onClick,
            contentPadding = padding,
            modifier = modifier,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            contentPadding = padding,
            modifier = modifier,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
