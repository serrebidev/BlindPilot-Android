package org.blindpilot.android.remote

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteActivityDeviceTest {
    private fun walk(view: View, out: MutableList<View>) {
        out += view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) walk(view.getChildAt(i), out)
        }
    }

    @Test fun remoteScreenLaunchesSignedOutWithSignInFields() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val savedToken = prefs.getString("brynify_token", null)
        prefs.edit().remove("brynify_token").commit()
        try {
            ActivityScenario.launch(RemoteActivity::class.java).use { scenario ->
                var found = false
                scenario.onActivity { activity ->
                    val views = mutableListOf<View>()
                    walk(activity.window.decorView, views)
                    val editLabels = views.filterIsInstance<EditText>().map { it.contentDescription?.toString() }
                    val buttonLabels = views.filterIsInstance<Button>().map { it.text.toString() }
                    found = editLabels.any { it?.contains("username", true) == true } &&
                        editLabels.any { it?.contains("password", true) == true } &&
                        buttonLabels.any { it.contains("Sign in") }
                }
                assertTrue("sign-in fields present", found)
            }
        } finally {
            if (savedToken != null) {
                prefs.edit().putString("brynify_token", savedToken).commit()
            }
        }
    }
}
