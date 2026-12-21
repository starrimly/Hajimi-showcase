package com.starrim.andriodhajimi.feature.pclink

import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal enum class ServiceState(val label: String) {
    Down("离线"), Pending("重试中"), Stale("已过期"), Unknown("待确认"), Maintenance("维护中"), Up("在线")
}

internal data class ServiceReading(
    val name: String,
    val state: ServiceState,
    val ping: Int?,
    val samples: List<Pair<Long, Boolean>> = emptyList(),

)

internal object StatusPage {
    private const val limit = 512 * 1024
    private val page = Regex("""https://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)/status/([A-Za-z0-9_-]{1,80})/?""")
    private val client by lazy {
        OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun endpoints(address: String): Pair<String, String> {
        val (host, slug) = requireNotNull(page.matchEntire(address)).destructured
        require(".." !in host)
        val base = "https://$host/api/status-page"
        return "$base/$slug" to "$base/heartbeat/$slug"
    }

    private fun read(url: String): String {
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        return client.newCall(request).execute().use { response ->
            require(response.code == 200)
            val body = requireNotNull(response.body)
            require(body.contentLength() <= limit)
            val source = body.source()
            require(!source.request(limit + 1L))
            source.readUtf8()
        }
    }

    fun fetch(address: String): List<ServiceReading> {
        val (info, beats) = endpoints(address)
        return parse(read(info), read(beats), Instant.now().epochSecond)
    }

    private fun JsonObject.number(key: String): Int? =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

    private fun JsonObject.text(key: String) =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.epoch(): Long? = text("time")?.let { raw ->
        val time = raw.replace(' ', 'T')
        val iso = if (time.endsWith("Z") || time.indexOfAny(charArrayOf('+', '-'), 19) >= 0) time else time + "Z"
        runCatching { OffsetDateTime.parse(iso).toEpochSecond() }.getOrNull()
    }

    // Status-page times are UTC. A missing or stale beat must never count as online.
    fun parse(info: String, beats: String, now: Long): List<ServiceReading> {
        val groups = (Json.parseToJsonElement(info) as JsonObject)["publicGroupList"] as JsonArray
        val history = (Json.parseToJsonElement(beats) as JsonObject)["heartbeatList"] as JsonObject
        val services = linkedMapOf<Int, ServiceReading>()
        for (group in groups) {
            for (entry in (group as JsonObject)["monitorList"] as JsonArray) {
                val monitor = entry as JsonObject
                val id = requireNotNull(monitor.number("id"))
                require(id > 0)
                if (id in services) continue
                require(services.size < 128)
                val name = monitor.text("name").orEmpty().filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }
                    .trim().take(64).ifEmpty { "服务 $id" }
                val samples = sortedMapOf<Long, Boolean>()
                var latest: JsonObject? = null
                var newest: Long? = null
                for (beat in (history[id.toString()] as? JsonArray).orEmpty()) {
                    val stamp = (beat as? JsonObject)?.epoch() ?: continue
                    if (stamp in (now - 86_400)..now) {
                        when (beat.number("status")) {
                            0 -> samples[stamp] = false
                            1 -> samples[stamp] = true
                            else -> samples.remove(stamp)
                        }
                    }
                    if (newest == null || stamp >= newest) {
                        latest = beat
                        newest = stamp
                    }
                }
                val last = latest
                val time = newest
                val state = when {
                    time == null || time > now + 60 -> ServiceState.Unknown
                    now - time > 300 -> ServiceState.Stale
                    else -> when (last?.number("status")) {
                        0 -> ServiceState.Down
                        1 -> ServiceState.Up
                        2 -> ServiceState.Pending
                        3 -> ServiceState.Maintenance
                        else -> ServiceState.Unknown
                    }
                }
                val ping = last?.number("ping")?.takeIf { state == ServiceState.Up && it in 0..600000 }
                services[id] = ServiceReading(name, state, ping, samples.toList().takeLast(60))
            }
        }
        require(services.isNotEmpty())
        return services.values.sortedBy { it.state }
    }
}

/** Refresh only aggregate counts for an installed home-screen widget. */
fun refreshWidgetCounts(context: android.content.Context) {
    val file = android.util.AtomicFile(java.io.File(context.noBackupFilesDir, "status-page.txt"))
    fun current() = runCatching { file.openRead().bufferedReader().use { it.readLine()?.trim() } }.getOrNull()
    val address = current()?.takeIf { it.isNotBlank() } ?: return
    val prefs = context.getSharedPreferences("service_counts", 0)
    val started = System.currentTimeMillis()
    if (started - prefs.getLong("updatedAt", 0L) in 0L..60_000L) return
    val rows = StatusPage.fetch(address)
    if (address == current() && prefs.getLong("updatedAt", 0L) < started) {
        prefs.edit().putInt("online", rows.count { it.state == ServiceState.Up })
            .putInt("total", rows.size).putLong("updatedAt", System.currentTimeMillis()).apply()
    }
}
