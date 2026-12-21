package com.resomi.chareditor.data.local

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.UnrecoverableEntryException
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.AEADBadTagException

sealed interface PatReadResult {
    data class Present(
        val token: String,
    ) : PatReadResult

    data object Missing : PatReadResult

    data class ClearedInvalid(
        val reason: String,
    ) : PatReadResult
}

interface GitHubPatStore {
    val hasPatFlow: Flow<Boolean>

    suspend fun readPat(): PatReadResult

    suspend fun savePat(token: String)

    suspend fun clearPat()
}

/**
 * Stores the user's Fine-Grained GitHub PAT encrypted with [SecretCipher] in Preferences DataStore
 * under `datastore/` (excluded from Android Auto Backup in `data_extraction_rules.xml`).
 * Automatically clears corrupted or Keystore-invalidated ciphertexts (and resets dead Keystore
 * aliases) rather than crashing or locking out re-entry.
 */
class DataStoreGitHubPatStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher,
) : GitHubPatStore {
    override val hasPatFlow: Flow<Boolean> =
        dataStore.data
            .catch { err ->
                if (err is IOException) emit(emptyPreferences()) else throw err
            }.map { prefs ->
                !prefs[ENCRYPTED_PAT_KEY].isNullOrBlank()
            }

    override suspend fun readPat(): PatReadResult {
        val encoded =
            dataStore.data
                .catch { err ->
                    if (err is IOException) emit(emptyPreferences()) else throw err
                }.first()[ENCRYPTED_PAT_KEY]
                ?: return PatReadResult.Missing

        return try {
            val cipherBytes = Base64.getDecoder().decode(encoded)
            val plainBytes = cipher.decrypt(cipherBytes)
            val token = plainBytes.toString(Charsets.UTF_8).trim()
            plainBytes.fill(0)
            if (token.isEmpty()) {
                clearIfMatches(encoded)
                PatReadResult.ClearedInvalid("Stored GitHub PAT was empty and has been cleared")
            } else {
                PatReadResult.Present(token)
            }
        } catch (e: KeyPermanentlyInvalidatedException) {
            clearIfMatches(encoded)
            cipher.resetKey()
            PatReadResult.ClearedInvalid("Android Keystore key was invalidated; please re-enter your PAT")
        } catch (e: UnrecoverableKeyException) {
            clearIfMatches(encoded)
            cipher.resetKey()
            PatReadResult.ClearedInvalid("Android Keystore key was unrecoverable; please re-enter your PAT")
        } catch (e: UnrecoverableEntryException) {
            clearIfMatches(encoded)
            cipher.resetKey()
            PatReadResult.ClearedInvalid("Android Keystore key was unrecoverable; please re-enter your PAT")
        } catch (e: AEADBadTagException) {
            clearIfMatches(encoded)
            PatReadResult.ClearedInvalid("Stored GitHub PAT failed decryption; please re-enter your PAT")
        } catch (e: GeneralSecurityException) {
            clearIfMatches(encoded)
            PatReadResult.ClearedInvalid("Stored GitHub PAT could not be decrypted; please re-enter your PAT")
        } catch (e: IllegalArgumentException) {
            clearIfMatches(encoded)
            PatReadResult.ClearedInvalid("Stored GitHub PAT was corrupted; please re-enter your PAT")
        }
    }

    override suspend fun savePat(token: String) {
        val trimmed = token.trim()
        require(isValidPatFormat(trimmed)) {
            "GitHub PAT cannot be blank or contain whitespace/control characters"
        }
        val plainBytes = trimmed.toByteArray(Charsets.UTF_8)
        val encrypted =
            try {
                cipher.encrypt(plainBytes)
            } finally {
                plainBytes.fill(0)
            }
        val encoded = Base64.getEncoder().encodeToString(encrypted)
        dataStore.edit { prefs ->
            prefs[ENCRYPTED_PAT_KEY] = encoded
        }
    }

    override suspend fun clearPat() {
        dataStore.edit { prefs ->
            prefs.remove(ENCRYPTED_PAT_KEY)
        }
    }

    private suspend fun clearIfMatches(expectedEncoded: String) {
        dataStore.edit { prefs ->
            if (prefs[ENCRYPTED_PAT_KEY] == expectedEncoded) {
                prefs.remove(ENCRYPTED_PAT_KEY)
            }
        }
    }

    companion object {
        private const val DATASTORE_NAME = "chareditor_secrets"
        private val ENCRYPTED_PAT_KEY = stringPreferencesKey("github_pat_aes_gcm")

        fun isValidPatFormat(rawToken: String): Boolean {
            val trimmed = rawToken.trim()
            return trimmed.isNotEmpty() && trimmed.none { it.code < 0x21 || it.code > 0x7E }
        }

        fun create(context: Context): DataStoreGitHubPatStore {
            val store =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    produceFile = { context.applicationContext.preferencesDataStoreFile(DATASTORE_NAME) },
                )
            return DataStoreGitHubPatStore(
                dataStore = store,
                cipher = AesGcmSecretCipher.androidKeystore(),
            )
        }
    }
}
