package com.starrim.andriodhajimi.core.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地告警存储：写入、同类去重、手动关闭、清空与持久化往返。
 */
class HajimiAlertStoreTest {

    private class MemoryPersistence(initial: String? = null) : HajimiAlertPersistence {
        var stored: String? = initial
        var writeCount: Int = 0

        override fun read(): String? = stored

        override fun write(text: String) {
            stored = text
            writeCount += 1
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun newStore(
        persistence: MemoryPersistence = MemoryPersistence(),
        now: Long = 1_000L,
    ): Pair<HajimiAlertStore, MemoryPersistence> {
        return HajimiAlertStore(persistence, scope) { now } to persistence
    }

    @Test
    fun postingAlertPublishesActiveRecordAndUnreadCount() {
        val (store, _) = newStore()
        val record = store.postAlert(
            severity = AlertSeverity.ERROR,
            source = AlertSource.PC,
            title = "电脑已掉线",
            message = "与电脑的心跳连接已断开",
            dedupKey = "pc:offline",
        )

        assertEquals(1, store.alerts.value.size)
        assertEquals(1, store.activeAlerts.value.size)
        assertEquals(1, store.unreadCount.value)
        assertEquals(record.id, store.activeAlerts.value.first().id)
        assertTrue(record.active)
        assertFalse(record.acknowledged)
        assertTrue(store.hasActiveAlert())
    }

    @Test
    fun sameDedupKeyUpdatesTimestampInsteadOfDuplicating() {
        val persistence = MemoryPersistence()
        var now = 1_000L
        val store = HajimiAlertStore(persistence, scope) { now }

        val first = store.postAlert(
            severity = AlertSeverity.WARN,
            source = AlertSource.VPS,
            title = "VPS 延迟偏高",
            message = "首次",
            dedupKey = "vps:node-1:latency",
        )
        now = 5_000L
        val second = store.postAlert(
            severity = AlertSeverity.ERROR,
            source = AlertSource.VPS,
            title = "VPS 延迟偏高",
            message = "更新后的原因",
            dedupKey = "vps:node-1:latency",
        )

        assertEquals("同类告警不得新增条目", 1, store.alerts.value.size)
        assertEquals("必须沿用原 id", first.id, second.id)
        assertEquals(5_000L, store.alerts.value.first().timestampMillis)
        assertEquals("更新后的原因", store.alerts.value.first().message)
        assertEquals(AlertSeverity.ERROR, store.alerts.value.first().severity)
    }

    @Test
    fun differentDedupKeysCreateSeparateRecords() {
        val (store, _) = newStore()
        store.postAlert(AlertSeverity.ERROR, AlertSource.PC, "PC 掉线", "a", dedupKey = "pc:offline")
        store.postAlert(AlertSeverity.ERROR, AlertSource.VPS, "VPS 失联", "b", dedupKey = "vps:offline")

        assertEquals(2, store.alerts.value.size)
        assertEquals(2, store.activeAlerts.value.size)
        assertEquals(2, store.unreadCount.value)
    }

    @Test
    fun dismissAlertDeactivatesOnlyThatRecord() {
        val (store, _) = newStore()
        val pc = store.postAlert(AlertSeverity.ERROR, AlertSource.PC, "PC 掉线", "a", dedupKey = "pc:offline")
        store.postAlert(AlertSeverity.WARN, AlertSource.QUOTA, "额度预警", "b", dedupKey = "quota:1")

        store.dismissAlert(pc.id)

        assertEquals("记录保留用于回看", 2, store.alerts.value.size)
        assertEquals(1, store.activeAlerts.value.size)
        assertEquals(1, store.unreadCount.value)
        val dismissed = store.alerts.value.first { it.id == pc.id }
        assertFalse(dismissed.active)
        assertTrue(dismissed.acknowledged)
    }

    @Test
    fun markAllReadKeepsRecordsButClearsUnread() {
        val (store, _) = newStore()
        store.postAlert(AlertSeverity.ERROR, AlertSource.PC, "PC 掉线", "a", dedupKey = "pc:offline")
        store.postAlert(AlertSeverity.WARN, AlertSource.VPS, "VPS 弱网", "b", dedupKey = "vps:weak")

        store.markAllRead()

        assertEquals(2, store.alerts.value.size)
        assertEquals(0, store.unreadCount.value)
        assertTrue(store.alerts.value.all { it.acknowledged })
        assertTrue("已读不会自动关闭告警", store.hasActiveAlert())
    }

    @Test
    fun clearAllEmptiesEverythingAndPersistsEmptyState() {
        val (store, persistence) = newStore()
        store.postAlert(AlertSeverity.ERROR, AlertSource.PC, "PC 掉线", "a", dedupKey = "pc:offline")
        store.postAlert(AlertSeverity.WARN, AlertSource.QUOTA, "额度预警", "b", dedupKey = "quota:1")

        store.clearAll()

        assertTrue(store.alerts.value.isEmpty())
        assertTrue(store.activeAlerts.value.isEmpty())
        assertEquals(0, store.unreadCount.value)
        assertFalse(store.hasActiveAlert())
        assertNotNull(persistence.stored)
        assertTrue(persistence.stored!!.contains("\"alerts\":[]"))
    }

    @Test
    fun recordsSurvivePersistenceRoundTrip() {
        val persistence = MemoryPersistence()
        var now = 2_000L
        val store = HajimiAlertStore(persistence, scope) { now }
        store.postAlert(AlertSeverity.ERROR, AlertSource.PC, "电脑已掉线", "原因", dedupKey = "pc:offline")
        now = 3_000L
        store.postAlert(AlertSeverity.WARN, AlertSource.SECURITY, "权限缺失", "原因 2", dedupKey = "sec:perm")

        // 新实例从同一个持久化文件恢复
        val reloaded = HajimiAlertStore(persistence, scope) { now }

        assertEquals(2, reloaded.alerts.value.size)
        assertEquals(2, reloaded.unreadCount.value)
        assertTrue(reloaded.alerts.value.any { it.dedupKey == "pc:offline" })
        assertTrue(reloaded.alerts.value.any { it.dedupKey == "sec:perm" })
    }

    @Test
    fun persistenceNeverKeepsMoreThanTwoHundredRecords() {
        val persistence = MemoryPersistence()
        var now = 0L
        val store = HajimiAlertStore(persistence, scope) { now }
        repeat(260) { idx ->
            now += 1L
            store.postAlert(
                severity = AlertSeverity.WARN,
                source = AlertSource.QUOTA,
                title = "告警 $idx",
                message = "msg $idx",
                dedupKey = "quota:$idx",
            )
        }

        assertEquals(HajimiAlertCodec.MAX_RECORDS, store.alerts.value.size)
        assertEquals(HajimiAlertCodec.MAX_RECORDS, store.activeAlerts.value.size)
        assertEquals(HajimiAlertCodec.MAX_RECORDS, HajimiAlertCodec.decode(persistence.stored).size)
        // 最新记录必须保留，最旧记录被裁掉
        assertTrue(store.alerts.value.any { it.dedupKey == "quota:259" })
        assertFalse(store.alerts.value.any { it.dedupKey == "quota:0" })
    }

    @Test
    fun decodeIgnoresCorruptPayloadAndIncompleteRecords() {
        assertTrue(HajimiAlertCodec.decode(null).isEmpty())
        assertTrue(HajimiAlertCodec.decode("   ").isEmpty())
        assertTrue(HajimiAlertCodec.decode("{not-json").isEmpty())

        val partial = """
            {"version":1,"alerts":[
              {"id":"a","timestampMillis":1,"severity":"ERROR","source":"PC","title":"t","message":"m","dedupKey":"k"},
              {"id":"","timestampMillis":2,"severity":"ERROR","source":"PC","title":"坏记录","message":"m","dedupKey":"k2"}
            ]}
        """.trimIndent()
        val decoded = HajimiAlertCodec.decode(partial)
        assertEquals(1, decoded.size)
        assertEquals("a", decoded.first().id)
    }

    @Test
    fun postingRecordDoesNotEmbedSecretsInFile() {
        val (store, persistence) = newStore()
        store.postAlert(
            severity = AlertSeverity.ERROR,
            source = AlertSource.VPS,
            title = "VPS 失联",
            message = "只读探针不可达",
            dedupKey = "vps:node:offline",
        )
        val storedText = persistence.stored.orEmpty()
        assertFalse("告警文件不得包含 token 字段", storedText.contains("bearer", ignoreCase = true))
        assertFalse(storedText.contains("hmac", ignoreCase = true))
        assertFalse(storedText.contains("apiKey", ignoreCase = true))
    }

    @Test
    fun postAfterDismissRevivesSameRecordInsteadOfGrowing() {
        val (store, _) = newStore()
        val first = store.postAlert(AlertSeverity.ERROR, AlertSource.PC, "PC 掉线", "a", dedupKey = "pc:offline")
        store.dismissAlert(first.id)
        val revived = store.postAlert(AlertSeverity.ERROR, AlertSource.PC, "PC 掉线", "b", dedupKey = "pc:offline")

        assertEquals(1, store.alerts.value.size)
        assertEquals(first.id, revived.id)
        assertTrue("重新触发应当恢复为待处理", store.alerts.value.first().active)
        assertEquals(1, store.unreadCount.value)
    }

    @Test
    fun reconnectClosesOnlyConnectionAlertsAndKeepsHistory() {
        val (store, disk) = newStore()
        for (key in listOf("pc:offline", "pc:auth", "pc:process:sample")) {
            store.postAlert(AlertSeverity.ERROR, AlertSource.PC, "电脑告警", "", key)
        }
        store.postAlert(AlertSeverity.ERROR, AlertSource.VPS, "离线", "", "vps:offline")
        store.resolvePcConnectionAlerts()
        val writes = disk.writeCount
        store.resolvePcConnectionAlerts()
        assertEquals(writes, disk.writeCount)
        val restored = newStore(disk).first
        assertEquals(4, restored.alerts.value.size)
        assertEquals(2, restored.unreadCount.value)
        assertTrue(restored.alerts.value.filter { it.isConnectionAlert }.all { it.acknowledged && !it.active })
        assertTrue(restored.activeAlerts.value.none { it.isConnectionAlert })
    }

    @Test
    fun dismissUnknownIdIsSafeNoOp() {
        val (store, _) = newStore()
        store.postAlert(AlertSeverity.ERROR, AlertSource.PC, "PC 掉线", "a", dedupKey = "pc:offline")
        store.dismissAlert("not-existing-id")
        assertEquals(1, store.activeAlerts.value.size)
        assertNull(store.alerts.value.firstOrNull { it.id == "not-existing-id" })
    }

    @Test fun doesNotReplaySameConditionOrEchoOldAcknowledgement() {
        val (store, _) = newStore()
        val sent = mutableListOf<String>()
        store.onLocalRead = { sent += it }
        fun post(ts: Long) = store.postAlert(AlertSeverity.ERROR, AlertSource.VPS,"t","m","vps:id:down",ts)
        val row = post(10)
        assertEquals(row, post(15))
        store.acknowledgeRemote(row.dedupKey, 9)
        assertEquals(1, store.unreadCount.value)
        store.acknowledgeRemote(row.dedupKey, 11)
        assertEquals(0, store.unreadCount.value)
        assertTrue(sent.isEmpty())
        post(20)
        assertEquals("远端已读后重复轮询不得复活", 0, store.unreadCount.value)
        store.resolveWhere { it.dedupKey == row.dedupKey }
        post(30)
        assertEquals(1, store.unreadCount.value)
        store.dismissAlert(row.id)
        assertEquals(listOf(row.dedupKey), sent)
    }

    @Test fun dismissedPollStaysQuietAcrossRestartUntilRecovery() {
        for (key in listOf("pc:offline", "pc:process:sample", "vps:id:offline", "quota:id")) {
            val (store, disk) = newStore()
            val source = when (key.substringBefore(':')) {
                "pc" -> AlertSource.PC
                "vps" -> AlertSource.VPS
                else -> AlertSource.QUOTA
            }
            fun post(target: HajimiAlertStore, time: Long) =
                target.postAlert(AlertSeverity.ERROR, source, "故障", "持续中", key, time)
            val first = post(store, 10)
            store.dismissAlert(first.id)
            val restored = newStore(disk).first
            val writes = disk.writeCount
            assertFalse(post(restored, 20).active)
            assertEquals(0, restored.unreadCount.value)
            assertEquals(writes, disk.writeCount)
            if (first.isConnectionAlert) restored.resolvePcConnectionAlerts()
            else restored.resolveWhere { it.dedupKey == key }
            assertTrue(post(restored, 30).active)
            assertEquals(1, restored.unreadCount.value)
            assertEquals(1, restored.alerts.value.size)
        }
    }

    @Test fun testButtonsAlwaysProduceANewRevision() {
        for (key in listOf("remote:test", "test:notification")) {
            val (store, _) = newStore()
            fun test() = store.postAlert(AlertSeverity.WARN, AlertSource.SECURITY, "测试", "测试", key)
            val first = test()
            val second = test()
            assertTrue(second.timestampMillis > first.timestampMillis)
            store.dismissAlert(first.id, first.timestampMillis)
            assertEquals("旧通知不能关闭后来的一条", 1, store.unreadCount.value)
            store.dismissAlert(second.id, second.timestampMillis)
            assertEquals(0, store.unreadCount.value)
            val third = test()
            assertTrue(third.active)
            assertTrue(third.timestampMillis > second.timestampMillis)
        }
    }

    @Test fun onlyNewAlertsRingWhenASecondUnreadAlertCloses() {
        val (store, _) = newStore()
        fun post(key: String, time: Long) =
            store.postAlert(AlertSeverity.ERROR, AlertSource.VPS, "故障", "持续中", key, time)
        val first = post("vps:a:offline", 10)
        val cursor = AlertNotificationCursor(store.activeAlerts.value)
        fun refresh() = cursor.advance(store.activeAlerts.value)
        assertTrue(refresh().isEmpty())
        val second = post("vps:b:offline", 20)
        assertEquals(second, refresh()[AlertKind.VPS])
        store.dismissAlert(second.id)
        val fallback = refresh()
        assertTrue(fallback.containsKey(AlertKind.VPS))
        assertNull(fallback[AlertKind.VPS])
        assertEquals(first, store.activeAlerts.value.single())
        assertTrue(refresh().isEmpty())
        store.resolveWhere { it.dedupKey == second.dedupKey }
        val recurrence = post(second.dedupKey, 30)
        assertEquals(recurrence, refresh()[AlertKind.VPS])
    }
}
