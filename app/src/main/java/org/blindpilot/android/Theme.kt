package org.blindpilot.android

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration

/**
 * Applies the stored theme preference (see [ChatController.PREF_THEME]) using
 * framework themes only. Call [apply] before the activity's content or dialog
 * is created so the chosen theme governs everything the activity builds.
 */
object AppTheme {
    const val LIGHT = "light"
    const val DARK = "dark"
    const val SYSTEM = "system"

    /** Stored preference values, in the order the Preferences spinner shows them. */
    val VALUES = listOf(LIGHT, DARK, SYSTEM)
    val LABELS = listOf("Light", "Dark", "Follow system")

    /** The stored preference, or [LIGHT] when unset or not a known value. */
    fun preference(preferences: SharedPreferences): String = validated(preferences.getString(ChatController.PREF_THEME, null))

    fun validated(value: String?): String = if (value in VALUES) value!! else LIGHT

    /** True when [preference] means the dark theme should be used. [night] is the device's current night mode. */
    fun isDark(preference: String, night: Boolean): Boolean = when (validated(preference)) {
        DARK -> true
        SYSTEM -> night
        else -> false
    }

    fun isNight(activity: Activity): Boolean =
        activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /**
     * Sets the activity's theme from the preference. [dialog] picks the
     * QuestionActivity dialog variants instead of the full-screen app themes.
     */
    fun apply(activity: Activity, dialog: Boolean = false) {
        val preferences = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val dark = isDark(preference(preferences), isNight(activity))
        activity.setTheme(
            when {
                dialog && dark -> R.style.QuestionThemeDark
                dialog -> R.style.QuestionThemeLight
                dark -> R.style.AppThemeDark
                else -> R.style.AppTheme
            }
        )
    }
}
