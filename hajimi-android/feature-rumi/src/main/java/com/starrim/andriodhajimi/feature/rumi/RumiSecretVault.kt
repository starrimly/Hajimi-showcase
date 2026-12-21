package com.starrim.andriodhajimi.feature.rumi

import android.content.Context
import com.starrim.andriodhajimi.core.state.HajimiSecureVault
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts Rumi Notion token, database IDs, city coordinates, and Kindle config using
 * Android Keystore + EncryptedSharedPreferences ([HajimiSecureVault]).
 * Transparently migrates legacy `rumi_notion_vault.enc` and deletes the old file.
 */
class RumiSecretVault(context: Context) {

    private val appContext = context.applicationContext
    private val secureVault = HajimiSecureVault.getInstance(appContext)
    private val legacyVaultFile = File(appContext.filesDir, VAULT_FILE_NAME)

    fun readDecryptedUtf8(): String? {
        val current = secureVault.getString(HajimiSecureVault.KEY_RUMI_SETTINGS)
        if (!current.isNullOrBlank()) {
            cleanupLegacyFile()
            return current
        }
        val migrated = readLegacyFileUtf8() ?: return null
        secureVault.putString(HajimiSecureVault.KEY_RUMI_SETTINGS, migrated)
        cleanupLegacyFile()
        return migrated
    }

    fun writeEncryptedUtf8(plainText: String) {
        secureVault.putString(HajimiSecureVault.KEY_RUMI_SETTINGS, plainText)
        cleanupLegacyFile()
    }

    private fun readLegacyFileUtf8(): String? {
        if (!legacyVaultFile.exists()) return null
        return runCatching {
            val raw = legacyVaultFile.readBytes()
            if (raw.size <= 1 + IV_BYTES) return null
            val ivLen = raw[0].toInt() and 0xFF
            if (ivLen != IV_BYTES || raw.size <= 1 + ivLen) return null
            val iv = raw.copyOfRange(1, 1 + ivLen)
            val ciphertext = raw.copyOfRange(1 + ivLen, raw.size)
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val key = ks.getKey(KEY_ALIAS, null) as? SecretKey ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun cleanupLegacyFile() {
        runCatching {
            if (legacyVaultFile.exists()) legacyVaultFile.delete()
            val tmp = File(legacyVaultFile.parentFile, "$VAULT_FILE_NAME.tmp")
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        const val VAULT_FILE_NAME = "rumi_notion_vault.enc"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "hajimi_rumi_vault_aes256"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
    }
}
