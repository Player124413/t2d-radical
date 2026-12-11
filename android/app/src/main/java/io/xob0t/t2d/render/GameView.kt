package io.xob0t.t2d.render

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.xob0t.t2d.gl.GlCaps
import io.xob0t.t2d.input.InputState
import io.xob0t.t2d.settings.RenderConfig

/**
 * The game's SurfaceView. It owns no GL itself — it only tracks the surface lifecycle and hands it
 * to the [RenderThread], plus forwards stats/caps callbacks to the main thread.
 */
class GameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    interface Listener {
        fun onGlReady(caps: GlCaps)
        fun onStats(fps: Float, p95Ms: Float, scale: Float, rendererSummary: String)
    }

    var listener: Listener? = null

    /**
     * Which [GameRenderer] the render thread builds: the demo scene by default, the engine-frame
     * presenter when GameActivity runs Radical. Read when the thread is created, so set it before
     * the first [startRendering].
     */
    var rendererFactory: () -> GameRenderer = { DemoGameRenderer() }

    private var thread: RenderThread? = null

    /** Surface captured before the thread exists (the surface can be created before onResume). */
    private var pendingSurface: Surface? = null
    private var pendingW = 0
    private var pendingH = 0

    private val threadListener = object : RenderThread.Listener {
        override fun onGlReady(caps: GlCaps) {
            post { listener?.onGlReady(caps) }
        }

        override fun onStats(fps: Float, p95Ms: Float, scale: Float, rendererSummary: String) {
            post { listener?.onStats(fps, p95Ms, scale, rendererSummary) }
        }
    }

    init {
        holder.addCallback(this)
    }

    /** Frame rate the display should prefer while this game runs (voted on the Surface). */
    private var desiredFrameRate: Float = 60f

    /** Resume (or start) rendering with the given settings and input snapshot. */
    fun startRendering(config: RenderConfig, input: InputState) {
        desiredFrameRate = config.targetFps.toFloat()
        applyFrameRate(pendingSurface)
        synchronized(this) {
            val existing = thread
            if (existing != null) {
                existing.startRendering(config, input)
            } else {
                val t = RenderThread(
                    refreshRateProvider = { display?.refreshRate ?: 60f },
                    listener = threadListener,
                    rendererFactory = rendererFactory
                )
                thread = t
                t.startRendering(config, input)
                pendingSurface?.let { s -> t.setSurface(s, pendingW, pendingH) }
            }
        }
    }

    fun updateConfig(config: RenderConfig) {
        desiredFrameRate = config.targetFps.toFloat()
        applyFrameRate(pendingSurface)
        thread?.updateConfig(config)
    }

    /**
     * On 90/120 Hz panels this lets the compositor run at the game's rate instead of burning
     * battery at max refresh. `SurfaceView` has no such vote of its own — it lives on Surface.
     */
    private fun applyFrameRate(s: Surface?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && s != null && s.isValid) {
            s.setFrameRate(
                desiredFrameRate,
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
            )
        }
    }

    /** Pause and release GL (bounded wait inside the thread). */
    fun pauseRendering() {
        thread?.pauseRendering()
    }

    /** Full stop; the view may start a fresh thread afterwards. */
    fun stopRendering() {
        synchronized(this) {
            thread?.shutdown()
            thread = null
        }
    }

    private fun feedSurface(holder: SurfaceHolder, w: Int, h: Int) {
        val s = holder.surface ?: return
        if (!s.isValid) return
        pendingSurface = s
        pendingW = w
        pendingH = h
        applyFrameRate(s)
        thread?.setSurface(s, w, h)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        feedSurface(holder, width, height)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        feedSurface(holder, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        pendingSurface = null
        pendingW = 0
        pendingH = 0
        thread?.setSurface(null, 0, 0)
    }
}
