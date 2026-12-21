package com.starrim.andriodhajimi

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.launch

/**
 * Fires periodically while screen is OFF using AlarmManager.setAndAllowWhileIdle.
 * Holds a tightly bounded temporary PARTIAL_WAKE_LOCK only for the single WSS network
 * keep-alive status probe, then lets the device return to deep sleep.
 */
class ScreenOffProbeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_PROBE) return
        val app = context.applicationContext as? HajimiApplication ?: return
        val pendingResult = goAsync()

        val pm = context.getSystemService(PowerManager::class.java)
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HajimiLink:ScreenOffProbe")?.apply {
                setReferenceCounted(false)
                acquire(12_000L)
            }
        }.getOrNull()

        app.appScope.launch {
            try {
                val conn = app.stateRepository.pcConnectionConfig.value
                val visual = app.stateRepository.visualConfig.value
                val isInteractive = pm?.isInteractive == true

                if (!conn.enabled || conn.host.isBlank() || !visual.screenOffMonitorEnabled || isInteractive) {
                    cancel(context)
                    return@launch
                }

                val outcome = app.pcLinkManager.performScreenOffProbe()

                val nextDelayMs = outcome.recommendedNextDelayMs
                    ?: (visual.screenOffProbeIntervalSec.coerceIn(15, 120) * 1000L)
                if (pm?.isInteractive != true) {
                    scheduleNext(context, nextDelayMs)
                }
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val ACTION_PROBE = "com.starrim.andriodhajimi.action.SCREEN_OFF_PROBE"
        private const val REQUEST_CODE = 8766

        private fun buildPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, ScreenOffProbeReceiver::class.java).apply {
                action = ACTION_PROBE
            }
            return PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        fun scheduleNext(context: Context, delayMs: Long) {
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(3_000L)
            val pi = buildPendingIntent(context)
            runCatching {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }

        fun cancel(context: Context) {
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            runCatching { alarmManager.cancel(buildPendingIntent(context)) }
        }
    }
}
