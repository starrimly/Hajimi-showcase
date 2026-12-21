package com.starrim.andriodhajimi.feature.rumi

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Schedules gentle, low-power exact alarms for the 5 daily routine anchors
 * (wake-up, breakfast, lunch, dinner, sleep) using AlarmManager.setExactAndAllowWhileIdle.
 */
object RoutineAlarmScheduler {

    const val ACTION_FIRE_REMINDER = "com.starrim.andriodhajimi.rumi.ACTION_FIRE_REMINDER"
    const val ACTION_FEEDBACK_COMPLETE = "com.starrim.andriodhajimi.rumi.ACTION_FEEDBACK_COMPLETE"
    const val ACTION_FEEDBACK_SNOOZE = "com.starrim.andriodhajimi.rumi.ACTION_FEEDBACK_SNOOZE"
    const val ACTION_FEEDBACK_SKIP = "com.starrim.andriodhajimi.rumi.ACTION_FEEDBACK_SKIP"

    const val EXTRA_SLOT = "extra_slot"
    const val EXTRA_DATE_KEY = "extra_date_key"
    const val EXTRA_SNOOZE_COUNT = "extra_snooze_count"
    const val EXTRA_SCHEDULED_MINUTE = "extra_scheduled_minute"
    const val MAX_SNOOZE_COUNT = 2

    private const val CHANNEL_ID = "rumi_routine_gentle"
    private const val BASE_REQUEST_CODE = 9100
    private const val BASE_NOTIFICATION_ID = 9200

    fun canScheduleExactAlarms(context: Context): Boolean {
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }
    }

    fun openExactAlarmSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun scheduleAll(context: Context, settings: RumiSettingsPayload) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(AlarmManager::class.java) ?: return
        val now = ZonedDateTime.now(ZoneId.systemDefault())

        RoutineSlot.entries.forEach { slot ->
            val cfg = settings.scheduleFor(slot)
            val pi = buildFirePendingIntent(
                context = appCtx,
                slot = slot,
                dateKey = null,
                snoozeCount = 0,
                scheduledMinute = cfg.minuteOfDay,
            )
            if (!cfg.enabled) {
                am.cancel(pi)
                return@forEach
            }
            var trigger = now.withHour(cfg.hour.coerceIn(0, 23))
                .withMinute(cfg.minute.coerceIn(0, 59))
                .withSecond(0)
                .withNano(0)
            if (!trigger.isAfter(now)) {
                trigger = trigger.plusDays(1)
            }
            scheduleSingleExact(am, appCtx, trigger.toInstant().toEpochMilli(), pi)
        }
    }

    fun scheduleSnooze15Min(
        context: Context,
        slot: RoutineSlot,
        dateKey: String,
        nextSnoozeCount: Int,
        scheduledMinute: Int,
    ) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(AlarmManager::class.java) ?: return
        val triggerMs = System.currentTimeMillis() + 15L * 60L * 1000L
        val pi = buildFirePendingIntent(
            context = appCtx,
            slot = slot,
            dateKey = dateKey,
            snoozeCount = nextSnoozeCount,
            scheduledMinute = scheduledMinute,
            requestCodeOffset = 50,
        )
        scheduleSingleExact(am, appCtx, triggerMs, pi)
    }

    fun cancelNotification(context: Context, slot: RoutineSlot) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(notificationIdFor(slot))
    }

    fun showRoutineNotification(
        context: Context,
        slot: RoutineSlot,
        dateKey: String,
        snoozeCount: Int,
        scheduledMinute: Int,
    ) {
        val appCtx = context.applicationContext
        val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm)

        val openIntent = appCtx.packageManager.getLaunchIntentForPackage(appCtx.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("extra_initial_tab", 1)
        }
        val contentPi = openIntent?.let {
            PendingIntent.getActivity(
                appCtx,
                notificationIdFor(slot),
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val title = slot.reminderPrompt
        val text = if (snoozeCount > 0) {
            "第 $snoozeCount 次提醒 | 计划 ${RumiNotionConstants.formatMinuteOfDay(scheduledMinute)}"
        } else {
            "计划 ${RumiNotionConstants.formatMinuteOfDay(scheduledMinute)} | 可直接在通知上反馈"
        }

        val builder = NotificationCompat.Builder(appCtx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .apply { if (contentPi != null) setContentIntent(contentPi) }
            .addAction(
                0,
                "已完成",
                buildActionPendingIntent(appCtx, ACTION_FEEDBACK_COMPLETE, slot, dateKey, snoozeCount, scheduledMinute, 1),
            )

        if (snoozeCount < MAX_SNOOZE_COUNT) {
            builder.addAction(
                0,
                "推迟 15 分钟",
                buildActionPendingIntent(appCtx, ACTION_FEEDBACK_SNOOZE, slot, dateKey, snoozeCount, scheduledMinute, 2),
            )
        }

        builder.addAction(
            0,
            "跳过",
            buildActionPendingIntent(appCtx, ACTION_FEEDBACK_SKIP, slot, dateKey, snoozeCount, scheduledMinute, 3),
        )

        runCatching { nm.notify(notificationIdFor(slot), builder.build()) }
    }

    private fun scheduleSingleExact(
        am: AlarmManager,
        context: Context,
        triggerAtMillis: Long,
        pendingIntent: PendingIntent,
    ) {
        if (canScheduleExactAlarms(context)) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
        }
    }

    private fun buildFirePendingIntent(
        context: Context,
        slot: RoutineSlot,
        dateKey: String?,
        snoozeCount: Int,
        scheduledMinute: Int,
        requestCodeOffset: Int = 0,
    ): PendingIntent {
        val intent = Intent(context, RoutineReminderReceiver::class.java).apply {
            action = ACTION_FIRE_REMINDER
            putExtra(EXTRA_SLOT, slot.name)
            if (dateKey != null) putExtra(EXTRA_DATE_KEY, dateKey)
            putExtra(EXTRA_SNOOZE_COUNT, snoozeCount)
            putExtra(EXTRA_SCHEDULED_MINUTE, scheduledMinute)
        }
        return PendingIntent.getBroadcast(
            context,
            BASE_REQUEST_CODE + requestCodeOffset + slot.ordinal,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildActionPendingIntent(
        context: Context,
        actionName: String,
        slot: RoutineSlot,
        dateKey: String,
        snoozeCount: Int,
        scheduledMinute: Int,
        actionIndex: Int,
    ): PendingIntent {
        val intent = Intent(context, RoutineReminderReceiver::class.java).apply {
            action = actionName
            putExtra(EXTRA_SLOT, slot.name)
            putExtra(EXTRA_DATE_KEY, dateKey)
            putExtra(EXTRA_SNOOZE_COUNT, snoozeCount)
            putExtra(EXTRA_SCHEDULED_MINUTE, scheduledMinute)
        }
        val reqCode = BASE_REQUEST_CODE + 100 + slot.ordinal * 10 + actionIndex
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun notificationIdFor(slot: RoutineSlot): Int = BASE_NOTIFICATION_ID + slot.ordinal

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "如蜜作息轻柔提醒",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "按时提醒起床、三餐与入睡，支持通知栏一键反馈"
            enableVibration(false)
            setShowBadge(true)
        }
        nm.createNotificationChannel(channel)
    }
}

class RoutineReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val slotName = intent.getStringExtra(RoutineAlarmScheduler.EXTRA_SLOT) ?: return
        val slot = runCatching { RoutineSlot.valueOf(slotName) }.getOrNull() ?: return
        val dateKey = intent.getStringExtra(RoutineAlarmScheduler.EXTRA_DATE_KEY) ?: LocalDate.now().toString()
        val snoozeCount = intent.getIntExtra(RoutineAlarmScheduler.EXTRA_SNOOZE_COUNT, 0)
        val scheduledMinute = intent.getIntExtra(RoutineAlarmScheduler.EXTRA_SCHEDULED_MINUTE, slot.defaultMinuteOfDay)

        val pendingResult = goAsync()
        val receiverScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        receiverScope.launch {
            try {
                val repo = resolveRumiRepository(context)
                repo.ensureLoaded()

                when (action) {
                    RoutineAlarmScheduler.ACTION_FIRE_REMINDER -> {
                        val existing = repo.getRoutineLog(dateKey, slot)
                        val alreadyResolved = existing != null && (
                            existing.status == RoutineActionStatus.COMPLETED.name ||
                                existing.status == RoutineActionStatus.SKIPPED.name
                            )
                        if (!alreadyResolved) {
                            RoutineAlarmScheduler.showRoutineNotification(
                                context = context,
                                slot = slot,
                                dateKey = dateKey,
                                snoozeCount = snoozeCount,
                                scheduledMinute = scheduledMinute,
                            )
                            // Ensure a pending row exists locally for tracking
                            repo.ensureRoutineLogExists(dateKey, slot, scheduledMinute, snoozeCount)
                        }
                        // Reschedule tomorrow's regular alarm if this was the primary daily trigger
                        if (snoozeCount == 0) {
                            RoutineAlarmScheduler.scheduleAll(context, repo.settings.value)
                        }
                    }

                    RoutineAlarmScheduler.ACTION_FEEDBACK_COMPLETE -> {
                        RoutineAlarmScheduler.cancelNotification(context, slot)
                        repo.recordRoutineFeedback(
                            dateKey = dateKey,
                            slot = slot,
                            status = RoutineActionStatus.COMPLETED,
                            scheduledMinuteOfDay = scheduledMinute,
                        )
                    }

                    RoutineAlarmScheduler.ACTION_FEEDBACK_SNOOZE -> {
                        RoutineAlarmScheduler.cancelNotification(context, slot)
                        if (snoozeCount < RoutineAlarmScheduler.MAX_SNOOZE_COUNT) {
                            val nextCount = snoozeCount + 1
                            repo.recordRoutineSnooze(dateKey, slot, scheduledMinute, nextCount)
                            RoutineAlarmScheduler.scheduleSnooze15Min(
                                context = context,
                                slot = slot,
                                dateKey = dateKey,
                                nextSnoozeCount = nextCount,
                                scheduledMinute = scheduledMinute,
                            )
                        } else {
                            // Exceeded max 2 snoozes -> automatically mark as unresponded (MISSED)
                            repo.recordRoutineFeedback(
                                dateKey = dateKey,
                                slot = slot,
                                status = RoutineActionStatus.MISSED,
                                scheduledMinuteOfDay = scheduledMinute,
                            )
                        }
                    }

                    RoutineAlarmScheduler.ACTION_FEEDBACK_SKIP -> {
                        RoutineAlarmScheduler.cancelNotification(context, slot)
                        repo.recordRoutineFeedback(
                            dateKey = dateKey,
                            slot = slot,
                            status = RoutineActionStatus.SKIPPED,
                            scheduledMinuteOfDay = scheduledMinute,
                        )
                    }
                }
            } finally {
                pendingResult.finish()
                receiverScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }
    }
}

class RoutineBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED
        ) {
            return
        }
        val pendingResult = goAsync()
        val receiverScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        receiverScope.launch {
            try {
                val repo = resolveRumiRepository(context)
                repo.ensureLoaded()
                RoutineAlarmScheduler.scheduleAll(context, repo.settings.value)
            } finally {
                pendingResult.finish()
                receiverScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }
    }
}
