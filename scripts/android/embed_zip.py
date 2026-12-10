"""Embeds the pieces of a game zip into the Android app before a build.

    python -I scripts/android/embed_zip.py <game.zip> [--app android/app] [--data]
                                           [--max-data-mb 768] [--dry-run]

What it does with the archive:

- **Native libraries** (`*.so`) go to `<app>/src/main/jniLibs/<abi>/`, where the Android Gradle
  plugin packages them into the APK. The ABI comes from the ELF header of the library itself
  (e_machine: aarch64/arm/x86/x86_64), falling back to a known ABI directory in the zip's path.
  A library not named `lib*.so` is renamed to one (System.loadLibrary needs the prefix), and the
  loadable base names are written to `<app>/src/main/assets/embedded/libs.txt` for the app to
  load at startup.
- **Game data** — any path with a Unity `*_Data/` folder — is only copied with `--data`, into
  `<app>/src/main/assets/game/`, and only up to `--max-data-mb` (default 768 MiB): past that the
  APK would be absurd, and the launcher's own import (SAF zip) is the right channel for the full
  install. Without `--data` the data is reported, never copied.
- Everything else is listed in the report so a dispatch of the wrong zip says so.

Safety: entries are extracted only under the app folder (zip-slip refused), the total copied is
capped, and a zip with nothing recognizable fails the run instead of producing an empty APK.

This is the CI half of "embed the library"; the player-facing half is the launcher's import of
the game data (docs/android.md, "Importing game files").
"""

import argparse
import posixpath
import struct
import sys
import zipfile
from pathlib import Path

sys.dont_write_bytecode = True

REPO = Path(__file__).resolve().parents[2]
DEFAULT_APP = REPO / "android" / "app"

GAME_DATA_SEGMENT_SUFFIX = "_Data"          # Unity data folder marker
ELF_MAGIC = b"\x7fELF"
KNOWN_ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
# ELF e_machine → ABI (little-endian u16 at offset 18).
ELF_MACHINE_ABI = {183: "arm64-v8a", 40: "armeabi-v7a", 3: "x86", 62: "x86_64"}

DEFAULT_MAX_DATA_MB = 768
COPY_CHUNK = 1 << 16


class Refused(Exception):
    """The archive is unusable for embedding: nothing is written."""


def _member_path(root: Path, rel: str) -> Path:
    """Resolves a zip member under root, refusing anything that escapes it (zip-slip).

    Zip entries always use '/', so posixpath.normpath collapses the inner '..' segments and a
    result that still starts with '..' or '/' is an escape.
    """
    norm = posixpath.normpath(rel.replace("\\", "/"))
    if norm.startswith("/") or norm == ".." or norm.startswith("../"):
        raise Refused(f"entry escapes the app folder: {rel}")
    if norm in (".", ""):
        raise Refused(f"empty entry path: {rel!r}")
    return root / norm


def elf_abi(header: bytes) -> str | None:
    """ABI from an ELF header's e_machine, or None when it is not a usable ELF."""
    if len(header) < 20 or header[:4] != ELF_MAGIC:
        return None
    machine = struct.unpack_from("<H", header, 18)[0]
    return ELF_MACHINE_ABI.get(machine)


def parent_abi(rel: str) -> str | None:
    for part in Path(rel).parts:
        if part in KNOWN_ABIS:
            return part
    return None


def base_name(file_name: str) -> str:
    """Loadable name for System.loadLibrary: 'libgame.so' → 'game', 'engine.so' → 'engine'."""
    stem = Path(file_name).name
    if stem.endswith(".so"):
        stem = stem[:-3]
    if stem.startswith("lib"):
        stem = stem[3:]
    return stem


def embed(zip_path: Path, app: Path, *, with_data: bool = False,
          max_data_bytes: int = DEFAULT_MAX_DATA_MB * 1024 * 1024,
          dry_run: bool = False) -> dict:
    """Inspects the zip and (unless dry_run) writes jniLibs/assets under app. Raises Refused."""
    if not app.is_dir():
        raise Refused(f"app folder not found: {app}")
    if not zipfile.is_zipfile(zip_path):
        raise Refused(f"not a zip archive: {zip_path}")

    libs: list[tuple[str, str]] = []        # (abi, member name)
    data_members: list[zipfile.ZipInfo] = []
    other: list[str] = []
    data_bytes = 0
    data_skipped_reason = None

    with zipfile.ZipFile(zip_path) as zf:
        for info in zf.infolist():
            if info.is_dir():
                continue
            name = info.filename
            # Containment check for every member we might touch.
            _member_path(app, name)

            if name.endswith(".so"):
                header = b""
                with zf.open(info) as fh:
                    header = fh.read(32)
                abi = elf_abi(header) or parent_abi(name)
                if abi is None:
                    raise Refused(f"cannot tell the ABI of {name} (not ELF, no ABI folder)")
                libs.append((abi, name))
                continue

            segments = Path(name).parts
            if any(s.endswith(GAME_DATA_SEGMENT_SUFFIX) for s in segments):
                data_members.append(info)
                data_bytes += info.file_size
                continue

            other.append(name)

        # --- size gate for data, before writing anything ---
        if data_members and not with_data:
            data_skipped_reason = "pass --data to embed it"
        elif data_members and data_bytes > max_data_bytes:
            data_skipped_reason = (
                f"{data_bytes // (1024 * 1024)} MiB exceeds --max-data "
                f"({max_data_bytes // (1024 * 1024)} MiB); import it from the launcher instead"
            )

        if dry_run:
            return {
                "libs": libs, "data_members": len(data_members), "data_bytes": data_bytes,
                "data_skipped": data_skipped_reason, "other": len(other), "written": False,
            }

        jni = app / "src" / "main" / "jniLibs"
        for abi, name in sorted(set(libs)):
            target_name = Path(name).name
            if not target_name.startswith("lib"):
                target_name = "lib" + target_name
            out = _member_path(jni, f"{abi}/{target_name}")
            out.parent.mkdir(parents=True, exist_ok=True)
            with zf.open(name) as src, out.open("wb") as dst:
                while True:
                    chunk = src.read(COPY_CHUNK)
                    if not chunk:
                        break
                    dst.write(chunk)

        # Loadable names for the app (assets/embedded/libs.txt).
        names = sorted({base_name(n) for _, n in libs})
        libs_txt = app / "src" / "main" / "assets" / "embedded" / "libs.txt"
        libs_txt.parent.mkdir(parents=True, exist_ok=True)
        libs_txt.write_text("\n".join(names) + ("\n" if names else ""), encoding="utf-8")

        if data_members and data_skipped_reason is None:
            game_dir = app / "src" / "main" / "assets" / "game"
            for info in data_members:
                segments = Path(info.filename).parts
                # Keep everything from the *_Data folder down, dropping junk above it.
                idx = next(
                    i for i, s in enumerate(segments) if s.endswith(GAME_DATA_SEGMENT_SUFFIX)
                )
                rel = Path(*segments[idx:])
                out = _member_path(game_dir, str(rel))
                out.parent.mkdir(parents=True, exist_ok=True)
                with zf.open(info) as src, out.open("wb") as dst:
                    while True:
                        chunk = src.read(COPY_CHUNK)
                        if not chunk:
                            break
                        dst.write(chunk)

    return {
        "libs": libs, "data_members": len(data_members), "data_bytes": data_bytes,
        "data_skipped": data_skipped_reason, "other": len(other), "written": True,
    }


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("zip", type=Path, help="the game zip to embed from")
    p.add_argument("--app", type=Path, default=DEFAULT_APP,
                   help="the Android app module (default android/app)")
    p.add_argument("--data", action="store_true",
                   help="also copy the game data into assets/game (size-capped)")
    p.add_argument("--max-data-mb", type=int, default=DEFAULT_MAX_DATA_MB,
                   help=f"cap for --data in MiB (default {DEFAULT_MAX_DATA_MB})")
    p.add_argument("--dry-run", action="store_true", help="report only, write nothing")
    args = p.parse_args(argv)

    try:
        report = embed(
            args.zip, args.app, with_data=args.data,
            max_data_bytes=args.max_data_mb * 1024 * 1024, dry_run=args.dry_run,
        )
    except Refused as e:
        print(f"refused: {e}", file=sys.stderr)
        return 1

    verb = "would embed" if report["written"] is False else "embedded"
    if report["libs"]:
        for abi, name in report["libs"]:
            print(f"{verb} lib: {name} -> jniLibs/{abi}/")
        print(f"  loadable names: "
              f"{', '.join(sorted({base_name(n) for _, n in report['libs']}))}")
    if report["data_members"]:
        print(f"game data: {report['data_members']} files, "
              f"{report['data_bytes'] // (1024 * 1024)} MiB — "
              + (f"NOT copied: {report['data_skipped']}"
                 if report["data_skipped"] else "copied into assets/game"))
    if report["other"]:
        print(f"other files in the zip (not embedded): {report['other']}")

    # Fail unless the archive actually contributed something (or would, when dry-running):
    # an empty embed must not produce a silently unchanged APK.
    if report["written"]:
        data_copied = report["data_members"] > 0 and not report["data_skipped"]
        contributed = bool(report["libs"]) or data_copied
    else:
        contributed = bool(report["libs"]) or report["data_members"] > 0
    if not contributed:
        print("refused: nothing was embedded (no native libraries, and the game data was "
              "skipped — see above)", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
