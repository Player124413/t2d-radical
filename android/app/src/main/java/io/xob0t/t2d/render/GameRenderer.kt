package io.xob0t.t2d.render

import io.xob0t.t2d.gl.GlCaps
import io.xob0t.t2d.input.InputState
import io.xob0t.t2d.settings.RenderConfig

/**
 * What the render thread drives. `BlackRenderer` is the idle state, `EngineFrameRenderer` the
 * game picture; Radical's engine target
 * (or any future scene) plugs in behind the same interface without touching the EGL/thread/input
 * machinery around it.
 *
 * All methods run on the render thread with the context current.
 */
interface GameRenderer {
    /** Context (re)created: upload everything GL-side. Called again after every context loss. */
    fun init(caps: GlCaps)

    /** The surface changed size (and once at start). The renderer owns its FBOs here. */
    fun resize(width: Int, height: Int)

    /**
     * Draw one frame.
     *
     * @param input the input snapshot for this frame (never null; zeroed when nothing is touched)
     * @param config the active graphics settings
     * @param scale render-scale in 0.55..1.0: draw the scene into an offscreen target of
     *   `width*scale × height*scale` when below 1 (the blit then upscales), or straight to the
     *   window at 1.0
     * @param dtSec seconds since the previous frame, already clamped by the caller
     */
    fun draw(input: InputState, config: RenderConfig, scale: Float, dtSec: Float)

    /** Context going away: delete GL objects. Only valid while the context is still current. */
    fun dispose()
}
