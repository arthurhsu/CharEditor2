package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.resomi.chareditor.data.drive.DriveTokenProvider
import com.resomi.chareditor.data.drive.DriveTokenResult
import com.resomi.chareditor.data.github.AnimCjkClient
import com.resomi.chareditor.data.github.GitHubAssetFetchResult
import com.resomi.chareditor.data.github.GitHubPatDiagnosticsClient
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubRawFetchResult
import com.resomi.chareditor.data.github.OkHttpGitHubRawClient
import com.resomi.chareditor.data.github.PatDiagnosticReport
import com.resomi.chareditor.data.github.StrokeGuideFetchResult
import com.resomi.chareditor.data.local.GitHubPatStore
import com.resomi.chareditor.data.local.PatReadResult
import com.resomi.chareditor.data.local.StrokeGuideStore
import com.resomi.chareditor.data.local.UnderlayStore
import com.resomi.chareditor.data.repository.BatchPublishOutcome
import com.resomi.chareditor.data.repository.BatchPublishRepository
import com.resomi.chareditor.data.repository.CachedFetchOutcome
import com.resomi.chareditor.data.repository.CorruptedDraftException
import com.resomi.chareditor.data.repository.DriveConflictChoice
import com.resomi.chareditor.data.repository.DriveConflictItem
import com.resomi.chareditor.data.repository.DriveSyncRepository
import com.resomi.chareditor.data.repository.FullZipSyncOutcome
import com.resomi.chareditor.data.repository.GitHubIndexRepository
import com.resomi.chareditor.data.repository.IndexSyncOutcome
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.data.repository.WordPriorityRepository
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.history.EditorSnapshot
import com.resomi.chareditor.domain.math.AnimCjkSvgParser
import com.resomi.chareditor.domain.math.BinaryInkMask
import com.resomi.chareditor.domain.math.PointD
import com.resomi.chareditor.domain.math.StrokeOrderMath
import com.resomi.chareditor.domain.math.StrokeSimplifier
import com.resomi.chareditor.domain.math.TransformMath
import com.resomi.chareditor.domain.math.UnderlayAutoTracer
import com.resomi.chareditor.domain.math.UnderlayFrame
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.GlyphTag
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.domain.model.deduplicateAdjacent
import com.resomi.chareditor.ui.browser.ComponentImportUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

class EditorViewModel(
    private val draftRepository: LocalDraftRepository,
    private val gitHubRawClient: GitHubRawClient = OkHttpGitHubRawClient(),
    private val gitHubIndexRepository: GitHubIndexRepository? = null,
    private val wordPriorityRepository: WordPriorityRepository? = null,
    private val patStore: GitHubPatStore? = null,
    private val patDiagnosticsClient: GitHubPatDiagnosticsClient? = null,
    private val batchPublishRepository: BatchPublishRepository? = null,
    private val driveSyncRepository: DriveSyncRepository? = null,
    private val driveTokenProvider: DriveTokenProvider? = null,
    private val underlayStore: UnderlayStore? = null,
    private val animCjkClient: AnimCjkClient? = null,
    private val strokeGuideStore: StrokeGuideStore? = null,
    private val inkMaskExtractor: (File) -> BinaryInkMask? = { UnderlayMaskExtractor.extractInkMask(it) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val dbMutex = Mutex()
    private val patMutex = Mutex()
    private val underlayMutex = Mutex()
    private val _uiState = MutableStateFlow(EditorUiState())
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    private var remoteLoadJob: Job? = null
    private var indexSyncJob: Job? = null
    private var patTestJob: Job? = null
    private var publishJob: Job? = null
    private var reconcileJob: Job? = null
    private var driveSyncJob: Job? = null
    private var foregroundSyncJob: Job? = null
    private var underlayLoadJob: Job? = null
    private var autoTraceJob: Job? = null
    private var componentLoadJob: Job? = null
    private var pendingConflictAfterConsent: Pair<DriveConflictItem, DriveConflictChoice>? = null
    private var patTestVersion: Long = 0L
    private var navigationVersion: Long = 0L
    private var underlayOpVersion: Long = 0L
    private var autoTraceVersion: Long = 0L
    private var componentLoadVersion: Long = 0L
    private var hasAttemptedStartupIndexSync: Boolean = false
    private var notifyOnActiveIndexSync: Boolean = false
    private val missingRemoteScans = HashSet<String>()
    private val suppressedAutoScans = HashSet<String>()
    private val missingStrokeGuides: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()

    init {
        viewModelScope.launch {
            draftRepository.observeDrafts().collect { drafts ->
                _uiState.update { state ->
                    if (!state.hasSelectedCharacter) {
                        return@update state.copy(drafts = drafts)
                    }
                    val currentDraft = drafts.firstOrNull { it.code == state.character.code }
                    val viewingUneditedRemote = state.charStatus == CharStatus.PUBLISHED && !state.hasLocalEdits
                    val nextStatus =
                        when {
                            viewingUneditedRemote -> CharStatus.PUBLISHED
                            currentDraft != null -> currentDraft.status
                            else -> CharStatus.DRAFT
                        }
                    state.copy(
                        drafts = drafts,
                        charStatus = nextStatus,
                        isPersistedDraft = !viewingUneditedRemote && currentDraft != null,
                    )
                }
            }
        }
        wordPriorityRepository?.let { repo ->
            viewModelScope.launch {
                repo.observePriorities().collect { priorities ->
                    _uiState.update { it.copy(browser = it.browser.copy(priorities = priorities)) }
                }
            }
        }
        gitHubIndexRepository?.let { repo ->
            viewModelScope.launch {
                repo.observeSummaries().collect { cached ->
                    val indexed = cached.count { it.hasJson && it.tagsCsv != null }
                    val totalJson = cached.count { it.hasJson }
                    val assetOnly = cached.count { !it.hasJson && it.hasAssetPng }
                    _uiState.update {
                        it.copy(
                            browser =
                                it.browser.copy(
                                    cachedChars = cached,
                                    indexedGitHubCount = indexed,
                                    totalGitHubCount = totalJson,
                                    assetOnlyGitHubCount = assetOnly,
                                ),
                        )
                    }
                }
            }
        }
        patStore?.let { store ->
            viewModelScope.launch {
                store.hasPatFlow.collect { hasPat ->
                    _uiState.update { it.copy(settings = it.settings.copy(hasGitHubPat = hasPat)) }
                }
            }
        }
        batchPublishRepository?.let { repo ->
            viewModelScope.launch {
                repo.observeActiveBatches().collect { batches ->
                    _uiState.update { it.copy(publish = it.publish.copy(activeBatches = batches)) }
                }
            }
        }
        driveSyncRepository?.let { repo ->
            viewModelScope.launch {
                repo.drivePrefsFlow.collect { prefs ->
                    _uiState.update { it.copy(drive = it.drive.copy(isLinked = prefs.linked)) }
                }
            }
        }
    }

    private fun cancelInFlightRemoteLoad(): Long {
        remoteLoadJob?.cancel()
        remoteLoadJob = null
        navigationVersion++
        _uiState.update { if (it.isLoadingRemote) it.copy(isLoadingRemote = false) else it }
        return navigationVersion
    }

    fun updateViewport(transform: (CanvasViewport) -> CanvasViewport) {
        _uiState.update { state -> state.copy(viewport = transform(state.viewport).clamped()) }
    }

    fun resetViewport() {
        _uiState.update { it.copy(viewport = CanvasViewport()) }
    }

    fun updateGuides(transform: (GuideConfig) -> GuideConfig) {
        _uiState.update { state ->
            val updated = transform(state.guides)
            state.copy(guides = updated.copy(opacity = updated.opacity.coerceIn(0.05f, 1f)))
        }
    }

    fun toggleShowStrokePoints() {
        _uiState.update { state ->
            state.copy(showStrokePoints = !state.showStrokePoints)
        }
    }

    private fun cancelInFlightUnderlayLoad(): Long {
        cancelInFlightAutoTrace()
        underlayLoadJob?.cancel()
        underlayLoadJob = null
        val nextVersion = ++underlayOpVersion
        _uiState.update { cur ->
            if (cur.underlay.isLoadingScan || cur.underlay.isAutoTracing) {
                cur.copy(underlay = cur.underlay.copy(isLoadingScan = false, isAutoTracing = false))
            } else {
                cur
            }
        }
        return nextVersion
    }

    fun updateUnderlay(transform: (UnderlayConfig) -> UnderlayConfig) {
        var codeToRefresh: String? = null
        _uiState.update { state ->
            val updated = transform(state.underlay).clamped()
            val becameEnabled = !state.underlay.enabled && updated.enabled
            codeToRefresh =
                if (becameEnabled &&
                    state.hasSelectedCharacter &&
                    state.underlay.photoPath == null &&
                    !state.underlay.isLoadingScan
                ) {
                    state.character.code
                } else {
                    null
                }
            state.copy(
                underlay =
                    updated.copy(
                        photoPath = state.underlay.photoPath,
                        photoVersion = state.underlay.photoVersion,
                        isLoadingScan = state.underlay.isLoadingScan,
                        isAutoTracing = state.underlay.isAutoTracing,
                        loadErrorMessage = state.underlay.loadErrorMessage,
                        loadErrorVersion = state.underlay.loadErrorVersion,
                    ),
            )
        }
        codeToRefresh?.let { code ->
            val text = _uiState.value.character.text
            loadUnderlayFor(code = code, text = text, forceRemote = false)
        }
    }

    /**
     * Copies a user-picked reference photo into persistent `filesDir/underlays/{CODE}.img`
     * scoped to the active character and activates the underlay.
     */
    fun importUnderlayPhoto(openStream: () -> InputStream?) {
        val store = underlayStore ?: return
        val snapshot = _uiState.value
        if (!snapshot.hasSelectedCharacter) return
        val targetCode = snapshot.character.code
        val targetText = snapshot.character.text
        val opVersion = cancelInFlightUnderlayLoad()
        underlayLoadJob =
            viewModelScope.launch {
                underlayMutex.withLock {
                    if (underlayOpVersion != opVersion) return@withLock
                    val savedFile =
                        try {
                            withContext(ioDispatcher) {
                                val stream =
                                    openStream()
                                        ?: throw IllegalStateException("Could not open selected image")
                                stream.use { store.savePhoto(targetCode, it) }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (underlayOpVersion == opVersion) {
                                _uiState.update { cur ->
                                    if (underlayOpVersion != opVersion) {
                                        cur
                                    } else {
                                        cur.copy(
                                            underlay = cur.underlay.copy(isLoadingScan = false),
                                            message = "Reference photo failed: ${e.message ?: "invalid image"}",
                                        )
                                    }
                                }
                            }
                            return@withLock
                        }
                    if (underlayOpVersion != opVersion) return@withLock
                    suppressedAutoScans.remove(targetCode)
                    _uiState.update { cur ->
                        if (underlayOpVersion != opVersion || !cur.hasSelectedCharacter || cur.character.code != targetCode) {
                            cur
                        } else {
                            cur.copy(
                                underlay =
                                    cur.underlay
                                        .copy(
                                            enabled = true,
                                            photoPath = savedFile.absolutePath,
                                            photoVersion = cur.underlay.photoVersion + 1L,
                                            scale = UnderlayConfig.DEFAULT_SCALE,
                                            offsetX = 0f,
                                            offsetY = 0f,
                                            isLoadingScan = false,
                                            loadErrorMessage = null,
                                        ).clamped(),
                                message = "Loaded reference photo for $targetText ($targetCode)",
                            )
                        }
                    }
                }
            }
    }

    /**
     * Explicitly downloads the scanned handwriting PNG (`assets/{firstHex}/{CODE}.png`) from
     * `arthurhsu/calligraphy`, replacing any local override and re-enabling the underlay.
     */
    fun reloadUnderlayScan() {
        val snapshot = _uiState.value
        if (!snapshot.hasSelectedCharacter) return
        loadUnderlayFor(
            code = snapshot.character.code,
            text = snapshot.character.text,
            forceRemote = true,
        )
    }

    /**
     * Automatically vectorizes the currently loaded underlay image into editable spline strokes
     * on the active glyph in one unified Undo step.
     */
    fun autoTraceUnderlay() {
        val snapshot = _uiState.value
        val photoPath = snapshot.underlay.photoPath
        if (!snapshot.hasSelectedCharacter ||
            !snapshot.underlay.isEffectivelyActive ||
            photoPath.isNullOrBlank() ||
            snapshot.isTransientEditActive ||
            snapshot.underlay.isLoadingScan ||
            snapshot.underlay.isAutoTracing
        ) {
            return
        }
        val targetCode = snapshot.character.code
        val targetGlyphIdx = snapshot.activeGlyphIndex
        val startSnapshot = snapshot.history.current
        val targetPhotoVersion = snapshot.underlay.photoVersion
        val clampedUnderlay = snapshot.underlay.clamped()
        val frame =
            UnderlayFrame(
                scale = clampedUnderlay.scale.toDouble(),
                offsetX = clampedUnderlay.offsetX.toDouble(),
                offsetY = clampedUnderlay.offsetY.toDouble(),
            )
        val opVersion = cancelInFlightAutoTrace()
        _uiState.update { cur ->
            if (!cur.hasSelectedCharacter || cur.character.code != targetCode) {
                cur
            } else {
                cur.copy(underlay = cur.underlay.copy(isAutoTracing = true))
            }
        }
        autoTraceJob =
            viewModelScope.launch {
                var nextCharacter: Character? = null
                try {
                    val mask =
                        underlayMutex.withLock {
                            if (autoTraceVersion != opVersion) return@launch
                            withContext(ioDispatcher) {
                                inkMaskExtractor(File(photoPath))
                            }
                        } ?: throw IllegalStateException("Could not decode underlay image")
                    val guideMedians = loadGuideMediansBestEffort(targetCode)
                    val tracedResult =
                        withContext(ioDispatcher) {
                            UnderlayAutoTracer.trace(mask = mask, frame = frame, guideMedians = guideMedians)
                        }
                    _uiState.update { cur ->
                        nextCharacter = null
                        if (autoTraceVersion != opVersion) {
                            return@update cur
                        }
                        if (!cur.hasSelectedCharacter ||
                            cur.character.code != targetCode ||
                            cur.activeGlyphIndex != targetGlyphIdx ||
                            cur.history.current != startSnapshot ||
                            cur.underlay.photoVersion != targetPhotoVersion ||
                            cur.isTransientEditActive
                        ) {
                            cur.copy(underlay = cur.underlay.copy(isAutoTracing = false))
                        } else if (tracedResult.strokes.isEmpty()) {
                            cur.copy(
                                underlay = cur.underlay.copy(isAutoTracing = false),
                                message = "No ink strokes detected in underlay image",
                            )
                        } else {
                            val (nextState, built) =
                                cur.withCommittedStrokes(
                                    updatedStrokes = tracedResult.strokes,
                                    selectedStrokeIndices = emptySet(),
                                    selectedNodeIndex = null,
                                )
                            nextCharacter = built
                            val count = tracedResult.strokes.size
                            val noun = if (count == 1) "stroke" else "strokes"
                            val suffix = if (tracedResult.usedGuide) " with stroke order" else ""
                            nextState.copy(
                                hiddenStrokeIndices = emptySet(),
                                underlay = nextState.underlay.copy(isAutoTracing = false),
                                message = "Auto-traced $count $noun$suffix (Undo to revert)",
                            )
                        }
                    }
                    nextCharacter?.let(::persistCharacterAsync)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update { cur ->
                        if (autoTraceVersion != opVersion) {
                            cur
                        } else {
                            cur.copy(
                                underlay = cur.underlay.copy(isAutoTracing = false),
                                message = "Auto-trace failed: ${e.message ?: "error"}",
                            )
                        }
                    }
                } finally {
                    _uiState.update { cur ->
                        if (autoTraceVersion == opVersion && cur.underlay.isAutoTracing) {
                            cur.copy(underlay = cur.underlay.copy(isAutoTracing = false))
                        } else {
                            cur
                        }
                    }
                }
            }
    }

    private suspend fun loadGuideMediansBestEffort(code: String): List<List<PointD>>? =
        withContext(ioDispatcher) {
            val cachedSvg =
                try {
                    strokeGuideStore?.loadGuideSvg(code)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            if (!cachedSvg.isNullOrBlank()) {
                val parsed = AnimCjkSvgParser.parseMedians(cachedSvg)
                if (parsed.isNotEmpty()) return@withContext parsed
            }
            if (code in missingStrokeGuides) return@withContext null
            val client = animCjkClient ?: return@withContext null
            val fetchResult =
                try {
                    client.fetchStrokeGuideSvg(code)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withContext null
                }
            when (fetchResult) {
                is StrokeGuideFetchResult.Found -> {
                    val parsed = AnimCjkSvgParser.parseMedians(fetchResult.svg)
                    if (parsed.isEmpty()) return@withContext null
                    try {
                        strokeGuideStore?.saveGuideSvg(code, fetchResult.svg)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Best-effort disk cache; still return parsed medians.
                    }
                    parsed
                }
                StrokeGuideFetchResult.NotFound -> {
                    missingStrokeGuides.add(code)
                    null
                }
                is StrokeGuideFetchResult.Error -> null
            }
        }

    private fun cancelInFlightAutoTrace(): Long {
        autoTraceVersion++
        autoTraceJob?.cancel()
        autoTraceJob = null
        _uiState.update { cur ->
            if (cur.underlay.isAutoTracing) {
                cur.copy(underlay = cur.underlay.copy(isAutoTracing = false))
            } else {
                cur
            }
        }
        return autoTraceVersion
    }

    fun clearUnderlayPhoto() {
        val store = underlayStore ?: return
        val snapshot = _uiState.value
        if (!snapshot.hasSelectedCharacter) return
        val targetCode = snapshot.character.code
        val opVersion = cancelInFlightUnderlayLoad()
        underlayLoadJob =
            viewModelScope.launch {
                underlayMutex.withLock {
                    if (underlayOpVersion != opVersion) return@withLock
                    try {
                        withContext(ioDispatcher) { store.deletePhoto(targetCode) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (underlayOpVersion == opVersion) {
                            _uiState.update { cur ->
                                if (underlayOpVersion != opVersion) {
                                    cur
                                } else {
                                    cur.copy(
                                        underlay = cur.underlay.copy(isLoadingScan = false),
                                        message = "Could not clear reference photo: ${e.message ?: "I/O error"}",
                                    )
                                }
                            }
                        }
                        return@withLock
                    }
                    if (underlayOpVersion != opVersion) return@withLock
                    suppressedAutoScans.add(targetCode)
                    _uiState.update { cur ->
                        if (underlayOpVersion != opVersion || !cur.hasSelectedCharacter || cur.character.code != targetCode) {
                            cur
                        } else {
                            cur.copy(
                                underlay =
                                    cur.underlay.copy(
                                        photoPath = null,
                                        photoVersion = cur.underlay.photoVersion + 1L,
                                        isLoadingScan = false,
                                        loadErrorMessage = null,
                                    ),
                            )
                        }
                    }
                }
            }
    }

    private fun refreshUnderlayPhotoFor(code: String) {
        val text = _uiState.value.character.text
        loadUnderlayFor(code = code, text = text, forceRemote = false)
    }

    private fun loadUnderlayFor(
        code: String,
        text: String,
        forceRemote: Boolean,
    ) {
        val store = underlayStore ?: return
        val opVersion = cancelInFlightUnderlayLoad()
        underlayLoadJob =
            viewModelScope.launch {
                try {
                    val indexRepo = gitHubIndexRepository
                    val isIndexSynced = indexRepo?.latestCommitSha != null
                    val expectedAssetSha =
                        if (isIndexSynced) {
                            indexRepo.getAssetBlobSha(code)
                        } else {
                            null
                        }
                    val (localFile, skipRemoteFetch) =
                        underlayMutex.withLock {
                            if (underlayOpVersion != opVersion) return@launch
                            if (forceRemote) {
                                missingRemoteScans.remove(code)
                                suppressedAutoScans.remove(code)
                                null to false
                            } else {
                                val (file, cachedSha) =
                                    try {
                                        withContext(ioDispatcher) {
                                            store.photoFileFor(code) to store.cachedSourceShaFor(code)
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        null to null
                                    }
                                // Only invalidate cached GitHub scans (non-null `.sha` sidecar); never wipe custom local photos.
                                val isStaleGitHubScan =
                                    file != null &&
                                        cachedSha != null &&
                                        isIndexSynced &&
                                        (expectedAssetSha == null || (cachedSha.isNotEmpty() && cachedSha != expectedAssetSha))
                                if (isStaleGitHubScan && expectedAssetSha == null) {
                                    runCatching { withContext(ioDispatcher) { store.deletePhoto(code) } }
                                    missingRemoteScans.add(code)
                                    null to true
                                } else {
                                    val reusableFile = if (isStaleGitHubScan) null else file
                                    val shouldSkip =
                                        reusableFile != null ||
                                            code in missingRemoteScans ||
                                            code in suppressedAutoScans ||
                                            !_uiState.value.underlay.enabled ||
                                            (isIndexSynced && expectedAssetSha == null)
                                    reusableFile to shouldSkip
                                }
                            }
                        }
                    if (!forceRemote && skipRemoteFetch) {
                        _uiState.update { cur ->
                            if (underlayOpVersion != opVersion || !cur.hasSelectedCharacter || cur.character.code != code) {
                                cur
                            } else {
                                cur.copy(
                                    underlay =
                                        cur.underlay.copy(
                                            photoPath = localFile?.absolutePath,
                                            photoVersion = cur.underlay.photoVersion + 1L,
                                            isLoadingScan = false,
                                            loadErrorMessage = null,
                                        ),
                                )
                            }
                        }
                        return@launch
                    }

                    _uiState.update { cur ->
                        if (underlayOpVersion != opVersion || !cur.hasSelectedCharacter || cur.character.code != code) {
                            cur
                        } else {
                            val clearStaleUnderlayError =
                                cur.message != null && cur.message == cur.underlay.loadErrorMessage
                            cur.copy(
                                underlay = cur.underlay.copy(isLoadingScan = true, loadErrorMessage = null),
                                message = if (clearStaleUnderlayError) null else cur.message,
                            )
                        }
                    }
                    val ref = gitHubIndexRepository?.latestCommitSha ?: GitHubRawClient.DEFAULT_BRANCH
                    val fetchResult =
                        try {
                            withContext(ioDispatcher) { gitHubRawClient.fetchAssetPng(code, ref = ref) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            GitHubAssetFetchResult.Error(e.message ?: "Network error")
                        }

                    val sourceShaToStore = expectedAssetSha ?: ""
                    underlayMutex.withLock {
                        if (underlayOpVersion != opVersion) return@withLock
                        var statusMessage: String? = null
                        var loadErrorMessage: String? = null
                        val savedFile =
                            when (fetchResult) {
                                is GitHubAssetFetchResult.Found ->
                                    try {
                                        withContext(ioDispatcher) {
                                            ByteArrayInputStream(fetchResult.bytes).use {
                                                store.savePhoto(code, it, sourceSha = sourceShaToStore)
                                            }
                                        }.also {
                                            if (forceRemote) {
                                                statusMessage = "Loaded scanned underlay for $text ($code)"
                                            }
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        val errorMsg =
                                            "Scanned PNG invalid for $text ($code): ${e.message ?: "decode error"}"
                                        statusMessage = errorMsg
                                        loadErrorMessage = errorMsg
                                        null
                                    }
                                GitHubAssetFetchResult.NotFound -> {
                                    missingRemoteScans.add(code)
                                    if (forceRemote) {
                                        statusMessage = "No scanned PNG found on GitHub for $text ($code)"
                                    }
                                    null
                                }
                                is GitHubAssetFetchResult.Error -> {
                                    val errorMsg = "Cannot load underlay for $text ($code): ${fetchResult.message}"
                                    statusMessage = errorMsg
                                    loadErrorMessage = errorMsg
                                    null
                                }
                            }
                        _uiState.update { cur ->
                            if (underlayOpVersion != opVersion || !cur.hasSelectedCharacter || cur.character.code != code) {
                                cur
                            } else {
                                val nextUnderlay =
                                    if (savedFile != null) {
                                        cur.underlay
                                            .copy(
                                                enabled = if (forceRemote) true else cur.underlay.enabled,
                                                photoPath = savedFile.absolutePath,
                                                photoVersion = cur.underlay.photoVersion + 1L,
                                                scale = if (forceRemote) UnderlayConfig.DEFAULT_SCALE else cur.underlay.scale,
                                                offsetX = if (forceRemote) 0f else cur.underlay.offsetX,
                                                offsetY = if (forceRemote) 0f else cur.underlay.offsetY,
                                                isLoadingScan = false,
                                                loadErrorMessage = null,
                                            ).clamped()
                                    } else {
                                        val nextPhotoPath = if (forceRemote) cur.underlay.photoPath else null
                                        val photoChanged = nextPhotoPath != cur.underlay.photoPath
                                        cur.underlay.copy(
                                            photoPath = nextPhotoPath,
                                            photoVersion =
                                                if (photoChanged) cur.underlay.photoVersion + 1L else cur.underlay.photoVersion,
                                            isLoadingScan = false,
                                            loadErrorMessage = loadErrorMessage,
                                            loadErrorVersion =
                                                if (loadErrorMessage != null) {
                                                    cur.underlay.loadErrorVersion + 1L
                                                } else {
                                                    cur.underlay.loadErrorVersion
                                                },
                                        )
                                    }
                                cur.copy(
                                    underlay = nextUnderlay,
                                    message = statusMessage ?: cur.message,
                                )
                            }
                        }
                    }
                } finally {
                    _uiState.update { cur ->
                        if (underlayOpVersion == opVersion && cur.underlay.isLoadingScan) {
                            cur.copy(underlay = cur.underlay.copy(isLoadingScan = false))
                        } else {
                            cur
                        }
                    }
                }
            }
    }

    fun togglePreviewBackground() {
        _uiState.update { it.copy(darkPreviewBackground = !it.darkPreviewBackground) }
    }

    fun toggleRightPanel(expanded: Boolean? = null) {
        _uiState.update { state ->
            val nextExpanded = expanded ?: !state.rightPanelExpanded
            state.copy(
                rightPanelExpanded = nextExpanded,
                simplifyPreview = if (nextExpanded) state.simplifyPreview else null,
            )
        }
    }

    fun toggleGlyphTag(tag: GlyphTag) {
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val activeIdx = cur.activeGlyphIndex
            val currentGlyph = cur.activeGlyph
            val updatedTags = GlyphTag.toggle(currentGlyph.tags, tag)
            if (updatedTags == currentGlyph.tags) return@update cur
            val updatedGlyph = currentGlyph.copy(tags = updatedTags)
            val updatedGlyphs =
                cur.character.glyphs.mapIndexed { idx, glyph ->
                    if (idx == activeIdx) updatedGlyph else glyph
                }
            val built = cur.character.copy(glyphs = updatedGlyphs)
            nextCharacter = built
            cur.copy(
                history = cur.history.push(EditorSnapshot(built, activeGlyphIndex = activeIdx)),
                hasLocalEdits = true,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                simplifyPreview = null,
            )
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun selectGlyph(index: Int) {
        cancelInFlightAutoTrace()
        _uiState.update { cur ->
            if (index !in cur.character.glyphs.indices || index == cur.activeGlyphIndex) return@update cur
            cur.copy(
                history = cur.history.withActiveGlyphIndex(index),
                selectedStrokeIndices = emptySet(),
                hiddenStrokeIndices = emptySet(),
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = null,
                simplifyTolerance = 0.0,
                lastSimplifyError = 0.0,
                simplifyPreview = null,
            )
        }
    }

    fun addGlyph() {
        cancelInFlightAutoTrace()
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val updatedGlyphs = cur.character.glyphs + Glyph()
            val nextIdx = updatedGlyphs.lastIndex
            val built = cur.character.copy(glyphs = updatedGlyphs)
            nextCharacter = built
            cur.copy(
                history = cur.history.push(EditorSnapshot(built, activeGlyphIndex = nextIdx)),
                hasLocalEdits = true,
                selectedStrokeIndices = emptySet(),
                hiddenStrokeIndices = emptySet(),
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = null,
                simplifyTolerance = 0.0,
                lastSimplifyError = 0.0,
                simplifyPreview = null,
            )
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun duplicateActiveGlyph() {
        cancelInFlightAutoTrace()
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val source = cur.activeGlyph
            val copy = Glyph(tags = source.tags.toList(), strokes = source.strokes.toList())
            val updatedGlyphs = cur.character.glyphs + copy
            val nextIdx = updatedGlyphs.lastIndex
            val built = cur.character.copy(glyphs = updatedGlyphs)
            nextCharacter = built
            cur.copy(
                history = cur.history.push(EditorSnapshot(built, activeGlyphIndex = nextIdx)),
                hasLocalEdits = true,
                selectedStrokeIndices = emptySet(),
                hiddenStrokeIndices = emptySet(),
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = null,
                simplifyTolerance = 0.0,
                lastSimplifyError = 0.0,
                simplifyPreview = null,
            )
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun deleteActiveGlyph() {
        cancelInFlightAutoTrace()
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val glyphs = cur.character.glyphs
            if (glyphs.size <= 1) {
                return@update cur.copy(message = "Cannot delete the last remaining glyph")
            }
            val removeIdx = cur.activeGlyphIndex
            val updatedGlyphs = glyphs.filterIndexed { idx, _ -> idx != removeIdx }
            val nextIdx = removeIdx.coerceAtMost(updatedGlyphs.lastIndex)
            val built = cur.character.copy(glyphs = updatedGlyphs)
            nextCharacter = built
            cur.copy(
                history = cur.history.push(EditorSnapshot(built, activeGlyphIndex = nextIdx)),
                hasLocalEdits = true,
                selectedStrokeIndices = emptySet(),
                hiddenStrokeIndices = emptySet(),
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = null,
                simplifyTolerance = 0.0,
                lastSimplifyError = 0.0,
                simplifyPreview = null,
            )
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun selectTool(tool: EditorTool) {
        _uiState.update { state ->
            val strokes = state.activeGlyph.strokes
            val validHidden = state.hiddenStrokeIndices.filter { it in strokes.indices }.toSet()
            val validExisting =
                state.selectedStrokeIndices.filter { it in strokes.indices && it !in validHidden }.toSet()
            val nextSelection =
                when (tool) {
                    EditorTool.DRAW -> validExisting.singleOrNull()?.let(::setOf).orEmpty()
                    EditorTool.SELECT -> validExisting
                    EditorTool.NODES -> {
                        val single =
                            validExisting.firstOrNull()
                                ?: strokes.indices.lastOrNull { it !in validHidden }
                        if (single != null) setOf(single) else emptySet()
                    }
                }
            val singleIdx = nextSelection.singleOrNull()
            val nextRaw = state.activeStrokeRawDots?.takeIf { it.first == singleIdx }
            state.copy(
                activeTool = tool,
                selectedStrokeIndices = nextSelection,
                hiddenStrokeIndices = validHidden,
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = nextRaw,
                simplifyTolerance = if (nextRaw != null) state.simplifyTolerance else 0.0,
                lastSimplifyError = if (nextRaw != null) state.lastSimplifyError else 0.0,
                simplifyPreview = null,
            )
        }
    }

    fun selectStroke(
        strokeIndex: Int?,
        nodeIndex: Int? = null,
    ) {
        _uiState.update { state ->
            val strokes = state.activeGlyph.strokes
            val validStroke = strokeIndex?.takeIf { it in strokes.indices && it !in state.hiddenStrokeIndices }
            val validNode =
                if (validStroke != null && nodeIndex != null && nodeIndex in strokes[validStroke].dots.indices) {
                    nodeIndex
                } else {
                    null
                }
            val keepRaw = state.activeStrokeRawDots?.takeIf { it.first == validStroke }
            state.copy(
                selectedStrokeIndices = if (validStroke != null) setOf(validStroke) else emptySet(),
                selectedNodeIndex = validNode,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = keepRaw,
                simplifyTolerance = if (keepRaw != null) state.simplifyTolerance else 0.0,
                lastSimplifyError = if (keepRaw != null) state.lastSimplifyError else 0.0,
                simplifyPreview = null,
            )
        }
    }

    /**
     * Selects [strokeIndex] from the Stroke List panel, automatically unhiding it if hidden.
     */
    fun selectStrokeFromList(strokeIndex: Int) {
        _uiState.update { state ->
            if (state.isTransientEditActive) return@update state
            val strokes = state.activeGlyph.strokes
            if (strokeIndex !in strokes.indices) return@update state
            val keepRaw = state.activeStrokeRawDots?.takeIf { it.first == strokeIndex }
            state.copy(
                selectedStrokeIndices = setOf(strokeIndex),
                hiddenStrokeIndices = state.hiddenStrokeIndices - strokeIndex,
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = keepRaw,
                simplifyTolerance = if (keepRaw != null) state.simplifyTolerance else 0.0,
                lastSimplifyError = if (keepRaw != null) state.lastSimplifyError else 0.0,
                simplifyPreview = null,
            )
        }
    }

    /**
     * Toggles ephemeral visibility of [strokeIndex] (never persisted to JSON).
     * Hiding a selected stroke removes it from the active selection so invisible handles never linger.
     */
    fun toggleStrokeVisibility(strokeIndex: Int) {
        _uiState.update { state ->
            if (state.isTransientEditActive) return@update state
            val strokes = state.activeGlyph.strokes
            if (strokeIndex !in strokes.indices) return@update state
            val hiding = strokeIndex !in state.hiddenStrokeIndices
            val nextHidden =
                if (hiding) state.hiddenStrokeIndices + strokeIndex else state.hiddenStrokeIndices - strokeIndex
            val nextSelected =
                if (hiding) state.selectedStrokeIndices - strokeIndex else state.selectedStrokeIndices
            val nextSingle = nextSelected.singleOrNull()
            val keepNode =
                if (nextSingle != null && nextSelected == state.selectedStrokeIndices) state.selectedNodeIndex else null
            val keepRaw = state.activeStrokeRawDots?.takeIf { it.first == nextSingle }
            state.copy(
                hiddenStrokeIndices = nextHidden,
                selectedStrokeIndices = nextSelected,
                selectedNodeIndex = keepNode,
                activeStrokeRawDots = keepRaw,
                simplifyTolerance = if (keepRaw != null) state.simplifyTolerance else 0.0,
                lastSimplifyError = if (keepRaw != null) state.lastSimplifyError else 0.0,
            )
        }
    }

    fun showAllStrokes() {
        _uiState.update { state ->
            if (state.isTransientEditActive || state.hiddenStrokeIndices.isEmpty()) return@update state
            state.copy(hiddenStrokeIndices = emptySet())
        }
    }

    /**
     * Reorders stroke [fromIndex] to [toIndex] in the active glyph as a single Undo snapshot,
     * remapping selected and hidden stroke indices cleanly.
     */
    fun moveStroke(
        fromIndex: Int,
        toIndex: Int,
    ) {
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            if (cur.isTransientEditActive) return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            if (fromIndex == toIndex || fromIndex !in baseStrokes.indices || toIndex !in baseStrokes.indices) {
                return@update cur
            }
            val mutable = baseStrokes.toMutableList()
            val moved = mutable.removeAt(fromIndex)
            mutable.add(toIndex, moved)

            val remappedSelected =
                StrokeOrderMath.remapIndexSetAfterMove(cur.selectedStrokeIndices, fromIndex, toIndex, mutable.size)
            val remappedHidden =
                StrokeOrderMath.remapIndexSetAfterMove(cur.hiddenStrokeIndices, fromIndex, toIndex, mutable.size)
            val remappedRaw =
                cur.activeStrokeRawDots?.let { (idx, dots) ->
                    val newIdx = StrokeOrderMath.remapIndexAfterMove(idx, fromIndex, toIndex)
                    if (newIdx == remappedSelected.singleOrNull()) newIdx to dots else null
                }
            val keptNode = if (remappedSelected.size == 1) cur.selectedNodeIndex else null

            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = mutable,
                    selectedStrokeIndices = remappedSelected,
                    selectedNodeIndex = keptNode,
                    activeStrokeRawDots = remappedRaw,
                    simplifyTolerance = if (remappedRaw != null) cur.simplifyTolerance else 0.0,
                    lastSimplifyError = if (remappedRaw != null) cur.lastSimplifyError else 0.0,
                )
            nextCharacter = built
            nextState.copy(hiddenStrokeIndices = remappedHidden)
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun toggleStrokeSelection(
        strokeIndex: Int,
        additive: Boolean,
    ) {
        _uiState.update { state ->
            val strokes = state.activeGlyph.strokes
            if (strokeIndex !in strokes.indices || strokeIndex in state.hiddenStrokeIndices) return@update state
            val nextSelection =
                if (additive) {
                    if (strokeIndex in state.selectedStrokeIndices) {
                        state.selectedStrokeIndices - strokeIndex
                    } else {
                        state.selectedStrokeIndices + strokeIndex
                    }
                } else {
                    setOf(strokeIndex)
                }
            val singleIdx = nextSelection.singleOrNull()
            val keepRaw = state.activeStrokeRawDots?.takeIf { it.first == singleIdx }
            state.copy(
                selectedStrokeIndices = nextSelection,
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = keepRaw,
                simplifyTolerance = if (keepRaw != null) state.simplifyTolerance else 0.0,
                lastSimplifyError = if (keepRaw != null) state.lastSimplifyError else 0.0,
                simplifyPreview = null,
            )
        }
    }

    /**
     * Applies a drag-lasso selection in Select mode, excluding hidden strokes and supporting Shift-additive union.
     */
    fun selectStrokesByLasso(
        strokeIndices: Set<Int>,
        additive: Boolean,
    ) {
        _uiState.update { state ->
            if (state.isTransientEditActive) return@update state
            val strokes = state.activeGlyph.strokes
            val valid = strokeIndices.filter { it in strokes.indices && it !in state.hiddenStrokeIndices }.toSet()
            val nextSelection =
                if (additive) {
                    (state.selectedStrokeIndices.filter { it in strokes.indices && it !in state.hiddenStrokeIndices } + valid)
                        .toSet()
                } else {
                    valid
                }
            val singleIdx = nextSelection.singleOrNull()
            val keepRaw = state.activeStrokeRawDots?.takeIf { it.first == singleIdx }
            state.copy(
                selectedStrokeIndices = nextSelection,
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = keepRaw,
                simplifyTolerance = if (keepRaw != null) state.simplifyTolerance else 0.0,
                lastSimplifyError = if (keepRaw != null) state.lastSimplifyError else 0.0,
                simplifyPreview = null,
            )
        }
    }

    /**
     * Selects all visible strokes in the active glyph and switches to Select/Transform mode so
     * the entire glyph can be dragged, scaled, or rotated directly on the canvas.
     */
    fun selectAllStrokes() {
        _uiState.update { state ->
            if (!state.hasSelectedCharacter || state.isTransientEditActive) return@update state
            val visible =
                state.activeGlyph.strokes.indices
                    .filter { it !in state.hiddenStrokeIndices }
                    .toSet()
            if (visible.isEmpty()) return@update state
            val singleIdx = visible.singleOrNull()
            val keepRaw = state.activeStrokeRawDots?.takeIf { it.first == singleIdx }
            state.copy(
                activeTool = EditorTool.SELECT,
                selectedStrokeIndices = visible,
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = keepRaw,
                simplifyTolerance = if (keepRaw != null) state.simplifyTolerance else 0.0,
                lastSimplifyError = if (keepRaw != null) state.lastSimplifyError else 0.0,
                simplifyPreview = null,
            )
        }
    }

    /**
     * Applies exact numeric scale, rotation, and translation to the selected visible stroke(s)
     * — or to all visible strokes of the active glyph when [fallbackToWholeGlyph] is true and
     * nothing is selected — in one unified Undo snapshot.
     */
    fun applyNumericTransform(
        dx: Int,
        dy: Int,
        scaleXPercent: Double,
        scaleYPercent: Double,
        rotateDegrees: Double,
        fallbackToWholeGlyph: Boolean = false,
    ) {
        if (dx !in -511..511 || dy !in -511..511) return
        if (!scaleXPercent.isFinite() || !scaleYPercent.isFinite() || !rotateDegrees.isFinite()) return
        if (scaleXPercent !in 5.0..1600.0 || scaleYPercent !in 5.0..1600.0 || rotateDegrees !in -360.0..360.0) return

        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            if (!cur.hasSelectedCharacter || cur.isTransientEditActive) return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            val (selectedVisible, targetIndices) = resolveTransformTargetIndices(cur, fallbackToWholeGlyph)
            if (targetIndices.isEmpty()) return@update cur

            val selectedBase = targetIndices.map { baseStrokes[it] }
            val transformed =
                TransformMath.transformAffine(
                    strokes = selectedBase,
                    scaleX = scaleXPercent / 100.0,
                    scaleY = scaleYPercent / 100.0,
                    rotateDegrees = rotateDegrees,
                    dx = dx,
                    dy = dy,
                )
            if (transformed == selectedBase) return@update cur

            val mutable = baseStrokes.toMutableList()
            for (i in targetIndices.indices) {
                mutable[targetIndices[i]] = transformed[i]
            }
            val keptSelection = if (selectedVisible.isNotEmpty()) selectedVisible.toSet() else emptySet()
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = mutable,
                    selectedStrokeIndices = keptSelection,
                    selectedNodeIndex = null,
                )
            nextCharacter = built
            nextState
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun beginTransform() {
        _uiState.update { cur ->
            if (cur.activeTool != EditorTool.SELECT) return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            val validIndices =
                cur.selectedStrokeIndices
                    .filter { it in baseStrokes.indices && it !in cur.hiddenStrokeIndices }
                    .toSet()
            if (validIndices.isEmpty()) return@update cur
            val bounds = TransformMath.boundingBox(validIndices.map { baseStrokes[it] }) ?: return@update cur
            cur.copy(
                selectedStrokeIndices = validIndices,
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = TransformSession(validIndices, baseStrokes, bounds),
                liveDragStrokes = null,
                simplifyPreview = null,
            )
        }
    }

    fun previewTransform(
        handle: TransformHandle,
        startX: Double,
        startY: Double,
        curX: Double,
        curY: Double,
    ) {
        _uiState.update { cur ->
            if (cur.activeTool != EditorTool.SELECT) return@update cur
            val session = cur.activeTransform ?: return@update cur
            val transformed = SelectTransformMath.applyTransform(session, handle, startX, startY, curX, curY)
            cur.copy(liveDragStrokes = transformed)
        }
    }

    fun commitTransform() {
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val session = cur.activeTransform ?: return@update cur
            val preview = cur.liveDragStrokes
            if (preview == null || cur.activeTool != EditorTool.SELECT || preview == cur.activeGlyph.strokes) {
                return@update cur.copy(activeTransform = null, liveDragStrokes = null)
            }
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = preview,
                    selectedStrokeIndices = session.strokeIndices,
                    selectedNodeIndex = null,
                )
            nextCharacter = built
            nextState
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun cancelTransform() {
        _uiState.update { cur ->
            if (cur.activeTransform != null) {
                cur.copy(activeTransform = null, liveDragStrokes = null)
            } else {
                cur
            }
        }
    }

    fun previewSimplifyTolerance(tolerance: Double) {
        if (!tolerance.isFinite()) return
        val safeTolerance = tolerance.coerceIn(0.0, MAX_SIMPLIFY_TOLERANCE)
        _uiState.update { cur ->
            val sIdx = cur.selectedStrokeIndex ?: return@update cur
            if (sIdx in cur.hiddenStrokeIndices) return@update cur
            val stroke = cur.activeGlyph.strokes.getOrNull(sIdx) ?: return@update cur
            val baseline =
                cur.simplifyPreview?.takeIf { it.strokeIndex == sIdx }?.baselineDots
                    ?: cur.activeStrokeRawDots?.takeIf { it.first == sIdx }?.second
                    ?: stroke.dots
            val result =
                StrokeSimplifier.simplify(
                    rawDots = baseline,
                    tolerance = safeTolerance,
                    runStage1Prefilter = true,
                )
            val previewDots = if (result.dots.size >= 2) result.dots else baseline
            cur.copy(
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                selectedNodeIndex = null,
                simplifyPreview =
                    SimplifyPreviewState(
                        strokeIndex = sIdx,
                        baselineDots = baseline,
                        tolerance = safeTolerance,
                        previewDots = previewDots,
                        maxError = result.maxError,
                    ),
            )
        }
    }

    fun commitSimplifyPreview() {
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val preview = cur.simplifyPreview ?: return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            val sIdx = preview.strokeIndex
            if (sIdx !in baseStrokes.indices) {
                return@update cur.copy(simplifyPreview = null)
            }
            val origDots = baseStrokes[sIdx].dots
            // Promote pre-simplify baseline so subsequent scrubs left/right remain non-destructive.
            val retainedBaseline = cur.activeStrokeRawDots?.takeIf { it.first == sIdx } ?: (sIdx to preview.baselineDots)
            if (preview.previewDots == origDots) {
                return@update cur.copy(
                    activeStrokeRawDots = retainedBaseline,
                    simplifyTolerance = preview.tolerance,
                    lastSimplifyError = preview.maxError,
                    simplifyPreview = null,
                )
            }
            val updatedStrokes =
                baseStrokes.mapIndexed { idx, s ->
                    if (idx == sIdx) s.copy(dots = preview.previewDots) else s
                }
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = updatedStrokes,
                    selectedStrokeIndex = sIdx,
                    selectedNodeIndex = null,
                    activeStrokeRawDots = retainedBaseline,
                    simplifyTolerance = preview.tolerance,
                    lastSimplifyError = preview.maxError,
                )
            nextCharacter = built
            nextState
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun cancelSimplifyPreview() {
        _uiState.update { cur -> if (cur.simplifyPreview != null) cur.copy(simplifyPreview = null) else cur }
    }

    /**
     * Removes the single removable interior point causing the smallest cubic-spline error.
     * No-ops safely when only endpoints or protected sharp corners remain.
     */
    fun pruneSafestPoint() {
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val sIdx = cur.selectedStrokeIndex ?: return@update cur
            if (sIdx in cur.hiddenStrokeIndices) return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            if (sIdx !in baseStrokes.indices) return@update cur
            val pruned = StrokeSimplifier.pruneSafestPoint(baseStrokes[sIdx].dots) ?: return@update cur
            if (pruned.dots.deduplicateAdjacent().size < 2) return@update cur
            val updatedStrokes =
                baseStrokes.mapIndexed { idx, stroke ->
                    if (idx == sIdx) stroke.copy(dots = pruned.dots) else stroke
                }
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = updatedStrokes,
                    selectedStrokeIndex = sIdx,
                    selectedNodeIndex = null,
                    activeStrokeRawDots = null,
                    simplifyTolerance = 0.0,
                    lastSimplifyError = pruned.maxError,
                )
            nextCharacter = built
            nextState
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    /**
     * Simplifies every stroke in the active glyph at [tolerance] in a single unified Undo snapshot.
     */
    fun optimizeAllStrokesInGlyph(tolerance: Double = StrokeSimplifier.DEFAULT_TOLERANCE) {
        if (!tolerance.isFinite()) return
        val safeTolerance = tolerance.coerceIn(0.0, MAX_SIMPLIFY_TOLERANCE)
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            if (cur.isTransientEditActive) return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            if (baseStrokes.isEmpty()) return@update cur

            var optimizedCount = 0
            var removedPoints = 0
            val updatedStrokes =
                baseStrokes.mapIndexed { idx, stroke ->
                    if (idx in cur.hiddenStrokeIndices || stroke.dots.size <= 2) {
                        stroke
                    } else {
                        val res =
                            StrokeSimplifier.simplify(
                                rawDots = stroke.dots,
                                tolerance = safeTolerance,
                                runStage1Prefilter = true,
                            )
                        if (res.dots.size >= 2 && res.dots.size < stroke.dots.size) {
                            optimizedCount++
                            removedPoints += stroke.dots.size - res.dots.size
                            stroke.copy(dots = res.dots)
                        } else {
                            stroke
                        }
                    }
                }

            if (removedPoints == 0) {
                return@update cur.copy(message = "All visible strokes are already optimal")
            }

            val validSelected =
                cur.selectedStrokeIndices.filter { it in updatedStrokes.indices && it !in cur.hiddenStrokeIndices }.toSet()
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = updatedStrokes,
                    selectedStrokeIndices = validSelected,
                    selectedNodeIndex = null,
                    activeStrokeRawDots = null,
                    simplifyTolerance = 0.0,
                    lastSimplifyError = 0.0,
                )
            nextCharacter = built
            nextState.copy(message = "Optimized $optimizedCount stroke(s) (-$removedPoints pts)")
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    /**
     * Nudges the selected node (when a node is selected), selected stroke(s), or all visible
     * strokes of the active glyph (when [fallbackToWholeGlyph] is true and nothing is selected)
     * by ([dx], [dy]) canvas units with border-safe clamping and single-point collapse protection.
     */
    fun nudgeSelection(
        dx: Int,
        dy: Int,
        fallbackToWholeGlyph: Boolean = false,
    ) {
        if (dx == 0 && dy == 0) return
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            if (!cur.hasSelectedCharacter || cur.isTransientEditActive) return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            val (selectedVisible, targetIndices) = resolveTransformTargetIndices(cur, fallbackToWholeGlyph)
            if (targetIndices.isEmpty()) return@update cur

            val updatedStrokes: List<Stroke>
            val keptNodeIdx: Int?

            if (selectedVisible.size == 1 && cur.selectedNodeIndex != null) {
                val sIdx = selectedVisible.first()
                val origStroke = baseStrokes[sIdx]
                val nIdx = cur.selectedNodeIndex
                if (nIdx !in origStroke.dots.indices) return@update cur
                val movedPt = Pt(origStroke.dots[nIdx].x + dx, origStroke.dots[nIdx].y + dy).clamped()
                if (movedPt == origStroke.dots[nIdx]) return@update cur
                val updatedDots = origStroke.dots.toMutableList().apply { this[nIdx] = movedPt }
                if (origStroke.dots.deduplicateAdjacent().size >= 2 && updatedDots.deduplicateAdjacent().size < 2) {
                    return@update cur.copy(message = "Cannot collapse stroke to a single point")
                }
                updatedStrokes =
                    baseStrokes.mapIndexed { idx, stroke ->
                        if (idx == sIdx) stroke.copy(dots = updatedDots) else stroke
                    }
                keptNodeIdx = nIdx
            } else {
                val selectedBase = targetIndices.map { baseStrokes[it] }
                val translated = TransformMath.translate(selectedBase, dx, dy)
                if (translated == selectedBase) return@update cur
                val mutable = baseStrokes.toMutableList()
                for (i in targetIndices.indices) {
                    mutable[targetIndices[i]] = translated[i]
                }
                updatedStrokes = mutable
                keptNodeIdx = null
            }

            val keptSelection = if (selectedVisible.isNotEmpty()) selectedVisible.toSet() else emptySet()
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = updatedStrokes,
                    selectedStrokeIndices = keptSelection,
                    selectedNodeIndex = keptNodeIdx,
                )
            nextCharacter = built
            nextState
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun beginNodeDrag(
        strokeIndex: Int,
        dotIndex: Int,
    ) {
        _uiState.update { cur ->
            if (cur.activeTool != EditorTool.NODES) return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            if (strokeIndex !in baseStrokes.indices || strokeIndex in cur.hiddenStrokeIndices) return@update cur
            if (dotIndex !in baseStrokes[strokeIndex].dots.indices) return@update cur
            cur.copy(
                selectedStrokeIndices = setOf(strokeIndex),
                selectedNodeIndex = dotIndex,
                activeNodeDrag = strokeIndex to dotIndex,
                activeTransform = null,
                liveDragStrokes = null,
                simplifyPreview = null,
            )
        }
    }

    fun previewMoveNode(
        strokeIndex: Int,
        dotIndex: Int,
        target: Pt,
    ) {
        val clamped = target.clamped()
        _uiState.update { cur ->
            if (cur.activeTool != EditorTool.NODES) return@update cur
            if (cur.activeNodeDrag != (strokeIndex to dotIndex)) return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            if (strokeIndex !in baseStrokes.indices) return@update cur
            val baseDots = baseStrokes[strokeIndex].dots
            if (dotIndex !in baseDots.indices) return@update cur
            val updatedDots = baseDots.toMutableList().apply { this[dotIndex] = clamped }
            val updatedStrokes =
                baseStrokes.mapIndexed { idx, stroke ->
                    if (idx == strokeIndex) stroke.copy(dots = updatedDots) else stroke
                }
            cur.copy(
                selectedStrokeIndices = setOf(strokeIndex),
                selectedNodeIndex = dotIndex,
                liveDragStrokes = updatedStrokes,
            )
        }
    }

    fun commitNodeDrag() {
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val dragTarget = cur.activeNodeDrag ?: return@update cur.copy(liveDragStrokes = null)
            val preview = cur.liveDragStrokes
            if (preview == null || cur.activeTool != EditorTool.NODES) {
                return@update cur.copy(activeNodeDrag = null, liveDragStrokes = null)
            }
            val sIdx = dragTarget.first
            if (sIdx !in preview.indices || sIdx !in cur.activeGlyph.strokes.indices) {
                return@update cur.copy(activeNodeDrag = null, liveDragStrokes = null)
            }
            val origDots = cur.activeGlyph.strokes[sIdx].dots
            val movedDots = preview[sIdx].dots
            if (movedDots == origDots) {
                return@update cur.copy(activeNodeDrag = null, liveDragStrokes = null)
            }
            // Reject degenerate collapse of a multi-point stroke onto a single unique point.
            if (origDots.deduplicateAdjacent().size >= 2 && movedDots.deduplicateAdjacent().size < 2) {
                return@update cur.copy(
                    activeNodeDrag = null,
                    liveDragStrokes = null,
                    message = "Cannot collapse stroke to a single point",
                )
            }
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = preview,
                    selectedStrokeIndex = sIdx,
                    selectedNodeIndex = dragTarget.second,
                )
            nextCharacter = built
            nextState
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun cancelNodeDrag() {
        _uiState.update { cur ->
            if (cur.activeNodeDrag != null) {
                cur.copy(activeNodeDrag = null, liveDragStrokes = null)
            } else {
                cur
            }
        }
    }

    fun insertNodeOnCurve(
        strokeIndex: Int,
        insertIndex: Int,
        point: Pt,
    ) {
        val clamped = point.clamped()
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val baseStrokes = cur.activeGlyph.strokes
            if (strokeIndex !in baseStrokes.indices || strokeIndex in cur.hiddenStrokeIndices) return@update cur
            val baseDots = baseStrokes[strokeIndex].dots
            val safeInsert = insertIndex.coerceIn(0, baseDots.size)
            val updatedDots = baseDots.toMutableList().apply { add(safeInsert, clamped) }
            val updatedStrokes =
                baseStrokes.mapIndexed { idx, stroke ->
                    if (idx == strokeIndex) stroke.copy(dots = updatedDots) else stroke
                }
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = updatedStrokes,
                    selectedStrokeIndex = strokeIndex,
                    selectedNodeIndex = safeInsert,
                )
            nextCharacter = built
            nextState
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun deleteSelectedNodeOrStroke() {
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val baseStrokes = cur.activeGlyph.strokes
            val validIndices =
                cur.selectedStrokeIndices
                    .filter { it in baseStrokes.indices && it !in cur.hiddenStrokeIndices }
                    .toSet()
            if (validIndices.isEmpty()) return@update cur

            val updatedStrokes: List<Stroke>
            val nextSelectedIndices: Set<Int>
            val nextSelectedNode: Int?
            val nextHiddenIndices: Set<Int>

            if (validIndices.size > 1) {
                updatedStrokes = baseStrokes.filterIndexed { idx, _ -> idx !in validIndices }
                nextHiddenIndices = StrokeOrderMath.remapIndexSetAfterRemoval(cur.hiddenStrokeIndices, validIndices)
                nextSelectedIndices = emptySet()
                nextSelectedNode = null
            } else {
                val sIdx = validIndices.first()
                val stroke = baseStrokes[sIdx]
                val nIdx = cur.selectedNodeIndex

                if (cur.deletesWholeStrokeOnDelete || nIdx == null || nIdx !in stroke.dots.indices) {
                    updatedStrokes = baseStrokes.filterIndexed { idx, _ -> idx != sIdx }
                    nextHiddenIndices =
                        StrokeOrderMath.remapIndexSetAfterRemoval(cur.hiddenStrokeIndices, setOf(sIdx))
                    val visibleCandidates = updatedStrokes.indices.filter { it !in nextHiddenIndices }
                    val fallback =
                        if (visibleCandidates.isEmpty()) {
                            null
                        } else {
                            visibleCandidates.firstOrNull { it >= sIdx } ?: visibleCandidates.last()
                        }
                    nextSelectedIndices =
                        if (cur.activeTool == EditorTool.NODES && fallback != null) setOf(fallback) else emptySet()
                    nextSelectedNode = null
                } else {
                    val remainingDots = stroke.dots.filterIndexed { idx, _ -> idx != nIdx }
                    updatedStrokes =
                        baseStrokes.mapIndexed { idx, s ->
                            if (idx == sIdx) s.copy(dots = remainingDots) else s
                        }
                    nextHiddenIndices = cur.hiddenStrokeIndices
                    nextSelectedIndices = setOf(sIdx)
                    nextSelectedNode = nIdx.coerceAtMost(remainingDots.lastIndex)
                }
            }

            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = updatedStrokes,
                    selectedStrokeIndices = nextSelectedIndices,
                    selectedNodeIndex = nextSelectedNode,
                )
            nextCharacter = built
            nextState.copy(hiddenStrokeIndices = nextHiddenIndices)
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    /**
     * Simplifies a finger/mouse stroke synchronously on release and records a unified Undo snapshot.
     */
    fun commitDrawnStroke(rawDots: List<Pt>) {
        val cleanedRaw = rawDots.deduplicateAdjacent()
        if (cleanedRaw.size < 2) return

        // Collapse slow-finger micro-clusters before spline fitting so hesitation does not lock
        // excessive nearby nodes or trigger uniform-spline overshoot.
        val decimated = StrokeSimplifier.decimateClosePoints(cleanedRaw)
        if (decimated.size < 2) return

        // Cap ephemeral raw baseline to <= 50 pts FIRST so initial auto-simplify and slider scrub match 1:1.
        val rawBaseline =
            if (decimated.size > StrokeSimplifier.MAX_STAGE1_POINTS) {
                StrokeSimplifier.prefilterRdp(
                    decimated,
                    initialEpsilon = 0.25,
                    maxPoints = StrokeSimplifier.MAX_STAGE1_POINTS,
                )
            } else {
                decimated
            }
        val simplified =
            StrokeSimplifier.simplify(
                rawDots = rawBaseline,
                tolerance = StrokeSimplifier.DEFAULT_TOLERANCE,
                runStage1Prefilter = true,
            )
        val strokeDots = if (simplified.dots.size >= 2) simplified.dots else rawBaseline
        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            val updatedStrokes = cur.activeGlyph.strokes + Stroke(strokeDots)
            val newStrokeIdx = updatedStrokes.lastIndex
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = updatedStrokes,
                    selectedStrokeIndex = newStrokeIdx,
                    selectedNodeIndex = null,
                    activeStrokeRawDots = newStrokeIdx to rawBaseline,
                    simplifyTolerance = StrokeSimplifier.DEFAULT_TOLERANCE,
                    lastSimplifyError = simplified.maxError,
                )
            nextCharacter = built
            nextState
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun undo() {
        cancelInFlightAutoTrace()
        var target: Character? = null
        _uiState.update { cur ->
            target = null
            if (!cur.canUndo) return@update cur
            val prevGlyphIdx = cur.activeGlyphIndex
            val nextHistory = cur.history.undo()
            target = nextHistory.current.character
            val switchedGlyph = nextHistory.current.activeGlyphIndex != prevGlyphIdx
            cur
                .copy(
                    history = nextHistory,
                    hasLocalEdits = true,
                    selectedStrokeIndices = if (switchedGlyph) emptySet() else cur.selectedStrokeIndices,
                ).sanitizeSelection()
        }
        target?.let(::persistCharacterAsync)
    }

    fun redo() {
        cancelInFlightAutoTrace()
        var target: Character? = null
        _uiState.update { cur ->
            target = null
            if (!cur.canRedo) return@update cur
            val prevGlyphIdx = cur.activeGlyphIndex
            val nextHistory = cur.history.redo()
            target = nextHistory.current.character
            val switchedGlyph = nextHistory.current.activeGlyphIndex != prevGlyphIdx
            cur
                .copy(
                    history = nextHistory,
                    hasLocalEdits = true,
                    selectedStrokeIndices = if (switchedGlyph) emptySet() else cur.selectedStrokeIndices,
                ).sanitizeSelection()
        }
        target?.let(::persistCharacterAsync)
    }

    /**
     * Opens a character by CJK glyph or 4-hex code:
     * 1. Loads existing local draft if present.
     * 2. Otherwise checks cached/GitHub published assets and displays them if found.
     * 3. Otherwise opens a blank canvas in Draw mode.
     */
    fun openOrCreateCharacter(rawInput: String): Boolean {
        val parsedChar = parseCjkCharacterInput(rawInput)
        if (parsedChar == null) {
            _uiState.update { it.copy(message = "Enter one CJK character or 4-hex code (4000-9FFF)") }
            return false
        }
        val version = cancelInFlightRemoteLoad()
        val targetCode = Character.codeFor(parsedChar)
        remoteLoadJob =
            viewModelScope.launch {
                try {
                    var resolvedLocal = false
                    dbMutex.withLock {
                        if (navigationVersion != version) return@withLock
                        val cur = _uiState.value
                        val viewingRemote = cur.charStatus == CharStatus.PUBLISHED && !cur.hasLocalEdits
                        if (cur.hasSelectedCharacter && cur.character.code == targetCode && !viewingRemote) {
                            resolvedLocal = true
                            return@withLock
                        }
                        if (cur.hasSelectedCharacter) {
                            flushCurrentLocked()
                        }
                        val loadedDraft =
                            try {
                                withContext(ioDispatcher) { draftRepository.loadDraft(targetCode) }
                            } catch (e: CorruptedDraftException) {
                                _uiState.update {
                                    it.copy(message = "Stored draft for $targetCode is corrupted; delete it to recover")
                                }
                                resolvedLocal = true
                                return@withLock
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                _uiState.update {
                                    it.copy(message = "Failed to open $targetCode: ${e.message ?: "error"}")
                                }
                                resolvedLocal = true
                                return@withLock
                            }
                        if (navigationVersion != version) {
                            resolvedLocal = true
                            return@withLock
                        }
                        if (loadedDraft != null) {
                            switchToCharacter(loadedDraft, isPersisted = true)
                            resolvedLocal = true
                        } else if (cur.hasSelectedCharacter && cur.character.code == targetCode && viewingRemote) {
                            resolvedLocal = true
                        }
                    }
                    if (resolvedLocal || navigationVersion != version) return@launch

                    _uiState.update { if (navigationVersion == version) it.copy(isLoadingRemote = true) else it }
                    val fetchOutcome = fetchPublishedCharacter(targetCode)
                    dbMutex.withLock {
                        if (navigationVersion != version) return@withLock
                        when (fetchOutcome) {
                            is CachedFetchOutcome.Success -> {
                                val decoded = fetchOutcome.character
                                switchToCharacter(
                                    character = decoded,
                                    isPersisted = false,
                                    statusOverride = CharStatus.PUBLISHED,
                                )
                                _uiState.update {
                                    it.copy(message = "Loaded existing ${decoded.text} ($targetCode) from GitHub")
                                }
                            }
                            CachedFetchOutcome.NotFound -> {
                                switchToCharacter(
                                    character = Character.createEmpty(parsedChar),
                                    isPersisted = false,
                                    resetToolToDraw = true,
                                )
                            }
                            is CachedFetchOutcome.Error -> {
                                switchToCharacter(
                                    character = Character.createEmpty(parsedChar),
                                    isPersisted = false,
                                    resetToolToDraw = true,
                                )
                                _uiState.update {
                                    it.copy(
                                        message =
                                            "Could not check GitHub (${fetchOutcome.message}); opened blank $parsedChar ($targetCode)",
                                    )
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (navigationVersion == version) {
                        _uiState.update { it.copy(message = "Failed to open $targetCode: ${e.message ?: "error"}") }
                    }
                } finally {
                    if (navigationVersion == version) {
                        _uiState.update { it.copy(isLoadingRemote = false) }
                    }
                }
            }
        return true
    }

    /**
     * Fetches a published character directly from `arthurhsu/calligraphy` raw GitHub storage
     * (zero PAT required) without overwriting or creating a local draft until edited.
     */
    fun loadFromGitHub(rawInput: String): Boolean {
        val parsedChar = parseCjkCharacterInput(rawInput)
        if (parsedChar == null) {
            _uiState.update { it.copy(message = "Enter one CJK character or 4-hex code (4000-9FFF)") }
            return false
        }
        val version = cancelInFlightRemoteLoad()
        val targetCode = Character.codeFor(parsedChar)
        _uiState.update { it.copy(isLoadingRemote = true) }

        remoteLoadJob =
            viewModelScope.launch {
                try {
                    dbMutex.withLock {
                        if (navigationVersion != version) return@withLock
                        if (_uiState.value.hasSelectedCharacter) {
                            flushCurrentLocked()
                        }
                    }
                    if (navigationVersion != version) return@launch
                    val fetchOutcome = fetchPublishedCharacter(targetCode)
                    dbMutex.withLock {
                        if (navigationVersion != version) return@withLock
                        when (fetchOutcome) {
                            is CachedFetchOutcome.Success -> {
                                val decoded = fetchOutcome.character
                                val hasExistingDraft =
                                    withContext(ioDispatcher) {
                                        draftRepository.getDraftEntity(targetCode) != null
                                    }
                                switchToCharacter(
                                    character = decoded,
                                    isPersisted = false,
                                    statusOverride = CharStatus.PUBLISHED,
                                )
                                val note =
                                    if (hasExistingDraft) {
                                        "Loaded upstream ${decoded.text} ($targetCode); local draft unchanged until edited"
                                    } else {
                                        "Loaded ${decoded.text} ($targetCode) from GitHub"
                                    }
                                _uiState.update { it.copy(message = note) }
                            }
                            CachedFetchOutcome.NotFound -> {
                                _uiState.update { it.copy(message = "$parsedChar ($targetCode) not found on GitHub") }
                            }
                            is CachedFetchOutcome.Error -> {
                                val msg =
                                    if (fetchOutcome.message.startsWith("Invalid GitHub JSON") ||
                                        fetchOutcome.message.startsWith("GitHub file mismatch")
                                    ) {
                                        fetchOutcome.message
                                    } else {
                                        "GitHub load failed: ${fetchOutcome.message}"
                                    }
                                _uiState.update { it.copy(message = msg) }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (navigationVersion == version) {
                        _uiState.update { it.copy(message = "GitHub load failed: ${e.message ?: "error"}") }
                    }
                } finally {
                    if (navigationVersion == version) {
                        _uiState.update { it.copy(isLoadingRemote = false) }
                    }
                }
            }
        return true
    }

    fun openDraft(code: String) {
        val version = cancelInFlightRemoteLoad()
        val normalized = code.trim().uppercase()
        viewModelScope.launch {
            dbMutex.withLock {
                if (navigationVersion != version) return@withLock
                val cur = _uiState.value
                if (cur.hasSelectedCharacter && cur.character.code == normalized && cur.isPersistedDraft) {
                    return@withLock
                }
                if (cur.hasSelectedCharacter) {
                    flushCurrentLocked()
                }
                if (navigationVersion != version) return@withLock
                openDraftLocked(normalized, expectedNavigationVersion = version)
            }
        }
    }

    private suspend fun openDraftLocked(
        code: String,
        expectedNavigationVersion: Long? = null,
    ) {
        val normalized = code.trim().uppercase()
        val loaded =
            try {
                withContext(ioDispatcher) { draftRepository.loadDraft(normalized) }
            } catch (e: CorruptedDraftException) {
                _uiState.update {
                    it.copy(message = "Stored draft for $normalized is corrupted; delete it to recover")
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(message = "Failed to load $normalized: ${e.message ?: "error"}") }
                return
            } ?: return
        if (expectedNavigationVersion != null && navigationVersion != expectedNavigationVersion) return
        switchToCharacter(loaded, isPersisted = true)
    }

    fun deleteDraft(code: String) {
        val normalized = code.trim().uppercase()
        val curBeforeDelete = _uiState.value
        if (curBeforeDelete.hasSelectedCharacter && curBeforeDelete.character.code == normalized) {
            cancelInFlightRemoteLoad()
        }
        viewModelScope.launch {
            dbMutex.withLock {
                val activePr =
                    try {
                        withContext(ioDispatcher) { draftRepository.hasActivePr(normalized) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _uiState.update { it.copy(message = "Delete failed: ${e.message ?: "storage error"}") }
                        return@withLock
                    }
                if (activePr) {
                    _uiState.update {
                        it.copy(message = "Cannot delete $normalized while it belongs to an active PR")
                    }
                    return@withLock
                }
                // Phase 3C: Delete remote Drive stage/ file online prior to clearing local row
                // so deleted drafts never resurrect on next sync.
                val remoteErr =
                    try {
                        driveSyncRepository?.deleteRemoteStageFileIfLinked(normalized)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "Remote Drive delete failed: ${e.message ?: "error"}"
                    }
                if (remoteErr != null) {
                    _uiState.update { it.copy(message = remoteErr) }
                    return@withLock
                }
                val deleted =
                    try {
                        withContext(ioDispatcher) { draftRepository.deleteDraft(normalized) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _uiState.update { it.copy(message = "Delete failed: ${e.message ?: "storage error"}") }
                        return@withLock
                    }
                if (!deleted) {
                    _uiState.update {
                        it.copy(message = "Cannot delete $normalized while it belongs to an active PR")
                    }
                    return@withLock
                }
                val curAfterDelete = _uiState.value
                if (curAfterDelete.hasSelectedCharacter && curAfterDelete.character.code == normalized) {
                    val empty = Character.createEmpty(curAfterDelete.character.text)
                    switchToCharacter(empty, isPersisted = false)
                }
            }
        }
    }

    /**
     * Toggles the currently open character between `DRAFT` and `READY_TO_PUBLISH`,
     * enforcing the Single-Active-PR Guard and rejecting empty 0-stroke drafts.
     */
    fun toggleCurrentReady() {
        viewModelScope.launch {
            dbMutex.withLock {
                val cur = _uiState.value
                if (!cur.hasSelectedCharacter) return@withLock
                val code = cur.character.code
                val text = cur.character.text
                if (cur.charStatus == CharStatus.PR_OPEN) {
                    _uiState.update { it.copy(message = "$text ($code) already belongs to an open PR") }
                    return@withLock
                }
                if (cur.charStatus == CharStatus.PUBLISHED && !cur.hasLocalEdits) {
                    _uiState.update { it.copy(message = "Edit $text ($code) locally before marking it ready") }
                    return@withLock
                }
                val targetReady = cur.charStatus != CharStatus.READY_TO_PUBLISH
                if (targetReady && cur.character.glyphs.none { it.strokes.isNotEmpty() }) {
                    _uiState.update { it.copy(message = "Draw at least one stroke before marking $text ($code) ready") }
                    return@withLock
                }
                val flushedSnapshot =
                    if (targetReady && cur.hasLocalEdits) {
                        val snapshot = cur.character
                        if (!flushCurrentLocked()) return@withLock
                        snapshot
                    } else {
                        null
                    }
                setDraftReadyLocked(
                    code = code,
                    label = "$text ($code)",
                    ready = targetReady,
                    flushedCharacter = flushedSnapshot,
                )
            }
        }
    }

    fun setDraftReady(
        code: String,
        ready: Boolean,
    ) {
        val normalized = code.trim().uppercase()
        viewModelScope.launch {
            dbMutex.withLock {
                val cur = _uiState.value
                val flushedSnapshot =
                    if (ready && cur.hasSelectedCharacter && cur.character.code == normalized && cur.hasLocalEdits) {
                        val snapshot = cur.character
                        if (!flushCurrentLocked()) return@withLock
                        snapshot
                    } else {
                        null
                    }
                if (ready) {
                    val loaded =
                        try {
                            withContext(ioDispatcher) { draftRepository.loadDraft(normalized) }
                        } catch (e: CorruptedDraftException) {
                            _uiState.update {
                                it.copy(message = "Stored draft for $normalized is corrupted; delete it to recover")
                            }
                            return@withLock
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            _uiState.update { it.copy(message = "Queue update failed: ${e.message ?: "storage error"}") }
                            return@withLock
                        }
                    if (loaded == null || loaded.glyphs.none { it.strokes.isNotEmpty() }) {
                        _uiState.update {
                            it.copy(message = "Draw at least one stroke before marking $normalized ready")
                        }
                        return@withLock
                    }
                }
                setDraftReadyLocked(
                    code = normalized,
                    label = normalized,
                    ready = ready,
                    flushedCharacter = flushedSnapshot,
                )
            }
        }
    }

    private suspend fun setDraftReadyLocked(
        code: String,
        label: String,
        ready: Boolean,
        flushedCharacter: Character?,
    ) {
        val updated =
            try {
                withContext(ioDispatcher) { draftRepository.setReadyToPublish(code, ready) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(message = "Queue update failed: ${e.message ?: "storage error"}") }
                return
            }
        if (!updated) {
            val msg =
                if (ready) {
                    "Cannot mark $label ready while it belongs to an active PR or is unsaved"
                } else {
                    "Cannot unmark $label from the PR queue"
                }
            _uiState.update { it.copy(message = msg) }
            return
        }
        val notice = if (ready) "Marked $label ready for PR" else "Moved $label back to Draft"
        _uiState.update { cur ->
            val viewingUneditedRemote = cur.charStatus == CharStatus.PUBLISHED && !cur.hasLocalEdits
            if (cur.hasSelectedCharacter && cur.character.code == code && !viewingUneditedRemote) {
                val clearedLocalEdits =
                    if (flushedCharacter != null && cur.character == flushedCharacter) {
                        false
                    } else {
                        cur.hasLocalEdits
                    }
                cur.copy(
                    charStatus = if (ready) CharStatus.READY_TO_PUBLISH else CharStatus.DRAFT,
                    isPersistedDraft = true,
                    hasLocalEdits = clearedLocalEdits,
                    message = notice,
                )
            } else {
                cur.copy(message = notice)
            }
        }
    }

    fun importWordList(rawText: String) {
        val repo = wordPriorityRepository ?: return
        viewModelScope.launch {
            try {
                val count = withContext(ioDispatcher) { repo.importFromText(rawText) }
                val uploaded =
                    try {
                        driveSyncRepository?.uploadWordListIfLinked(rawText) == true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                val suffix = if (uploaded) " and synced to Drive" else ""
                _uiState.update { it.copy(message = "Imported $count priority characters from word.txt$suffix") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(message = "word.txt import failed: ${e.message ?: "invalid file"}") }
            }
        }
    }

    /**
     * Triggers a silent GitHub index sync at most once per ViewModel lifecycle so Activity
     * recreations (rotation / window resize) never re-fetch or burn anonymous rate-limit quota.
     */
    fun syncGitHubIndexOnLaunch() {
        if (hasAttemptedStartupIndexSync) return
        hasAttemptedStartupIndexSync = true
        syncGitHubIndex(silent = true)
    }

    fun syncGitHubIndex(silent: Boolean = false) {
        val repo = gitHubIndexRepository ?: return
        if (!silent) {
            notifyOnActiveIndexSync = true
        }
        if (indexSyncJob?.isActive == true) return
        notifyOnActiveIndexSync = !silent
        _uiState.update { it.copy(browser = it.browser.copy(isSyncingIndex = true)) }
        indexSyncJob =
            viewModelScope.launch {
                try {
                    var clearedNotice: String? = null
                    val token =
                        when (val patRes = patStore?.let { patMutex.withLock { withContext(ioDispatcher) { it.readPat() } } }) {
                            is PatReadResult.Present -> patRes.token
                            is PatReadResult.ClearedInvalid -> {
                                clearedNotice = patRes.reason
                                null
                            }
                            PatReadResult.Missing, null -> null
                        }
                    val syncMsg =
                        when (val outcome = repo.syncIndex(authToken = token)) {
                            is IndexSyncOutcome.Synced -> {
                                onGitHubIndexSynced()
                                if (outcome.assetOnlyCount > 0) {
                                    "Synced ${outcome.totalCount} GitHub JSON + ${outcome.assetOnlyCount} scanned PNGs"
                                } else {
                                    "Synced ${outcome.totalCount} GitHub characters"
                                }
                            }
                            IndexSyncOutcome.NotModified -> "GitHub index is already up to date"
                            is IndexSyncOutcome.Error -> "GitHub sync failed: ${outcome.message}"
                        }
                    val shouldNotify = notifyOnActiveIndexSync
                    if (shouldNotify || clearedNotice != null) {
                        val combined =
                            when {
                                !shouldNotify -> clearedNotice
                                clearedNotice != null -> "$clearedNotice. $syncMsg"
                                else -> syncMsg
                            }
                        if (combined != null) {
                            _uiState.update { it.copy(message = combined) }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (notifyOnActiveIndexSync) {
                        _uiState.update { it.copy(message = "GitHub sync failed: ${e.message ?: "error"}") }
                    }
                } finally {
                    notifyOnActiveIndexSync = false
                    _uiState.update { it.copy(browser = it.browser.copy(isSyncingIndex = false)) }
                }
            }
    }

    /**
     * Downloads the commit-pinned GitHub ZIP archive and populates 100% of local Room `tagsCsv`
     * and `jsonBody` caches in one pass.
     */
    fun syncFullGitHubZipIndex() {
        val repo = gitHubIndexRepository ?: return
        if (indexSyncJob?.isActive == true) return
        _uiState.update { it.copy(browser = it.browser.copy(isSyncingFullZip = true)) }
        indexSyncJob =
            viewModelScope.launch {
                try {
                    var clearedNotice: String? = null
                    val token =
                        when (val patRes = patStore?.let { patMutex.withLock { withContext(ioDispatcher) { it.readPat() } } }) {
                            is PatReadResult.Present -> patRes.token
                            is PatReadResult.ClearedInvalid -> {
                                clearedNotice = patRes.reason
                                null
                            }
                            PatReadResult.Missing, null -> null
                        }
                    val syncMsg =
                        when (val outcome = repo.syncFullLocalTagIndex(authToken = token)) {
                            is FullZipSyncOutcome.Synced -> {
                                onGitHubIndexSynced()
                                "Indexed ${outcome.indexedCount} / ${outcome.totalCount} GitHub characters from ZIP"
                            }
                            is FullZipSyncOutcome.Error ->
                                "Full ZIP sync failed: ${outcome.message}"
                        }
                    val combined = if (clearedNotice != null) "$clearedNotice. $syncMsg" else syncMsg
                    _uiState.update { it.copy(message = combined) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update { it.copy(message = "Full ZIP sync failed: ${e.message ?: "error"}") }
                } finally {
                    _uiState.update { it.copy(browser = it.browser.copy(isSyncingFullZip = false)) }
                }
            }
    }

    private suspend fun onGitHubIndexSynced() {
        underlayMutex.withLock { missingRemoteScans.clear() }
        val cur = _uiState.value
        val store = underlayStore ?: return
        if (!cur.hasSelectedCharacter) return
        val code = cur.character.code
        val expectedSha = gitHubIndexRepository?.getAssetBlobSha(code)
        val cachedSha =
            underlayMutex.withLock {
                runCatching { withContext(ioDispatcher) { store.cachedSourceShaFor(code) } }.getOrNull()
            }
        val needsRefresh =
            (cur.underlay.photoPath == null && expectedSha != null && cur.underlay.enabled) ||
                (cachedSha != null && (expectedSha == null || (cachedSha.isNotEmpty() && cachedSha != expectedSha)))
        if (needsRefresh) {
            refreshUnderlayPhotoFor(code)
        }
    }

    private fun cancelInFlightPatTest(): Long {
        patTestJob?.cancel()
        patTestJob = null
        patTestVersion++
        return patTestVersion
    }

    fun saveGitHubPat(rawToken: String) {
        val store = patStore ?: return
        cancelInFlightPatTest()
        _uiState.update {
            it.copy(
                settings =
                    it.settings.copy(
                        isTestingPat = false,
                        patDiagnostic = null,
                        statusMessage = null,
                        isStatusError = false,
                    ),
            )
        }
        viewModelScope.launch {
            patMutex.withLock {
                try {
                    withContext(ioDispatcher) { store.savePat(rawToken) }
                    _uiState.update {
                        it.copy(
                            settings =
                                it.settings.copy(
                                    patDiagnostic = null,
                                    statusMessage = "GitHub PAT saved (encrypted)",
                                    isStatusError = false,
                                ),
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(
                            settings =
                                it.settings.copy(
                                    statusMessage = "Failed to save PAT: ${e.message ?: "invalid token"}",
                                    isStatusError = true,
                                ),
                        )
                    }
                }
            }
        }
    }

    fun clearGitHubPat() {
        val store = patStore ?: return
        cancelInFlightPatTest()
        _uiState.update {
            it.copy(
                settings =
                    it.settings.copy(
                        isTestingPat = false,
                        patDiagnostic = null,
                        statusMessage = null,
                        isStatusError = false,
                    ),
            )
        }
        viewModelScope.launch {
            patMutex.withLock {
                try {
                    withContext(ioDispatcher) { store.clearPat() }
                    _uiState.update {
                        it.copy(
                            settings =
                                it.settings.copy(
                                    patDiagnostic = null,
                                    statusMessage = "GitHub PAT cleared",
                                    isStatusError = false,
                                ),
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(
                            settings =
                                it.settings.copy(
                                    statusMessage = "Failed to clear PAT: ${e.message ?: "error"}",
                                    isStatusError = true,
                                ),
                        )
                    }
                }
            }
        }
    }

    fun testGitHubPat(candidateToken: String? = null) {
        val client = patDiagnosticsClient ?: return
        if (patTestJob?.isActive == true) return
        val version = ++patTestVersion
        _uiState.update {
            it.copy(
                settings =
                    it.settings.copy(
                        isTestingPat = true,
                        patDiagnostic = null,
                        statusMessage = null,
                        isStatusError = false,
                    ),
            )
        }
        patTestJob =
            viewModelScope.launch {
                try {
                    val tokenToTest =
                        candidateToken?.trim()?.takeIf { it.isNotEmpty() }
                            ?: when (
                                val patRes =
                                    patStore?.let { patMutex.withLock { withContext(ioDispatcher) { it.readPat() } } }
                            ) {
                                is PatReadResult.Present -> patRes.token
                                is PatReadResult.ClearedInvalid -> {
                                    if (patTestVersion == version) {
                                        _uiState.update {
                                            it.copy(
                                                settings =
                                                    it.settings.copy(
                                                        patDiagnostic =
                                                            PatDiagnosticReport(isValid = false, summary = patRes.reason),
                                                    ),
                                            )
                                        }
                                    }
                                    return@launch
                                }
                                PatReadResult.Missing, null -> {
                                    if (patTestVersion == version) {
                                        _uiState.update {
                                            it.copy(
                                                settings =
                                                    it.settings.copy(
                                                        patDiagnostic =
                                                            PatDiagnosticReport(
                                                                isValid = false,
                                                                summary = "No GitHub PAT entered or saved",
                                                            ),
                                                    ),
                                            )
                                        }
                                    }
                                    return@launch
                                }
                            }
                    val report = client.testPat(tokenToTest)
                    if (patTestVersion == version) {
                        _uiState.update { it.copy(settings = it.settings.copy(patDiagnostic = report)) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (patTestVersion == version) {
                        _uiState.update {
                            it.copy(
                                settings =
                                    it.settings.copy(
                                        patDiagnostic =
                                            PatDiagnosticReport(
                                                isValid = false,
                                                summary = "PAT test failed: ${e.message ?: "error"}",
                                            ),
                                    ),
                            )
                        }
                    }
                } finally {
                    if (patTestVersion == version) {
                        _uiState.update { it.copy(settings = it.settings.copy(isTestingPat = false)) }
                    }
                }
            }
    }

    fun clearPatDiagnostic() {
        cancelInFlightPatTest()
        _uiState.update {
            it.copy(
                settings =
                    it.settings.copy(
                        isTestingPat = false,
                        patDiagnostic = null,
                        statusMessage = null,
                        isStatusError = false,
                    ),
            )
        }
    }

    fun publishReadyBatch() {
        val repo = batchPublishRepository ?: return
        if (publishJob?.isActive == true || reconcileJob?.isActive == true) return
        _uiState.update {
            it.copy(
                publish =
                    it.publish.copy(
                        isPublishing = true,
                        statusMessage = null,
                        isStatusError = false,
                    ),
            )
        }
        publishJob =
            viewModelScope.launch {
                try {
                    val token =
                        when (val patRes = patStore?.let { patMutex.withLock { withContext(ioDispatcher) { it.readPat() } } }) {
                            is PatReadResult.Present -> patRes.token
                            is PatReadResult.ClearedInvalid -> {
                                _uiState.update {
                                    it.copy(
                                        publish =
                                            it.publish.copy(
                                                statusMessage = patRes.reason,
                                                isStatusError = true,
                                            ),
                                    )
                                }
                                return@launch
                            }
                            PatReadResult.Missing, null -> {
                                _uiState.update {
                                    it.copy(
                                        publish =
                                            it.publish.copy(
                                                statusMessage = "Configure a GitHub PAT in Settings before creating a PR",
                                                isStatusError = true,
                                            ),
                                    )
                                }
                                return@launch
                            }
                        }
                    when (val outcome = repo.publishReadyBatch(token)) {
                        is BatchPublishOutcome.Created -> {
                            _uiState.update {
                                it.copy(
                                    publish =
                                        it.publish.copy(
                                            lastCreatedPrNumber = outcome.prNumber,
                                            lastCreatedPrUrl = outcome.htmlUrl,
                                            statusMessage =
                                                "Created PR #${outcome.prNumber} with ${outcome.charCount} character(s)",
                                            isStatusError = false,
                                        ),
                                )
                            }
                        }
                        is BatchPublishOutcome.RecoveredExistingPr -> {
                            _uiState.update {
                                it.copy(
                                    publish =
                                        it.publish.copy(
                                            lastCreatedPrNumber = outcome.prNumber,
                                            lastCreatedPrUrl = outcome.htmlUrl,
                                            statusMessage =
                                                "Attached existing PR #${outcome.prNumber} (${outcome.charCount} char(s))",
                                            isStatusError = false,
                                        ),
                                )
                            }
                        }
                        is BatchPublishOutcome.UncertainPendingRecovery -> {
                            _uiState.update {
                                it.copy(
                                    publish =
                                        it.publish.copy(
                                            statusMessage = outcome.message,
                                            isStatusError = true,
                                        ),
                                )
                            }
                        }
                        is BatchPublishOutcome.Error -> {
                            _uiState.update {
                                it.copy(
                                    publish =
                                        it.publish.copy(
                                            statusMessage = outcome.message,
                                            isStatusError = true,
                                        ),
                                )
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(
                            publish =
                                it.publish.copy(
                                    statusMessage = "PR publish failed: ${e.message ?: "error"}",
                                    isStatusError = true,
                                ),
                        )
                    }
                } finally {
                    _uiState.update { it.copy(publish = it.publish.copy(isPublishing = false)) }
                }
            }
    }

    /**
     * Serializes foreground PR reconciliation before silent Drive stage sync so PR-merge cleanups
     * never race with Drive stage listing/pulling.
     */
    fun onAppForeground() {
        if (foregroundSyncJob?.isActive == true) return
        foregroundSyncJob =
            viewModelScope.launch {
                reconcileJob?.join()
                if (batchPublishRepository != null && publishJob?.isActive != true && reconcileJob?.isActive != true) {
                    val job =
                        viewModelScope.launch {
                            runReconcilePrBatchesLocked(silentIfIdle = true)
                        }
                    reconcileJob = job
                    job.join()
                }
                requestDriveSync(interactive = false)
            }
    }

    fun reconcilePrBatches(silentIfIdle: Boolean = false) {
        if (batchPublishRepository == null) return
        if (publishJob?.isActive == true || reconcileJob?.isActive == true) return
        reconcileJob =
            viewModelScope.launch {
                runReconcilePrBatchesLocked(silentIfIdle = silentIfIdle)
            }
    }

    private suspend fun runReconcilePrBatchesLocked(silentIfIdle: Boolean) {
        val repo = batchPublishRepository ?: return
        if (silentIfIdle && !repo.hasPendingReconciliation()) {
            return
        }
        _uiState.update { it.copy(publish = it.publish.copy(isReconciling = true)) }
        try {
            var clearedNotice: String? = null
            val token =
                when (val patRes = patStore?.let { patMutex.withLock { withContext(ioDispatcher) { it.readPat() } } }) {
                    is PatReadResult.Present -> patRes.token
                    is PatReadResult.ClearedInvalid -> {
                        clearedNotice = patRes.reason
                        null
                    }
                    PatReadResult.Missing, null -> null
                }
            val summary = repo.reconcileBatches(token)
            val parts = mutableListOf<String>()
            if (summary.recoveredCount > 0) parts.add("${summary.recoveredCount} recovered")
            if (summary.mergedCount > 0) parts.add("${summary.mergedCount} merged")
            if (summary.closedCount > 0) parts.add("${summary.closedCount} closed")
            if (summary.cleanedDrafts > 0) parts.add("${summary.cleanedDrafts} published drafts cleaned")
            if (summary.preservedReEditedDrafts > 0) {
                parts.add("${summary.preservedReEditedDrafts} re-edited drafts preserved")
            }
            if (summary.pendingRetries > 0) parts.add("${summary.pendingRetries} cleanup retries pending")

            val hasMeaningfulChanges = parts.isNotEmpty() || clearedNotice != null
            if (hasMeaningfulChanges || !silentIfIdle) {
                val baseMsg =
                    when {
                        summary.errors.isNotEmpty() && parts.isEmpty() ->
                            "PR check error: ${summary.errors.first()}"
                        parts.isNotEmpty() ->
                            "PR status: ${parts.joinToString(", ")}"
                        else ->
                            "All tracked PRs are up to date"
                    }
                val msg = if (clearedNotice != null) "$clearedNotice. $baseMsg" else baseMsg
                _uiState.update {
                    it.copy(
                        publish =
                            it.publish.copy(
                                statusMessage = msg,
                                isStatusError = clearedNotice != null || (summary.errors.isNotEmpty() && parts.isEmpty()),
                            ),
                        message = if (silentIfIdle && hasMeaningfulChanges) msg else it.message,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!silentIfIdle) {
                _uiState.update {
                    it.copy(
                        publish =
                            it.publish.copy(
                                statusMessage = "PR status refresh failed: ${e.message ?: "error"}",
                                isStatusError = true,
                            ),
                    )
                }
            }
        } finally {
            _uiState.update { it.copy(publish = it.publish.copy(isReconciling = false)) }
        }
    }

    fun clearPublishStatus() {
        _uiState.update {
            it.copy(
                publish =
                    it.publish.copy(
                        statusMessage = null,
                        isStatusError = false,
                        lastCreatedPrUrl = null,
                        lastCreatedPrNumber = null,
                    ),
            )
        }
    }

    fun requestDriveSync(interactive: Boolean = true) {
        val repo = driveSyncRepository ?: return
        val provider = driveTokenProvider ?: return
        if (driveSyncJob?.isActive == true || publishJob?.isActive == true || reconcileJob?.isActive == true) return
        driveSyncJob =
            viewModelScope.launch {
                if (!interactive && !repo.isLinked()) {
                    return@launch
                }
                _uiState.update {
                    it.copy(
                        drive =
                            it.drive.copy(
                                isSyncing = true,
                                statusMessage = if (interactive) null else it.drive.statusMessage,
                                isStatusError = false,
                            ),
                    )
                }
                try {
                    when (val tokenRes = provider.acquireAccessToken(allowConsentIntent = interactive)) {
                        is DriveTokenResult.Token -> {
                            repo.markLinked()
                            runDriveSyncWithTokenLocked(repo, tokenRes.accessToken, silentIfClean = !interactive)
                        }
                        is DriveTokenResult.NeedsConsent -> {
                            pendingConflictAfterConsent = null
                            _uiState.update {
                                it.copy(drive = it.drive.copy(pendingConsentIntent = tokenRes.intentSender))
                            }
                        }
                        is DriveTokenResult.Error -> {
                            if (interactive) {
                                _uiState.update {
                                    it.copy(
                                        drive =
                                            it.drive.copy(
                                                statusMessage = tokenRes.message,
                                                isStatusError = true,
                                            ),
                                    )
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (interactive) {
                        _uiState.update {
                            it.copy(
                                drive =
                                    it.drive.copy(
                                        statusMessage = "Drive sync failed: ${e.message ?: "error"}",
                                        isStatusError = true,
                                    ),
                            )
                        }
                    }
                } finally {
                    _uiState.update { it.copy(drive = it.drive.copy(isSyncing = false)) }
                }
            }
    }

    fun consumeDriveConsentIntent() {
        _uiState.update { it.copy(drive = it.drive.copy(pendingConsentIntent = null)) }
    }

    fun onDriveConsentLaunchFailed(reason: String?) {
        pendingConflictAfterConsent = null
        _uiState.update {
            it.copy(
                drive =
                    it.drive.copy(
                        pendingConsentIntent = null,
                        statusMessage = "Could not launch Drive authorization: ${reason ?: "unavailable"}",
                        isStatusError = true,
                    ),
            )
        }
    }

    fun onDriveConsentActivityResult(
        ok: Boolean,
        data: android.content.Intent?,
    ) {
        val token = if (ok) driveTokenProvider?.extractTokenFromConsentResult(data) else null
        onDriveConsentResult(token)
    }

    fun onDriveConsentResult(accessToken: String?) {
        val pendingConflict = pendingConflictAfterConsent
        pendingConflictAfterConsent = null
        _uiState.update { it.copy(drive = it.drive.copy(pendingConsentIntent = null)) }
        if (accessToken.isNullOrBlank()) {
            _uiState.update {
                it.copy(
                    drive =
                        it.drive.copy(
                            statusMessage = "Google Drive authorization cancelled",
                            isStatusError = true,
                        ),
                )
            }
            return
        }
        val repo = driveSyncRepository ?: return
        val prevJob = driveSyncJob
        driveSyncJob =
            viewModelScope.launch {
                prevJob?.cancel()
                prevJob?.join()
                _uiState.update { it.copy(drive = it.drive.copy(isSyncing = true)) }
                try {
                    repo.markLinked()
                    if (pendingConflict != null) {
                        applyConflictResolutionLocked(repo, accessToken, pendingConflict.first, pendingConflict.second)
                    } else {
                        runDriveSyncWithTokenLocked(repo, accessToken, silentIfClean = false)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(
                            drive =
                                it.drive.copy(
                                    statusMessage = "Drive sync failed: ${e.message ?: "error"}",
                                    isStatusError = true,
                                ),
                        )
                    }
                } finally {
                    _uiState.update { it.copy(drive = it.drive.copy(isSyncing = false)) }
                }
            }
    }

    fun unlinkDrive() {
        val repo = driveSyncRepository ?: return
        pendingConflictAfterConsent = null
        val prevJob = driveSyncJob
        driveSyncJob = null
        viewModelScope.launch {
            prevJob?.cancel()
            prevJob?.join()
            repo.unlinkDrive()
            _uiState.update {
                it.copy(
                    drive =
                        it.drive.copy(
                            isLinked = false,
                            isSyncing = false,
                            pendingConflicts = emptyList(),
                            pendingConsentIntent = null,
                            statusMessage = "Google Drive unlinked",
                            isStatusError = false,
                        ),
                )
            }
        }
    }

    fun resolveDriveConflict(
        conflict: DriveConflictItem,
        choice: DriveConflictChoice,
    ) {
        val repo = driveSyncRepository ?: return
        val provider = driveTokenProvider ?: return
        if (driveSyncJob?.isActive == true) return
        _uiState.update { it.copy(drive = it.drive.copy(isSyncing = true)) }
        driveSyncJob =
            viewModelScope.launch {
                try {
                    val token =
                        when (val tok = provider.acquireAccessToken(allowConsentIntent = true)) {
                            is DriveTokenResult.Token -> tok.accessToken
                            is DriveTokenResult.NeedsConsent -> {
                                pendingConflictAfterConsent = conflict to choice
                                _uiState.update {
                                    it.copy(drive = it.drive.copy(pendingConsentIntent = tok.intentSender))
                                }
                                return@launch
                            }
                            is DriveTokenResult.Error -> {
                                _uiState.update { it.copy(message = tok.message) }
                                return@launch
                            }
                        }
                    applyConflictResolutionLocked(repo, token, conflict, choice)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update { it.copy(message = "Conflict resolution failed: ${e.message ?: "error"}") }
                } finally {
                    _uiState.update { it.copy(drive = it.drive.copy(isSyncing = false)) }
                }
            }
    }

    private suspend fun applyConflictResolutionLocked(
        repo: DriveSyncRepository,
        token: String,
        conflict: DriveConflictItem,
        choice: DriveConflictChoice,
    ) {
        val err = repo.resolveConflict(token, conflict, choice)
        if (err != null) {
            _uiState.update { it.copy(message = err) }
            return
        }
        _uiState.update { cur ->
            cur.copy(
                drive =
                    cur.drive.copy(
                        pendingConflicts = cur.drive.pendingConflicts.filterNot { it.code == conflict.code },
                    ),
                message =
                    if (choice == DriveConflictChoice.KEEP_LOCAL) {
                        "Kept local version of ${conflict.text} (${conflict.code})"
                    } else {
                        "Loaded Drive version of ${conflict.text} (${conflict.code})"
                    },
            )
        }
        val curOpen = _uiState.value
        if (choice == DriveConflictChoice.USE_DRIVE &&
            curOpen.hasSelectedCharacter &&
            curOpen.character.code == conflict.code
        ) {
            dbMutex.withLock { openDraftLocked(conflict.code) }
        }
    }

    fun dismissDriveConflicts() {
        _uiState.update { it.copy(drive = it.drive.copy(pendingConflicts = emptyList())) }
    }

    private suspend fun runDriveSyncWithTokenLocked(
        repo: DriveSyncRepository,
        accessToken: String,
        silentIfClean: Boolean,
    ) {
        dbMutex.withLock { flushCurrentLocked() }
        val report = repo.syncStage(accessToken)

        // Refresh the active canvas if sync updated or dropped the currently open clean draft.
        dbMutex.withLock {
            val cur = _uiState.value
            val openCode = cur.character.code
            val viewingUneditedRemote = cur.charStatus == CharStatus.PUBLISHED && !cur.hasLocalEdits
            if (cur.hasSelectedCharacter && !viewingUneditedRemote && !cur.hasLocalEdits && !cur.isTransientEditActive) {
                when (openCode) {
                    in report.pulledCodes -> openDraftLocked(openCode)
                    in report.droppedCodes -> {
                        switchToCharacter(Character.createEmpty(cur.character.text), isPersisted = false)
                    }
                }
            }
        }

        val parts = mutableListOf<String>()
        if (report.pushedCount > 0) parts.add("${report.pushedCount} pushed")
        if (report.pulledCount > 0) parts.add("${report.pulledCount} pulled")
        if (report.droppedDeletedCount > 0) parts.add("${report.droppedDeletedCount} removed")
        if (report.wordListImportedCount != null) parts.add("${report.wordListImportedCount} word.txt")
        if (report.conflicts.isNotEmpty()) parts.add("${report.conflicts.size} conflict(s)")

        val errMsg = report.errorMessage
        val hasError = errMsg != null
        val summary =
            when {
                errMsg != null && parts.isEmpty() -> errMsg
                errMsg != null -> "Drive sync: ${parts.joinToString(", ")} ($errMsg)"
                parts.isNotEmpty() -> "Drive sync: ${parts.joinToString(", ")}"
                else -> "Drive stage is up to date"
            }
        val showStatus = parts.isNotEmpty() || hasError || !silentIfClean
        _uiState.update { cur ->
            cur.copy(
                drive =
                    cur.drive.copy(
                        pendingConflicts = report.conflicts,
                        statusMessage = if (showStatus) summary else cur.drive.statusMessage,
                        isStatusError = hasError,
                    ),
                message =
                    if (report.conflicts.isNotEmpty() || !silentIfClean) {
                        summary
                    } else {
                        cur.message
                    },
            )
        }
    }

    fun openComponentImportDialog() {
        _uiState.update { cur ->
            if (cur.isTransientEditActive) return@update cur
            cur.copy(componentImport = ComponentImportUiState(isOpen = true))
        }
    }

    fun dismissComponentImportDialog() {
        componentLoadJob?.cancel()
        componentLoadJob = null
        componentLoadVersion++
        _uiState.update { cur ->
            if (cur.componentImport.isOpen || cur.componentImport.isLoading) {
                cur.copy(componentImport = ComponentImportUiState())
            } else {
                cur
            }
        }
    }

    /**
     * Loads a source character (from local Room drafts or cached/remote GitHub storage) for the
     * Component / Radical Import dialog without altering the currently open editor character.
     */
    fun loadComponentSourceCharacter(
        rawInput: String,
        preferLocalDraft: Boolean = true,
    ) {
        componentLoadJob?.cancel()
        componentLoadJob = null
        val version = ++componentLoadVersion
        val parsedChar = parseCjkCharacterInput(rawInput)
        if (parsedChar == null) {
            _uiState.update { cur ->
                if (!cur.componentImport.isOpen) return@update cur
                cur.copy(
                    componentImport =
                        cur.componentImport.copy(
                            isLoading = false,
                            errorMessage = "Enter one CJK character or 4-hex code (4000-9FFF)",
                        ),
                )
            }
            return
        }
        val targetCode = Character.codeFor(parsedChar)
        val openState = _uiState.value
        if (preferLocalDraft &&
            openState.hasSelectedCharacter &&
            openState.character.code == targetCode &&
            (openState.hasLocalEdits || openState.isPersistedDraft || openState.character.glyphs.any { it.strokes.isNotEmpty() })
        ) {
            val liveSnapshot = openState.character
            _uiState.update { cur ->
                if (!cur.componentImport.isOpen) return@update cur
                cur.copy(
                    componentImport =
                        cur.componentImport.copy(
                            isLoading = false,
                            sourceCharacter = liveSnapshot,
                            sourceOrigin = "Current Editor",
                            sourceLoadId = cur.componentImport.sourceLoadId + 1L,
                            errorMessage = null,
                        ),
                )
            }
            return
        }

        _uiState.update { cur ->
            if (!cur.componentImport.isOpen) return@update cur
            cur.copy(
                componentImport =
                    cur.componentImport.copy(
                        isLoading = true,
                        errorMessage = null,
                    ),
            )
        }
        componentLoadJob =
            viewModelScope.launch {
                try {
                    var loaded: Pair<Character, String>? = null
                    if (preferLocalDraft) {
                        val localDraft =
                            try {
                                withContext(ioDispatcher) { draftRepository.loadDraft(targetCode) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        if (localDraft != null) {
                            loaded = localDraft to "Local Draft"
                        }
                    }

                    var errorMsg: String? = null
                    if (loaded == null) {
                        when (val fetchOutcome = fetchPublishedCharacter(targetCode)) {
                            is CachedFetchOutcome.Success -> loaded = fetchOutcome.character to "GitHub"
                            CachedFetchOutcome.NotFound -> errorMsg = "$parsedChar ($targetCode) not found"
                            is CachedFetchOutcome.Error -> errorMsg = fetchOutcome.message
                        }
                    }

                    _uiState.update { cur ->
                        if (componentLoadVersion != version || !cur.componentImport.isOpen) {
                            cur
                        } else if (loaded != null) {
                            cur.copy(
                                componentImport =
                                    cur.componentImport.copy(
                                        isLoading = false,
                                        sourceCharacter = loaded.first,
                                        sourceOrigin = loaded.second,
                                        sourceLoadId = cur.componentImport.sourceLoadId + 1L,
                                        errorMessage = null,
                                    ),
                            )
                        } else {
                            cur.copy(
                                componentImport =
                                    cur.componentImport.copy(
                                        isLoading = false,
                                        errorMessage = errorMsg ?: "Could not load $parsedChar ($targetCode)",
                                    ),
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update { cur ->
                        if (componentLoadVersion != version || !cur.componentImport.isOpen) {
                            cur
                        } else {
                            cur.copy(
                                componentImport =
                                    cur.componentImport.copy(
                                        isLoading = false,
                                        errorMessage = "Load failed: ${e.message ?: "error"}",
                                    ),
                            )
                        }
                    }
                }
            }
    }

    /**
     * Appends chosen component/radical [strokesToInsert] into the active glyph (even when non-empty),
     * switches to Select/Transform mode, and pre-selects the inserted strokes as one Undo snapshot.
     */
    fun insertComponentStrokes(strokesToInsert: List<Stroke>) {
        val sanitized =
            strokesToInsert.mapNotNull { stroke ->
                val clamped = stroke.dots.map { it.clamped() }
                if (clamped.isNotEmpty()) Stroke(clamped) else null
            }
        if (sanitized.isEmpty()) return

        componentLoadJob?.cancel()
        componentLoadJob = null
        componentLoadVersion++

        var nextCharacter: Character? = null
        _uiState.update { cur ->
            nextCharacter = null
            if (cur.isTransientEditActive) return@update cur
            val baseStrokes = cur.activeGlyph.strokes
            val insertStart = baseStrokes.size
            val updatedStrokes = baseStrokes + sanitized
            val insertedSelection = (insertStart until updatedStrokes.size).toSet()
            val (nextState, built) =
                cur.withCommittedStrokes(
                    updatedStrokes = updatedStrokes,
                    selectedStrokeIndices = insertedSelection,
                    selectedNodeIndex = null,
                )
            nextCharacter = built
            nextState.copy(
                activeTool = EditorTool.SELECT,
                componentImport = ComponentImportUiState(),
                message = "Inserted ${sanitized.size} stroke(s) — drag to position",
            )
        }
        nextCharacter?.let(::persistCharacterAsync)
    }

    fun importJson(rawJson: String) {
        val version = cancelInFlightRemoteLoad()
        viewModelScope.launch {
            dbMutex.withLock {
                if (navigationVersion != version) return@withLock
                if (_uiState.value.hasSelectedCharacter) {
                    flushCurrentLocked()
                }
                val imported =
                    try {
                        withContext(ioDispatcher) { draftRepository.importJson(rawJson) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _uiState.update { it.copy(message = "Failed to import JSON: ${e.message ?: "invalid format"}") }
                        return@withLock
                    }
                if (navigationVersion != version) return@withLock
                switchToCharacter(imported, isPersisted = true)
                _uiState.update { it.copy(message = "Imported ${imported.text} (${imported.code})") }
            }
        }
    }

    fun exportSnapshot(): Pair<String, String> {
        val current = _uiState.value.character
        return current.code to CharacterJsonCodec.encode(current)
    }

    fun flushNow() {
        val state = _uiState.value
        if (!state.hasSelectedCharacter || !state.hasLocalEdits) return
        persistCharacterAsync(state.character)
    }

    fun showMessage(text: String) {
        _uiState.update { it.copy(message = text) }
    }

    fun clearMessage() {
        _uiState.update { it.copy(message = null) }
    }

    private suspend fun flushCurrentLocked(): Boolean {
        val state = _uiState.value
        if (!state.hasSelectedCharacter || !state.hasLocalEdits) return true
        return try {
            withContext(NonCancellable + ioDispatcher) {
                draftRepository.saveDraft(state.character)
            }
            true
        } catch (e: Exception) {
            _uiState.update { it.copy(message = "Auto-save failed: ${e.message ?: "storage error"}") }
            false
        }
    }

    private fun persistCharacterAsync(character: Character) {
        viewModelScope.launch {
            dbMutex.withLock {
                try {
                    withContext(NonCancellable + ioDispatcher) {
                        draftRepository.saveDraft(character)
                    }
                } catch (e: Exception) {
                    _uiState.update { it.copy(message = "Save failed: ${e.message ?: "storage error"}") }
                }
            }
        }
    }

    private suspend fun fetchPublishedCharacter(targetCode: String): CachedFetchOutcome =
        if (gitHubIndexRepository != null) {
            gitHubIndexRepository.fetchAndCacheCharacter(targetCode)
        } else {
            when (val raw = withContext(ioDispatcher) { gitHubRawClient.fetchCharacterJson(targetCode) }) {
                is GitHubRawFetchResult.Found ->
                    try {
                        val decoded = CharacterJsonCodec.decode(raw.json)
                        if (decoded.code != targetCode) {
                            CachedFetchOutcome.Error(
                                "GitHub file mismatch: expected $targetCode, got ${decoded.code}",
                            )
                        } else {
                            CachedFetchOutcome.Success(decoded)
                        }
                    } catch (e: Exception) {
                        CachedFetchOutcome.Error(
                            "Invalid GitHub JSON for $targetCode: ${e.message ?: "parse error"}",
                        )
                    }
                GitHubRawFetchResult.NotFound -> CachedFetchOutcome.NotFound
                is GitHubRawFetchResult.Error -> CachedFetchOutcome.Error(raw.message)
            }
        }

    private fun switchToCharacter(
        character: Character,
        isPersisted: Boolean,
        statusOverride: CharStatus? = null,
        resetToolToDraw: Boolean = false,
    ) {
        cancelInFlightAutoTrace()
        _uiState.update { cur ->
            val entity = cur.drafts.firstOrNull { it.code == character.code }
            val isRemoteView = statusOverride == CharStatus.PUBLISHED
            cur.copy(
                history = cur.history.reset(EditorSnapshot(character, activeGlyphIndex = 0)),
                hasSelectedCharacter = true,
                activeTool = if (resetToolToDraw) EditorTool.DRAW else cur.activeTool,
                charStatus = statusOverride ?: entity?.status ?: CharStatus.DRAFT,
                isPersistedDraft = if (isRemoteView) false else (isPersisted || entity != null),
                hasLocalEdits = false,
                selectedStrokeIndices = emptySet(),
                hiddenStrokeIndices = emptySet(),
                selectedNodeIndex = null,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = null,
                simplifyTolerance = StrokeSimplifier.DEFAULT_TOLERANCE,
                lastSimplifyError = 0.0,
                simplifyPreview = null,
                underlay =
                    cur.underlay.copy(
                        scale = UnderlayConfig.DEFAULT_SCALE,
                        offsetX = 0f,
                        offsetY = 0f,
                        photoPath = null,
                        photoVersion = cur.underlay.photoVersion + 1L,
                        isLoadingScan = false,
                        isAutoTracing = false,
                        loadErrorMessage = null,
                    ),
                message = if (cur.message != null && cur.message == cur.underlay.loadErrorMessage) null else cur.message,
                viewport = CanvasViewport(),
            )
        }
        refreshUnderlayPhotoFor(character.code)
    }

    private fun resolveTransformTargetIndices(
        cur: EditorUiState,
        fallbackToWholeGlyph: Boolean,
    ): Pair<List<Int>, List<Int>> {
        val baseStrokes = cur.activeGlyph.strokes
        val selectedVisible =
            cur.selectedStrokeIndices
                .filter { it in baseStrokes.indices && it !in cur.hiddenStrokeIndices }
                .sorted()
        val targets =
            when {
                selectedVisible.isNotEmpty() -> selectedVisible
                fallbackToWholeGlyph -> baseStrokes.indices.filter { it !in cur.hiddenStrokeIndices }
                else -> emptyList()
            }
        return selectedVisible to targets
    }

    private fun EditorUiState.withCommittedStrokes(
        updatedStrokes: List<Stroke>,
        selectedStrokeIndex: Int?,
        selectedNodeIndex: Int?,
        activeStrokeRawDots: Pair<Int, List<Pt>>? = null,
        simplifyTolerance: Double = 0.0,
        lastSimplifyError: Double = 0.0,
    ): Pair<EditorUiState, Character> =
        withCommittedStrokes(
            updatedStrokes = updatedStrokes,
            selectedStrokeIndices = if (selectedStrokeIndex != null) setOf(selectedStrokeIndex) else emptySet(),
            selectedNodeIndex = selectedNodeIndex,
            activeStrokeRawDots = activeStrokeRawDots,
            simplifyTolerance = simplifyTolerance,
            lastSimplifyError = lastSimplifyError,
        )

    private fun EditorUiState.withCommittedStrokes(
        updatedStrokes: List<Stroke>,
        selectedStrokeIndices: Set<Int>,
        selectedNodeIndex: Int?,
        activeStrokeRawDots: Pair<Int, List<Pt>>? = null,
        simplifyTolerance: Double = 0.0,
        lastSimplifyError: Double = 0.0,
    ): Pair<EditorUiState, Character> {
        val activeIdx = activeGlyphIndex
        val updatedGlyph = activeGlyph.copy(strokes = updatedStrokes)
        val updatedGlyphs =
            character.glyphs.mapIndexed { idx, glyph ->
                if (idx == activeIdx) updatedGlyph else glyph
            }
        val built = character.copy(glyphs = updatedGlyphs)
        val nextState =
            copy(
                history = history.push(EditorSnapshot(built, activeGlyphIndex = activeIdx)),
                hasSelectedCharacter = true,
                hasLocalEdits = true,
                selectedStrokeIndices = selectedStrokeIndices,
                selectedNodeIndex = selectedNodeIndex,
                activeNodeDrag = null,
                activeTransform = null,
                liveDragStrokes = null,
                activeStrokeRawDots = activeStrokeRawDots,
                simplifyTolerance = simplifyTolerance,
                lastSimplifyError = lastSimplifyError,
                simplifyPreview = null,
            )
        return nextState to built
    }

    private fun EditorUiState.sanitizeSelection(): EditorUiState {
        val strokes = activeGlyph.strokes
        val validIndices = selectedStrokeIndices.filter { it in strokes.indices }.toSet()
        val singleIdx = validIndices.singleOrNull()
        val validNode =
            if (singleIdx != null && selectedNodeIndex != null && selectedNodeIndex in strokes[singleIdx].dots.indices) {
                selectedNodeIndex
            } else {
                null
            }
        return copy(
            selectedStrokeIndices = validIndices,
            hiddenStrokeIndices = emptySet(),
            selectedNodeIndex = validNode,
            activeNodeDrag = null,
            activeTransform = null,
            liveDragStrokes = null,
            activeStrokeRawDots = null,
            simplifyTolerance = 0.0,
            lastSimplifyError = 0.0,
            simplifyPreview = null,
        )
    }
}
