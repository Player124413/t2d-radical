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
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * The built-in test scene: a parallax checker ground, a runner that reacts to the stick/jump/fire
 * controls, stars and projectiles — a full workout for the whole stack (input → physics → scaled
 * FBO → blit → swap) without needing game data staged.
 *
 * Design points for the "every phone, locked 60 FPS" goal:
 *  - **zero per-frame allocation**: geometry goes into a preallocated scratch FloatBuffer, the
 *    projectile/star tables are fixed arrays, shader uniforms are looked up once and cached;
 *  - **two shader dialects**: the same scene is generated as `#version 300 es` on an ES 3 context
 *    and as classic GLES2 source on an ES 2 context, with a precision header that degrades to
 *    mediump only where highp is missing;
 *  - **one render pass + optional blit**: at scale 1.0 the scene draws straight to the window; below
 *    1.0 it draws into a linearly-filtered FBO that the blit upscales (the dynamic scaler's lever);
 *  - **fixed-timestep physics** decoupled from display jitter.
 */
class DemoGameRenderer : GameRenderer {

    private var caps: GlCaps? = null
    private var scene: ShaderProgram? = null
    private var blit: ShaderProgram? = null

    private var sceneVbo = 0
    private var blitVbo = 0
    private var fbo = 0
    private var fboTex = 0
    private var fboW = 0
    private var fboH = 0
    private var useFbo = false

    private var surfaceW = 0
    private var surfaceH = 0

    /** Scene target size in px (scaled when the FBO is on). */
    private var curW = 0
    private var curH = 0

    private val scratch = FloatArray(MAX_VERTS * FLOATS_PER_VERT)
    private var scratchFloats = 0
    private val geometry: FloatBuffer = ByteBuffer
        .allocateDirect(MAX_VERTS * FLOATS_PER_VERT * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private val blitData: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    // --- simulation state (fixed arrays only) ---
    private var time = 0f
    private var accumulator = 0f
    private var worldX = 0f
    private var jumpH = 0f
    private var jumpVy = 0f
    private var grounded = true
    private var facing = 1f
    private var fireCd = 0f
    private var prevJump = false
    private val proj = FloatArray(MAX_PROJ * 4)      // x, y, vx, alive
    private val stars = FloatArray(STAR_COUNT * 4)   // x01, y01, depth, phase

    override fun init(caps: GlCaps) {
        this.caps = caps
        val sceneSrc = sceneSources(caps.es)
        val s = ShaderProgram("scene")
        s.compile(sceneSrc.first, sceneSrc.second, listOf("aPos", "aUV", "aColor"))
        scene = s

        val blitSrc = blitSources(caps.es)
        val b = ShaderProgram("blit")
        b.compile(blitSrc.first, blitSrc.second, listOf("aPos", "aUV"))
        blit = b

        sceneVbo = genBuffer()
        blitVbo = genBuffer()

        // Static fullscreen blit quad (TRIANGLE_STRIP): pos.xy, uv.xy.
        blitData.clear()
        putVert(blitData, -1f, -1f, 0f, 0f)
        putVert(blitData, 1f, -1f, 1f, 0f)
        putVert(blitData, -1f, 1f, 0f, 1f)
        putVert(blitData, 1f, 1f, 1f, 1f)
        blitData.position(0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, blitVbo)
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER, blitData.capacity() * 4, blitData, GLES20.GL_STATIC_DRAW
        )
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)

        // Star field: fixed seed, so every launch draws the same sky.
        val rnd = Random(0x2D2D)
        for (i in 0 until STAR_COUNT) {
            val o = i * 4
            stars[o] = rnd.nextFloat()
            stars[o + 1] = rnd.nextFloat() * 0.65f
            stars[o + 2] = 0.05f + rnd.nextFloat() * 0.25f
            stars[o + 3] = rnd.nextFloat() * 6.28f
        }

        GLES20.glEnableVertexAttribArray(0)
        GLES20.glEnableVertexAttribArray(1)
        GLES20.glEnableVertexAttribArray(2)

        // Stars twinkle with alpha: blending must be on for every scene draw.
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GlLog.check("DemoGameRenderer.init")
    }

    override fun resize(width: Int, height: Int) {
        if (width != surfaceW || height != surfaceH) {
            surfaceW = width
            surfaceH = height
        }
    }

    override fun draw(input: InputState, config: RenderConfig, scale: Float, dtSec: Float) {
        val w = surfaceW
        val h = surfaceH
        val sc = scene ?: return
        if (w <= 0 || h <= 0) return

        // Fixed-timestep simulation, decoupled from the display's cadence.
        accumulator += dtSec
        var steps = 0
        while (accumulator >= FIXED_DT && steps < MAX_STEPS) {
            step(input)
            accumulator -= FIXED_DT
            steps++
        }
        if (steps == MAX_STEPS) accumulator = 0f
        time += dtSec

        // Render-scale target.
        val rw = (w * scale).roundToInt().coerceIn(1, w)
        val rh = (h * scale).roundToInt().coerceIn(1, h)
        if (rw < w || rh < h) ensureFbo(rw, rh) else releaseFbo()

        curW = if (useFbo) fboW else w
        curH = if (useFbo) fboH else h

        // --- pass 1: scene (into the FBO, or straight to the window) ---
        GLES20.glBindFramebuffer(
            GLES20.GL_FRAMEBUFFER,
            if (useFbo) fbo else 0
        )
        GLES20.glViewport(0, 0, curW, curH)
        GLES20.glClearColor(SKY_TOP_R, SKY_TOP_G, SKY_TOP_B, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        sc.use()

        // Sky.
        pushQuad(0f, 0f, curW.toFloat(), curH.toFloat(), 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f)
        sc.setInt(U_MODE, 0)
        flush(sc)

        // Ground: checker in world space, so it scrolls with the stick.
        val groundTop = curH * GROUND_FRACTION
        val cell = CELL_PX
        pushQuad(
            0f, groundTop, curW.toFloat(), curH.toFloat(),
            worldX / cell, groundTop / cell,
            (worldX + curW) / cell, curH / cell,
            1f, 1f, 1f, 1f
        )
        sc.setInt(U_MODE, 1)
        flush(sc)

        // Solids: stars, player, projectiles.
        pushSolids(groundTop)
        sc.setInt(U_MODE, 2)
        flush(sc)

        // --- pass 2: upscale blit (only when rendering below native resolution) ---
        if (useFbo) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            blitToScreen()
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GlLog.check("DemoGameRenderer.draw")
    }

    override fun dispose() {
        scene?.dispose()
        scene = null
        blit?.dispose()
        blit = null
        deleteBuffer(sceneVbo); sceneVbo = 0
        deleteBuffer(blitVbo); blitVbo = 0
        releaseFbo()
        caps = null
    }

    // ------------------------------------------------------------------ simulation

    private fun step(input: InputState) {
        worldX += input.moveX * RUN_SPEED * FIXED_DT
        if (input.moveX > 0.15f) facing = 1f
        else if (input.moveX < -0.15f) facing = -1f

        if (input.jump && !prevJump && grounded) {
            jumpVy = JUMP_V
            grounded = false
        }
        prevJump = input.jump
        if (!grounded) {
            jumpH += jumpVy * FIXED_DT
            jumpVy += GRAVITY * FIXED_DT
            if (jumpH <= 0f) {
                jumpH = 0f
                jumpVy = 0f
                grounded = true
            }
        }

        fireCd -= FIXED_DT
        if (input.fire && fireCd <= 0f) {
            fireCd = FIRE_INTERVAL
            spawnProjectile()
        }

        val w = surfaceW.toFloat()
        for (i in 0 until MAX_PROJ) {
            val o = i * 4
            if (proj[o + 3] > 0f) {
                proj[o] += proj[o + 2] * FIXED_DT
                if (proj[o] < -80f || proj[o] > w + 80f) proj[o + 3] = 0f
            }
        }
    }

    private fun spawnProjectile() {
        for (i in 0 until MAX_PROJ) {
            val o = i * 4
            if (proj[o + 3] <= 0f) {
                val px = playerX() + facing * playerW() * 0.9f
                val py = surfaceH * GROUND_FRACTION - jumpH - surfaceH * 0.10f
                proj[o] = px
                proj[o + 1] = py
                proj[o + 2] = PROJ_SPEED * facing
                proj[o + 3] = 1f
                return
            }
        }
    }

    private fun playerX(): Float = curW * PLAYER_X_FRACTION

    private fun playerW(): Float = curH * 0.055f

    // ------------------------------------------------------------------ geometry

    private fun pushSolids(groundTop: Float) {
        // Stars (parallax + twinkle).
        val w = curW.toFloat()
        for (i in 0 until STAR_COUNT) {
            val o = i * 4
            val depth = stars[o + 2]
            var sx = (stars[o] * w - worldX * depth * 0.08f) % w
            if (sx < 0f) sx += w
            val sy = stars[o + 1] * groundTop * 0.92f
            val tw = 0.35f + 0.65f * (0.5f + 0.5f * kotlin.math.sin(time * 2.2f + stars[o + 3]))
            val size = 2.5f + depth * 6f
            pushQuad(sx, sy, sx + size, sy + size, 0f, 0f, 1f, 1f, tw, tw, tw, tw)
        }

        // Player: body + head + barrel, so the rectangle reads as a runner.
        val px = playerX()
        val pw = playerW()
        val ph = curH * 0.15f
        val bottom = groundTop - jumpH
        val top = bottom - ph
        pushQuad(px, top + ph * 0.30f, px + pw, bottom, 0f, 0f, 1f, 1f, 0.86f, 0.24f, 0.22f, 1f)
        pushQuad(px + pw * 0.15f, top, px + pw * 0.85f, top + ph * 0.34f, 0f, 0f, 1f, 1f, 0.92f, 0.88f, 0.84f, 1f)
        val barrelY = top + ph * 0.42f
        if (facing >= 0f) {
            pushQuad(px + pw * 0.8f, barrelY, px + pw * 1.6f, barrelY + ph * 0.14f, 0f, 0f, 1f, 1f, 0.55f, 0.57f, 0.60f, 1f)
        } else {
            pushQuad(px - pw * 0.6f, barrelY, px + pw * 0.2f, barrelY + ph * 0.14f, 0f, 0f, 1f, 1f, 0.55f, 0.57f, 0.60f, 1f)
        }

        // Projectiles.
        for (i in 0 until MAX_PROJ) {
            val o = i * 4
            if (proj[o + 3] > 0f) {
                val x = proj[o]
                val y = proj[o + 1]
                pushQuad(x, y, x + 10f, y + 4f, 0f, 0f, 1f, 1f, 1f, 0.85f, 0.35f, 1f)
            }
        }
    }

    /** Appends two triangles (6 vertices) of a px-space rectangle, converting to NDC here. */
    private fun pushQuad(
        x0: Float, y0: Float, x1: Float, y1: Float,
        u0: Float, v0: Float, u1: Float, v1: Float,
        r: Float, g: Float, b: Float, a: Float
    ) {
        if (scratchFloats + 6 * FLOATS_PER_VERT > scratch.size) return
        // Two CCW-independent triangles for a quad; y flips into GL's up-left origin.
        val n0x = ndcX(x0); val n0y = ndcY(y0)
        val n1x = ndcX(x1); val n1y = ndcY(y1)
        vertex(n0x, n0y, u0, v0, r, g, b, a)
        vertex(n1x, n0y, u1, v0, r, g, b, a)
        vertex(n0x, n1y, u0, v1, r, g, b, a)
        vertex(n1x, n0y, u1, v0, r, g, b, a)
        vertex(n1x, n1y, u1, v1, r, g, b, a)
        vertex(n0x, n1y, u0, v1, r, g, b, a)
    }

    private fun ndcX(px: Float): Float =
        if (curW > 0) px / curW * 2f - 1f else 0f

    private fun ndcY(px: Float): Float =
        if (curH > 0) 1f - px / curH * 2f else 0f

    private fun vertex(
        x: Float, y: Float, u: Float, v: Float,
        r: Float, g: Float, b: Float, a: Float
    ) {
        val i = scratchFloats
        scratch[i] = x
        scratch[i + 1] = y
        scratch[i + 2] = u
        scratch[i + 3] = v
        scratch[i + 4] = r
        scratch[i + 5] = g
        scratch[i + 6] = b
        scratch[i + 7] = a
        scratchFloats += FLOATS_PER_VERT
    }

    /** Uploads the scratch geometry and draws it with the scene program's current uMode. */
    private fun flush(program: ShaderProgram) {
        if (scratchFloats == 0) return
        geometry.clear()
        geometry.put(scratch, 0, scratchFloats)
        geometry.position(0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, sceneVbo)
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER,
            scratchFloats * 4,
            geometry,
            GLES20.GL_DYNAMIC_DRAW
        )
        val stride = FLOATS_PER_VERT * 4
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, stride, 0)
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, stride, 8)
        GLES20.glVertexAttribPointer(2, 4, GLES20.GL_FLOAT, false, stride, 16)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, scratchFloats / FLOATS_PER_VERT)
        scratchFloats = 0
    }

    private fun blitToScreen() {
        val b = blit ?: return
        val tex = fboTex
        if (tex == 0) return
        b.use()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        b.setInt(U_TEX, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, blitVbo)
        GLES20.glDisableVertexAttribArray(2)   // blit has no color attribute
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, 0)
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, 8)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glEnableVertexAttribArray(2)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    // ------------------------------------------------------------------ FBO

    private fun ensureFbo(w: Int, h: Int) {
        if (useFbo && fboW == w && fboH == h) return
        releaseFbo()
        val maxTex = caps?.maxTextureSize ?: 4096
        val fw = w.coerceAtMost(maxTex)
        val fh = h.coerceAtMost(maxTex)

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        fboTex = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, fw, fh, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        val fb = IntArray(1)
        GLES20.glGenFramebuffers(1, fb, 0)
        fbo = fb[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, fboTex, 0
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            // Old ES2 drivers occasionally refuse NPOT FBOs: fall back to native-resolution
            // rendering rather than showing a black screen.
            GlLog.warn("FBO incomplete 0x${Integer.toHexString(status)}; native scale only")
            releaseFbo()
            return
        }
        fboW = fw
        fboH = fh
        useFbo = true
    }

    private fun releaseFbo() {
        if (fbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            fbo = 0
        }
        if (fboTex != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(fboTex), 0)
            fboTex = 0
        }
        fboW = 0
        fboH = 0
        useFbo = false
    }

    // ------------------------------------------------------------------ shaders

    private fun sceneSources(es: Int): Pair<String, String> {
        val varyOut = if (es == 3) "out" else "varying"
        val varyIn = if (es == 3) "in" else "varying"
        val vs = buildString {
            if (es == 3) append("#version 300 es\n")
            if (es == 3) {
                append("in vec2 aPos;\nin vec2 aUV;\nin vec4 aColor;\n")
            } else {
                append("attribute vec2 aPos;\nattribute vec2 aUV;\nattribute vec4 aColor;\n")
            }
            append("$varyOut vec2 vUV;\n$varyOut vec4 vColor;\n")
            append(
                "void main() {\n" +
                    "  vUV = aUV;\n" +
                    "  vColor = aColor;\n" +
                    "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
                    "}\n"
            )
        }
        val fs = buildString {
            append(ShaderProgram.fragmentHeader(es))
            if (es == 3) append("out vec4 fragColor;\n") else append("#define fragColor gl_FragColor\n")
            append("uniform int uMode;\n")
            append("$varyIn vec2 vUV;\n$varyIn vec4 vColor;\n")
            append(
                "void main() {\n" +
                    "  if (uMode == 0) {\n" +
                    // Sky: vertical gradient + a low red glow on the horizon.
                    "    vec3 top = vec3(0.035, 0.045, 0.075);\n" +
                    "    vec3 bottom = vec3(0.34, 0.09, 0.09);\n" +
                    "    vec3 c = mix(top, bottom, clamp(vUV.y, 0.0, 1.0));\n" +
                    "    float d = distance(vUV, vec2(0.72, 0.66));\n" +
                    "    c += vec3(0.42, 0.12, 0.06) * smoothstep(0.34, 0.0, d);\n" +
                    "    fragColor = vec4(c, 1.0);\n" +
                    "  } else if (uMode == 1) {\n" +
                    // Ground: world-space checker.
                    "    vec2 cell = floor(vUV);\n" +
                    "    float chk = mod(cell.x + cell.y, 2.0);\n" +
                    "    vec3 a = vec3(0.12, 0.13, 0.15);\n" +
                    "    vec3 b = vec3(0.17, 0.15, 0.14);\n" +
                    "    fragColor = vec4(mix(a, b, chk), 1.0);\n" +
                    "  } else {\n" +
                    "    fragColor = vColor;\n" +
                    "  }\n" +
                    "}\n"
            )
        }
        return vs to fs
    }

    private fun blitSources(es: Int): Pair<String, String> {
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
            append("void main() {\n  fragColor = $texFn(uTex, vUV);\n}\n")
        }
        return vs to fs
    }

    // ------------------------------------------------------------------ small GL helpers

    private fun genBuffer(): Int {
        val ids = IntArray(1)
        GLES20.glGenBuffers(1, ids, 0)
        return ids[0]
    }

    private fun deleteBuffer(id: Int) {
        if (id != 0) GLES20.glDeleteBuffers(1, intArrayOf(id), 0)
    }

    private fun putVert(buf: FloatBuffer, x: Float, y: Float, u: Float, v: Float) {
        buf.put(x); buf.put(y); buf.put(u); buf.put(v)
    }

    companion object {
        private const val FIXED_DT = 1f / 120f
        private const val MAX_STEPS = 4

        private const val RUN_SPEED = 340f          // px/s at full stick
        private const val JUMP_V = 560f
        private const val GRAVITY = -1600f
        private const val FIRE_INTERVAL = 0.13f
        private const val PROJ_SPEED = 900f

        private const val GROUND_FRACTION = 0.72f
        private const val CELL_PX = 56f
        private const val PLAYER_X_FRACTION = 0.30f

        private const val MAX_VERTS = 1280
        private const val FLOATS_PER_VERT = 8
        private const val MAX_PROJ = 16
        private const val STAR_COUNT = 56

        private const val U_MODE = "uMode"
        private const val U_TEX = "uTex"

        private const val SKY_TOP_R = 0.035f
        private const val SKY_TOP_G = 0.045f
        private const val SKY_TOP_B = 0.075f
    }
}
