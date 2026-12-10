"""Stages T2D's texture pack into the Android app's assets, after the pack's own checks.

    python -I scripts/android/stage_data.py [--pack <manifest.bin>] [--out <dir>] [--dry-run] [--force]

The pack is the one tools/atlas-repack/pack.py writes (docs/atlas-repack.md): a manifest.bin plus
the container of pages next to it, with a report.json recording how it was built.

Before anything is copied:
 1. report.json next to the manifest must record manifest_sha256 — the SHA-256 of exactly these
    manifest bytes — and the packer's version among its inputs;
 2. the container (pages.bin, the name format 7/8 packs use) must be a regular file next to the
    manifest;
 3. when Radical is available (scripts/locate.py finds RADICAL_ROOT or a sibling checkout), its
    own manifest checks run first (tools/texture-pack/manifest.py makes every check the engine's
    parser makes). Without Radical the basic checks above run alone and the script says so.

Writes into the out directory (default android/app/src/main/assets/texture-pack/): manifest.bin,
pages.bin and stage.json (sizes, SHA-256s, packer version, UTC timestamp). Nothing else, and
nothing at all when a check fails or with --dry-run (which checks and lists only).

This is the Android counterpart of scripts/vita/stage_data.py: it never reads the game install and
never touches work/ outside its output directory.
"""

import argparse
import hashlib
import json
import shutil
import sys
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.dont_write_bytecode = True

MANIFEST_NAME = "manifest.bin"
CONTAINER_NAME = "pages.bin"
REPORT_NAME = "report.json"
STAGE_NAME = "stage.json"
DEFAULT_OUT = REPO / "android" / "app" / "src" / "main" / "assets" / "texture-pack"


class Refused(Exception):
    """A check failed: nothing is written."""


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _regular_file(path: Path) -> bool:
    return path.is_file() and not path.is_symlink()


def check_pack(pack_dir: Path, manifest_name: str = MANIFEST_NAME) -> dict:
    """Runs every check and returns the info the staging record needs. Raises Refused."""
    pack_dir = pack_dir.resolve()
    if not pack_dir.is_dir():
        raise Refused(f"pack folder not found: {pack_dir}")

    manifest = pack_dir / manifest_name
    if not _regular_file(manifest):
        raise Refused(f"manifest is not a regular file: {manifest}")
    report_path = pack_dir / REPORT_NAME
    if not _regular_file(report_path):
        raise Refused(f"{REPORT_NAME} not found next to the manifest: {report_path}")

    try:
        report = json.loads(report_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as e:
        raise Refused(f"{REPORT_NAME} unreadable: {e}") from e

    recorded = report.get("manifest_sha256")
    if not isinstance(recorded, str) or not recorded:
        raise Refused(f"{REPORT_NAME} records no manifest_sha256")
    actual = sha256_file(manifest)
    if actual != recorded:
        raise Refused(
            f"manifest SHA-256 mismatch: report says {recorded[:16]}…, file is {actual[:16]}…"
        )

    inputs = report.get("inputs") or {}
    packer_version = inputs.get("PACKER_VERSION")
    if packer_version is None:
        raise Refused(f"{REPORT_NAME} records no inputs.PACKER_VERSION")

    container = pack_dir / CONTAINER_NAME
    if not _regular_file(container):
        raise Refused(f"container not found (or not a regular file): {container}")

    radical_note = radical_manifest_check(manifest, pack_dir)
    return {
        "manifest": manifest,
        "container": container,
        "manifest_sha256": actual,
        "packer_version": packer_version,
        "radical_check": radical_note,
    }


def radical_manifest_check(manifest: Path, pack_dir: Path) -> str:
    """Runs Radical's manifest checks when Radical is findable; returns how that went.

    Import is lazy and every failure degrades to a note: the basic checks above must be enough to
    stage a pack on a machine without the engine checkout.
    """
    try:
        sys.path.insert(0, str(REPO / "scripts"))
        import locate  # noqa: F401  (its import itself performs Radical's API checks)
    except SystemExit as e:
        return f"Radical unavailable ({e}); basic checks only"
    except Exception as e:  # pragma: no cover - environment-dependent
        return f"Radical unavailable ({e}); basic checks only"

    try:
        tools = Path(locate.radical_tools)
        checker = tools / "texture-pack" / "manifest.py"
        if not checker.is_file():
            return "Radical has no tools/texture-pack/manifest.py; basic checks only"
        import importlib.util

        spec = importlib.util.spec_from_file_location("radical_manifest", checker)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
    except Exception as e:
        # The module itself failed to load (missing sibling imports, deps): degrade to the
        # basic checks rather than refusing a pack over a tooling hiccup.
        return f"Radical manifest module unavailable ({e}); basic checks only"

    # Radical's checker exposes the engine's own parse+verify entry (docs/texture-pack.md).
    fn = next(
        (getattr(mod, n) for n in ("verify_manifest", "check_manifest", "load_manifest")
         if callable(getattr(mod, n, None))),
        None,
    )
    if fn is None:
        return "Radical manifest module exposes no known entry; basic checks only"
    try:
        fn(str(manifest))
    except SystemExit as e:
        raise Refused(f"Radical refused the manifest: {e}") from e
    except Exception as e:
        raise Refused(f"Radical manifest check failed: {e}") from e
    return "Radical manifest checks passed"


def stage(pack_dir: Path, out_dir: Path, manifest_name: str = MANIFEST_NAME,
          dry_run: bool = False, force: bool = False) -> dict:
    """Checks the pack and (unless dry_run) copies manifest + container + stage.json to out_dir."""
    info = check_pack(pack_dir, manifest_name)
    manifest: Path = info["manifest"]
    container: Path = info["container"]

    manifest_bytes = manifest.read_bytes()
    container_bytes = container.read_bytes()
    record = {
        "format": "t2d-android-stage-v1",
        "manifest_name": manifest.name,
        "container_name": container.name,
        "manifest_sha256": info["manifest_sha256"],
        "manifest_size": len(manifest_bytes),
        "container_size": len(container_bytes),
        "packer_version": info["packer_version"],
        "radical_check": info["radical_check"],
        "staged_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
    }

    if dry_run:
        return {"dry_run": True, "out": str(out_dir), **record}

    out_dir.mkdir(parents=True, exist_ok=True)
    # Skip the copy when the very same pack is already staged (unless --force).
    stage_path = out_dir / STAGE_NAME
    if not force and stage_path.is_file():
        try:
            old = json.loads(stage_path.read_text(encoding="utf-8"))
            if (old.get("manifest_sha256") == record["manifest_sha256"]
                    and (out_dir / manifest.name).is_file()
                    and (out_dir / container.name).is_file()
                    and (out_dir / manifest.name).stat().st_size == record["manifest_size"]
                    and (out_dir / container.name).stat().st_size == record["container_size"]):
                return {"dry_run": False, "out": str(out_dir), "unchanged": True, **record}
        except (OSError, ValueError):
            pass

    tmp = out_dir / ".stage-tmp"
    if tmp.exists():
        shutil.rmtree(tmp)
    tmp.mkdir()
    try:
        (tmp / manifest.name).write_bytes(manifest_bytes)
        (tmp / container.name).write_bytes(container_bytes)
        (tmp / STAGE_NAME).write_text(
            json.dumps(record, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )
        # Publish: replace each file only after the whole set is written.
        for name in (manifest.name, container.name, STAGE_NAME):
            (tmp / name).replace(out_dir / name)
    finally:
        if tmp.exists():
            shutil.rmtree(tmp, ignore_errors=True)

    return {"dry_run": False, "out": str(out_dir), "unchanged": False, **record}


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--pack", type=Path, default=None,
                   help="folder holding manifest.bin (default: work/texture-pack/rgba4444)")
    p.add_argument("--manifest-name", default=MANIFEST_NAME,
                   help=f"manifest file name (default {MANIFEST_NAME})")
    p.add_argument("--out", type=Path, default=DEFAULT_OUT,
                   help="output folder (default android/app/src/main/assets/texture-pack)")
    p.add_argument("--dry-run", action="store_true", help="check and list, write nothing")
    p.add_argument("--force", action="store_true", help="copy even if the same pack is staged")
    args = p.parse_args(argv)

    pack_dir = args.pack or (REPO / "work" / "texture-pack" / "rgba4444")
    try:
        info = stage(pack_dir, args.out, args.manifest_name,
                     dry_run=args.dry_run, force=args.force)
    except Refused as e:
        print(f"refused: {e}", file=sys.stderr)
        return 1

    verb = "would stage" if info["dry_run"] else ("staged (unchanged)" if info.get("unchanged")
                                                  else "staged")
    print(f"{verb}: {info['manifest_name']} ({info['manifest_size']} B, "
          f"sha256 {info['manifest_sha256'][:16]}…) + {info['container_name']} "
          f"({info['container_size']} B) -> {info['out']}")
    print(f"  packer version {info['packer_version']}; {info['radical_check']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
