package org.blindpilot.android.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CronExpressionTest {
    private val zone: ZoneId = ZoneId.of("UTC")

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun dailyCronFindsNextDayAfterTimePassed() {
        val cron = CronExpression.parse("0 9 * * *")!!
        assertEquals(millis(2027, 1, 6, 9, 0), cron.nextAfter(millis(2027, 1, 5, 10, 0), zone))
    }

    @Test
    fun dailyCronFindsSameDayBeforeTime() {
        val cron = CronExpression.parse("0 9 * * *")!!
        assertEquals(millis(2027, 1, 5, 9, 0), cron.nextAfter(millis(2027, 1, 5, 8, 0), zone))
    }

    @Test
    fun weekdayCronSkipsWeekend() {
        // 2027-01-02 is a Saturday; 0 9 * * 1-5 next fires Monday 2027-01-04.
        val cron = CronExpression.parse("0 9 * * 1-5")!!
        assertEquals(millis(2027, 1, 4, 9, 0), cron.nextAfter(millis(2027, 1, 2, 10, 0), zone))
    }

    @Test
    fun stepExpressionStepsMinutes() {
        val cron = CronExpression.parse("*/15 * * * *")!!
        assertEquals(millis(2027, 1, 5, 8, 15), cron.nextAfter(millis(2027, 1, 5, 8, 1), zone))
    }

    @Test
    fun leapDayCronFindsLeapDay() {
        val cron = CronExpression.parse("0 0 29 2 *")!!
        assertEquals(millis(2028, 2, 29, 0, 0), cron.nextAfter(millis(2027, 3, 1, 0, 0), zone))
    }

    @Test
    fun invalidExpressionsDoNotParse() {
        assertNull(CronExpression.parse(""))
        assertNull(CronExpression.parse("0 9 * *"))
        assertNull(CronExpression.parse("60 9 * * *"))
        assertNull(CronExpression.parse("0 9 * * mon"))
        assertNull(CronExpression.parse("0 9 32 * *"))
    }

    @Test
    fun scheduleNextRunUsesOneTimeAndCron() {
        val oneTime = Schedule(prompt = "x", oneTimeAt = millis(2027, 1, 5, 9, 0))
        assertEquals(millis(2027, 1, 5, 9, 0), oneTime.nextRunAt(millis(2027, 1, 5, 8, 0)))
        assertNull(oneTime.nextRunAt(millis(2027, 1, 5, 10, 0)))
        val recurring = Schedule(prompt = "x", cron = "0 9 * * *")
        assertEquals(true, recurring.isRecurring)
    }
}
