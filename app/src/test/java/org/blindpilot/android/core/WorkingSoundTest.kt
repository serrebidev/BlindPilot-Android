package org.blindpilot.android.core

import android.os.Handler
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WorkingSoundTest {
    @Test fun playsAtOnceThenEveryIntervalAndStopsWhenNotBusy() {
        var plays = 0
        val sound = WorkingSound(Handler(Looper.getMainLooper()), { plays++ }, { 2000L })
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        sound.update(true)
        assertEquals(1, plays)
        looper.idleFor(2, TimeUnit.SECONDS)
        assertEquals(2, plays)
        // A second update(true) must not start a second loop or play again at once.
        sound.update(true)
        assertEquals(2, plays)
        looper.idleFor(2, TimeUnit.SECONDS)
        assertEquals(3, plays)
        sound.update(false)
        looper.idleFor(10, TimeUnit.SECONDS)
        assertEquals(3, plays)
    }

    @Test fun intervalZeroNeverPlays() {
        var plays = 0
        val sound = WorkingSound(Handler(Looper.getMainLooper()), { plays++ }, { 0L })
        sound.update(true)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
        assertEquals(0, plays)
    }
}
