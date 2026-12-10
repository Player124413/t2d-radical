package io.xob0t.t2d.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceFragmentCompat
import io.xob0t.t2d.R
import io.xob0t.t2d.settings.GameSettings

/** Graphics and input settings, written straight into the file the render thread reads a snapshot from. */
class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        immersive()
        if (supportFragmentManager.findFragmentById(R.id.settings_container) == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settings_container, PrefsFragment())
                .commit()
        }
    }

    class PrefsFragment : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.sharedPreferencesName = GameSettings.PREFS_NAME
            setPreferencesFromResource(R.xml.preferences, rootKey)
        }
    }
}
