package io.xob0t.t2d.game

import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import android.net.Uri
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Imports the player's own game files from a zip picked with the Storage Access Framework:
 * copy → safe extract → build-identity verify → atomic swap into `filesDir/game/`.
 *
 * The verification is the same one every tool in this repo runs before it reads the game
 * (`tools/port.py`, `recovered/build.py`): `GameAssembly.dll` and `global-metadata.dat` must both
 * hash to a known build. An archive with only the Unity data folder (no identity files) imports
 * as "unverified" — the engine can still read it, nothing here refuses to keep the player's own
 * files. An identity file the port has never seen (an Android `GameAssembly.so`, a newer build)
 * also imports as "unverified" with its hash recorded: a wrong version surfaces as a runtime
 * error in the engine, not as a refusal to keep the player's files.
 *
 * [ensureEmbedded] is the CI half of the same pipeline: it lifts the game files an earlier
 * workflow dispatch embedded into `assets/game/` into the same `filesDir/game/` folder, so an APK
 * built with `game_zip_url` runs without a manual import.
 *
 * Extraction is zip-slip-proof (every entry's canonical path must stay inside the temp folder),
 * capped in total size, written to a temp folder and only swapped into place after verification,
 * so a failed or interrupted import never leaves a half-written game behind.
 */
object GameImport {

    /** The Unity data folder every T2D install has (tools/port.py's GAME_DATA). */
    const val GAME_DATA = "Terminator 2D NO FATE_Data"

    private const val PREFS_NAME = "t2d_game"

    /** Where CI-embedded game files live in the APK (scripts/android/embed_zip.py). */
    private const val EMBEDDED_ASSET_DIR = "game"

    private const val KEY_STATE = "state"
    private const val KEY_ROOT = "root"

    /** Set once the embedded-files lift has run, whatever its outcome (a one-time lift). */
    private const val KEY_EMBEDDED_DONE = "embedded_done"
    private const val KEY_BUILD = "build"
    private const val KEY_DETAIL = "detail"

    private const val STATE_READY = "ready"
    private const val STATE_UNVERIFIED = "unverified"
    private const val STATE_NO_FILES = "nofiles"
    private const val STATE_WRONG_BUILD = "wrongbuild"
    private const val STATE_FAILED = "failed"

    /** 6 GiB of extracted files: above any real install, below a zip bomb. */
    private const val MAX_EXTRACTED_BYTES = 6L * 1024 * 1024 * 1024

    private const val MAX_FIND_DEPTH = 6
    private const val COPY_BUFFER = 1 shl 16

    enum class State {
        /** Nothing imported yet. */
        NONE,

        /** Data imported and the build identity verified. */
        READY,

        /** Data imported; the archive carried no identity files to verify. */
        READY_UNVERIFIED,

        /** The archive has no recognizable game files. */
        NO_GAME_FILES,

        /** Identity files are present but are not a build this port knows. */
        WRONG_BUILD,

        /** I/O or archive failure; [Status.detail] says what. */
        FAILED
    }

    data class Status(val state: State, val build: String? = null, val detail: String? = null)

    /**
     * Steam build 24040403 (see tools/port.py): SHA-256 of GameAssembly.dll → SHA-256 of
     * global-metadata.dat → build name. Pairs must match together.
     */
    private val KNOWN_BUILDS = listOf(
        Triple(
            "2d7f522d1035eb181dc4161b20b8ce5c822805f8217f0b6826e0802907892c8c",
            "fed567b826eff1310181c843ac25b449cc8119709329f5cedc177640521022be",
            "Steam build 24040403"
        )
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** The imported game folder (`filesDir/game`), or null when nothing valid is there. */
    fun gameRoot(context: Context): File? {
        val p = prefs(context)
        if (p.getString(KEY_STATE, "none") !in setOf(STATE_READY, STATE_UNVERIFIED)) return null
        val root = p.getString(KEY_ROOT, null)?.let(::File) ?: return null
        val data = File(root, GAME_DATA)
        return if (data.isDirectory) root else null
    }

    /** The `Terminator 2D NO FATE_Data` folder of a successful import, or null. */
    fun dataDir(context: Context): File? =
        gameRoot(context)?.let { File(it, GAME_DATA) }

    /** Current status for the launcher line; a stale "ready" (files deleted) degrades to NONE. */
    fun status(context: Context): Status {
        val p = prefs(context)
        return when (p.getString(KEY_STATE, "none")) {
            STATE_READY, STATE_UNVERIFIED -> {
                if (gameRoot(context) != null) {
                    val build = p.getString(KEY_BUILD, null)
                    Status(
                        if (p.getString(KEY_STATE, "") == STATE_READY) State.READY
                        else State.READY_UNVERIFIED,
                        build
                    )
                } else {
                    p.edit().remove(KEY_STATE).remove(KEY_ROOT).apply()
                    Status(State.NONE)
                }
            }

            STATE_NO_FILES -> Status(State.NO_GAME_FILES)
            STATE_WRONG_BUILD -> Status(State.WRONG_BUILD, p.getString(KEY_BUILD, null))
            STATE_FAILED -> Status(State.FAILED, detail = p.getString(KEY_DETAIL, null))
            else -> Status(State.NONE)
        }
    }

    /**
     * Lifts the game files embedded by CI (`assets/game/`, scripts/android/embed_zip.py) into
     * `filesDir/game/`, the same folder the launcher's import produces. Blocking I/O — call it
     * off the main thread. Returns null when there is nothing to do (already imported, or the APK
     * carries no embedded files), otherwise the recorded status. Synchronized with [importZip]:
     * both publish the same folder.
     */
    @Synchronized
    fun ensureEmbedded(context: Context): Status? {
        val app = context.applicationContext
        val p = prefs(app)
        if (p.getBoolean(KEY_EMBEDDED_DONE, false)) return null
        if (p.getString(KEY_STATE, "none") in setOf(STATE_READY, STATE_UNVERIFIED)) {
            p.edit().putBoolean(KEY_EMBEDDED_DONE, true).apply()
            return null
        }
        val top = app.assets.list(EMBEDDED_ASSET_DIR) ?: return null
        if (top.isEmpty()) {
            p.edit().putBoolean(KEY_EMBEDDED_DONE, true).apply()
            return null
        }

        val tmp = File(app.filesDir, "game.tmp-${System.nanoTime()}")
        if (tmp.exists()) tmp.deleteRecursively()
        if (!tmp.mkdirs()) return record(app, Status(State.FAILED, detail = "cannot create ${tmp.name}"))
        return try {
            copyAssets(app.assets, "", tmp)
            when (val v = verify(tmp)) {
                is Verified.Ok -> {
                    val final = File(app.filesDir, "game")
                    if (final.exists()) final.deleteRecursively()
                    if (!tmp.renameTo(final)) {
                        record(app, Status(State.FAILED, detail = "cannot publish game folder"))
                    } else {
                        val dataParent = File(final, v.dataParent.relativeTo(tmp).path)
                        prefs(app).edit()
                            .putString(
                                KEY_STATE,
                                if (v.verified) STATE_READY else STATE_UNVERIFIED
                            )
                            .putString(KEY_ROOT, dataParent.absolutePath)
                            .putString(KEY_BUILD, v.build ?: "embedded")
                            .remove(KEY_DETAIL)
                            .apply()
                        Status(
                            if (v.verified) State.READY else State.READY_UNVERIFIED,
                            v.build ?: "embedded"
                        )
                    }
                }

                Verified.NoFiles -> record(app, Status(State.NO_GAME_FILES))
                is Verified.WrongBuild -> record(app, Status(State.WRONG_BUILD, v.build))
            }
        } catch (e: IOException) {
            record(app, Status(State.FAILED, detail = e.message))
        } catch (e: SecurityException) {
            record(app, Status(State.FAILED, detail = e.message))
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
            // One lift per install, whatever the outcome: a zip with no data folder must not be
            // re-extracted on every launch. A crash mid-lift leaves this unset and retries.
            p.edit().putBoolean(KEY_EMBEDDED_DONE, true).apply()
        }
    }

    /** Recursively copies `assets/game/<rel>` into `destRoot/<rel>`; returns bytes written. */
    private fun copyAssets(am: AssetManager, rel: String, destRoot: File): Long {
        val assetPath = if (rel.isEmpty()) EMBEDDED_ASSET_DIR else "$EMBEDDED_ASSET_DIR/$rel"
        val children = am.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            // A file (AssetManager.list returns nothing for one).
            val out = File(destRoot, rel)
            out.parentFile?.mkdirs()
            var total = 0L
            am.open(assetPath).use { ins ->
                out.outputStream().use { outs ->
                    val buf = ByteArray(COPY_BUFFER)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_EXTRACTED_BYTES) {
                            throw IOException("embedded game files expand past 6 GiB")
                        }
                        outs.write(buf, 0, n)
                    }
                }
            }
            return total
        }
        var total = 0L
        for (child in children) {
            total += copyAssets(am, if (rel.isEmpty()) child else "$rel/$child", destRoot)
        }
        return total
    }

    /**
     * Imports [uri] (a zip the player picked). Blocking — call it off the main thread; returns
     * the status it recorded, success or failure.
     */
    @Synchronized
    fun importZip(context: Context, uri: Uri): Status {
        val app = context.applicationContext
        val cache = File(app.cacheDir, "import-${System.nanoTime()}.zip")
        return try {
            val opened = app.contentResolver.openInputStream(uri)
                ?: return record(app, Status(State.FAILED, detail = "cannot open ${uri}"))
            opened.use { ins ->
                cache.outputStream().use { out -> ins.copyTo(out, COPY_BUFFER) }
            }
            val status = try {
                extractAndVerify(app, cache)
            } finally {
                cache.delete()
            }
            record(app, status)
        } catch (e: SecurityException) {
            record(app, Status(State.FAILED, detail = e.message))
        } catch (e: IOException) {
            record(app, Status(State.FAILED, detail = e.message))
        } catch (e: OutOfMemoryError) {
            record(app, Status(State.FAILED, detail = "out of memory"))
        }
    }

    private fun record(app: Context, status: Status): Status {
        val editor = prefs(app).edit()
        when (status.state) {
            State.READY, State.READY_UNVERIFIED -> { /* written by extractAndVerify */ }

            State.NONE -> editor.remove(KEY_STATE).remove(KEY_ROOT)
            State.NO_GAME_FILES -> editor.remove(KEY_ROOT).putString(KEY_STATE, STATE_NO_FILES)
            State.WRONG_BUILD -> editor.remove(KEY_ROOT)
                .putString(KEY_STATE, STATE_WRONG_BUILD)
                .putString(KEY_BUILD, status.build)

            State.FAILED -> editor.remove(KEY_ROOT)
                .putString(KEY_STATE, STATE_FAILED)
                .putString(KEY_DETAIL, status.detail ?: "unknown")
        }
        editor.apply()
        return status
    }

    private sealed class Verified {
        data class Ok(val dataParent: File, val build: String?, val verified: Boolean) : Verified()
        object NoFiles : Verified()
        data class WrongBuild(val build: String?) : Verified()
    }

    private fun extractAndVerify(app: Context, zip: File): Status {
        val tmp = File(app.filesDir, "game.tmp-${System.nanoTime()}")
        if (tmp.exists()) tmp.deleteRecursively()
        if (!tmp.mkdirs()) return Status(State.FAILED, detail = "cannot create ${tmp.name}")
        try {
            extract(zip, tmp)
            return when (val v = verify(tmp)) {
                is Verified.Ok -> {
                    val final = File(app.filesDir, "game")
                    if (final.exists()) final.deleteRecursively()
                    if (!tmp.renameTo(final)) {
                        return Status(State.FAILED, detail = "cannot publish game folder")
                    }
                    val dataParent = File(final, v.dataParent.relativeTo(tmp).path)
                    prefs(app).edit()
                        .putString(
                            KEY_STATE,
                            if (v.verified) STATE_READY else STATE_UNVERIFIED
                        )
                        .putString(KEY_ROOT, dataParent.absolutePath)
                        .putString(KEY_BUILD, v.build ?: "")
                        .remove(KEY_DETAIL)
                        .apply()
                    Status(
                        if (v.verified) State.READY else State.READY_UNVERIFIED,
                        v.build
                    )
                }

                Verified.NoFiles -> Status(State.NO_GAME_FILES)
                is Verified.WrongBuild -> Status(State.WRONG_BUILD, v.build)
            }
        } catch (e: SecurityException) {
            return Status(State.FAILED, detail = e.message)
        } catch (e: IOException) {
            return Status(State.FAILED, detail = e.message)
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
        }
    }

    private fun extract(zip: File, dest: File) {
        val destRoot = dest.canonicalFile
        var written = 0L
        ZipFile(zip).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val out = File(dest, entry.name)
                // Zip-slip: the resolved path must stay inside dest.
                if (!out.canonicalFile.toPath().startsWith(destRoot.toPath())) {
                    throw SecurityException("entry outside the archive root: ${entry.name}")
                }
                if (entry.isDirectory) {
                    out.mkdirs()
                    continue
                }
                out.parentFile?.mkdirs()
                zf.getInputStream(entry).use { ins ->
                    out.outputStream().use { outs ->
                        val buf = ByteArray(COPY_BUFFER)
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            written += n
                            if (written > MAX_EXTRACTED_BYTES) {
                                throw IOException("archive expands past 6 GiB")
                            }
                            outs.write(buf, 0, n)
                        }
                    }
                }
            }
        }
    }

    private fun verify(root: File): Verified {
        val dataDir = root.walkTopDown()
            .maxDepth(MAX_FIND_DEPTH)
            .firstOrNull { it.isDirectory && it.name == GAME_DATA }
            ?: return Verified.NoFiles
        val dataParent = dataDir.parentFile ?: return Verified.NoFiles

        // The identity file is the Windows DLL (known builds) or the Android/Unix .so: both are
        // what the engine dlopens as the game's own code.
        val identity = root.walkTopDown().maxDepth(MAX_FIND_DEPTH)
            .firstOrNull { it.isFile && (it.name == "GameAssembly.dll" || it.name == "GameAssembly.so") }
        val meta = root.walkTopDown().maxDepth(MAX_FIND_DEPTH)
            .firstOrNull { it.isFile && it.name == "global-metadata.dat" }

        if (identity == null) {
            // Data only: usable, but nothing to prove the build with.
            return Verified.Ok(dataParent, build = null, verified = false)
        }
        val identitySha = sha256(identity)
        val metaSha = meta?.let { sha256(it) }
        for ((knownDll, knownMeta, name) in KNOWN_BUILDS) {
            if (identitySha == knownDll && metaSha == knownMeta) {
                return Verified.Ok(dataParent, build = name, verified = true)
            }
        }
        // Unknown identity — an Android GameAssembly.so has its own hash for every build — keep the
        // files, record the hash, and let the engine be the judge at runtime.
        return Verified.Ok(dataParent, build = "unknown (${identitySha.take(12)}…)", verified = false)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(COPY_BUFFER)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
