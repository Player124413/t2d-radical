package io.xob0t.t2d.render

import android.opengl.GLES20
import io.xob0t.t2d.gl.GlCaps
import io.xob0t.t2d.gl.GlLog
import io.xob0t.t2d.gl.ShaderProgram
import io.xob0t.t2d.input.InputState
import io.xob0t.t2d.settings.RenderConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** One frame the engine thread delivered (`radical_android_present_frame` → `onEngineFrame`). */
class EngineFrame(val rgba: ByteArray, val width: Int, val height: Int)

/**
 * Presents the Radical engine's frames on the existing GL surface. The engine thread publishes
 * through [submit]; the render thread uploads the newest frame each display frame and drops the
 * rest — the display's FramePacer sets the cadence, the engine runs at its own pace.
 *
 * Before the first frame (or after the engine stops) the surface is cleared to black, so a
 * missing or dead engine never leaves a stale picture on screen.
 */
class EngineFrameRenderer : GameRenderer {

    @Volatile
    private var pending: EngineFrame? = null

    /** Last frame uploaded GL-side; only touched on the render thread. */
    private var uploaded: EngineFrame? = null

    private var program: ShaderProgram? = null
    private var quad = 0
    private var texture = 0
    private var texW = 0
    private var texH = 0

    /** Called from any thread (the engine's). */
    fun submit(frame: EngineFrame) {
        pending = frame
    }

    override fun init(caps: GlCaps) {
        val es = caps.es
        val varyOut = if (es == 3) "out" else "varying"
        val varyIn = if (es == 3) "in" else "varying"
        val texFn = if (es == 3) "texture" else "texture2D"
        val vs = buildString {
            if (es == 3) append("#version 300 es\n")
            if (es == 3) append("in vec2 aPos;\nin vec2 aUV;\n")
            else append("attribute vec2 aPos;\nattribute vec2 aUV;\n")
            append("$varyOut vec2 vUV;\n")
            append("void main() {\n  vUV = aUV;\n  gl_Position = vec4(aPos, 0.0, 1.0);\n}\n")
        }
        val fs = buildString {
            append(ShaderProgram.fragmentHeader(es))
            if (es == 3) append("out vec4 fragColor;\n") else append("#define fragColor gl_FragColor\n")
            append("uniform sampler2D uTex;\n")
            append("$varyIn vec2 vUV;\n")
            // The engine's back buffer is top-down (D3D row 0 is the top); GL's v0 is the bottom.
            append("void main() {\n  fragColor = $texFn(uTex, vec2(vUV.x, 1.0 - vUV.y));\n}\n")
        }
        val p = ShaderProgram("engine_frame")
        p.compile(vs, fs, listOf("aPos", "aUV"))
        program = p

        // Fullscreen triangle strip: pos.xy, uv.xy (the flip lives in the shader above).
        val verts = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )
        val data = ByteBuffer.allocateDirect(verts.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        data.put(verts).position(0)
        val ids = IntArray(1)
        GLES20.glGenBuffers(1, ids, 0)
        quad = ids[0]
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quad)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, verts.size * 4, data, GLES20.GL_STATIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)

        GLES20.glGenTextures(1, ids, 0)
        texture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GlLog.check("EngineFrameRenderer.init")
    }

    override fun resize(width: Int, height: Int) {
        // The quad stretches to the surface; the engine's own resolution lives in the frame.
    }

    override fun draw(input: InputState, config: RenderConfig, scale: Float, dtSec: Float) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val frame = pending ?: return
        val p = program ?: return
        if (frame.width <= 0 || frame.height <= 0) return

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        val buf = ByteBuffer.wrap(frame.rgba)
        if (frame.width != texW || frame.height != texH) {
            texW = frame.width
            texH = frame.height
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, texW, texH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf
            )
        } else {
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0, texW, texH,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf
            )
        }

        p.use()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        p.setInt("uTex", 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quad)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, 0)
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, 8)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        uploaded = frame
        GlLog.check("EngineFrameRenderer.draw")
    }

    override fun dispose() {
        if (texture != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            texture = 0
        }
        if (quad != 0) {
            GLES20.glDeleteBuffers(1, intArrayOf(quad), 0)
            quad = 0
        }
        program?.dispose()
        program = null
        uploaded = null
        texW = 0
        texH = 0
    }
}
