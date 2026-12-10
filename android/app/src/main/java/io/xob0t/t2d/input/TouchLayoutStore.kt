package io.xob0t.t2d.input

import android.content.Context
import android.content.SharedPreferences

/**
 * Persists the touch layout in its own preferences file, kept apart from the settings file so a
 * settings change can never collide with a layout write. A missing or unreadable layout decodes to
 * the default one.
 */
class TouchLayoutStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): TouchLayout =
        TouchLayoutCodec.fromJson(prefs.getString(KEY_LAYOUT, null)) ?: TouchLayout.default()

    fun save(layout: TouchLayout) {
        prefs.edit().putString(KEY_LAYOUT, TouchLayoutCodec.toJson(layout)).apply()
    }

    fun reset() {
        prefs.edit().remove(KEY_LAYOUT).apply()
    }

    companion object {
        const val PREFS_NAME = "t2d_touch"
        const val KEY_LAYOUT = "layout"
    }
}
