package com.starrim.andriodhajimi.feature.quota

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.starrim.andriodhajimi.core.state.HajimiSecureVault
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local-only vault backed by Android Keystore + EncryptedSharedPreferences ([HajimiSecureVault]).
 * Automatically migrates any legacy AES-GCM file (`quota_vault.enc`) on first read and deletes it.
 */
class QuotaVaultCrypto(context: Context) {

    private val appContext = context.applicationContext
    private val secureVault = HajimiSecureVault.getInstance(appContext)
    private val legacyVaultFile: File
        get() = File(appContext.filesDir, VAULT_FILE_NAME)

    fun writeEncryptedUtf8(plainText: String) {
        secureVault.putString(HajimiSecureVault.KEY_QUOTA_PAYLOAD, plainText)
        cleanupLegacyFile()
    }

    fun readDecryptedUtf8(): String? {
        val current = secureVault.getString(HajimiSecureVault.KEY_QUOTA_PAYLOAD)
        if (!current.isNullOrBlank()) {
            cleanupLegacyFile()
            return current
        }
        val migrated = readLegacyFileUtf8() ?: return null
        secureVault.putString(HajimiSecureVault.KEY_QUOTA_PAYLOAD, migrated)
        cleanupLegacyFile()
        return migrated
    }

    private fun readLegacyFileUtf8(): String? {
        val file = legacyVaultFile
        if (!file.exists() || file.length() < 16L) return null
        return runCatching {
            val bytes = file.readBytes()
            if (bytes[0] != FORMAT_VERSION) return null
            val ivLen = bytes[1].toInt() and 0xFF
            if (ivLen <= 0 || bytes.size <= 2 + ivLen) return null
            val iv = bytes.copyOfRange(2, 2 + ivLen)
            val cipherBytes = bytes.copyOfRange(2 + ivLen, bytes.size)

            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val key = keyStore.getKey(KEY_ALIAS, null) as? SecretKey ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun cleanupLegacyFile() {
        runCatching {
            if (legacyVaultFile.exists()) legacyVaultFile.delete()
            val tmp = File(appContext.filesDir, "$VAULT_FILE_NAME.tmp")
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        const val VAULT_FILE_NAME = "quota_vault.enc"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "hajimilink_quota_vault_aes256_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT_VERSION: Byte = 1
        private const val GCM_TAG_BITS = 128
    }
}
