package com.starrim.andriodhajimi.wrist

import com.starrim.andriodhajimi.HajimiApplication
import com.starrim.andriodhajimi.R
import com.starrim.andriodhajimi.core.state.ConnectionPhase
import com.starrim.andriodhajimi.core.state.HookEventRecord
import com.starrim.wristlink.WristChannel
import com.starrim.wristlink.WristService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

internal object WristFeed {
    // Only the bridge's typed, redacted events. Never forward hook bodies, logs or executable actions.
    fun encode(records: List<HookEventRecord>, online: Boolean, now: Long): String {
        val rows = records.sortedByDescending { it.tsMillis }.distinctBy { it.eventId }.mapNotNull { record ->
            if (record.acknowledged) return@mapNotNull null
            val card = record.wristCard ?: return@mapNotNull null
            val (source, id, task, kind, tool, stamp) = card
            val age = now - stamp
            if (age < -30 || age >= (if (card.pending) 900 else 86400)) return@mapNotNull null
            card.pending to buildJsonObject {
                put("id", id); put("source", source); put("task", task)
                put("kind", kind); put("tool", tool); put("at", stamp)
            }
        }.sortedByDescending { it.first }
        return buildJsonObject {
            put("v", 1); put("at", now); put("pc", online)
            put("test_v", 1)
            put("events", JsonArray(rows.take(20).map { it.second }))
            put("omitted", (rows.size - 20).coerceAtLeast(0))
        }.toString()
    }
}

internal class PhoneRelayService : WristService() {
    companion object {
        private val active = MutableStateFlow<WristCheck?>(null)
        val diagnostic = active.asStateFlow()
    }

    override val phone = true
    override val icon = R.drawable.companion_glyph

    override suspend fun session(channel: WristChannel, read: () -> String): Unit = coroutineScope {
        val app = application as HajimiApplication
        val sync = app.wristSync
        val repo = app.stateRepository
        val probe = WristCheck(this, channel::send)
        active.value = probe
        coroutineContext.job.invokeOnCompletion { active.compareAndSet(probe, null) }
        fun reply(id: String, deleted: Long, status: String) {
            channel.send(buildJsonObject {
                put("type", "receipt"); put("id", id); put("deleted", deleted); put("status", status)
            }.toString())
        }
        // Send final receipts only for records submitted on this connection.
        val waiting = java.util.concurrent.ConcurrentHashMap<String, Long>()
        launch {
            sync.delivered.collect { saved ->
                if (waiting.remove(saved.id, saved.deleted)) reply(saved.id, saved.deleted, saved.result)
            }
        }
        launch {
            val pulse = flow { while (true) { emit(Unit); delay(60_000) } }
            combine(repo.hookEvents, repo.pcLiveState.map { it.phase }.distinctUntilChanged(), pulse) { events, phase, _ ->
                WristFeed.encode(events, phase == ConnectionPhase.CONNECTED, System.currentTimeMillis() / 1000)
            }.collect { channel.send(it) }
        }
        while (isActive) {
            val raw = read()
            if (raw == "ping" || raw == "ping/test1" || raw == "ping/test1-stale") {
                probe.negotiate(raw != "ping", raw != "ping/test1-stale")
                continue
            }
            val item = Json.parseToJsonElement(raw).jsonObject
            if (item["type"]?.jsonPrimitive?.content == "test_receipt") {
                probe.receipt(item.getValue("id").jsonPrimitive.content, item.getValue("status").jsonPrimitive.content)
                continue
            }
            require(item["type"]?.jsonPrimitive?.content == "moment")
            val id = item.getValue("id").jsonPrimitive.content
            val kind = item.getValue("kind").jsonPrimitive.content
            val millis = item.getValue("millis").jsonPrimitive.long
            val deleted = item.getValue("deleted").jsonPrimitive.long
            // Let the watch retry when clocks agree, without disconnecting all other traffic.
            if (maxOf(millis, deleted) > System.currentTimeMillis() + 300_000L) continue
            waiting[id] = deleted
            val status = sync.receive(id, kind, millis, deleted)
            if (status != "phone") waiting.remove(id, deleted)
            reply(id, deleted, status)
        }
    }
}
