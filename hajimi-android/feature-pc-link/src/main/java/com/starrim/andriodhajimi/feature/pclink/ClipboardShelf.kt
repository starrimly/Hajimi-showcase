package com.starrim.andriodhajimi.feature.pclink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.starrim.andriodhajimi.core.state.HajimiSecureVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class ClipEntry(
    val text: String,
    val fromPc: Boolean,
    val time: Long,
    val starred: Boolean = false,
) {
    override fun toString() = "ClipEntry(length=${text.length}, fromPc=$fromPc, starred=$starred)"
}

internal object ClipPolicy {
    const val HOUR = 3_600_000L
    const val MAX_FAVORITES = 10
    const val MAX_RECENTS = 20

    fun update(
        current: List<ClipEntry>,
        now: Long,
        hours: Int,
        incoming: ClipEntry? = null,
    ): List<ClipEntry> {
        val previous = current.find { it.text == incoming?.text }
        val ordered = listOfNotNull(incoming?.copy(starred = previous?.starred ?: incoming.starred)) + current
        val clean = ordered.filter { it.text.isNotBlank() && it.text.length <= ClipboardBridge.MAX_CLIPBOARD_CHARS }
            .distinctBy { it.text }.sortedByDescending { it.time }
        return clean.filter { it.starred }.take(MAX_FAVORITES) +
            clean.filter { !it.starred && hours > 0 && it.time <= now && now - it.time < hours * HOUR }
                .take(MAX_RECENTS)
    }
}

/** Only explicitly starred entries are persisted, and only inside the existing encrypted vault. */
internal class ClipboardShelf(private val context: Context) {
    private val prefs = context.getSharedPreferences("hajimi_clipboard", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val vault = HajimiSecureVault.getInstance(context)
    private val _hours = MutableStateFlow(prefs.getInt("hours", 0))
    val hours = _hours.asStateFlow()
    private val _entries = MutableStateFlow<List<ClipEntry>>(emptyList())
    val entries = _entries.asStateFlow()
    private val expire = Runnable { prune() }
    private var vaultKey: String? = null

    @Synchronized
    fun bind(fingerprint: String?) {
        val key = fingerprint?.takeIf(PinnedLanTlsFactory::isValidSha256Hex)?.let {
            "clipboard_stars_" + PinnedLanTlsFactory.normalizeFingerprint(it)
        }
        if (key == vaultKey) return
        vaultKey = key
        val saved = key?.let { vault.getString(it) }
        val restored = saved?.let { runCatching { Json.decodeFromString<List<ClipEntry>>(it) }.getOrNull() }
        publish(restored.orEmpty().filter { it.starred })
    }

    @Synchronized
    fun configure(value: Int) {
        require(value in setOf(0, 1, 24))
        _hours.value = value
        prefs.edit().putInt("hours", value).apply()
        prune()
    }

    @Synchronized
    fun add(text: String, fromPc: Boolean) {
        if (vaultKey == null || hours.value == 0) return
        val current = _entries.value
        val now = System.currentTimeMillis()
        val next = ClipPolicy.update(current, now, hours.value, ClipEntry(text, fromPc, now))
        publish(next, persist = current.any { it.text == text && it.starred })
    }

    @Synchronized
    fun toggle(entry: ClipEntry): Boolean {
        if (vaultKey == null || entry !in _entries.value) return false
        if (!entry.starred && _entries.value.count { it.starred } >= ClipPolicy.MAX_FAVORITES) return false
        publish(_entries.value.map { if (it == entry) it.copy(starred = !it.starred) else it }, persist = true)
        return true
    }

    @Synchronized
    fun delete(entry: ClipEntry) = publish(_entries.value - entry, persist = entry.starred)

    @Synchronized
    fun clearRecent() = publish(_entries.value.filter { it.starred })

    @Synchronized
    fun prune() = publish(_entries.value)

    @Synchronized
    fun copy(entry: ClipEntry): Boolean {
        prune()
        if (entry !in _entries.value) return false
        return runCatching {
            requireNotNull(context.getSystemService(ClipboardManager::class.java))
                .setPrimaryClip(ClipData.newPlainText("Hajimi", entry.text))
        }.isSuccess
    }

    private fun publish(items: List<ClipEntry>, persist: Boolean = false) {
        val now = System.currentTimeMillis()
        val clean = ClipPolicy.update(items, now, hours.value)
        _entries.value = clean
        if (persist) vaultKey?.let { key ->
            val favorites = clean.filter { it.starred }
            if (favorites.isEmpty()) vault.remove(key) else vault.putString(key, Json.encodeToString(favorites))
        }
        handler.removeCallbacks(expire)
        clean.lastOrNull { !it.starred }?.let {
            handler.postDelayed(expire, (it.time + hours.value * ClipPolicy.HOUR - now).coerceAtLeast(1L))
        }
    }
}
