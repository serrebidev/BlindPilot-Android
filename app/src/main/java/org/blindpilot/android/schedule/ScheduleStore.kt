package org.blindpilot.android.schedule

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Schedules and their run history, in their own SQLite file.
 *
 * Deliberately separate from data/Store.kt: schedules must not interact with the
 * main store's schema or migrations. Conversations produced by runs still live
 * in the main store; a run only keeps that conversation's id.
 */
class ScheduleStore(context: Context) : SQLiteOpenHelper(context, "blindpilot_schedules.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE schedules(id TEXT PRIMARY KEY,name TEXT NOT NULL,account_id TEXT NOT NULL," +
                "profile_id TEXT NOT NULL,prompt TEXT NOT NULL,one_time_at INTEGER,cron TEXT," +
                "enabled INTEGER NOT NULL,created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE schedule_runs(id TEXT PRIMARY KEY,schedule_id TEXT NOT NULL,started_at INTEGER NOT NULL," +
                "finished_at INTEGER,status TEXT NOT NULL,conversation_id TEXT NOT NULL DEFAULT '',error TEXT)"
        )
        db.execSQL("CREATE INDEX schedule_runs_schedule ON schedule_runs(schedule_id,started_at DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun schedules(): List<Schedule> =
        readableDatabase.rawQuery(
            "SELECT id,name,account_id,profile_id,prompt,one_time_at,cron,enabled,created_at,updated_at FROM schedules ORDER BY updated_at DESC",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        Schedule(
                            id = c.getString(0),
                            name = c.getString(1),
                            accountId = c.getString(2),
                            profileId = c.getString(3),
                            prompt = c.getString(4),
                            oneTimeAt = if (c.isNull(5)) null else c.getLong(5),
                            cron = if (c.isNull(6)) null else c.getString(6),
                            enabled = c.getInt(7) != 0,
                            createdAt = c.getLong(8),
                            updatedAt = c.getLong(9),
                        )
                    )
                }
            }
        }

    fun schedule(id: String): Schedule? = schedules().firstOrNull { it.id == id }

    fun save(schedule: Schedule) {
        val stored = schedule.copy(updatedAt = System.currentTimeMillis())
        writableDatabase.insertWithOnConflict(
            "schedules",
            null,
            ContentValues().apply {
                put("id", stored.id)
                put("name", stored.name)
                put("account_id", stored.accountId)
                put("profile_id", stored.profileId)
                put("prompt", stored.prompt)
                if (stored.oneTimeAt == null) putNull("one_time_at") else put("one_time_at", stored.oneTimeAt)
                if (stored.cron == null) putNull("cron") else put("cron", stored.cron)
                put("enabled", if (stored.enabled) 1 else 0)
                put("created_at", stored.createdAt)
                put("updated_at", stored.updatedAt)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun delete(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("schedule_runs", "schedule_id=?", arrayOf(id))
            db.delete("schedules", "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        schedule(id)?.let { save(it.copy(enabled = enabled)) }
    }

    /** All runs, newest first; pass a schedule id to limit to one schedule. */
    fun runs(scheduleId: String? = null): List<ScheduleRun> {
        val sql = "SELECT id,schedule_id,started_at,finished_at,status,conversation_id,error FROM schedule_runs" +
            (if (scheduleId == null) "" else " WHERE schedule_id=?") + " ORDER BY started_at DESC"
        val args: Array<String>? = scheduleId?.let { arrayOf(it) }
        return readableDatabase.rawQuery(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        ScheduleRun(
                            id = c.getString(0),
                            scheduleId = c.getString(1),
                            startedAt = c.getLong(2),
                            finishedAt = if (c.isNull(3)) null else c.getLong(3),
                            status = runCatching { ScheduleRunStatus.valueOf(c.getString(4)) }.getOrDefault(ScheduleRunStatus.FAILED),
                            conversationId = c.getString(5),
                            error = if (c.isNull(6)) null else c.getString(6),
                        )
                    )
                }
            }
        }
    }

    /** Records that a run started and returns the persisted run for later updates. */
    fun recordRunStarted(scheduleId: String, conversationId: String = ""): ScheduleRun {
        val run = ScheduleRun(scheduleId = scheduleId, conversationId = conversationId)
        insertRun(run)
        return run
    }

    /** Records a run that ended before a conversation could be created. */
    fun recordRunSkipped(scheduleId: String, reason: String): ScheduleRun {
        val run =
            ScheduleRun(
                scheduleId = scheduleId,
                finishedAt = System.currentTimeMillis(),
                status = ScheduleRunStatus.SKIPPED,
                error = reason,
            )
        insertRun(run)
        return run
    }

    /** Terminal transition for a run; only a still-running run can be finished. */
    fun finishRun(id: String, status: ScheduleRunStatus, conversationId: String? = null, error: String? = null): Boolean {
        if (status == ScheduleRunStatus.RUNNING) return false
        val values =
            ContentValues().apply {
                put("finished_at", System.currentTimeMillis())
                put("status", status.name)
                if (conversationId != null) put("conversation_id", conversationId)
                if (error == null) putNull("error") else put("error", error)
            }
        return writableDatabase.update("schedule_runs", values, "id=? AND status=?", arrayOf(id, ScheduleRunStatus.RUNNING.name)) > 0
    }

    /** True while a run for [scheduleId] is still in flight; used to avoid overlapping runs. */
    fun hasActiveRun(scheduleId: String): Boolean =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM schedule_runs WHERE schedule_id=? AND status=?",
            arrayOf(scheduleId, ScheduleRunStatus.RUNNING.name),
        ).use { it.moveToFirst() && it.getInt(0) > 0 }

    /**
     * Marks runs left marked running by a dead process as failed, so they cannot
     * block every later run of their schedule. [keepIds] names runs live in this
     * process (ScheduleRunner's in-flight set); those are never reconciled.
     */
    fun reconcileStaleRuns(now: Long = System.currentTimeMillis(), keepIds: Set<String> = emptySet()): Int {
        val keep = keepIds.toList()
        val placeholders = if (keep.isEmpty()) "" else " AND id NOT IN (${keep.joinToString(",") { "?" }})"
        return writableDatabase.update(
            "schedule_runs",
            ContentValues().apply {
                put("status", ScheduleRunStatus.FAILED.name)
                put("finished_at", now)
                put("error", "Interrupted: BlindPilot stopped before this run finished.")
            },
            "status=?$placeholders",
            (listOf(ScheduleRunStatus.RUNNING.name) + keep).toTypedArray(),
        )
    }

    private fun insertRun(run: ScheduleRun) {
        writableDatabase.insertOrThrow(
            "schedule_runs",
            null,
            ContentValues().apply {
                put("id", run.id)
                put("schedule_id", run.scheduleId)
                put("started_at", run.startedAt)
                if (run.finishedAt == null) putNull("finished_at") else put("finished_at", run.finishedAt)
                put("status", run.status.name)
                put("conversation_id", run.conversationId)
                if (run.error == null) putNull("error") else put("error", run.error)
            },
        )
        // Keep run history bounded, as upstream does.
        writableDatabase.execSQL(
            "DELETE FROM schedule_runs WHERE id NOT IN (SELECT id FROM schedule_runs ORDER BY started_at DESC LIMIT ?)",
            arrayOf(MAX_RUNS),
        )
    }

    private companion object {
        const val MAX_RUNS = 200
    }
}
