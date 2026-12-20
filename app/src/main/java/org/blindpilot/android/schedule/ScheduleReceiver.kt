/*
 * The alarm-arming approach in ScheduleAlarms is adapted from AndCode's
 * feature/schedule/ScheduleManager.kt, which is MIT licensed:
 * Copyright (c) 2026 AndCode contributors. The full MIT license text is in
 * ScheduleModels.kt in this package.
 */
package org.blindpilot.android.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Wakes the app when a schedule's alarm fires, and re-arms all alarms after
 * boot, an app update, or a clock change.
 *
 * The run itself happens on a background thread through [ScheduleRunner]; the
 * receiver never does network or generation work on the main thread.
 */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_RUN_SCHEDULE -> {
                val scheduleId = intent.getStringExtra(EXTRA_SCHEDULE_ID) ?: return
                val pending = goAsync()
                Thread {
                    try {
                        ScheduleRunner.runNow(context.applicationContext, scheduleId, automatic = true)
                    } finally {
                        // A cron alarm is one-shot: re-arm the next occurrence even
                        // when this run failed, was skipped, or never started, or
                        // the whole series would silently end.
                        runCatching { ScheduleAlarms.rescheduleAll(context.applicationContext) }
                        pending.finish()
                    }
                }.start()
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            -> ScheduleAlarms.rescheduleAll(context.applicationContext)
        }
    }

    companion object {
        const val ACTION_RUN_SCHEDULE = "org.blindpilot.android.RUN_SCHEDULE"
        const val EXTRA_SCHEDULE_ID = "schedule_id"
    }
}

/**
 * Owns the AlarmManager alarms that wake the process when a schedule is due.
 *
 * Every mutation of a schedule (create, edit, delete, toggle, a finished
 * one-time run) must call [reschedule] or [rescheduleAll] afterwards so the
 * pending alarms always match the stored schedules.
 *
 * Exact-alarm policy: when the app may schedule exact alarms, alarms are exact
 * and allowed while idle. When it may not (Android 12+ without the user's
 * grant), the alarm is still armed inexact so the schedule is never silently
 * dropped, and [exactAlarmError] gives the schedule list and editor a plain
 * text warning to show, with a button that opens the system grant screen.
 * A run that fires late is recorded like any other run; nothing fails silently.
 */
object ScheduleAlarms {
    /** Shown wherever schedules are listed when exact alarms are not granted. */
    const val EXACT_ALARM_WARNING: String =
        "Exact alarms are not allowed for BlindPilot, so scheduled prompts may run late. " +
            "Open Android settings to allow exact alarms for on-time runs."

    fun exactAlarmsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val manager = context.getSystemService(AlarmManager::class.java) ?: return false
        return manager.canScheduleExactAlarms()
    }

    /** The warning to surface in the UI, or null when exact alarms are allowed. */
    fun exactAlarmError(context: Context): String? = if (exactAlarmsAllowed(context)) null else EXACT_ALARM_WARNING

    /** Screens that let the user grant exact alarms, best first. */
    fun exactAlarmSettingsIntents(context: Context): List<Intent> {
        val appSettings =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return listOf(appSettings)
        return listOf(
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            appSettings,
        )
    }

    fun rescheduleAll(context: Context) {
        val store = ScheduleStore(context)
        try {
            store.schedules().forEach { reschedule(context, store, it) }
        } finally {
            store.close()
        }
    }

    fun reschedule(context: Context, schedule: Schedule) {
        val store = ScheduleStore(context)
        try {
            reschedule(context, store, schedule)
        } finally {
            store.close()
        }
    }

    fun reschedule(context: Context, store: ScheduleStore, schedule: Schedule) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = pendingIntent(context, schedule.id) ?: return
        manager.cancel(pending)
        if (!schedule.enabled) return
        val triggerAt = schedule.nextRunAt() ?: return
        // Exact when permitted; otherwise inexact but armed, with the warning
        // surfaced in the UI by exactAlarmError(). Never a silent no-run.
        if (exactAlarmsAllowed(context)) {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        } else {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        }
    }

    fun cancel(context: Context, scheduleId: String) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        pendingIntent(context, scheduleId, create = false)?.let { manager.cancel(it) }
    }

    /** "Next run: Monday, January 5 at 9:00 AM", or why there is none, as plain text. */
    fun describeNextRun(context: Context, schedule: Schedule, now: Long = System.currentTimeMillis()): String {
        if (!schedule.enabled) return "Disabled. No next run."
        val next = schedule.nextRunAt(now) ?: return when {
            schedule.oneTimeAt != null -> "One-time time has passed. No next run."
            schedule.cron != null && CronExpression.parse(schedule.cron) == null -> "Cron expression is not valid. No next run."
            else -> "No next run."
        }
        val whenText = SimpleDateFormat("EEEE, MMMM d 'at' h:mm a", Locale.getDefault()).format(Date(next))
        val late = if (exactAlarmsAllowed(context)) "" else " May run late: exact alarms are not allowed."
        return "Next run: $whenText.$late"
    }

    private fun pendingIntent(context: Context, scheduleId: String, create: Boolean = true): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            scheduleId.hashCode(),
            Intent(context, ScheduleReceiver::class.java).apply {
                action = ScheduleReceiver.ACTION_RUN_SCHEDULE
                // Distinct data per schedule so PendingIntents never collide across schedules
                // whose id hash codes happen to match; extras do not take part in matching.
                data = Uri.parse("blindpilot://schedule/$scheduleId")
                putExtra(ScheduleReceiver.EXTRA_SCHEDULE_ID, scheduleId)
            },
            (if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE) or PendingIntent.FLAG_IMMUTABLE,
        )
}
