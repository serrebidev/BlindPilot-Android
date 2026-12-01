package org.blindpilot.android.core

import android.os.Handler

/**
 * Periodic soft cue while a request runs. [update] is called on [handler]'s thread
 * whenever busy changes. Plays once when work starts, then every [intervalMs];
 * an interval of 0 (or less) means off. Never touches speech or live regions.
 */
class WorkingSound(private val handler: Handler, private val play: () -> Unit, private val intervalMs: () -> Long) {
    private var running = false
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val interval = intervalMs()
            if (interval <= 0) { running = false; return }
            play()
            handler.postDelayed(this, interval)
        }
    }

    fun update(busy: Boolean) {
        if (!busy) {
            running = false
            handler.removeCallbacks(tick)
            return
        }
        if (running) return
        val interval = intervalMs()
        if (interval <= 0) return
        running = true
        play()
        handler.postDelayed(tick, interval)
    }
}
