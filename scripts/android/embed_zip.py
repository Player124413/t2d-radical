"""Embeds the pieces of a game zip into the Android app before a build.

    python -I scripts/android/embed_zip.py <game.zip> [--app android/app] [--data]
                                           [--max-data-mb 768] [--dry-run]

What it does with the archive:

- **Everything next to the Unity `*_Data/` folder** — `GameAssembly.so`, native plugins, the data
  tree itself — is mirrored into `<app>/src/main/assets/game/`, preserving the zip's layout. On
  first run the launcher lifts those files into `filesDir/game/`
  (GameImport.ensureEmbedded), which is exactly where the Radical engine looks for
  `GameAssembly.so`, the `*_Data` folder and the plugin directories. A zip with no `*_Data`
  folder (a libraries-only archive) embeds its `*.so` files flat, at the root of assets/game.
- **Native libraries are validated**: every `*.so` must be an ELF, and a `GameAssembly.so` that is
  not arm64 is refused outright — it could never load on the target device.
- **Size**: the data half is only copied with `--data`, and only up to `--max-data-mb`
  (default 768 MiB): past that the APK would be absurd, and the launcher's own import (SAF zip)
  is the right channel for the full install. Without `--data` the data is reported, never copied.
  The libraries are always copied — they are the point of a dispatch.
- Everything else is listed in the report so a dispatch of the wrong zip says so.

Safety: entries are extracted only under the app folder (zip-slip refused), the data copy is
capped, and a zip with nothing recognizable fails the run instead of producing an empty APK.

This is the CI half of "embed the game"; the player-facing half is the launcher's import of the
game data (docs/android.md, "Importing game files").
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
# ELF e_machine → ABI name (little-endian u16 at offset 18).
ELF_MACHINE_ABI = {183: "arm64-v8a", 40: "armeabi-v7a", 3: "x86", 62: "x86_64"}
AARCH64_MACHINE = 183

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


def elf_machine(header: bytes) -> int | None:
    """ELF e_machine, or None when the header is not a usable ELF."""
    if len(header) < 20 or header[:4] != ELF_MAGIC:
        return None
    return struct.unpack_from("<H", header, 18)[0]


def game_root_of(names: list[str]) -> str | None:
    """Zip-relative folder that holds the `*_Data` directory ('' when it is the zip root)."""
    for name in names:
        segments = Path(name).parts
        for i, segment in enumerate(segments):
            if segment.endswith(GAME_DATA_SEGMENT_SUFFIX):
                return "/".join(segments[:i])
    return None


def embed(zip_path: Path, app: Path, *, with_data: bool = False,
          max_data_bytes: int = DEFAULT_MAX_DATA_MB * 1024 * 1024,
          dry_run: bool = False) -> dict:
    """Inspects the zip and (unless dry_run) writes assets/game under app. Raises Refused."""
    if not app.is_dir():
        raise Refused(f"app folder not found: {app}")
    if not zipfile.is_zipfile(zip_path):
        raise Refused(f"not a zip archive: {zip_path}")

    libs: list[tuple[str, str, str]] = []        # (abi name, zip member, path under assets/game)
    data_members: list[tuple[zipfile.ZipInfo, str]] = []  # (member, rel path under assets/game)
    other: list[str] = []
    data_bytes = 0
    data_skipped_reason = None

    with zipfile.ZipFile(zip_path) as zf:
        names = [i.filename for i in zf.infolist() if not i.is_dir()]
        root = game_root_of(names)
        flat_libs = root is None  # a libraries-only zip: keep the .so flat at the assets root
        seen_flat: dict[str, str] = {}

        for info in zf.infolist():
            if info.is_dir():
                continue
            name = info.filename
            _member_path(app, name)  # containment check for every member we might touch

            if root is not None:
                prefix = root + "/" if root else ""
                if prefix and not name.startswith(prefix):
                    other.append(name)  # a sibling of the game folder: junk, listed only
                    continue
                rel = name[len(prefix):]
            else:
                rel = name

            if name.endswith(".so"):
                header = b""
                with zf.open(info) as fh:
                    header = fh.read(32)
                machine = elf_machine(header)
                if machine is None:
                    raise Refused(f"{name} is not an ELF library")
                abi = ELF_MACHINE_ABI.get(machine, f"e_machine={machine}")
                if Path(rel).name == "GameAssembly.so" and machine != AARCH64_MACHINE:
                    raise Refused(
                        f"GameAssembly.so is {abi}; this port targets arm64-v8a devices only"
                    )
                if flat_libs:
                    base = Path(rel).name
                    if base in seen_flat and seen_flat[base] != name:
                        raise Refused(f"two different libraries are both named {base}")
                    seen_flat[base] = name
                    rel = base
                libs.append((abi, name, rel))
                continue

            if flat_libs:
                other.append(name)  # nothing but libraries is expected without a data folder
                continue
            data_members.append((info, rel))
            data_bytes += info.file_size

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

        game_dir = app / "src" / "main" / "assets" / "game"
        for _abi, name, rel in sorted(libs, key=lambda t: t[2]):
            out = _member_path(game_dir, rel)
            out.parent.mkdir(parents=True, exist_ok=True)
            with zf.open(name) as src, out.open("wb") as dst:
                while True:
                    chunk = src.read(COPY_CHUNK)
                    if not chunk:
                        break
                    dst.write(chunk)

        if data_members and data_skipped_reason is None:
            for info, rel in data_members:
                out = _member_path(game_dir, rel)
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
    for abi, name, rel in report["libs"]:
        print(f"{verb} lib: {name} -> assets/game/{rel} ({abi})")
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
