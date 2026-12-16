package io.xob0t.t2d.render

import android.opengl.GLES20
import io.xob0t.t2d.gl.GlCaps
import io.xob0t.t2d.input.InputState
import io.xob0t.t2d.settings.RenderConfig

/**
 * Clears to black and draws nothing: the screen whenever the engine cannot run (no game code,
 * native libraries failed, no Vulkan). The message text in [io.xob0t.t2d.ui.GameActivity] says why.
 */
class BlackRenderer : GameRenderer {

    override fun init(caps: GlCaps) = Unit

    override fun resize(width: Int, height: Int) = Unit

    override fun draw(input: InputState, config: RenderConfig, scale: Float, dtSec: Float) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    override fun dispose() = Unit
}
