package io.xob0t.t2d.render

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.util.Log
import android.view.Surface
import io.xob0t.t2d.gl.GlException
import io.xob0t.t2d.gl.GlLog

/**
 * Owns the EGL display, context and window surfaces for the render thread.
 *
 * Context creation is negotiated: it asks for an ES 3.0 context first (with an ES3-capable config)
 * and falls back to ES 2.0, so the same build runs the modern shader dialect where the GPU has it
 * and the conservative one everywhere else — the floor every phone since 2011 meets.
 *
 * Created, used and torn down on the render thread only.
 */
class EglCore {
    var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private set
    var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private set

    /** Version of the context actually created: 3 or 2. */
    var glEs: Int = 2
        private set

    private var config: EGLConfig? = null

    val isInitialized: Boolean
        get() = display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT

    fun init() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            throw GlException("eglGetDisplay failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            display = EGL14.EGL_NO_DISPLAY
            throw GlException("eglInitialize failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
        val cfg = chooseConfig(preferEs3 = true) ?: chooseConfig(preferEs3 = false)
            ?: run {
                releaseDisplay()
                throw GlException("no EGL window config (ES3/ES2)")
            }
        config = cfg

        // ES 3 first, ES 2 as the guaranteed floor.
        if (createContext(3)) {
            glEs = 3
        } else if (createContext(2)) {
            glEs = 2
        } else {
            val err = EGL14.eglGetError()
            releaseDisplay()
            throw GlException("eglCreateContext failed: 0x${Integer.toHexString(err)}")
        }
        GlLog.info("EGL ${EGL14.eglQueryString(display, EGL14.EGL_VERSION)}, context ES $glEs")
    }

    private fun chooseConfig(preferEs3: Boolean): EGLConfig? {
        val renderableType =
            EGL14.EGL_OPENGL_ES2_BIT or (if (preferEs3) EGL_OPENGL_ES3_BIT_KHR else 0)
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, renderableType,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        // (dpy, attrib_list, attrib_listOffset, configs, configsOffset, config_size,
        //  num_config, num_configOffset)
        return if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) &&
            num[0] > 0
        ) {
            configs[0]
        } else null
    }

    private fun createContext(version: Int): Boolean {
        val cfg = config ?: return false
        val attribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, version, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, attribs, 0)
        if (ctx == EGL14.EGL_NO_CONTEXT) return false
        context = ctx
        return true
    }

    fun createWindowSurface(surface: Surface): EGLSurface {
        val cfg = config ?: throw GlException("EGL not initialized")
        val attribs = intArrayOf(EGL14.EGL_NONE)
        val eglSurface = EGL14.eglCreateWindowSurface(display, cfg, surface, attribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            throw GlException("eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
        return eglSurface
    }

    fun makeCurrent(surface: EGLSurface) {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            throw GlException("eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    /** Best-effort makeCurrent for cleanup paths; never throws. */
    fun makeCurrentSafe(surface: EGLSurface): Boolean =
        EGL14.eglMakeCurrent(display, surface, surface, context)

    fun releaseCurrent() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
        }
    }

    fun setSwapInterval(interval: Int) {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglSwapInterval(display, interval)
        }
    }

    /** Presents; returns false on failure (the caller reads eglGetError to spot a lost context). */
    fun swap(surface: EGLSurface): Boolean =
        EGL14.eglSwapBuffers(display, surface)

    fun destroySurface(surface: EGLSurface?) {
        if (surface != null && surface != EGL14.EGL_NO_SURFACE && display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(display, surface)
        }
    }

    fun destroyContext() {
        if (context != EGL14.EGL_NO_CONTEXT && display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroyContext(display, context)
        }
        context = EGL14.EGL_NO_CONTEXT
        glEs = 2
    }

    private fun releaseDisplay() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
    }

    fun releaseAll() {
        releaseCurrent()
        destroyContext()
        releaseDisplay()
    }

    companion object {
        private const val TAG = "T2D-EGL"

        /** EGL_OPENGL_ES3_BIT_KHR from the KHR_create_context extension. */
        const val EGL_OPENGL_ES3_BIT_KHR = 0x0040

        /** EGL_CONTEXT_LOST: the driver took the context (GPU reset, app backgrounded). */
        const val EGL_CONTEXT_LOST = 0x300E

        fun logError(where: String) {
            val err = EGL14.eglGetError()
            Log.w(TAG, "$where: 0x${Integer.toHexString(err)}")
        }
    }
}
