package com.resomi.chareditor.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

data class DriveFolderPrefs(
    val linked: Boolean = false,
    val rootFolderId: String? = null,
    val stageFolderId: String? = null,
    val wordFileId: String? = null,
    val wordFileSha256: String? = null,
)

interface AppPrefsStore {
    val drivePrefsFlow: Flow<DriveFolderPrefs>

    suspend fun getDrivePrefs(): DriveFolderPrefs

    suspend fun setDriveLinked(linked: Boolean)

    suspend fun updateDriveFolderIds(
        rootFolderId: String?,
        stageFolderId: String?,
    )

    suspend fun updateDriveWordFile(
        wordFileId: String?,
        wordFileSha256: String?,
    )

    suspend fun clearDrivePrefs()
}

/**
 * Non-secret Preferences DataStore under `datastore/` storing verified Google Drive folder IDs
 * (`CharEditor/`, `CharEditor/stage/`, `word.txt`) so `DRIVE_FILE` sync never duplicates folders.
 */
class DataStoreAppPrefsStore(
    private val dataStore: DataStore<Preferences>,
) : AppPrefsStore {
    override val drivePrefsFlow: Flow<DriveFolderPrefs> =
        dataStore.data
            .catch { err ->
                if (err is IOException) emit(emptyPreferences()) else throw err
            }.map(::toDrivePrefs)

    override suspend fun getDrivePrefs(): DriveFolderPrefs = drivePrefsFlow.first()

    override suspend fun setDriveLinked(linked: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_DRIVE_LINKED] = linked
        }
    }

    override suspend fun updateDriveFolderIds(
        rootFolderId: String?,
        stageFolderId: String?,
    ) {
        dataStore.edit { prefs ->
            if (rootFolderId != null) prefs[KEY_DRIVE_ROOT_ID] = rootFolderId else prefs.remove(KEY_DRIVE_ROOT_ID)
            if (stageFolderId != null) prefs[KEY_DRIVE_STAGE_ID] = stageFolderId else prefs.remove(KEY_DRIVE_STAGE_ID)
        }
    }

    override suspend fun updateDriveWordFile(
        wordFileId: String?,
        wordFileSha256: String?,
    ) {
        dataStore.edit { prefs ->
            if (wordFileId != null) prefs[KEY_DRIVE_WORD_ID] = wordFileId else prefs.remove(KEY_DRIVE_WORD_ID)
            if (wordFileSha256 != null) {
                prefs[KEY_DRIVE_WORD_SHA256] = wordFileSha256
            } else {
                prefs.remove(KEY_DRIVE_WORD_SHA256)
            }
        }
    }

    override suspend fun clearDrivePrefs() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_DRIVE_LINKED)
            prefs.remove(KEY_DRIVE_ROOT_ID)
            prefs.remove(KEY_DRIVE_STAGE_ID)
            prefs.remove(KEY_DRIVE_WORD_ID)
            prefs.remove(KEY_DRIVE_WORD_SHA256)
        }
    }

    private fun toDrivePrefs(prefs: Preferences): DriveFolderPrefs =
        DriveFolderPrefs(
            linked = prefs[KEY_DRIVE_LINKED] ?: false,
            rootFolderId = prefs[KEY_DRIVE_ROOT_ID],
            stageFolderId = prefs[KEY_DRIVE_STAGE_ID],
            wordFileId = prefs[KEY_DRIVE_WORD_ID],
            wordFileSha256 = prefs[KEY_DRIVE_WORD_SHA256],
        )

    companion object {
        private const val DATASTORE_NAME = "chareditor_prefs"
        private val KEY_DRIVE_LINKED = booleanPreferencesKey("drive_linked")
        private val KEY_DRIVE_ROOT_ID = stringPreferencesKey("drive_root_folder_id")
        private val KEY_DRIVE_STAGE_ID = stringPreferencesKey("drive_stage_folder_id")
        private val KEY_DRIVE_WORD_ID = stringPreferencesKey("drive_word_file_id")
        private val KEY_DRIVE_WORD_SHA256 = stringPreferencesKey("drive_word_file_sha256")

        fun create(context: Context): DataStoreAppPrefsStore {
            val store =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    produceFile = { context.applicationContext.preferencesDataStoreFile(DATASTORE_NAME) },
                )
            return DataStoreAppPrefsStore(store)
        }
    }
}
