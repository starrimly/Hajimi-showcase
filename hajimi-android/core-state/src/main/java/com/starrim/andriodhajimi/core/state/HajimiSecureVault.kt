package com.starrim.andriodhajimi.core.state

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom

/**
 * Unified Android Keystore (AES-256-GCM MasterKey) + EncryptedSharedPreferences vault.
 *
 * Stores all sensitive user secrets strictly at rest on device:
 * - PC pairing token
 * - Notion Internal Integration token & DB config
 * - AI provider API keys
 * - VPS probe endpoint / Bearer token / HMAC secret / SSH Ed25519 private key
 * - User city/coordinates & weather cache
 * - Kindle Send-to-Kindle email & New 3DS LL LAN node info
 * - Random 256-bit SQLCipher Room database passphrase
 *
 * Never writes secret values to Logcat, crash logs, DataStore plaintext, or cloud backups.
 */
class HajimiSecureVault private constructor(context: Context) {

    private val appContext = context.applicationContext

    private val prefs: SharedPreferences by lazy {
        createEncryptedPrefs()
    }

    private fun createEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            appContext,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    /** Single encrypted transaction for shared configuration. Refuse to overwrite unreadable entries. */
    @Synchronized
    fun commitProfiles(quotaPayload: String, nodePayload: String): Boolean = runCatching {
        val keys = mapOf(KEY_QUOTA_PAYLOAD to quotaPayload, KEY_VPS_NODES_JSON to nodePayload)
        val previous = keys.keys.associateWith { prefs.getString(it, null) }
        val editor = prefs.edit()
        keys.forEach { (k, v) -> editor.putString(k, v) }
        if (editor.commit()) return@runCatching true
        // SharedPreferences can publish in-memory changes before a failed disk write.
        val restore = prefs.edit()
        previous.forEach { (k, v) -> if (v == null) restore.remove(k) else restore.putString(k, v) }
        restore.commit()
        false
    }.getOrDefault(false)

    @Synchronized
    fun commitString(key: String, value: String?): Boolean = runCatching {
        val edit = prefs.edit()
        if (value == null) edit.remove(key) else edit.putString(key, value)
        edit.commit()
    }.getOrDefault(false)

    @Synchronized
    fun getString(key: String): String? {
        return runCatching { prefs.getString(key, null) }.getOrNull()
    }

    @Synchronized
    fun putString(key: String, value: String?) {
        runCatching {
            val editor = prefs.edit()
            if (value == null) {
                editor.remove(key)
            } else {
                editor.putString(key, value)
            }
            editor.apply()
        }
    }

    @Synchronized
    fun remove(key: String) {
        runCatching { prefs.edit().remove(key).apply() }
    }

    /**
     * Returns a persistent 32-byte (256-bit) cryptographically random passphrase for SQLCipher.
     * Generated once on first launch and sealed inside Keystore-backed EncryptedSharedPreferences.
     */
    @Synchronized
    fun getOrCreateDatabasePassphraseBytes(): ByteArray {
        val existing = getString(KEY_RUMI_SQLCIPHER_PASS)
        if (!existing.isNullOrBlank()) {
            val decoded = runCatching { Base64.decode(existing, Base64.NO_WRAP) }.getOrNull()
            if (decoded != null && decoded.size >= 32) {
                return decoded
            }
        }
        val fresh = ByteArray(32)
        SecureRandom().nextBytes(fresh)
        putString(KEY_RUMI_SQLCIPHER_PASS, Base64.encodeToString(fresh, Base64.NO_WRAP))
        return fresh
    }

    companion object {
        const val PREFS_FILE_NAME = "hajimi_secure_vault_v1"

        const val KEY_PC_TOKEN = "pc_pairing_token"
        const val KEY_QUOTA_PAYLOAD = "quota_vault_payload_json"
        const val KEY_RUMI_SETTINGS = "rumi_settings_payload_json"
        const val KEY_RUMI_WEATHER_CACHE = "rumi_weather_cache_json"
        const val KEY_RUMI_STEPS_BASELINE = "rumi_steps_baseline_json"
        const val KEY_VPS_CONFIG = "vps_node_config_json"
        const val KEY_VPS_NODES_JSON = "vps_nodes_config_json"
        const val KEY_VPS_SSH_ED25519_KEY = "vps_ssh_ed25519_private_key"
        const val KEY_N3DS_CONFIG = "n3ds_lan_config_json"
        const val KEY_N3DS_PLAYLOG = "n3ds_playlog_summary_json"
        const val KEY_KINDLE_EMAIL = "kindle_send_to_email"
        private const val KEY_RUMI_SQLCIPHER_PASS = "rumi_sqlcipher_db_passphrase_b64"

        @Volatile
        private var INSTANCE: HajimiSecureVault? = null

        fun getInstance(context: Context): HajimiSecureVault {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: HajimiSecureVault(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
