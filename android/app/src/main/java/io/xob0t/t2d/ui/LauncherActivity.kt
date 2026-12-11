package io.xob0t.t2d.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import io.xob0t.t2d.R
import io.xob0t.t2d.game.GameImport
import io.xob0t.t2d.game.NativeEngine

/**
 * The game's launcher: play, import the player's own game files (SAF zip → verify → swap into
 * app storage), touch-control editor, settings, about.
 *
 * The data line under the buttons is the import status: it re-reads [GameImport.status] on every
 * resume, so returning from the file picker or deleting files in a file manager stays truthful.
 */
class LauncherActivity : AppCompatActivity() {

    private lateinit var statusView: TextView
    private lateinit var importButton: MaterialButton
    private var importing = false

    /**
     * First touch of libradical.so: loads it, runs the engine's one-time setup against the app's
     * filesDir, and keeps the version string for the status line. Null when the library is absent
     * (an APK built without the engine job) — everything else in the launcher still works.
     */
    private val engineVersion: String? by lazy {
        if (!NativeEngine.isLoaded) {
            Log.i(TAG, "engine: libradical.so absent")
            null
        } else {
            NativeEngine.setup(filesDir.path)
            NativeEngine.version.also { Log.i(TAG, "engine: ${it ?: "version unavailable"}") }
        }
    }

    private val pickGameZip = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) runImport(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_launcher)
        immersive()

        findViewById<TextView>(R.id.launcher_version).text =
            getString(R.string.launcher_version, appVersion())

        statusView = findViewById(R.id.launcher_data_status)
        importButton = findViewById(R.id.btn_import)

        findViewById<MaterialButton>(R.id.btn_play).setOnClickListener {
            startActivity(Intent(this, GameActivity::class.java))
        }
        importButton.setOnClickListener {
            if (!importing) pickGameZip.launch(arrayOf("*/*"))
        }
        findViewById<MaterialButton>(R.id.btn_controls).setOnClickListener {
            startActivity(Intent(this, TouchEditorActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btn_about).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.about_title)
                .setMessage(R.string.about_body)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }

        // An APK built with an embedded game zip gets its files into filesDir/game on first run;
        // a no-op when the APK carries nothing or the player already imported.
        Thread({
            val done = GameImport.ensureEmbedded(this)
            if (done != null && !isFinishing) runOnUiThread { refreshStatus() }
        }, "t2d-embedded").start()
    }

    override fun onResume() {
        super.onResume()
        if (!importing) refreshStatus()
    }

    private fun refreshStatus() {
        val s = GameImport.status(this)
        statusView.text = when (s.state) {
            GameImport.State.NONE -> getString(R.string.import_none)
            GameImport.State.READY ->
                getString(R.string.import_ok, s.build ?: getString(R.string.import_ok_unverified))

            GameImport.State.READY_UNVERIFIED -> getString(R.string.import_ok_unverified)
            GameImport.State.NO_GAME_FILES -> getString(R.string.import_not_found)
            GameImport.State.WRONG_BUILD -> getString(R.string.import_wrong_build)
            GameImport.State.FAILED ->
                getString(R.string.import_failed, s.detail ?: "unknown")
        }
        engineVersion?.let { statusView.append(getString(R.string.launcher_engine, it)) }
        importButton.isEnabled = true
        importButton.setText(R.string.launcher_import)
    }

    private fun runImport(uri: Uri) {
        if (importing) return
        importing = true
        importButton.isEnabled = false
        importButton.setText(R.string.import_running)
        statusView.setText(R.string.import_running)
        Thread({
            try {
                // GameImport is blocking I/O: hashing a multi-hundred-MB install off the UI thread.
                GameImport.importZip(applicationContext, uri)
            } catch (t: Throwable) {
                // GameImport records its own failures; anything else must not wedge the button.
            }
            runOnUiThread {
                importing = false
                if (!isFinishing) refreshStatus()
            }
        }, "t2d-import").start()
    }

    private fun appVersion(): String = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    companion object {
        private const val TAG = "T2D-Launcher"
    }
}
