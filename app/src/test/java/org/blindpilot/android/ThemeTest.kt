package org.blindpilot.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ThemeTest {
    private fun preferences() = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("settings", Context.MODE_PRIVATE)

    @Test fun themeDefaultsToLight() {
        val prefs = preferences()
        prefs.edit().clear().commit()
        assertEquals(AppTheme.LIGHT, AppTheme.preference(prefs))
    }

    @Test fun storedThemeIsReadBackAndUnknownValuesFallBackToLight() {
        val prefs = preferences()
        for (value in AppTheme.VALUES) {
            prefs.edit().putString(ChatController.PREF_THEME, value).commit()
            assertEquals(value, AppTheme.preference(prefs))
        }
        prefs.edit().putString(ChatController.PREF_THEME, "not-a-theme").commit()
        assertEquals(AppTheme.LIGHT, AppTheme.preference(prefs))
    }

    @Test fun darkResolutionFollowsPreferenceAndNightMode() {
        assertFalse(AppTheme.isDark(AppTheme.LIGHT, night = false))
        assertFalse(AppTheme.isDark(AppTheme.LIGHT, night = true))
        assertTrue(AppTheme.isDark(AppTheme.DARK, night = false))
        assertTrue(AppTheme.isDark(AppTheme.DARK, night = true))
        assertFalse(AppTheme.isDark(AppTheme.SYSTEM, night = false))
        assertTrue(AppTheme.isDark(AppTheme.SYSTEM, night = true))
    }

    @Test fun labelsLineUpWithValues() {
        assertEquals(AppTheme.VALUES.size, AppTheme.LABELS.size)
        assertEquals(listOf("Light", "Dark", "Follow system"), AppTheme.LABELS)
    }
}
