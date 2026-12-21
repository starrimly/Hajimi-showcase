package com.starrim.andriodhajimi.core.state

import java.io.InputStream
import java.net.URI
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.*

/** Only authenticated, time-bounded, read-only events cross this boundary. */
object RelayCodec {
    const val MAX_AGE_MS = 60 * 60 * 1000L
    data class Event(val id: String, val time: Long, val key: String, val title: String,
                     val message: String, val severity: AlertSeverity, val source: AlertSource)

    private val cursorPattern = Regex("[a-zA-Z0-9_-]{8,64}")
    fun since(cursor: String, savedAt: Long, now: Long): String =
        cursor.takeIf { it.matches(cursorPattern) && savedAt in (now - MAX_AGE_MS)..now } ?: "1h"

    internal fun alertKey(raw: String, id: String): String =
        if (raw.length in 1..160 && raw.none { it.isISOControl() }) "remote:alert:$raw" else "remote:$id"

    /** A local alert can suppress its own relay copy but may never be overwritten by that copy. */
    fun shouldNotify(event: Event, alerts: List<HajimiAlertRecord>, hooks: List<HookEventRecord>): Boolean {
        if (event.key.startsWith("hook:")) {
            val id = event.key.removePrefix("hook:").substringBeforeLast(':')
            val task = hooks.firstOrNull { it.eventId == id }
            if (task != null && (task.tsMillis > event.time ||
                    (task.acknowledged && task.tsMillis == event.time))) return false
        }
        val localKey = if (event.key.startsWith("remote:alert:")) event.key.removePrefix("remote:alert:") else null
        return alerts.none { record ->
            (record.dedupKey == event.key || (record.source == event.source && record.dedupKey == localKey)) &&
                record.timestampMillis >= event.time
        }
    }

    data class Page(val cursor: String?, val more: Boolean)

    /** Consume only whole ntfy records. The last outer id is a cursor, never an alert identifier. */
    fun readPage(input: InputStream, topic: String, previous: String, consume: (String) -> Unit): Page {
        val bytes = input.buffered()
        val line = ByteArray(8192)
        var used = 0
        var total = 0
        var count = 0
        var cursor: String? = null
        while (total < 2 * 1024 * 1024) {
            val byte = bytes.read()
            total++
            if (byte != -1 && byte != 10) {
                if (used < line.size) line[used] = byte.toByte()
                used++
                continue
            }
            if (used in 1..line.size) {
                val outer = runCatching { Json.parseToJsonElement(String(line, 0, used, Charsets.UTF_8)).jsonObject }.getOrNull()
                fun field(name: String) = (outer?.get(name) as? JsonPrimitive)?.contentOrNull
                if (field("event") == "message" && field("topic") == topic) {
                    field("message")?.takeIf { it.startsWith("HJM1.") }?.let(consume)
                    val id = field("id")
                    if (id != null && id.matches(cursorPattern) && id != previous) {
                        cursor = id
                        count++
                        if (count >= 128 || total >= 512 * 1024) return Page(cursor, true)
                    }
                }
            }
            used = 0
            if (byte == -1) return Page(cursor, false)
        }
        require(cursor != null) { "Invalid relay stream" }
        return Page(cursor, true)
    }
    fun topic(address: String): String {
        val uri = URI(address)
        require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
            uri.rawFragment == null && uri.rawQuery == null && uri.port in -1..65535 && uri.port != 0)
        require(uri.rawPath.matches(Regex("/[a-zA-Z0-9_-]{1,64}")))
        return uri.rawPath.drop(1)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

    fun open(packet: String, secret: String, topic: String, now: Long): Event? = runCatching {
        require(secret.length >= 32 && packet.startsWith("HJM1.") && packet.length <= 3300)
        val bytes = Base64.getUrlDecoder().decode(packet.substring(5))
        require(bytes.size in 29..2428)
        val context = ("hajimi/notify/v1/" + topic).toByteArray()
        val prk = hmac("hajimi/relay/v1".toByteArray(), secret.toByteArray())
        val key = hmac(prk, context + 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key,"AES"), GCMParameterSpec(128,bytes,0,12))
        cipher.updateAAD(context)
        val decoded = cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString(throwOnInvalidSequence = true)
        val obj = Json.parseToJsonElement(decoded).jsonObject
        fun str(k: String) = obj[k]?.jsonPrimitive?.contentOrNull.orEmpty().filterNot {
            it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
        }.trim()
        val ts = obj.getValue("time").jsonPrimitive.long
        require(ts in (now - MAX_AGE_MS)..(now + 60_000))
        val id = str("id")
        require(id.matches(Regex("[a-fA-F0-9-]{36}")))
        val title = str("title").take(100)
        require(title.isNotEmpty())
        val message = str("detail").take(200)
        val error = AlertSeverity.ERROR
        val warn = AlertSeverity.WARN
        when (str("kind")) {
            "task" -> {
                val event = str("event")
                require(event.length in 1..128)
                val (status, label) = when (str("state")) {
                    "failed" -> "failed" to "任务失败"
                    "waiting_input" -> "waiting" to "等待输入"
                    "completed" -> "done" to "已完成"
                    else -> error("Not a task result")
                }
                Event(id, ts, "hook:$event:$status","$label · $title",message,
                    if (status == "failed") error else warn, AlertSource.PC)
            }
            "alert" -> Event(id, ts, alertKey(str("dedup_key"), id),title,message,
                if (obj["urgent"]?.jsonPrimitive?.booleanOrNull == true) error else warn,
                when(str("source").lowercase()) {
                    "vps" -> AlertSource.VPS
                    "quota" -> AlertSource.QUOTA
                    "security" -> AlertSource.SECURITY
                    else -> AlertSource.PC
                })
            "test" -> Event(id, ts, "remote:test", title, message, warn, AlertSource.SECURITY)
            else -> error("Unknown message")
        }
    }.getOrNull()
}
