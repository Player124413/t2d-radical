package io.xob0t.t2d.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import io.xob0t.t2d.R
import io.xob0t.t2d.gl.GlCaps
import io.xob0t.t2d.gl.GlLog
import io.xob0t.t2d.input.TouchControlsView
import io.xob0t.t2d.input.TouchLayoutStore
import io.xob0t.t2d.render.GameView
import io.xob0t.t2d.settings.GameSettings
import io.xob0t.t2d.settings.RenderConfig

/**
 * The game screen: GL surface + touch overlay + stats + pause menu.
 *
 * Rendering starts in onResume (after the surface exists) and pauses in onPause with a full GL
 * release. Coming back — from the editor, the settings or the app switcher — re-reads both the
 * graphics config and the touch layout, so every edit applies without a restart.
 */
class GameActivity : AppCompatActivity(), GameView.Listener {

    private lateinit var gameView: GameView
    private lateinit var touchView: TouchControlsView
    private lateinit var statsView: TextView
    private lateinit var pauseMenu: View
    private lateinit var settings: GameSettings
    private lateinit var store: TouchLayoutStore

    private var config = RenderConfig()
    private var capsSummary = ""
    private var pauseOpen = false
    private var statsWanted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Stacked GL error checks cost a pipeline flush; only debug builds pay for them.
        @Suppress("DEPRECATION")
        GlLog.enabled =
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

        setContentView(R.layout.activity_game)
        immersive()

        settings = GameSettings(this)
        store = TouchLayoutStore(this)

        gameView = findViewById(R.id.game_view)
        touchView = findViewById(R.id.touch_view)
        statsView = findViewById(R.id.stats_view)
        pauseMenu = findViewById(R.id.pause_menu)

        gameView.listener = this
        touchView.layout = store.load()
        touchView.onPauseTap = { showPause() }

        findViewById<MaterialButton>(R.id.btn_resume).setOnClickListener { hidePause() }
        findViewById<MaterialButton>(R.id.btn_edit_controls).setOnClickListener {
            hidePause()
            startActivity(Intent(this, TouchEditorActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btn_pause_settings).setOnClickListener {
            hidePause()
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btn_quit).setOnClickListener { finish() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (pauseOpen) hidePause() else showPause()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        config = settings.config()
        touchView.hapticsEnabled = config.haptics
        touchView.layout = store.load() // pick up edits made in the editor
        statsWanted = config.showStats
        statsView.visibility = if (statsWanted) View.VISIBLE else View.GONE
        gameView.startRendering(config, touchView.input)
        if (pauseOpen) pauseMenu.visibility = View.VISIBLE
    }

    override fun onPause() {
        touchView.resetInput()
        gameView.pauseRendering()
        super.onPause()
    }

    override fun onDestroy() {
        gameView.stopRendering()
        super.onDestroy()
    }

    private fun showPause() {
        if (pauseOpen) return
        pauseOpen = true
        touchView.resetInput()
        pauseMenu.visibility = View.VISIBLE
    }

    private fun hidePause() {
        if (!pauseOpen) return
        pauseOpen = false
        pauseMenu.visibility = View.GONE
        touchView.resetInput()
    }

    // --- GameView.Listener (already on the main thread) ---

    override fun onGlReady(caps: GlCaps) {
        capsSummary = caps.summary
        refreshStats(null)
    }

    override fun onStats(fps: Float, p95Ms: Float, scale: Float, rendererSummary: String) {
        if (capsSummary.isEmpty()) capsSummary = rendererSummary
        refreshStats(Triple(fps, p95Ms, scale) to rendererSummary)
    }

    private fun refreshStats(
        data: Pair<Triple<Float, Float, Float>, String>?
    ) {
        if (!statsWanted) return
        if (data == null) {
            if (statsView.text.isEmpty()) {
                statsView.text = capsSummary
            }
            return
        }
        val (t, summary) = data
        statsView.text = getString(
            R.string.stats_format,
            t.first, t.second, t.third, summary
        )
    }
}
