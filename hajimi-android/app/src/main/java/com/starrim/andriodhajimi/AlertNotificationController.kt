package com.starrim.andriodhajimi

import com.starrim.andriodhajimi.core.state.AlertKind
import com.starrim.andriodhajimi.core.state.AlertNotificationCursor
import com.starrim.andriodhajimi.core.state.Delivery
import com.starrim.andriodhajimi.core.state.ConnectionPhase
import java.time.LocalTime
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.starrim.andriodhajimi.core.state.AlertSeverity
import com.starrim.andriodhajimi.core.state.AlertSource
import com.starrim.andriodhajimi.core.state.HajimiAlertRecord
import com.starrim.andriodhajimi.core.state.HajimiAlertStore

/** The system owns presentation, sound, swipe dismissal and lock-screen privacy. */
class AlertNotificationController(
    private val context: Context,
    private val store: HajimiAlertStore,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val settings = NotificationPreferences(context)
    private val shown = mutableMapOf<Int, String>()
    private var cursor = AlertNotificationCursor(emptyList())
    private val records = PendingIntent.getActivity(
        context, 8792, Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_ALERTS, true),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun start() {
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "设备与服务告警", NotificationManager.IMPORTANCE_HIGH),
        )
        manager?.createNotificationChannel(
            NotificationChannel(PC_CHANNEL_ID, "电脑连接", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "电脑断开时提醒，重新连接后自动收起"
            },
        )
        manager?.createNotificationChannel(NotificationChannel(TASK_CHANNEL, "开发任务", NotificationManager.IMPORTANCE_DEFAULT))
        manager?.createNotificationChannel(NotificationChannel(WAIT_CHANNEL, "任务等待输入或失败", NotificationManager.IMPORTANCE_HIGH))
        manager?.createNotificationChannel(NotificationChannel(SILENT_CHANNEL, "静默提醒", NotificationManager.IMPORTANCE_LOW))
        manager?.cancel(8770) // quota worker notifications are now routed through the shared store
        // Remove the legacy persistent notification during upgrade. Do not replay old alerts.
        manager?.activeNotifications?.filter { it.id == ALERT_ID && it.isOngoing }
            ?.forEach { manager.cancel(it.id) }
        val previous = store.activeAlerts.value.filterNot { it.acknowledged }
        cursor = AlertNotificationCursor(previous)
        for (kind in AlertKind.entries) {
            val record = previous.firstOrNull { AlertKind.of(it) == kind }
            if (record == null) manager?.cancel(kind.notificationId)
            else shown[kind.notificationId] = identity(record)
        }
    }

    fun postTestAlert() {
        store.postAlert(AlertSeverity.WARN, AlertSource.SECURITY, "通知测试",
            "通知已开启。点按可查看告警记录。", "test:notification")
    }

    @Synchronized
    fun refresh() {
        val changes = cursor.advance(store.activeAlerts.value)
        if (changes.isEmpty()) return
        val app = context.applicationContext as HajimiApplication
        val atPc = app.stateRepository.pcLiveState.value.phase == ConnectionPhase.CONNECTED && app.pcLinkManager.pcActive.value
        val policy = settings.load()
        val hour = LocalTime.now().hour
        for ((kind, record) in changes) {
            display(kind, record, policy.decide(kind, hour, atPc, record?.severity == AlertSeverity.ERROR))
        }
    }

    private fun identity(record: HajimiAlertRecord) = record.id + ":" + record.timestampMillis

    private fun display(kind: AlertKind, record: HajimiAlertRecord?, delivery: Delivery) {
        val id = kind.notificationId
        val nm = manager ?: return
        if (record == null) {
            if (shown.remove(id) != null) nm.cancel(id)
            return
        }
        val identity = identity(record)
        if (shown[id] == identity) return
        if (!nm.areNotificationsEnabled() || (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) return

        if (delivery == Delivery.RECORD) {
            nm.cancel(id)
            shown[id] = identity
            return
        }
        val channel = when {
            delivery == Delivery.SILENT -> SILENT_CHANNEL
            kind == AlertKind.LINK -> PC_CHANNEL_ID
            kind == AlertKind.WAIT || kind == AlertKind.FAILURE -> WAIT_CHANNEL
            kind == AlertKind.DONE -> TASK_CHANNEL
            else -> CHANNEL_ID
        }
        val builder = NotificationCompat.Builder(context, channel)
            .setSilent(delivery == Delivery.SILENT)
            .setSubText(kind.label)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(record.title)
            .setContentText(record.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(record.message))
            .setWhen(record.timestampMillis)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!record.isTestNotification && shown[id]?.startsWith(record.id + ":") == true)
            .setContentIntent(records)
        if (record.dedupKey == "pc:offline") {
            builder.addAction(0, "重连", action(RECONNECT, record))
        }
        builder.addAction(0, "查看记录", records)
        val dismiss = action(DISMISS, record)
        builder.setDeleteIntent(dismiss).addAction(0, "知道了", dismiss)
        try {
            nm.notify(id, builder.build())
            shown[id] = identity
        } catch (_: SecurityException) {
            // Notification permission may be revoked between the check and notify().
        }
    }

    private fun action(action: String, record: HajimiAlertRecord): PendingIntent =
        PendingIntent.getBroadcast(context, record.id.hashCode(),
            Intent(context, AlertActionReceiver::class.java).setAction(action)
                // Extras do not distinguish PendingIntents. Bind actions to exactly one revision.
                .setData(android.net.Uri.Builder().scheme("hajimi").authority("alert")
                    .appendPath(record.id).appendPath(record.timestampMillis.toString()).build())
                .putExtra("id", record.id).putExtra("timestamp", record.timestampMillis),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    companion object {
        const val CHANNEL_ID = "hajimi_critical_alerts"
        const val PC_CHANNEL_ID = "hajimi_pc_connection"
        const val RECONNECT = "hajimi.alert.reconnect"
        const val DISMISS = "hajimi.alert.dismiss"
        private const val ALERT_ID = 8791
        const val TASK_CHANNEL = "hajimi_tasks"
        const val WAIT_CHANNEL = "hajimi_wait"
        const val SILENT_CHANNEL = "hajimi_quiet"
    }
}

/** Explicit immutable actions also work if the app process has been reclaimed. */
class AlertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as HajimiApplication
        val record = app.alertStore.activeAlerts.value.firstOrNull {
            it.id == intent.getStringExtra("id") && it.timestampMillis == intent.getLongExtra("timestamp", -1L)
        } ?: return
        when (intent.action) {
            AlertNotificationController.DISMISS -> app.alertStore.dismissAlert(record.id, record.timestampMillis)
            AlertNotificationController.RECONNECT -> {
                if (record.dedupKey == "pc:offline" && app.stateRepository.pcConnectionConfig.value.enabled) {
                    app.pcLinkManager.reconnectNow()
                }
            }
        }
    }
}
