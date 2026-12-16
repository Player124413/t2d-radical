package io.xob0t.t2d.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import java.io.File
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import io.xob0t.t2d.R
import io.xob0t.t2d.game.GameImport
import io.xob0t.t2d.game.NativeEngine
import io.xob0t.t2d.gl.GlCaps
import io.xob0t.t2d.gl.GlLog
import io.xob0t.t2d.input.EngineInput
import io.xob0t.t2d.input.TouchControlsView
import io.xob0t.t2d.input.TouchLayoutStore
import io.xob0t.t2d.render.BlackRenderer
import io.xob0t.t2d.render.EngineFrame
import io.xob0t.t2d.render.EngineFrameRenderer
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
    private lateinit var gameMessage: TextView
    private lateinit var pauseMenu: View
    private lateinit var settings: GameSettings
    private lateinit var store: TouchLayoutStore

    private var config = RenderConfig()
    private var capsSummary = ""
    private var pauseOpen = false
    private var statsWanted = false

    /** Engine mode: Radical renders — only with files, loaded libs, Vulkan and game code. */
    private val engineRenderer = EngineFrameRenderer()
    private var engineThread: Thread? = null
    private var engineMode = false
    private var vulkanWarned = false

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
        gameMessage = findViewById(R.id.game_message)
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

        installHiddenEngineSurface()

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
        val root = GameImport.gameRoot(this)
        val vulkan = hasVulkan()
        val gameCode = root != null && File(root, "GameAssembly.so").exists()
        engineMode = root != null && NativeEngine.isLoaded && vulkan && gameCode
        // The chosen GPU path (DXVK → Vulkan) cannot start without a driver: say so once instead
        // of a black screen (the ~7% of active devices without Vulkan).
        if (root != null && NativeEngine.isLoaded && !vulkan && !vulkanWarned) {
            vulkanWarned = true
            AlertDialog.Builder(this)
                .setTitle(R.string.vulkan_missing_title)
                .setMessage(R.string.vulkan_missing_body)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
        // No demo scene: when the engine cannot run, the screen stays black under one message
        // that says why, and the controls (which would go nowhere) are hidden.
        val blocked = when {
            root == null -> null
            !NativeEngine.isLoaded -> getString(R.string.engine_not_loaded)
            !vulkan -> null // the dialog above already says it
            !gameCode -> getString(R.string.game_code_missing)
            else -> null
        }
        gameMessage.text = blocked ?: ""
        gameMessage.visibility = if (blocked != null) View.VISIBLE else View.GONE
        touchView.visibility = if (engineMode) View.VISIBLE else View.GONE
        gameView.rendererFactory = if (engineMode) ({ engineRenderer }) else ({ BlackRenderer() })
        EngineInput.enabled = engineMode
        if (engineMode) NativeEngine.setFrameListener(this)
        gameView.startRendering(config, touchView.input)
        if (engineMode && engineThread == null && root != null) {
            engineThread = Thread({
                // Idempotent if the launcher already ran it (the process may have been recreated
                // straight into this activity).
                NativeEngine.setup(filesDir.path)
                val rc = NativeEngine.run(root.absolutePath, ENGINE_FRAMES)
                Log.i(TAG, "engine exited with $rc")
            }, "t2d-engine").apply {
                isDaemon = true
                start()
            }
        }
        if (pauseOpen) pauseMenu.visibility = View.VISIBLE
    }

    override fun onPause() {
        touchView.resetInput()
        // The render thread stops syncing here; release now so the engine sees no stuck key
        // while the activity is away (it keeps running on its own thread).
        EngineInput.releaseAll()
        gameView.pauseRendering()
        super.onPause()
    }

    override fun onDestroy() {
        gameView.stopRendering()
        EngineInput.releaseAll()
        EngineInput.enabled = false
        NativeEngine.setFrameListener(null)
        super.onDestroy()
    }

    /**
     * A hidden 16×16 SurfaceView whose window is the engine's frame-boundary swap chain
     * (device_d3d11 presents DXVK's tiny swap chain here; nothing is drawn into it). The visible
     * picture flows the other way: engine frames → [onEngineFrame] → [engineRenderer] → gameView.
     */
    /** FEATURE_VULKAN_HARDWARE_VERSION: the device reports a Vulkan driver version. */
    private fun hasVulkan(): Boolean =
        packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)

    private fun installHiddenEngineSurface() {
        val hidden = SurfaceView(this)
        hidden.visibility = View.INVISIBLE
        (findViewById<View>(android.R.id.content) as ViewGroup)
            .addView(hidden, ViewGroup.LayoutParams(16, 16))
        hidden.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                NativeEngine.setSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                NativeEngine.setSurface(null)
            }
        })
    }

    /**
     * Called on the engine thread by `radical_android_present_frame`; the pixels land in the GL
     * renderer, which uploads the newest frame on the next display frame.
     */
    fun onEngineFrame(bytes: ByteArray, width: Int, height: Int) {
        engineRenderer.submit(EngineFrame(bytes, width, height))
    }

    companion object {
        private const val TAG = "T2D-Game"

        /** ~36 h of 60 fps: the run loop has no stop hook yet, so it gets a very large budget. */
        private const val ENGINE_FRAMES = 7_776_000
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
