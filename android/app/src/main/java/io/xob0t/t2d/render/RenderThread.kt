package io.xob0t.t2d.render

import android.opengl.EGL14
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.xob0t.t2d.gl.GlCaps
import io.xob0t.t2d.gl.GlException
import io.xob0t.t2d.gl.GlLog
import io.xob0t.t2d.input.EngineInput
import io.xob0t.t2d.input.InputState
import io.xob0t.t2d.settings.RenderConfig

/**
 * The render thread: owns EGL, the GL context, the renderer and the frame loop. Everything GL
 * happens here, on one thread — the UI thread only ever posts commands and reads volatile state.
 *
 * Lifecycle:
 *  - `startRendering` unpauses (creating the thread on first call);
 *  - `setSurface` is driven by the SurfaceView callbacks;
 *  - `pauseRendering` (Activity.onPause) waits — bounded — until the loop is idle, and the session
 *    then releases the window surface *and* the context, so no GPU memory is held while the app is
 *    backgrounded (and a driver that killed the context anyway costs us nothing);
 *  - `shutdown` exits for good.
 *
 * A lost context (EGL_CONTEXT_LOST, a GPU reset) ends the session with a GlException; the loop
 * rebuilds EGL from scratch and the renderer re-inits, so the game comes back without an ANR or a
 * black screen.
 */
class RenderThread(
    private val refreshRateProvider: () -> Float,
    private val listener: Listener,
    private val rendererFactory: () -> GameRenderer = { DemoGameRenderer() }
) : Thread("T2D-GL") {

    interface Listener {
        fun onGlReady(caps: GlCaps)

        /** About once a second. */
        fun onStats(fps: Float, p95Ms: Float, scale: Float, rendererSummary: String)
    }

    private val lock = Object()
    private val commands = ArrayDeque<Runnable>()

    @Volatile
    private var paused = true

    @Volatile
    private var config: RenderConfig = RenderConfig()

    @Volatile
    private var input: InputState = InputState()

    private var exit = false
    private var idle = true
    private var surface: Surface? = null
    private var surfaceW = 0
    private var surfaceH = 0

    fun startRendering(cfg: RenderConfig, inputState: InputState) {
        synchronized(lock) {
            config = cfg
            input = inputState
            paused = false
            if (!isAlive) {
                start()
            } else {
                lock.notifyAll()
            }
        }
    }

    fun updateConfig(cfg: RenderConfig) {
        synchronized(lock) {
            config = cfg
            lock.notifyAll()
        }
    }

    /**
     * Pause and release GL. Waits (up to ~2 s) for the loop to go idle so the caller knows the
     * context is gone by the time it returns — but never waits forever if the driver is stuck.
     */
    fun pauseRendering() {
        synchronized(lock) {
            paused = true
            lock.notifyAll()
            val deadline = SystemClock.uptimeMillis() + 2000
            while (!idle && isAlive) {
                val remain = deadline - SystemClock.uptimeMillis()
                if (remain <= 0) break
                lock.wait(remain)
            }
        }
    }

    fun setSurface(s: Surface?, w: Int, h: Int) {
        synchronized(lock) {
            surface = s
            surfaceW = w
            surfaceH = h
            lock.notifyAll()
        }
    }

    fun shutdown() {
        synchronized(lock) {
            exit = true
            paused = true
            surface = null
            lock.notifyAll()
        }
        try {
            join(2500)
        } catch (e: InterruptedException) {
            interrupt()
        }
    }

    override fun run() {
        val egl = EglCore()
        var glAlive = false
        try {
            try {
                egl.init()
                glAlive = true
            } catch (e: Throwable) {
                Log.e(TAG, "EGL init failed", e)
            }

            while (true) {
                // Wait for a surface and an unpaused thread.
                var surf: Surface? = null
                var w = 0
                var h = 0
                synchronized(lock) {
                    while (!exit && (paused || surface == null || !glAlive)) {
                        idle = true
                        lock.notifyAll()
                        lock.wait()
                    }
                    idle = false
                    lock.notifyAll()
                    if (exit) return
                    surf = surface
                    w = surfaceW
                    h = surfaceH
                }
                val s = surf ?: continue

                try {
                    session(egl, s, w, h)
                } catch (e: GlException) {
                    GlLog.warn("GL session ended: ${e.message}")
                    // Full EGL teardown and re-init: covers context loss and bad surfaces alike.
                    try {
                        egl.releaseAll()
                        egl.init()
                        glAlive = true
                    } catch (e2: Throwable) {
                        Log.e(TAG, "EGL re-init failed", e2)
                        glAlive = false
                    }
                    try {
                        sleep(50)
                    } catch (ie: InterruptedException) {
                        interrupt()
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "render thread died", t)
        } finally {
            egl.releaseAll()
            synchronized(lock) {
                idle = true
                lock.notifyAll()
            }
        }
    }

    /** One EGL window-surface + context lifetime: init renderer, frame-loop, dispose. */
    private fun session(egl: EglCore, surf: Surface, w0: Int, h0: Int) {
        var window: android.opengl.EGLSurface? = null
        var renderer: GameRenderer? = null
        var caps: GlCaps? = null
        try {
            window = egl.createWindowSurface(surf)
            egl.makeCurrent(window)
            caps = GlCaps.query(egl.glEs)

            val pacer = FramePacer(config.targetFps, refreshRateProvider())
            egl.setSwapInterval(if (pacer.useVsync) 1 else 0)

            val r = rendererFactory()
            r.init(caps)
            r.resize(w0, h0)
            renderer = r

            listener.onGlReady(caps)
            frameLoop(egl, window, r, caps, surf, pacer)
        } finally {
            try {
                if (window != null && caps != null && egl.makeCurrentSafe(window)) {
                    renderer?.dispose()
                }
            } catch (e: Throwable) {
                Log.w(TAG, "renderer dispose failed: ${e.message}")
            }
            egl.releaseCurrent()
            egl.destroySurface(window)
            egl.destroyContext()
        }
    }

    private fun frameLoop(
        egl: EglCore,
        window: android.opengl.EGLSurface,
        renderer: GameRenderer,
        caps: GlCaps,
        boundSurface: Surface,
        initialPacer: FramePacer
    ) {
        var w = 0
        var h = 0
        synchronized(lock) {
            w = surfaceW
            h = surfaceH
        }
        renderer.resize(w, h)

        val stats = FrameStats(CAPACITY)
        val scaler = DynamicScaler()
        scaler.configure(config)
        var pacer = initialPacer
        var prevEnd = System.nanoTime()
        var lastPublish = 0L

        while (true) {
            // Commands and session-exit conditions.
            var quit = false
            synchronized(lock) {
                while (commands.isNotEmpty()) {
                    commands.removeFirst().run()
                }
                if (exit || paused || surface !== boundSurface) {
                    quit = true
                } else {
                    w = surfaceW
                    h = surfaceH
                }
            }
            if (quit) return

            val cfg = config
            if (cfg.targetFps != pacer.targetFps) {
                pacer = FramePacer(cfg.targetFps, refreshRateProvider())
                egl.setSwapInterval(if (pacer.useVsync) 1 else 0)
            }
            scaler.configure(cfg)

            val now = System.nanoTime()
            val dtSec = ((now - prevEnd).coerceAtLeast(0L) / 1_000_000_000f)
                .coerceAtMost(0.1f)

            renderer.resize(w, h)
            // Controls → engine keys (no-op unless the engine is running).
            EngineInput.sync(input)
            renderer.draw(input, cfg, scaler.scale, dtSec)

            if (!egl.swap(window)) {
                val err = EGL14.eglGetError()
                throw GlException(
                    "eglSwapBuffers failed: 0x${Integer.toHexString(err)}", err
                )
            }

            val end = System.nanoTime()
            stats.onFrame(end - prevEnd)
            prevEnd = end

            scaler.update(stats.p95(), cfg)
            pacer.pace()

            if (end - lastPublish >= 1_000_000_000L) {
                lastPublish = end
                val snap = stats.snapshot()
                listener.onStats(snap.fps, snap.p95Ms, scaler.scale, caps.summary)
            }
        }
    }

    companion object {
        private const val TAG = "T2D-Render"

        /** 2 s of frames at 60 fps: enough for a stable p95, short enough to adapt quickly. */
        private const val CAPACITY = 120
    }
}
