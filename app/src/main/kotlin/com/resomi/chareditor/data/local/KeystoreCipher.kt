package com.resomi.chareditor.data.local

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableEntryException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface SecretCipher {
    @Throws(GeneralSecurityException::class)
    fun encrypt(plaintext: ByteArray): ByteArray

    @Throws(GeneralSecurityException::class)
    fun decrypt(ciphertext: ByteArray): ByteArray

    /** Deletes any invalidated backing key so a subsequent [encrypt] can generate a fresh one. */
    fun resetKey() {}
}

/**
 * AES-256-GCM cipher framing `[1-byte ivLen][iv][ciphertext + 16-byte tag]`.
 * Uses `AndroidKeyStore` in production and accepts an injectable [SecretKey] provider for JVM tests.
 */
class AesGcmSecretCipher(
    private val keyProvider: () -> SecretKey,
    private val keyResetter: () -> Unit = {},
    private val provideRandomIv: Boolean = false,
) : SecretCipher {
    private val keyLock = Any()

    override fun encrypt(plaintext: ByteArray): ByteArray =
        try {
            encryptOnce(plaintext)
        } catch (e: KeyPermanentlyInvalidatedException) {
            resetKey()
            encryptOnce(plaintext)
        } catch (e: UnrecoverableKeyException) {
            resetKey()
            encryptOnce(plaintext)
        } catch (e: UnrecoverableEntryException) {
            resetKey()
            encryptOnce(plaintext)
        }

    private fun encryptOnce(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val key = synchronized(keyLock) { keyProvider() }
        if (provideRandomIv) {
            val iv = ByteArray(GCM_IV_BYTES).also { SecureRandom().nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        } else {
            // AndroidKeyStore generates a hardware-backed random IV automatically when omitted.
            cipher.init(Cipher.ENCRYPT_MODE, key)
        }
        val iv = cipher.iv
        require(iv != null && iv.size == GCM_IV_BYTES) { "Invalid GCM IV length" }
        val encrypted = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + encrypted.size).apply {
            this[0] = iv.size.toByte()
            iv.copyInto(this, destinationOffset = 1)
            encrypted.copyInto(this, destinationOffset = 1 + iv.size)
        }
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        if (ciphertext.size <= 1 + GCM_IV_BYTES + GCM_TAG_BYTES) {
            throw GeneralSecurityException("Truncated encrypted secret payload")
        }
        val ivLen = ciphertext[0].toInt() and 0xFF
        if (ivLen != GCM_IV_BYTES) {
            throw GeneralSecurityException("Unsupported GCM IV length: $ivLen")
        }
        val iv = ciphertext.copyOfRange(1, 1 + ivLen)
        val body = ciphertext.copyOfRange(1 + ivLen, ciphertext.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val key = synchronized(keyLock) { keyProvider() }
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(body)
    }

    override fun resetKey() {
        synchronized(keyLock) {
            keyResetter()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "chareditor_github_pat_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16

        fun androidKeystore(keyAlias: String = DEFAULT_KEY_ALIAS): AesGcmSecretCipher =
            AesGcmSecretCipher(
                keyProvider = { getOrCreateKeystoreKey(keyAlias) },
                keyResetter = { deleteKeystoreKey(keyAlias) },
                provideRandomIv = false,
            )

        private fun deleteKeystoreKey(alias: String) {
            try {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (keyStore.containsAlias(alias)) {
                    keyStore.deleteEntry(alias)
                }
            } catch (_: Exception) {
                // Best-effort cleanup; next key generation will overwrite or fail cleanly.
            }
        }

        private fun getOrCreateKeystoreKey(alias: String): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry
            if (existing != null) return existing.secretKey

            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec =
                KeyGenParameterSpec
                    .Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            generator.init(spec)
            return generator.generateKey()
        }
    }
}
