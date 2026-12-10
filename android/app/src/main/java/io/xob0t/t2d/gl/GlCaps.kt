package io.xob0t.t2d.gl

import android.opengl.GLES20
import android.util.Log

/** A GL call that failed fatally for the current context (compile, link, EGL). */
class GlException(message: String, val code: Int = 0) : RuntimeException(message)

/**
 * Everything about the current GL context the rest of the app needs to know, queried once right
 * after the context is made current. The renderer picks its shader dialect (ES 2.0 vs 3.0) and
 * optional features from this instead of guessing from the device model.
 */
class GlCaps(
    /** 2 or 3 — the context version actually created. */
    val es: Int,
    val version: String,
    val renderer: String,
    val vendor: String,
    val maxTextureSize: Int,
    val maxVertexAttribs: Int,
    val extensions: Set<String>,
    val maxAnisotropy: Float
) {
    val summary: String get() = "GLES $es · $renderer"

    fun hasExtension(name: String): Boolean = name in extensions

    companion object {
        /** GL_EXT_texture_filter_anisotropic / GL_EXT_texture_filter_anisotropic is aliased by some drivers. */
        const val EXT_ANISOTROPIC = "GL_EXT_texture_filter_anisotropic"
        private const val GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FF

        fun query(es: Int): GlCaps {
            val extensions = (GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: "")
                .split(' ')
                .filterTo(mutableSetOf()) { it.isNotEmpty() }
            var anisotropy = 0f
            if (EXT_ANISOTROPIC in extensions) {
                val buf = FloatArray(1)
                GLES20.glGetFloatv(GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT, buf, 0)
                anisotropy = buf[0]
            }
            return GlCaps(
                es = es,
                version = GLES20.glGetString(GLES20.GL_VERSION) ?: "unknown",
                renderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown",
                vendor = GLES20.glGetString(GLES20.GL_VENDOR) ?: "unknown",
                maxTextureSize = intQuery(GLES20.GL_MAX_TEXTURE_SIZE, 2048),
                maxVertexAttribs = intQuery(GLES20.GL_MAX_VERTEX_ATTRIBS, 8),
                extensions = extensions,
                maxAnisotropy = anisotropy
            )
        }

        private fun intQuery(pname: Int, fallback: Int): Int {
            val buf = IntArray(1)
            GLES20.glGetIntegerv(pname, buf, 0)
            val v = buf[0]
            return if (v in 1..65536) v else fallback
        }
    }
}

/**
 * Optional per-pass GL error checks. glGetError costs a pipeline flush, so it is off by default and
 * turned on from a debug build: the point is catching "no errors and no graphical bugs" during
 * development without paying for it on a phone in the player's hands.
 */
object GlLog {
    private const val TAG = "T2D-GL"

    @Volatile
    var enabled: Boolean = false

    fun check(where: String) {
        if (!enabled) return
        val err = GLES20.glGetError()
        if (err != GLES20.GL_NO_ERROR) {
            Log.w(TAG, "$where: GL error 0x${Integer.toHexString(err)}")
        }
    }

    fun info(msg: String) {
        Log.i(TAG, msg)
    }

    fun warn(msg: String) {
        Log.w(TAG, msg)
    }
}
