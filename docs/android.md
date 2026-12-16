# T2D on Android (the port shell)

The Android port of Terminator 2D: NO FATE on Radical: a launcher, a fully editable touch layout,
an OpenGL ES 2.0/3.0 render host with a locked frame rate, and the staging step that puts the
game's texture pack into the APK. The engine itself still runs through Radical; this repository
holds everything Android-specific, the same way `scripts/vita/` holds everything Vita-specific.

```
python -I scripts/android/stage_data.py --dry-run    # check a pack without writing
python -I scripts/android/stage_data.py              # stage work/texture-pack/rgba4444 into assets/
python -I -B -m unittest discover -s recovered/tests -p "test_stage_android.py" -v
cd android && gradle assembleDebug                  # JDK 17, Gradle 8.7 (CI pins the pair)
```

CI (`.github/workflows/android.yml`) runs the staging tests and builds the debug APK on every
change under `android/`, `scripts/android/` or the workflow itself.

## What is where

| Path | What |
|---|---|
| `android/` | The Gradle project (AGP 8.5.2, Kotlin 1.9.24, minSdk 24, compileSdk 34). |
| `android/app/src/main/java/io/xob0t/t2d/…` | All app code (below). |
| `scripts/android/stage_data.py` | The pack → assets staging, with the pack's own checks. |
| `recovered/tests/test_stage_android.py` | Its tests on synthetic packs (no Radical needed). |

### The app

| Package | What |
|---|---|
| `ui.LauncherActivity` | The launcher: play, touch editor, settings, about; immersive, landscape. |
| `ui.GameActivity` | The game screen: `GameView` + `TouchControlsView` + stats + pause menu. Reading settings and the touch layout happens in `onResume`, so edits from the editor or the settings apply on return — no restart. |
| `ui.TouchEditorActivity` | The layout editor (below). |
| `ui.SettingsActivity` | Preference screen writing `t2d_settings` — the file `RenderConfig` snapshots from. |
| `render.GameView` | `SurfaceView` that tracks the surface lifecycle and owns the render thread's handle. |
| `render.RenderThread` | The render thread: EGL, context, frame loop, stats, commands. |
| `render.EglCore` | EGL display/config/context/window surfaces; ES 3.0 context with ES 2.0 fallback. |
| `render.DemoGameRenderer` | `GameRenderer` implementation: the built-in test scene (the Radical target swaps in behind the same interface). |
| `render.FramePacer` / `FrameStats` / `DynamicScaler` | The 60 FPS machinery (below). |
| `gl.GlCaps` / `gl.ShaderProgram` | Context capability query, shader compile/link with full logs, precision headers. |
| `input.*` | Touch model, codec, store, live overlay and the editor view. |
| `game.GameImport` | Zip import (`.dll`/`.so` identity, unverified-with-hash for unknown builds), atomic swap, status; `ensureEmbedded` lifts CI-embedded files from `assets/game/`. |
| `settings.GameSettings` | `RenderConfig` snapshotting from preferences. |

## Touch controls (editable)

- **Model** — every control is a `TouchControl`: type (`STICK`/`BUTTON`), bound `Action`
  (`MOVE`, `JUMP`, `FIRE`, `INTERACT`, `PAUSE`), normalized position (fractions of the screen),
  size as a fraction of the shorter side, opacity, sensitivity, dead zone and a short label. A
  whole layout is a `TouchLayout`, serialised to JSON by `TouchLayoutCodec` into its own
  preferences file (`t2d_touch`), separate from settings so the two can never clobber each other.
  Decoding is defensive: a bad field falls back, a bad file falls back to the default layout.
- **Live overlay** (`TouchControlsView`) — multi-touch with one finger per control: the stick's
  knob follows the finger (clamped), the dead zone rescales the output past its threshold, and
  sensitivity scales the axes; buttons press on touch, release when the finger slides out and
  re-press when it returns. The pause control fires the pause menu on touch-down. The overlay
  redraws only when something changed (`postInvalidateOnAnimation`), never per frame, and the
  whole touch path is allocation-free.
- **Editor** (`TouchEditorActivity` + `TouchEditorView`) — tap to select, drag to move (grid
  snapping, 24 dp), drag the cyan corner handle or pinch with two fingers to resize; the panel
  edits action, label, size, opacity, sensitivity and dead zone with live values; presets
  (default / left-hand mirror / minimal), add stick, add button, duplicate, delete, reset.
  Edits happen on a deep copy — **Save** persists, **Cancel** discards — so the running game
  never sees a half-edited layout. From the game, the pause menu opens the editor directly.

## Frame rate: how 60 is held

1. **Vsync-aligned pacing when it is free.** If the panel already runs at the target (60 Hz panel,
   60 FPS target), `eglSwapInterval(1)` paces the loop — the cheapest, lowest-jitter path.
2. **A nanosecond grid otherwise.** A 90/120 Hz panel (or a 30 FPS target) switches to interval 0
   and `FramePacer` parks until the last ~0.6 ms of each slot, then spins to land the swap on the
   grid. Overruns re-sync instead of spiralling. On API 30+ the view also votes the display's
   refresh rate with `Surface.setFrameRate(target)` so the panel can drop to the game's rate.
3. **Dynamic resolution (AUTO quality).** `DynamicScaler` watches the rolling p95 frame time: over
   budget +12 % → render scale −10 % (floor 0.55×, ceiling of the preset), with headroom → scale
   creeps back up, with cooldowns so it never oscillates. The scene renders into a
   linearly-filtered FBO at `scale × native` and blits up; at 1.0× the FBO is skipped entirely.
4. **Quality presets** cap the scale (LOW 0.70–0.75, MEDIUM 0.85–0.90, HIGH/ULTRA 1.0); AUTO starts
   at native and adapts. A 30 FPS target halves the pacing grid for battery.
5. **One render thread, no work on the UI thread.** The UI thread posts commands; the loop reads a
   volatile `RenderConfig` snapshot — no SharedPreferences, no locks in the frame path, no
   per-frame allocation (fixed geometry buffer, fixed projectile/star tables, cached uniform
   locations). The stats overlay publishes once a second, not per frame.
6. **Pause releases everything.** `onPause` waits (bounded, 2 s) until the loop is idle and the
   context is destroyed — no GPU memory held in the background, and a driver that killed the
   context anyway costs nothing.

## OpenGL ES support

- **Floor ES 2.0, dialect up to ES 3.0.** `EglCore` negotiates: config with the ES3 renderable
   bit, context version 3, falling back to config-then-context version 2 on any failure. Every
   phone since 2011 runs the same APK.
- **Both shader dialects from one source.** `DemoGameRenderer` emits `#version 300 es`
   (`in`/`out`/`texture`) on ES 3 contexts and classic `attribute`/`varying`/`texture2D` on ES 2 —
   never a dialect the driver silently miscompiles.
- **Precision that degrades correctly.** ES 3 declares highp (mandated); ES 2 wraps the fragment
   prologue in `#ifdef GL_FRAGMENT_PRECISION_HIGH` and falls back to mediump only where highp is
   missing — the classic source of "graphical bugs on old phones".
- **Capabilities, not guesses.** `GlCaps.query()` records version/renderer/vendor, max texture
   size, attribs, the full extension set and max anisotropy (for texture work later).
- **Checked, loudly, in debug.** `GlLog.check()` after every pass (glGetError) is enabled only in
   debug builds — zero cost in release, full error trails in development. Shader compile/link
   failures log the info log *and* the numbered source.
- **Context loss is a normal path.** EGL_CONTEXT_LOST (or any swap failure) ends the session with
   `GlException`; the loop tears EGL down, re-inits, and the renderer rebuilds from `init()` —
  no ANR, no black screen. Surface replacement (rotation, app switch) rebuilds the window surface.
- **FBO fallback.** If an old ES2 driver refuses an NPOT framebuffer, the renderer logs it and
  keeps rendering at native resolution instead of showing a black screen.

## Staging game data

`scripts/android/stage_data.py` copies `manifest.bin` + `pages.bin` from the pack
`tools/atlas-repack/pack.py` writes into `android/app/src/main/assets/texture-pack/`, but only
after the pack's own checks: `report.json` must record the SHA-256 of exactly these manifest
bytes and the packer version; the container must be a regular file; when Radical is findable
(`scripts/locate.py`) its `tools/texture-pack/manifest.py` checks run first, and a manifest the
engine refuses stops the staging. The output carries `stage.json` (sizes, SHA-256s, provenance).
Re-running the same pack reports `unchanged` and rewrites nothing (`--force` overrides),
`--dry-run` checks and lists only.

## Importing game files (the launcher)

The launcher's **Import game files** button opens the system file picker (`ACTION_OPEN_DOCUMENT`,
any file — you point it at the game zip) and runs `game.GameImport`:

1. the archive is copied to cache, then extracted to `filesDir/game.tmp-<n>` — every entry's
   canonical path must stay inside the temp folder (zip-slip refused), total expansion capped at
   6 GiB;
2. the extract is verified the way every tool in this repo verifies a game before reading it
   (`tools/port.py`): `GameAssembly.dll` + `global-metadata.dat` must both hash to a known build
   (Steam `24040403` today). An archive with only the Unity `*_Data` folder imports as
   "unverified" — kept, usable, just unproven; identity files that don't match are refused;
3. only after verification is the temp folder swapped into `filesDir/game` — a failed or
   interrupted import never leaves a half-written game behind;
4. the status line under the launcher buttons re-reads the stored state on every resume
   (`GameImport.status`), so deleting files behind the app's back shows "not imported".

`GameImport.dataDir(context)` is the path the engine target will read (`…/Terminator 2D NO FATE_Data`).

## Embedding a zip in CI (the workflow half)

A manual run of the **Android** workflow with the `game_zip_url` input builds an APK with the
zip's contents inside:

1. the runner downloads the URL (curl, retries, 30 min cap);
2. `scripts/android/embed_zip.py` mirrors **everything next to the Unity `*_Data/` folder** —
   `GameAssembly.so`, native plugins, the data tree — into `src/main/assets/game/`, keeping the
   zip's layout (only a wrapper folder above the game root is dropped; a libraries-only zip
   embeds its `*.so` flat at the assets root):
   - every `*.so` must be ELF, and a `GameAssembly.so` that is not arm64 is refused — it could
     never load on the target device;
   - the data half is only copied with `--data` (the workflow passes it) and only up to
     `--max-data-mb` (768 MiB by default): past that the launcher's own import is the right
     channel. The libraries are always copied — they are the point of a dispatch;
   - zip-slip refused, nothing recognizable → the run fails instead of shipping an unchanged APK;
3. on first launch `GameImport.ensureEmbedded` lifts `assets/game/` into `filesDir/game/` — the
   same folder the manual import produces, and the one the Radical engine reads (`GameAssembly.so`
   next to `*_Data/`, plugins under their own folders) — then records the status the launcher
   shows; a no-op when the APK carries nothing or the player already imported;
4. Gradle builds, the artifact `t2d-radical-embedded-apk` comes out of the run.

So: **files in the APK** = workflow dispatch with the link; **game files on the device** = the
launcher's import (or the automatic lift of an embedded zip). Both channels publish the same
`filesDir/game/` folder and the same status line.

## The engine (`libradical.so`)

The Radical engine itself builds for Android in CI (workflow job **`radical`**):

1. checkout of `Player124413/radical` at the pinned revision in `.github/workflows/android.yml`;
2. `git am android/radical-android.patch` — the engine-side Android work: the `RADICAL_ANDROID`
   CMake platform (NDK, arm64-v8a only, PIC), `hosts/android/` (JNI over the shared host flow),
   AArch64 icall thunks (`stubs_arm64.cpp`) with the AAPCS64 struct-return rules,
   `Platform::allow_return` so the in-process host returns instead of `_exit`ing the app, and the
   **GPU device**: with `-DRADICAL_DXVK_NATIVE_DIR` the runtime builds `device_d3d11` against
   DXVK-native (D3D11 → Vulkan), makes the tiny frame-boundary swap chain on the app's hidden
   SurfaceView window (`vkCreateAndroidSurfaceKHR`, no SDL2 on Android), and after every present
   reads the back buffer and upcalls `onEngineFrame([BII)V` on the engine thread. The patch is
   generated with `git format-patch` from that work and applies with `git am --3way`;
3. the **`dxvk` job** cross-compiles DXVK v2.6.1 for android-arm64 with the NDK (meson +
   `scripts/android/dxvk-android.patch`, an Android WSI driver that advertises
   `VK_KHR_surface`/`VK_KHR_android_surface`) and uploads the prefix as `dxvk-android-arm64`;
   the `radical` job needs it and configures with `-DRADICAL_DXVK_NATIVE_DIR` (NDK r26b,
   `android.toolchain.cmake`, `arm64-v8a`, `android-24`) → artifact `libradical-arm64`;
4. both APK jobs (`build`, `embed`) download the engine **and the DXVK libs** into
   `src/main/jniLibs/arm64-v8a/` before Gradle (SONAME links recreated — artifacts flatten
   symlinks), so every debug APK ships the engine and its D3D11-over-Vulkan runtime.

On the Kotlin side, `io.xob0t.t2d.game.NativeEngine` loads the library (optional — an APK without
it still works), exposes `version`/`setup`/`run`/`setSurface`/`setFrameListener`, and the launcher
shows `· движок radical-android <digest>` on the status line (logcat: `T2D-Launcher`,
`T2D-Native`, `T2D-Render`, `T2D-Engine`). `run(gameDir, frames)` is the desktop host flow on the
calling thread (background only); work output lands in `<filesDir>/radical-work/`.

**The present pipeline** (`GameActivity`): a hidden 16×16 SurfaceView supplies the window for the
engine's frame-boundary swap chain (`nativeSetSurface` → `radical_android_window`), the engine
runs on a daemon thread when `GameImport.gameRoot` has files, and each present arrives as
`onEngineFrame(bytes, w, h)` → `EngineFrameRenderer` (a `GameRenderer`) uploads the newest frame
and blits it fullscreen through the existing EGL/GLES `GameView` stack. There is no demo scene:
without the engine the screen is `BlackRenderer` (clear only) under one message naming what is
missing (engine libs / Vulkan driver / `GameAssembly.so` for ARM), and the controls are hidden.
The engine-side notes (`docs/android-engine.md`) travel inside `android/radical-android.patch`.

**Updating the pin:** rebase the engine work in a Radical checkout, regenerate
`android/radical-android.patch` (`git format-patch <base>..android/ndk-host --stdout`), and bump
`ref:` in the workflow to the new base revision.

## What's left

1. **AArch64 game code — pipeline in place, first real run pending.** `dn2cpp` (Radical's
   clean-room AOT, `docs/aot-runtime.md`) compiles the game's recovered IL for Windows x64,
   Linux x64 and Vita armv7; **`--arch android-arm64` now exists** (separate patch
   `android/recovered-android-arch.patch` on Radical's main: NDK aarch64 clang, bionic CMake
   cross flags for the dn2cpp runtime + bdwgc, PIC) and the **`gamecode` CI job** runs the
   whole chain on a dispatch with `game_zip_url`: pinned Rewind fork + Mono.Cecil + pinned
   dn2cpp + Unity 6000.0.60f1's bcl/engine files + NDK, then `recovered/build.py --arch
   android-arm64` (recover → repair → link → dn2cpp → package); `embed` ships the resulting
   `GameAssembly.so` beside the game's files. The pack's downgrade rules and the Rewind
   signature library are vendored here (`recovered/downgrade-rules/`,
   `recovered/rewind-signatures/`) so CI needs no private checkout; toolchain paths stay on
   the CLI (`--rewind/--cecil/--unity`). Build identity: the pack knows Steam build 24040403.
   The run loop also has no stop hook yet (`ENGINE_FRAMES` is a ~36 h budget instead).
   *Touch input is in*: `EngineInput` diffs the overlay's `InputState` into Unity KeyCode edges
   (`LeftArrow`/`RightArrow`/`UpArrow`/`DownArrow`, X, Z, Return, P — T2D's bindings from
   `scripts/input/*.txt`) → `injectKey` → the engine's cross-thread queue → `begin_frame` latches
   them like any device, so `GetKeyDown` reads each press for exactly one frame.
2. **Texture-pack rendering.** `stage_data.py` puts the pack in assets; the renderer that decodes
   Radical's format-8 pages and draws them belongs with the engine target.
3. **Audio.** Not in the shell yet; the engine's audio brings it.
4. **On-device numbers.** `docs/performance.md` style measurements for Android phones — the shell
   publishes p95/fps/scale through the overlay for exactly this.
