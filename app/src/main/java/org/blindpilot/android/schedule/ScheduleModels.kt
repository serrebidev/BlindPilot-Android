/*
 * The CronExpression class in this file is ported near-verbatim from AndCode
 * (data/schedule/ScheduleModels.kt), which is MIT licensed:
 *
 * MIT License
 * Copyright (c) 2026 AndCode contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 *
 * The Schedule and ScheduleRun shapes are reshaped for BlindPilot: upstream's
 * runtime/workspace fields and its per-schedule auto-accept-permissions field
 * are deliberately NOT carried over. BlindPilot schedules never auto-approve
 * anything; see ScheduleRunner.
 */
package org.blindpilot.android.schedule

import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

/** A user-defined prompt to run once, or on a cron schedule, on a chat account. */
data class Schedule(
    val id: String = UUID.randomUUID().toString(),
    /** Display name; when blank the prompt's first line is shown instead. */
    val name: String = "",
    /** The chat account this schedule runs on. Hermes and device-action runs are never scheduled. */
    val accountId: String = "",
    /** The profile whose system prompt and settings shape the run. */
    val profileId: String = "",
    val prompt: String = "",
    /** Epoch millis of the single run. Mutually exclusive with [cron]. */
    val oneTimeAt: Long? = null,
    /** Five-field cron expression (minute hour day-of-month month day-of-week). */
    val cron: String? = null,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val displayName: String
        get() =
            name.trim().takeIf(String::isNotEmpty)
                ?: prompt.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                    .ifBlank { id.take(8) }

    val isRecurring: Boolean get() = cron != null

    /** Next moment this schedule fires after [fromMillis], or null when it has none. */
    fun nextRunAt(fromMillis: Long = System.currentTimeMillis()): Long? =
        when {
            oneTimeAt != null -> oneTimeAt.takeIf { it > fromMillis }
            cron != null -> CronExpression.parse(cron)?.nextAfter(fromMillis)
            else -> null
        }
}

enum class ScheduleRunStatus { RUNNING, COMPLETED, FAILED, SKIPPED }

/** One execution of a [Schedule], tied to the conversation the run produced. */
data class ScheduleRun(
    val id: String = UUID.randomUUID().toString(),
    val scheduleId: String,
    val startedAt: Long = System.currentTimeMillis(),
    val finishedAt: Long? = null,
    val status: ScheduleRunStatus = ScheduleRunStatus.RUNNING,
    /** Conversation in the main store holding the prompt and the reply; blank when none was created. */
    val conversationId: String = "",
    val error: String? = null,
) {
    val isActive: Boolean get() = status == ScheduleRunStatus.RUNNING
}

/** 5-field cron expression with a [nextAfter] calculator. Field order: minute hour dom month dow. */
class CronExpression private constructor(
    val raw: String,
    private val minutesField: Field,
    private val hoursField: Field,
    private val daysOfMonthField: Field,
    private val monthsField: Field,
    private val daysOfWeekField: Field,
) {
    /** Sorted values for the "minute" field. */
    val minutes: List<Int> get() = minutesField.ints

    /** Sorted values for the "hour" field. */
    val hours: List<Int> get() = hoursField.ints

    /** Sorted values for the "day-of-month" field. */
    val daysOfMonth: List<Int> get() = daysOfMonthField.ints

    /** Sorted values for the "month" field. */
    val months: List<Int> get() = monthsField.ints

    /** Sorted values for the "day-of-week" field (0 = Sunday). */
    val daysOfWeek: List<Int> get() = daysOfWeekField.ints

    fun nextAfter(
        fromMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val start = Instant.ofEpochMilli(fromMillis).atZone(zone)
        val startDate = start.toLocalDate()
        val startTime = start.toLocalTime()

        // Scan up to five years forward so e.g. "0 0 29 2 *" still finds the next leap day.
        repeat(5 * 366) { dayOffset ->
            val date = startDate.plusDays(dayOffset.toLong())
            if (!monthsField.contains(date.monthValue)) return@repeat
            val domRestricted = daysOfMonthField.isRestricted
            val dowRestricted = daysOfWeekField.isRestricted
            val domMatches = daysOfMonthField.contains(date.dayOfMonth)
            val dowMatches = daysOfWeekField.contains(date.dayOfWeek.value % 7)
            val dayMatches =
                when {
                    domRestricted && dowRestricted -> domMatches || dowMatches
                    domRestricted -> domMatches
                    dowRestricted -> dowMatches
                    else -> true
                }
            if (!dayMatches) return@repeat

            val after = if (dayOffset == 0) startTime else null
            for (time in candidateTimesAfter(after)) {
                val dateTime = LocalDateTime.of(date, time)
                // A wall-clock time in a DST fall-back overlap exists twice; atZone alone would
                // pick the earlier offset, which is in the past when `fromMillis` already sits
                // in the second pass through the repeated hour. Take the earliest instant at
                // this wall time that is strictly after `fromMillis`, and move on to the next
                // candidate time today when both passes are already past. A time in a
                // spring-forward gap has no valid offset; keep atZone's shift-forward result.
                val offsets = zone.rules.getValidOffsets(dateTime)
                val instants =
                    if (offsets.isEmpty()) {
                        listOf(dateTime.atZone(zone).toInstant().toEpochMilli())
                    } else {
                        offsets.map { dateTime.toInstant(it).toEpochMilli() }
                    }
                instants.filter { it > fromMillis }.minOrNull()?.let { return it }
            }
        }
        return null
    }

    /** Every HH:mm this expression fires at, in order, keeping only those after [after] when set. */
    private fun candidateTimesAfter(after: LocalTime?): List<LocalTime> =
        hoursField.ints.flatMap { hour ->
            minutesField.ints
                .filter { minute ->
                    after == null || hour > after.hour || (hour == after.hour && minute > after.minute)
                }.map { minute -> LocalTime.of(hour, minute) }
        }

    companion object {
        fun parse(expression: String): CronExpression? {
            val fields = expression.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
            if (fields.size != 5) return null
            val minute = Field.parse(fields[0], 0, 59) ?: return null
            val hour = Field.parse(fields[1], 0, 23) ?: return null
            val dom = Field.parse(fields[2], 1, 31) ?: return null
            val month = Field.parse(fields[3], 1, 12) ?: return null
            val dow = Field.parse(fields[4], 0, 7) ?: return null
            return CronExpression(expression.trim(), minute, hour, dom, month, dow)
        }

        /** Plain-language explanation of the cron fields, shown in the schedule editor. */
        const val EXPLANATION: String =
            "Cron has five fields: minute (0-59), hour (0-23), day of month (1-31), month (1-12), " +
                "day of week (0-7, where 0 and 7 are Sunday). Use * for every value, commas for a list " +
                "such as 1,15, hyphens for a range such as 1-5, and / for steps such as */15. " +
                "Example: 0 9 * * 1-5 runs at 9:00 AM on weekdays."
    }

    private class Field(
        private val values: Set<Int>,
        val isRestricted: Boolean,
    ) {
        val ints: List<Int> get() = values.sorted()

        fun contains(value: Int): Boolean = value in values

        companion object {
            fun parse(
                raw: String,
                min: Int,
                max: Int,
            ): Field? {
                var restricted = raw != "*"
                val values = mutableSetOf<Int>()
                for (part in raw.split(',')) {
                    if (part.isBlank()) return null
                    val stepPart = part.split('/')
                    if (stepPart.size > 2) return null
                    val step = stepPart.getOrNull(1)?.toIntOrNull() ?: 1
                    if (step < 1) return null
                    val rangePart = stepPart[0]
                    val (lo, hi) =
                        if (rangePart == "*") {
                            // "*/n" with n > 1 restricts to every n-th value.
                            if (step > 1) restricted = true
                            min to max
                        } else {
                            val bounds = rangePart.split('-')
                            if (bounds.size == 1) {
                                val single = bounds[0].toIntOrNull() ?: return null
                                single to single
                            } else if (bounds.size == 2) {
                                val lo = bounds[0].toIntOrNull() ?: return null
                                val hi = bounds[1].toIntOrNull() ?: return null
                                lo to hi
                            } else {
                                return null
                            }
                        }
                    if (lo < min || hi > max || lo > hi) return null
                    var value = lo
                    while (value <= hi) {
                        values += value
                        value += step
                    }
                }
                val normalized =
                    if (min == 0 && max == 7) {
                        // cron allows both 0 and 7 for Sunday.
                        values.map { if (it == 7) 0 else it }.toSet()
                    } else {
                        values
                    }
                return Field(normalized, restricted)
            }
        }
    }
}
