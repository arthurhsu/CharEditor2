package com.resomi.chareditor.data.repository

import androidx.room.withTransaction
import com.resomi.chareditor.data.drive.DriveApiResult
import com.resomi.chareditor.data.drive.DriveFileMeta
import com.resomi.chareditor.data.drive.DriveRestClient
import com.resomi.chareditor.data.drive.DriveTokenProvider
import com.resomi.chareditor.data.drive.DriveTokenResult
import com.resomi.chareditor.data.local.AppPrefsStore
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.data.local.DriveFolderPrefs
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class DriveConflictChoice {
    KEEP_LOCAL,
    USE_DRIVE,
}

data class DriveConflictItem(
    val code: String,
    val text: String,
    val localSha256: String,
    val remoteFileId: String,
    val remoteSha256: String,
)

data class DriveSyncReport(
    val pulledCount: Int = 0,
    val pushedCount: Int = 0,
    val droppedDeletedCount: Int = 0,
    val wordListImportedCount: Int? = null,
    val pulledCodes: Set<String> = emptySet(),
    val droppedCodes: Set<String> = emptySet(),
    val conflicts: List<DriveConflictItem> = emptyList(),
    val errorMessage: String? = null,
)

/**
 * Coordinates Google Drive `CharEditor/stage/` & `word.txt` sync with SHA-256 conflict detection,
 * clean-draft non-resurrection, persisted `stageFolderId` reuse, online remote delete, and
 * live-verified post-merge `stage/` cleanup via [RemoteStageCleaner].
 */
class DriveSyncRepository(
    private val database: CharEditorDatabase,
    private val driveClient: DriveRestClient,
    private val prefsStore: AppPrefsStore,
    private val wordPriorityRepository: WordPriorityRepository,
    private val tokenProvider: DriveTokenProvider? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : RemoteStageCleaner {
    private val draftDao = database.draftDao()
    private val prBatchDao = database.prBatchDao()
    private val syncMutex = Mutex()

    val drivePrefsFlow: Flow<DriveFolderPrefs> = prefsStore.drivePrefsFlow

    suspend fun isLinked(): Boolean = withContext(ioDispatcher) { prefsStore.getDrivePrefs().linked }

    suspend fun markLinked() =
        withContext(ioDispatcher) {
            syncMutex.withLock {
                if (!prefsStore.getDrivePrefs().linked) {
                    prefsStore.setDriveLinked(true)
                }
            }
        }

    /**
     * Unlinks Google Drive and clears Drive sync metadata on all local drafts so re-linking
     * another account or recreated folder never wipes clean local drafts.
     */
    suspend fun unlinkDrive() =
        withContext(ioDispatcher) {
            syncMutex.withLock {
                prefsStore.clearDrivePrefs()
                database.withTransaction {
                    draftDao.clearAllDriveSyncMetadata()
                }
            }
        }

    /**
     * Deletes the remote Drive `stage/{CODE}.json` file online prior to clearing a local draft row,
     * preventing deleted drafts from resurrecting on the next sync.
     * Returns `null` on success (or when unlinked / unsynced), or a user-facing error message if
     * online remote deletion failed.
     */
    suspend fun deleteRemoteStageFileIfLinked(code: String): String? =
        withContext(ioDispatcher) {
            syncMutex.withLock {
                val normalized = code.trim().uppercase()
                val prefs = prefsStore.getDrivePrefs()
                if (!prefs.linked) return@withLock null
                val draft = draftDao.getByCode(normalized) ?: return@withLock null
                val fileId = draft.driveFileId?.takeIf { it.isNotBlank() } ?: return@withLock null
                val token =
                    when (val tok = tokenProvider?.acquireAccessToken(allowConsentIntent = false)) {
                        is DriveTokenResult.Token -> tok.accessToken
                        is DriveTokenResult.NeedsConsent ->
                            return@withLock "Re-authorize Google Drive in Settings before deleting synced draft $normalized"
                        is DriveTokenResult.Error ->
                            return@withLock "Cannot delete synced draft $normalized offline: ${tok.message}"
                        null -> return@withLock null
                    }
                when (val del = driveClient.deleteFile(token, fileId)) {
                    is DriveApiResult.Ok, DriveApiResult.NotFound -> null
                    DriveApiResult.Unauthorized ->
                        "Google Drive authorization expired; re-link Drive before deleting $normalized"
                    is DriveApiResult.Error ->
                        "Could not delete $normalized from Google Drive (${del.message}); local draft kept"
                }
            }
        }

    /**
     * Uploads a locally imported `word.txt` to `CharEditor/word.txt` when Drive is linked,
     * making `word.txt` accessible across devices under `DRIVE_FILE` scope.
     */
    suspend fun uploadWordListIfLinked(rawText: String): Boolean =
        withContext(ioDispatcher) {
            syncMutex.withLock {
                val prefs = prefsStore.getDrivePrefs()
                if (!prefs.linked) return@withLock false
                val token =
                    when (val tok = tokenProvider?.acquireAccessToken(allowConsentIntent = false)) {
                        is DriveTokenResult.Token -> tok.accessToken
                        else -> return@withLock false
                    }
                val folders =
                    when (val res = ensureFolderIdsLocked(token)) {
                        is FolderResolve.Ok -> res
                        is FolderResolve.Error -> return@withLock false
                    }
                val existingId =
                    prefs.wordFileId
                        ?: (
                            driveClient.findChildByName(token, WORD_LIST_FILE_NAME, folders.rootFolderId)
                                as? DriveApiResult.Ok
                        )?.value?.id
                val updated =
                    if (!existingId.isNullOrBlank()) {
                        driveClient.updateFileMedia(
                            accessToken = token,
                            fileId = existingId,
                            mimeType = DriveRestClient.TEXT_PLAIN_MIME_TYPE,
                            contentUtf8 = rawText,
                        )
                    } else {
                        null
                    }
                val uploaded =
                    when {
                        updated == null ->
                            driveClient.createFile(
                                accessToken = token,
                                name = WORD_LIST_FILE_NAME,
                                parentId = folders.rootFolderId,
                                mimeType = DriveRestClient.TEXT_PLAIN_MIME_TYPE,
                                contentUtf8 = rawText,
                            )
                        updated is DriveApiResult.NotFound -> {
                            prefsStore.updateDriveWordFile(null, null)
                            driveClient.createFile(
                                accessToken = token,
                                name = WORD_LIST_FILE_NAME,
                                parentId = folders.rootFolderId,
                                mimeType = DriveRestClient.TEXT_PLAIN_MIME_TYPE,
                                contentUtf8 = rawText,
                            )
                        }
                        else -> updated
                    }
                if (uploaded is DriveApiResult.Ok) {
                    val sha =
                        uploaded.value.sha256Checksum?.lowercase()
                            ?: CharacterJsonCodec.sha256Hex(rawText.toByteArray(Charsets.UTF_8))
                    prefsStore.updateDriveWordFile(uploaded.value.id, sha)
                    true
                } else {
                    false
                }
            }
        }

    /**
     * Live-verified Drive `stage/{CODE}.json` cleanup invoked by [BatchPublishRepository] on PR merge.
     * Executes `files.get(fileId, fields="sha256Checksum,trashed")` right before deleting.
     */
    override suspend fun verifyAndDeleteIfHashMatches(
        code: String,
        driveFileId: String?,
        submittedSha256: String,
    ): RemoteCleanupOutcome =
        withContext(ioDispatcher) {
            syncMutex.withLock {
                val prefs = prefsStore.getDrivePrefs()
                if (!prefs.linked || driveFileId.isNullOrBlank()) {
                    return@withLock RemoteCleanupOutcome.DeletedOrUnlinked
                }
                val token =
                    when (val tok = tokenProvider?.acquireAccessToken(allowConsentIntent = false)) {
                        is DriveTokenResult.Token -> tok.accessToken
                        else -> return@withLock RemoteCleanupOutcome.TransientError
                    }
                when (val metaRes = driveClient.getFileMetadata(token, driveFileId)) {
                    DriveApiResult.NotFound -> RemoteCleanupOutcome.DeletedOrUnlinked
                    DriveApiResult.Unauthorized, is DriveApiResult.Error -> RemoteCleanupOutcome.TransientError
                    is DriveApiResult.Ok -> {
                        val meta = metaRes.value
                        if (meta.trashed) {
                            return@withLock RemoteCleanupOutcome.DeletedOrUnlinked
                        }
                        val liveSha = meta.sha256Checksum?.lowercase()
                        if (liveSha == null || liveSha != submittedSha256.lowercase()) {
                            return@withLock RemoteCleanupOutcome.RemoteModified
                        }
                        when (driveClient.deleteFile(token, driveFileId)) {
                            is DriveApiResult.Ok, DriveApiResult.NotFound -> RemoteCleanupOutcome.DeletedOrUnlinked
                            DriveApiResult.Unauthorized, is DriveApiResult.Error -> RemoteCleanupOutcome.TransientError
                        }
                    }
                }
            }
        }

    /**
     * Runs a full bidirectional `CharEditor/stage/` and `word.txt` sync using [accessToken].
     */
    suspend fun syncStage(accessToken: String): DriveSyncReport =
        withContext(ioDispatcher) {
            syncMutex.withLock {
                val folders =
                    when (val res = ensureFolderIdsLocked(accessToken)) {
                        is FolderResolve.Ok -> res
                        is FolderResolve.Error -> return@withLock DriveSyncReport(errorMessage = res.message)
                    }

                val remoteFiles =
                    when (val listRes = driveClient.listChildren(accessToken, folders.stageFolderId)) {
                        is DriveApiResult.Ok -> listRes.value
                        DriveApiResult.NotFound -> {
                            prefsStore.updateDriveFolderIds(folders.rootFolderId, null)
                            return@withLock DriveSyncReport(
                                errorMessage = "Drive stage folder no longer exists; retry sync",
                            )
                        }
                        DriveApiResult.Unauthorized ->
                            return@withLock DriveSyncReport(
                                errorMessage = "Google Drive authorization expired; re-link Drive",
                            )
                        is DriveApiResult.Error ->
                            return@withLock DriveSyncReport(
                                errorMessage = "Failed listing Drive stage: ${listRes.message}",
                            )
                    }

                val remoteByCode = HashMap<String, DriveFileMeta>()
                for (file in remoteFiles) {
                    val code = parseStageCode(file.name) ?: continue
                    remoteByCode[code] = file
                }

                val localDrafts =
                    database.withTransaction {
                        draftDao.getByStatus(CharStatus.DRAFT) +
                            draftDao.getByStatus(CharStatus.READY_TO_PUBLISH) +
                            draftDao.getByStatus(CharStatus.PR_OPEN)
                    }
                val localByCode = localDrafts.associateBy { it.code }

                var pushed = 0
                var failedCount = 0
                val pulledCodes = LinkedHashSet<String>()
                val droppedCodes = LinkedHashSet<String>()
                val conflicts = mutableListOf<DriveConflictItem>()

                // 1. Pull new remote files not yet present locally.
                for ((code, remote) in remoteByCode) {
                    if (code in localByCode) continue
                    val ok = pullRemoteIntoDraftLocked(accessToken, code, remote, allowOverwriteDirty = false)
                    if (ok) pulledCodes.add(code) else failedCount++
                }

                // 2. Reconcile existing local drafts against remote stage/.
                for (local in localDrafts) {
                    val remote = remoteByCode[local.code]
                    if (!local.dirty) {
                        if (remote == null) {
                            // Non-resurrection rule: clean local draft removed remotely -> drop locally
                            // unless protected by an active PR batch.
                            if (local.driveFileId != null) {
                                val deleted =
                                    database.withTransaction {
                                        val latest = draftDao.getByCode(local.code)
                                        val activePr = prBatchDao.getActiveBatchForCode(local.code)
                                        if (latest != null && !latest.dirty && activePr == null) {
                                            draftDao.deleteByCode(local.code)
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                if (deleted) droppedCodes.add(local.code)
                            }
                        } else {
                            val remoteSha = remote.sha256Checksum?.lowercase()
                            val knownSha = local.remoteSha256?.lowercase()
                            if (remoteSha != null && remoteSha != knownSha) {
                                val ok =
                                    pullRemoteIntoDraftLocked(
                                        accessToken = accessToken,
                                        code = local.code,
                                        remote = remote,
                                        allowOverwriteDirty = false,
                                    )
                                if (ok) pulledCodes.add(local.code) else failedCount++
                            }
                        }
                    } else {
                        // Local draft is dirty: check SHA-256 conflict before pushing.
                        if (remote != null && remote.sha256Checksum == null) {
                            failedCount++
                            continue
                        }
                        val remoteSha = remote?.sha256Checksum?.lowercase()
                        val localSha = local.localContentSha256.lowercase()
                        val knownRemoteSha = local.remoteSha256?.lowercase()

                        if (remote != null && remoteSha == localSha) {
                            // Already identical on Drive: link metadata and mark clean without redundant PATCH.
                            database.withTransaction {
                                val latest = draftDao.getByCode(local.code) ?: return@withTransaction
                                if (latest.localContentSha256.equals(localSha, ignoreCase = true)) {
                                    draftDao.upsert(
                                        latest.copy(
                                            dirty = false,
                                            driveFileId = remote.id,
                                            remoteSha256 = remoteSha,
                                        ),
                                    )
                                }
                            }
                            continue
                        }

                        val isConflict =
                            remote != null &&
                                remoteSha != null &&
                                remoteSha != localSha &&
                                (knownRemoteSha == null || remoteSha != knownRemoteSha)

                        if (isConflict) {
                            conflicts.add(
                                DriveConflictItem(
                                    code = local.code,
                                    text = local.text,
                                    localSha256 = local.localContentSha256,
                                    remoteFileId = remote.id,
                                    remoteSha256 = remoteSha,
                                ),
                            )
                        } else {
                            val pushRes = pushDraftLocked(accessToken, local, remote?.id, folders.stageFolderId)
                            if (pushRes) pushed++ else failedCount++
                        }
                    }
                }

                // 3. Optional word.txt sync from CharEditor/word.txt (skipped when SHA-256 unchanged).
                val wordCount = pullWordListIfChangedLocked(accessToken, folders.rootFolderId)

                DriveSyncReport(
                    pulledCount = pulledCodes.size,
                    pushedCount = pushed,
                    droppedDeletedCount = droppedCodes.size,
                    wordListImportedCount = wordCount,
                    pulledCodes = pulledCodes,
                    droppedCodes = droppedCodes,
                    conflicts = conflicts,
                    errorMessage = if (failedCount > 0) "$failedCount file(s) failed to sync with Drive" else null,
                )
            }
        }

    /**
     * Resolves a SHA-256 Drive conflict via the user's explicit 2-choice selection:
     * [DriveConflictChoice.KEEP_LOCAL] or [DriveConflictChoice.USE_DRIVE].
     */
    suspend fun resolveConflict(
        accessToken: String,
        conflict: DriveConflictItem,
        choice: DriveConflictChoice,
    ): String? =
        withContext(ioDispatcher) {
            syncMutex.withLock {
                when (choice) {
                    DriveConflictChoice.KEEP_LOCAL -> {
                        val local =
                            draftDao.getByCode(conflict.code)
                                ?: return@withLock "Draft ${conflict.code} no longer exists"
                        val updated =
                            driveClient.updateFileMedia(
                                accessToken = accessToken,
                                fileId = conflict.remoteFileId,
                                mimeType = DriveRestClient.JSON_MIME_TYPE,
                                contentUtf8 = local.jsonBody,
                            )
                        when (updated) {
                            is DriveApiResult.Ok -> {
                                val meta = updated.value
                                database.withTransaction {
                                    val latest = draftDao.getByCode(conflict.code) ?: return@withTransaction
                                    val stillMatches = latest.localContentSha256 == local.localContentSha256
                                    draftDao.upsert(
                                        latest.copy(
                                            dirty = !stillMatches,
                                            driveFileId = meta.id,
                                            remoteSha256 = meta.sha256Checksum?.lowercase() ?: local.localContentSha256,
                                        ),
                                    )
                                }
                                null
                            }
                            DriveApiResult.NotFound -> "Remote file for ${conflict.code} was deleted"
                            DriveApiResult.Unauthorized -> "Google Drive authorization expired"
                            is DriveApiResult.Error -> "Failed pushing ${conflict.code}: ${updated.message}"
                        }
                    }
                    DriveConflictChoice.USE_DRIVE -> {
                        val meta =
                            DriveFileMeta(
                                id = conflict.remoteFileId,
                                name = "${conflict.code}.json",
                                sha256Checksum = null,
                            )
                        val ok =
                            pullRemoteIntoDraftLocked(
                                accessToken = accessToken,
                                code = conflict.code,
                                remote = meta,
                                allowOverwriteDirty = true,
                            )
                        if (ok) null else "Failed downloading Drive version of ${conflict.code}"
                    }
                }
            }
        }

    private suspend fun ensureFolderIdsLocked(accessToken: String): FolderResolve {
        val prefs = prefsStore.getDrivePrefs()
        val cachedRoot = prefs.rootFolderId
        val cachedStage = prefs.stageFolderId
        if (!cachedRoot.isNullOrBlank() && !cachedStage.isNullOrBlank()) {
            when (val verifyStage = driveClient.getFileMetadata(accessToken, cachedStage)) {
                is DriveApiResult.Ok -> {
                    val meta = verifyStage.value
                    val isValidFolder =
                        !meta.trashed &&
                            (meta.mimeType == null || meta.mimeType == DriveRestClient.FOLDER_MIME_TYPE)
                    if (isValidFolder) {
                        return FolderResolve.Ok(cachedRoot, cachedStage)
                    }
                }
                DriveApiResult.NotFound -> Unit // Deleted on Drive: re-resolve below.
                DriveApiResult.Unauthorized ->
                    return FolderResolve.Error("Google Drive authorization expired; re-link Drive")
                is DriveApiResult.Error ->
                    return FolderResolve.Error("Failed verifying Drive stage folder: ${verifyStage.message}")
            }
        }

        val rootId =
            when (
                val foundRoot =
                    driveClient.findChildByName(
                        accessToken = accessToken,
                        name = ROOT_FOLDER_NAME,
                        parentId = DRIVE_MY_DRIVE_ROOT,
                        mimeType = DriveRestClient.FOLDER_MIME_TYPE,
                    )
            ) {
                is DriveApiResult.Ok -> {
                    val existing = foundRoot.value
                    if (existing != null) {
                        existing.id
                    } else {
                        when (
                            val created =
                                driveClient.createFolder(
                                    accessToken = accessToken,
                                    name = ROOT_FOLDER_NAME,
                                    parentId = DRIVE_MY_DRIVE_ROOT,
                                )
                        ) {
                            is DriveApiResult.Ok -> created.value.id
                            DriveApiResult.Unauthorized ->
                                return FolderResolve.Error("Google Drive authorization expired")
                            DriveApiResult.NotFound, is DriveApiResult.Error ->
                                return FolderResolve.Error("Could not create CharEditor folder on Drive")
                        }
                    }
                }
                DriveApiResult.Unauthorized -> return FolderResolve.Error("Google Drive authorization expired")
                DriveApiResult.NotFound, is DriveApiResult.Error ->
                    return FolderResolve.Error("Could not locate CharEditor folder on Drive")
            }

        val stageId =
            when (
                val foundStage =
                    driveClient.findChildByName(
                        accessToken = accessToken,
                        name = STAGE_FOLDER_NAME,
                        parentId = rootId,
                        mimeType = DriveRestClient.FOLDER_MIME_TYPE,
                    )
            ) {
                is DriveApiResult.Ok -> {
                    val existing = foundStage.value
                    if (existing != null) {
                        existing.id
                    } else {
                        when (val created = driveClient.createFolder(accessToken, STAGE_FOLDER_NAME, parentId = rootId)) {
                            is DriveApiResult.Ok -> created.value.id
                            DriveApiResult.Unauthorized ->
                                return FolderResolve.Error("Google Drive authorization expired")
                            DriveApiResult.NotFound, is DriveApiResult.Error ->
                                return FolderResolve.Error("Could not create stage folder on Drive")
                        }
                    }
                }
                DriveApiResult.Unauthorized -> return FolderResolve.Error("Google Drive authorization expired")
                DriveApiResult.NotFound, is DriveApiResult.Error ->
                    return FolderResolve.Error("Could not locate stage folder on Drive")
            }

        prefsStore.updateDriveFolderIds(rootFolderId = rootId, stageFolderId = stageId)
        return FolderResolve.Ok(rootId, stageId)
    }

    private suspend fun pullRemoteIntoDraftLocked(
        accessToken: String,
        code: String,
        remote: DriveFileMeta,
        allowOverwriteDirty: Boolean,
    ): Boolean {
        val downloaded =
            when (val res = driveClient.downloadFileUtf8(accessToken, remote.id, maxBytes = MAX_STAGE_JSON_BYTES)) {
                is DriveApiResult.Ok -> res.value
                else -> return false
            }
        val decoded =
            try {
                CharacterJsonCodec.decode(downloaded)
            } catch (_: Exception) {
                return false
            }
        if (decoded.code != code) return false
        val canonical = CharacterJsonCodec.encode(decoded)
        val localSha = CharacterJsonCodec.sha256Hex(canonical.toByteArray(Charsets.UTF_8))
        // Authoritatively hash downloaded bytes so remoteSha256 matches actual pulled content.
        val remoteSha = CharacterJsonCodec.sha256Hex(downloaded.toByteArray(Charsets.UTF_8))
        val tagsCsv =
            decoded.glyphs
                .flatMap { it.tags }
                .distinct()
                .joinToString(",")

        return database.withTransaction {
            val latest = draftDao.getByCode(code)
            if (!allowOverwriteDirty && latest != null && latest.dirty) {
                return@withTransaction false
            }
            // If pulled content changed relative to local draft, reset READY_TO_PUBLISH/PR_OPEN to DRAFT.
            val nextStatus =
                if (latest != null && latest.localContentSha256 == localSha && latest.status != CharStatus.PUBLISHED) {
                    latest.status
                } else {
                    CharStatus.DRAFT
                }
            draftDao.upsert(
                DraftEntity(
                    code = decoded.code,
                    text = decoded.text,
                    jsonBody = canonical,
                    tagsCsv = tagsCsv,
                    status = nextStatus,
                    localContentSha256 = localSha,
                    dirty = false,
                    driveFileId = remote.id,
                    remoteSha256 = remoteSha,
                    updatedAt = clock(),
                ),
            )
            true
        }
    }

    private suspend fun pushDraftLocked(
        accessToken: String,
        local: DraftEntity,
        existingRemoteId: String?,
        stageFolderId: String,
    ): Boolean {
        // Re-check row still exists before uploading so a concurrently merged/deleted draft is not uploaded.
        val current = draftDao.getByCode(local.code) ?: return false
        val result =
            if (!existingRemoteId.isNullOrBlank()) {
                driveClient.updateFileMedia(
                    accessToken = accessToken,
                    fileId = existingRemoteId,
                    mimeType = DriveRestClient.JSON_MIME_TYPE,
                    contentUtf8 = current.jsonBody,
                )
            } else {
                driveClient.createFile(
                    accessToken = accessToken,
                    name = "${current.code}.json",
                    parentId = stageFolderId,
                    mimeType = DriveRestClient.JSON_MIME_TYPE,
                    contentUtf8 = current.jsonBody,
                )
            }
        return when (result) {
            is DriveApiResult.Ok -> {
                val meta = result.value
                database.withTransaction {
                    val latest = draftDao.getByCode(current.code) ?: return@withTransaction
                    val unchanged = latest.localContentSha256 == current.localContentSha256
                    draftDao.upsert(
                        latest.copy(
                            dirty = !unchanged,
                            driveFileId = meta.id,
                            remoteSha256 = meta.sha256Checksum?.lowercase() ?: current.localContentSha256,
                        ),
                    )
                }
                true
            }
            else -> false
        }
    }

    private suspend fun pullWordListIfChangedLocked(
        accessToken: String,
        rootFolderId: String,
    ): Int? {
        val wordMeta =
            when (
                val found =
                    driveClient.findChildByName(
                        accessToken = accessToken,
                        name = WORD_LIST_FILE_NAME,
                        parentId = rootFolderId,
                    )
            ) {
                is DriveApiResult.Ok -> {
                    found.value ?: run {
                        if (prefsStore.getDrivePrefs().wordFileId != null) {
                            prefsStore.updateDriveWordFile(null, null)
                        }
                        return null
                    }
                }
                else -> return null
            }
        val prefs = prefsStore.getDrivePrefs()
        val remoteSha = wordMeta.sha256Checksum?.lowercase()
        if (remoteSha != null && remoteSha == prefs.wordFileSha256?.lowercase()) {
            return null
        }
        val text =
            when (val dl = driveClient.downloadFileUtf8(accessToken, wordMeta.id)) {
                is DriveApiResult.Ok -> dl.value
                else -> return null
            }
        val actualSha = remoteSha ?: CharacterJsonCodec.sha256Hex(text.toByteArray(Charsets.UTF_8))
        if (actualSha == prefs.wordFileSha256?.lowercase()) {
            return null
        }
        return try {
            val count = wordPriorityRepository.importFromText(text)
            prefsStore.updateDriveWordFile(wordMeta.id, actualSha)
            count
        } catch (_: Exception) {
            null
        }
    }

    private fun parseStageCode(fileName: String): String? {
        if (fileName.length != 9 || !fileName.endsWith(".json")) return null
        val code = fileName.substring(0, 4)
        if (code.any { it !in '0'..'9' && it !in 'A'..'F' }) return null
        val cp = code.toIntOrNull(16) ?: return null
        return if (cp in Character.MIN_CJK_CODEPOINT..Character.MAX_CJK_CODEPOINT) code else null
    }

    private sealed interface FolderResolve {
        data class Ok(
            val rootFolderId: String,
            val stageFolderId: String,
        ) : FolderResolve

        data class Error(
            val message: String,
        ) : FolderResolve
    }

    companion object {
        private const val DRIVE_MY_DRIVE_ROOT = "root"
        private const val ROOT_FOLDER_NAME = "CharEditor"
        private const val STAGE_FOLDER_NAME = "stage"
        private const val WORD_LIST_FILE_NAME = "word.txt"
        private const val MAX_STAGE_JSON_BYTES = 1024 * 1024
    }
}
