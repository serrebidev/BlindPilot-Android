package org.blindpilot.android

import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FeedbackDeviceTest {
    @Test fun liveReadingAndSilence() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefs = ChatController.get(instrumentation.targetContext).preferences
        val original = prefs.getInt("speech_mode", 0)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val reply = "Live speech test. " + "Long answer. ".repeat(12000)
                lateinit var view: TextView
                lateinit var feedback: Feedback
                scenario.onActivity {
                    view = TextView(it)
                    it.addContentView(view, android.view.ViewGroup.LayoutParams(-1, -2))
                    feedback = Feedback(view)
                    prefs.edit().putInt("speech_mode", 0).apply()
                    feedback.stream(1, reply, true)
                }
                Thread.sleep(1200)
                scenario.onActivity {
                    assertEquals(reply.take(400).trim(), view.text.toString())
                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, view.accessibilityLiveRegion)
                    feedback.stop()
                    prefs.edit().putInt("speech_mode", 2).apply()
                    feedback.speak("Silent status")
                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, view.accessibilityLiveRegion)
                    feedback.reset()
                }
            }
        } finally { prefs.edit().putInt("speech_mode", original).apply() }
    }
}

