package com.resomi.chareditor.data.local

import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class PatStorageTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun generateAes256Key(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun saveReadClear_roundTripsRealAes256GcmAndRandomizesIv() =
        runTest {
            val key = generateAes256Key()
            val cipher = AesGcmSecretCipher(keyProvider = { key }, provideRandomIv = true)
            val file = File(tempFolder.root, "secrets_roundtrip.preferences_pb")
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = backgroundScope,
                    produceFile = { file },
                )
            val store = DataStoreGitHubPatStore(dataStore, cipher)

            assertFalse(store.hasPatFlow.first())
            assertEquals(PatReadResult.Missing, store.readPat())

            val token = "github_pat_11ABCDEF_exampleSecretToken123"
            store.savePat("  $token  ")
            assertTrue(store.hasPatFlow.first())
            assertEquals(PatReadResult.Present(token), store.readPat())

            // Verify raw DataStore file never contains plaintext PAT.
            val rawBytes = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(rawBytes.contains(token))

            // Verify encrypt uses randomized IVs.
            val ct1 = cipher.encrypt(token.toByteArray(Charsets.UTF_8))
            val ct2 = cipher.encrypt(token.toByteArray(Charsets.UTF_8))
            assertNotEquals(ct1.toList(), ct2.toList())

            store.clearPat()
            assertFalse(store.hasPatFlow.first())
            assertEquals(PatReadResult.Missing, store.readPat())
        }

    @Test
    fun readPat_wrongKeyAeadBadTagAutoClearsSecretWithoutCrashing() =
        runTest {
            var activeKey = generateAes256Key()
            val cipher = AesGcmSecretCipher(keyProvider = { activeKey }, provideRandomIv = true)
            val file = File(tempFolder.root, "secrets_invalidated.preferences_pb")
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = backgroundScope,
                    produceFile = { file },
                )
            val store = DataStoreGitHubPatStore(dataStore, cipher)

            store.savePat("github_pat_valid_before_key_reset")
            assertTrue(store.hasPatFlow.first())

            // Rotate key -> triggers real AEADBadTagException on decrypt.
            activeKey = generateAes256Key()
            val res = store.readPat()
            assertTrue(res is PatReadResult.ClearedInvalid)
            assertFalse(store.hasPatFlow.first())
            assertEquals(PatReadResult.Missing, store.readPat())
        }

    @Test
    fun invalidatedKey_resetsKeyAliasAndAllowsSubsequentSaveAndRead() =
        runTest {
            var invalidated = false
            var keyResetCount = 0
            var activeKey = generateAes256Key()
            val delegate = AesGcmSecretCipher(keyProvider = { activeKey }, provideRandomIv = true)
            val fakeKeystoreCipher =
                object : SecretCipher {
                    override fun encrypt(plaintext: ByteArray): ByteArray {
                        if (invalidated) {
                            resetKey()
                        }
                        return delegate.encrypt(plaintext)
                    }

                    override fun decrypt(ciphertext: ByteArray): ByteArray {
                        if (invalidated) throw KeyPermanentlyInvalidatedException("Biometric enrollment changed")
                        return delegate.decrypt(ciphertext)
                    }

                    override fun resetKey() {
                        keyResetCount++
                        invalidated = false
                        activeKey = generateAes256Key()
                    }
                }
            val file = File(tempFolder.root, "secrets_key_invalidated.preferences_pb")
            val dataStore =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    scope = backgroundScope,
                    produceFile = { file },
                )
            val store = DataStoreGitHubPatStore(dataStore, fakeKeystoreCipher)

            store.savePat("github_pat_old")
            invalidated = true

            val res = store.readPat()
            assertTrue(res is PatReadResult.ClearedInvalid)
            assertEquals(1, keyResetCount)
            assertFalse(store.hasPatFlow.first())

            // Re-entering a new PAT succeeds cleanly after alias reset.
            store.savePat("github_pat_new_after_reset")
            assertEquals(PatReadResult.Present("github_pat_new_after_reset"), store.readPat())
        }

    @Test
    fun readPat_corruptedBase64AutoClearsGracefully() =
        runTest {
            val key = generateAes256Key()
            val cipher = AesGcmSecretCipher(keyProvider = { key }, provideRandomIv = true)
            val file = File(tempFolder.root, "secrets_corrupt_b64.preferences_pb")
            val dataStore =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    scope = backgroundScope,
                    produceFile = { file },
                )
            dataStore.edit { it[stringPreferencesKey("github_pat_aes_gcm")] = "!!!not-base64!!!" }
            val store = DataStoreGitHubPatStore(dataStore, cipher)

            val res = store.readPat()
            assertTrue(res is PatReadResult.ClearedInvalid)
            assertFalse(store.hasPatFlow.first())
        }

    @Test(expected = IllegalArgumentException::class)
    fun savePat_rejectsNewlineOrControlChars() =
        runTest {
            val key = generateAes256Key()
            val cipher = AesGcmSecretCipher(keyProvider = { key }, provideRandomIv = true)
            val file = File(tempFolder.root, "secrets_bad.preferences_pb")
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = backgroundScope,
                    produceFile = { file },
                )
            val store = DataStoreGitHubPatStore(dataStore, cipher)
            store.savePat("github_pat_abc\ndef")
        }
}
