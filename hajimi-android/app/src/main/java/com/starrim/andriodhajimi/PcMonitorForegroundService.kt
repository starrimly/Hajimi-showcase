package com.starrim.andriodhajimi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.starrim.andriodhajimi.core.state.HeartEvaluation
import com.starrim.andriodhajimi.core.state.HeartStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Low-priority silent Foreground Service (type = specialUse) that keeps the process alive
 * on ColorOS during screen-off so periodic low-power PC heartbeat probes and static lock
 * wallpaper updates are never frozen by OEM app killers.
 */
class PcMonitorForegroundService : Service() {

    private var serviceScope: CoroutineScope? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val app = application as? HajimiApplication
        app?.stateRepository?.setForegroundMonitorRunning(true)

        val initialEval = app?.stateRepository?.heartEvaluation?.value
            ?: HeartEvaluation(HeartStatus.ALIVE, "正在连接电脑...")
        startInForeground(initialEval)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        serviceScope = scope
        if (app != null) {
            scope.launch {
                app.stateRepository.heartEvaluation.collect { eval ->
                    updateNotification(eval)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        (application as? HajimiApplication)?.stateRepository?.setForegroundMonitorRunning(false)
        serviceScope?.cancel()
        serviceScope = null
        super.onDestroy()
    }

    private fun startInForeground(eval: HeartEvaluation) {
        val notification = buildNotification(eval)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun updateNotification(eval: HeartEvaluation) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(eval)) }
    }

    private fun buildNotification(eval: HeartEvaluation): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (eval.status == HeartStatus.BROKEN) {
            "正在检查设备连接"
        } else {
            "正在监控设备"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText("后台连接已开启")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "后台连接",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "用于息屏期间检测电脑断连或受监控进程退出"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "hajimi_pc_monitor_silent"
        private const val NOTIFICATION_ID = 8765
        private const val ACTION_STOP = "com.starrim.andriodhajimi.action.STOP_PC_MONITOR"

        fun start(context: Context) {
            val intent = Intent(context, PcMonitorForegroundService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, PcMonitorForegroundService::class.java))
            }
        }
    }
}
