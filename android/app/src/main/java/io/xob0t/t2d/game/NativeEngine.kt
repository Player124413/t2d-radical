package io.xob0t.t2d.game

import android.util.Log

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

    private external fun nativeVersion(): String
    private external fun nativeSetup(filesDir: String): Boolean
    private external fun nativeRun(gameDir: String, frames: Int): Int
}
