package io.xob0t.t2d.settings

import android.content.Context
import android.content.SharedPreferences

/** Graphics quality presets. AUTO is the adaptive one: it starts at native resolution and lets the dynamic scaler trade pixels for a locked frame rate. */
enum class QualityPreset { AUTO, LOW, MEDIUM, HIGH, ULTRA }

/**
 * An immutable snapshot of every setting the render thread reads. The render thread must never
 * touch SharedPreferences (it would risk I/O and locking inside the frame loop), so the activity
 * builds one of these and hands it over; changes are posted back as a whole.
 */
data class RenderConfig(
    val quality: QualityPreset = QualityPreset.AUTO,
    val targetFps: Int = 60,
    val dynamicResolution: Boolean = true,
    val showStats: Boolean = false,
    val haptics: Boolean = true
) {
    /** Fixed render scale for the non-adaptive presets. */
    val baseScale: Float
        get() = when (quality) {
            QualityPreset.LOW -> 0.70f
            QualityPreset.MEDIUM -> 0.85f
            else -> 1.0f
        }

    /** Ceiling the dynamic scaler may never exceed. */
    val maxScale: Float
        get() = when (quality) {
            QualityPreset.LOW -> 0.75f
            QualityPreset.MEDIUM -> 0.90f
            else -> 1.0f
        }

    /** Whether the frame loop adapts the scale itself. */
    val adaptive: Boolean
        get() = quality == QualityPreset.AUTO && dynamicResolution

    val frameBudgetNanos: Long
        get() = 1_000_000_000L / targetFps.coerceIn(15, 240)

    companion object {
        /**
         * Reads the preferences file the settings screen (PreferenceFragment) writes. ListPreference
         * stores numbers as strings and switches as booleans, so each key is read by its shape, not
         * by a fixed getter — a type mismatch degrades to the default instead of crashing a launch.
         */
        fun from(prefs: SharedPreferences): RenderConfig {
            val all = prefs.all
            val quality = when (val q = all[KEY_QUALITY]) {
                is String -> runCatching { QualityPreset.valueOf(q) }.getOrDefault(QualityPreset.AUTO)
                else -> QualityPreset.AUTO
            }
            val fps = when (val f = all[KEY_FPS]) {
                is Int -> f
                is String -> f.toIntOrNull() ?: 60
                else -> 60
            }.coerceIn(30, 240)
            return RenderConfig(
                quality = quality,
                targetFps = fps,
                dynamicResolution = all[KEY_DYNAMIC] as? Boolean ?: true,
                showStats = all[KEY_STATS] as? Boolean ?: false,
                haptics = all[KEY_HAPTICS] as? Boolean ?: true
            )
        }

        const val KEY_QUALITY = "quality"
        const val KEY_FPS = "fps"
        const val KEY_DYNAMIC = "dynamic"
        const val KEY_STATS = "stats"
        const val KEY_HAPTICS = "haptics"
    }
}

/** The app's settings file — the same one the settings screen writes. */
class GameSettings(context: Context) {
    val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun config(): RenderConfig = RenderConfig.from(prefs)

    companion object {
        const val PREFS_NAME = "t2d_settings"
    }
}
