package com.starrim.andriodhajimi.feature.pclink

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** A battery warning is a transition. Hovering at the threshold must not repeat the warning. */
internal class BatteryLatch {
    private var notified = false

    @Synchronized
    fun update(level: Int?, charging: Boolean?, limit: Int): Boolean {
        if (limit == 0 || charging == true || (level != null && level >= limit + 5)) notified = false
        if (limit <= 0 || level == null || level !in 0..limit || charging != false || notified) return false
        notified = true
        return true
    }
}

internal data class PeerAck(val key: String, val timestamp: Long) {
    companion object {
        fun parse(data: JsonObject, now: Long): PeerAck? {
            val key = (data["dedup_key"] as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
            val ts = (data["ts"] as? JsonPrimitive)?.longOrNull ?: return null
            if (key.length !in 1..180 || ts !in 1L..(now + 300_000L)) return null
            return PeerAck(key, ts)
        }
    }
}

internal class PeerSignals(private val context: Context?) {
    val route = MutableStateFlow("")
    val reason = MutableStateFlow<String?>(null)
    val intentionalAt = MutableStateFlow(0L)
    val active = MutableStateFlow(false)
    val level = MutableStateFlow<Int?>(null)
    val charging = MutableStateFlow<Boolean?>(null)

    private val preferences = context?.getSharedPreferences("hajimi_peer_power", Context.MODE_PRIVATE)
    val threshold = MutableStateFlow(preferences?.getInt("warning", 20)?.coerceIn(0, 50) ?: 20)
    val sharePower = MutableStateFlow(preferences?.getBoolean("share", false) ?: false)
    private val latch = BatteryLatch()
    private var lastReport = 0L

    @Synchronized
    fun configure(limit: Int, share: Boolean) {
        threshold.value = limit.coerceIn(0, 50)
        sharePower.value = share
        lastReport = 0L
        preferences?.edit()?.putInt("warning", threshold.value)?.putBoolean("share", share)?.apply()
    }

    fun connected(transport: String) {
        route.value = transport
        reason.value = null
        intentionalAt.value = 0L
    }

    fun disconnected() {
        active.value = false
        level.value = null
        charging.value = null
        route.value = ""
    }

    fun goingOffline(message: JsonObject) {
        val value = (message["reason"] as? JsonPrimitive)?.contentOrNull ?: return
        if (value !in setOf("exit", "shutdown", "sleep")) return
        reason.value = value
        intentionalAt.value = System.currentTimeMillis()
    }

    fun update(payload: PcStatusPayload, notify: ((Int) -> Unit)?) {
        active.value = payload.userActive == true
        val percent = payload.batteryPercent?.takeIf { it in 0..100 }
        level.value = percent
        charging.value = payload.batteryCharging?.takeIf { percent != null }
        if (latch.update(percent, charging.value, threshold.value)) percent?.let { notify?.invoke(it) }
    }

    // Piggyback on authenticated heartbeats. No alarms, wake locks or polling when disconnected.
    @Synchronized
    fun powerPayload(force: Boolean): String? {
        if (!sharePower.value) return null
        val now = SystemClock.elapsedRealtime()
        if (!force && lastReport > 0 && now - lastReport < 120_000L) return null
        lastReport = now
        val battery = context?.getSystemService(BatteryManager::class.java) ?: return null
        val percent = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (percent !in 0..100) return null
        return buildJsonObject {
            put("percent", percent)
            put("charging", battery.isCharging)
            put("threshold", threshold.value)
        }.toString()
    }
}

internal fun plannedOfflineLabel(reason: String?): String? = when (reason) {
    "sleep" -> "电脑休眠中"
    "shutdown" -> "电脑已关机"
    "exit" -> "桌面端已退出"
    else -> null
}
