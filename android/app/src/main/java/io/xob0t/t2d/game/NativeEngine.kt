package io.xob0t.t2d.game

import android.util.Log
import android.view.Surface

/**
 * JNI surface of `libradical.so` — the Radical engine built in CI (`.github/workflows/android.yml`,
 * job `radical`) from the pinned engine revision plus `android/radical-android.patch`.
 *
 * Loading is optional: without the library the launcher simply reports no engine and the demo
 * renderer in [io.xob0t.t2d.ui.GameActivity] is unaffected. The engine host flow is headless in
 * phase 1 (null GPU device, null audio); `run` executes on the calling thread and must never be
 * called from the UI thread.
 */
object NativeEngine {

    private const val TAG = "T2D-Native"

    private val loadError: Throwable? = try {
        System.loadLibrary("radical")
        null
    } catch (t: Throwable) {
        // UnsatisfiedLinkError (no lib in this APK) or an earlier init failure — degrade, don't crash.
        Log.w(TAG, "libradical.so not loaded", t)
        t
    }

    val isLoaded: Boolean get() = loadError == null

    /** `"radical-android <digest>"`, or null when the library is absent or the call fails. */
    val version: String?
        get() = if (!isLoaded) null else try {
            nativeVersion()
        } catch (t: Throwable) {
            Log.w(TAG, "nativeVersion failed", t)
            null
        }

    /** One-time host setup: base directory + headless environment defaults. */
    fun setup(filesDir: String): Boolean {
        if (!isLoaded) return false
        return try {
            nativeSetup(filesDir)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeSetup failed", t)
            false
        }
    }

    /**
     * Runs the engine for [frames] frames on the calling thread and returns the host exit code
     * (0 normal end, 1 runtime error, 2 usage). Blocking; background thread only.
     */
    fun run(gameDir: String, frames: Int): Int {
        check(isLoaded) { "libradical.so is not loaded" }
        return nativeRun(gameDir, frames)
    }

    /**
     * The hidden SurfaceView's window: the engine's tiny frame-boundary swap chain presents to it
     * (device_d3d11 on Android). Null detaches (surface destroyed).
     */
    fun setSurface(surface: Surface?) {
        if (!isLoaded) return
        try {
            nativeSetSurface(surface)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeSetSurface failed", t)
        }
    }

    /**
     * Where engine frames go: [listener] must expose `onEngineFrame(bytes: ByteArray, w: Int,
     * h: Int)` — GameActivity implements it and hands the pixels to the GL renderer.
     */
    fun setFrameListener(listener: Any?) {
        if (!isLoaded) return
        try {
            nativeSetFrameListener(listener)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeSetFrameListener failed", t)
        }
    }

    /**
     * One edge of a Unity KeyCode into the engine's input queue (names as the input scripts spell
     * them: "LeftArrow", "X", "Z", "P", "Return"). Applied on the engine thread at the next frame.
     */
    fun injectKey(name: String, down: Boolean) {
        if (!isLoaded) return
        try {
            nativeInjectKey(name, down)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeInjectKey failed", t)
        }
    }

    /** One touch contact (device pixels, origin bottom-left) into the engine's input queue. */
    fun injectTouch(source: Int, down: Boolean, x: Float, y: Float) {
        if (!isLoaded) return
        try {
            nativeInjectTouch(source, down, x, y)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeInjectTouch failed", t)
        }
    }

    private external fun nativeVersion(): String
    private external fun nativeSetup(filesDir: String): Boolean
    private external fun nativeRun(gameDir: String, frames: Int): Int
    private external fun nativeSetSurface(surface: Surface?)
    private external fun nativeSetFrameListener(listener: Any?)
    private external fun nativeInjectKey(name: String, down: Boolean)
    private external fun nativeInjectTouch(source: Int, down: Boolean, x: Float, y: Float)
}
