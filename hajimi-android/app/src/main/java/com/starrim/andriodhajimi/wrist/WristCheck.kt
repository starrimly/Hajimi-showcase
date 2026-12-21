package com.starrim.andriodhajimi.wrist

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Lives for one authenticated Bluetooth session. Never replay tests after reconnect. */
internal class WristCheck(
    private val session: CoroutineScope,
    private val send: (String) -> Unit,
) {
    enum class Status(val hint: String) {
        Connecting("正在核对手表版本"),
        Legacy("请更新表端腕伴以使用测试提醒"),
        Ready("发送一条独立通知，不会增加审批或如蜜记录"),
        Waiting("等待手表回执…"),
        Posted("手表已接收并提交通知，请在表上查看"),
        Disabled("手表已接收，请在表上开启「审批与提醒」通知"),
        Failed("手表已接收，系统未能发布通知"),
        Timeout("未收到手表回执，请检查蓝牙和后台运行权限"),
    }
    private val current = MutableStateFlow(Status.Connecting)
    val status = current.asStateFlow()
    private val rejected = MutableStateFlow(false)
    val feedRejected = rejected.asStateFlow()
    private var pending: String? = null

    fun negotiate(supported: Boolean, accepted: Boolean = true) {
        rejected.value = !accepted
        current.compareAndSet(Status.Connecting, if (supported) Status.Ready else Status.Legacy)
    }

    @Synchronized fun start() {
        if (pending != null || current.value in setOf(Status.Connecting, Status.Legacy)) return
        val id = UUID.randomUUID().toString()
        pending = id
        current.value = Status.Waiting
        session.launch {
            send(buildJsonObject { put("type", "test"); put("id", id) }.toString())
        }
        session.launch { delay(12_000); finish(id, Status.Timeout) }
    }

    fun receipt(id: String, outcome: String) {
        val result = when (outcome) {
            "posted" -> Status.Posted
            "disabled" -> Status.Disabled
            "failed" -> Status.Failed
            else -> return
        }
        finish(id, result)
    }

    @Synchronized internal fun finish(id: String, result: Status) {
        if (pending != id) return
        pending = null
        current.value = result
    }
}
