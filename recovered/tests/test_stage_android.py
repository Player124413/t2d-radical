"""Tests for scripts/android/stage_data.py on synthetic packs only — no Radical, no game, no network.

    python -I -B -m unittest discover -s recovered/tests -p "test_stage_android.py" -v

- A pack whose report.json records the manifest's SHA-256 and holds a packer version stages
  manifest.bin + pages.bin + stage.json into the assets folder, and stage.json records the sizes
  and SHA-256s of exactly the bytes copied.
- A manifest that changed after the report was written (SHA mismatch) is refused and nothing is
  written; a missing or non-regular container is refused the same way; a report with no
  manifest_sha256 or no PACKER_VERSION is refused.
- A second run over the same pack reports unchanged and does not rewrite the files; --force
  rewrites them.
- --dry-run checks and lists but writes nothing.
"""

import hashlib
import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
MODULE_PATH = REPO / "scripts" / "android" / "stage_data.py"


def load_module():
    spec = importlib.util.spec_from_file_location("stage_android", MODULE_PATH)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def write_pack(root: Path, *, manifest=b"fake manifest bytes", container=b"fake pages",
               sha=None, packer_version=8, report_extra=None) -> Path:
    pack = root / "pack"
    pack.mkdir(parents=True, exist_ok=True)
    (pack / "manifest.bin").write_bytes(manifest)
    (pack / "pages.bin").write_bytes(container)
    report = {}
    if sha is not False:
        report["manifest_sha256"] = sha or hashlib.sha256(manifest).hexdigest()
    if packer_version is not None:
        report["inputs"] = {"PACKER_VERSION": packer_version}
    if report_extra:
        report.update(report_extra)
    (pack / "report.json").write_bytes(json.dumps(report).encode())
    return pack


class StageAndroidTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.m = load_module()

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="t2d-stage-android-")
        self.root = Path(self._tmp.name)
        self.out = self.root / "assets"

    def tearDown(self):
        self._tmp.cleanup()

    def test_stages_a_good_pack(self):
        pack = write_pack(self.root)
        info = self.m.stage(pack, self.out)
        self.assertFalse(info["dry_run"])
        self.assertFalse(info["unchanged"])
        staged_manifest = self.out / "manifest.bin"
        staged_container = self.out / "pages.bin"
        self.assertEqual(staged_manifest.read_bytes(), b"fake manifest bytes")
        self.assertEqual(staged_container.read_bytes(), b"fake pages")
        record = json.loads((self.out / "stage.json").read_text())
        self.assertEqual(record["manifest_sha256"], hashlib.sha256(b"fake manifest bytes").hexdigest())
        self.assertEqual(record["manifest_size"], len(b"fake manifest bytes"))
        self.assertEqual(record["container_size"], len(b"fake pages"))
        self.assertEqual(record["packer_version"], 8)
        self.assertEqual(record["container_name"], "pages.bin")

    def test_sha_mismatch_refused_and_nothing_written(self):
        pack = write_pack(self.root, sha="0" * 64)
        with self.assertRaises(self.m.Refused):
            self.m.stage(pack, self.out)
        self.assertFalse(self.out.exists())

    def test_missing_container_refused(self):
        pack = write_pack(self.root)
        (pack / "pages.bin").unlink()
        with self.assertRaises(self.m.Refused):
            self.m.stage(pack, self.out)
        self.assertFalse(self.out.exists())

    def test_report_without_sha_refused(self):
        pack = write_pack(self.root, sha=False)
        with self.assertRaises(self.m.Refused):
            self.m.stage(pack, self.out)

    def test_report_without_packer_version_refused(self):
        pack = write_pack(self.root, packer_version=None)
        with self.assertRaises(self.m.Refused):
            self.m.stage(pack, self.out)

    def test_rerun_is_unchanged(self):
        pack = write_pack(self.root)
        self.m.stage(pack, self.out)
        stamp = (self.out / "stage.json").stat().st_mtime_ns
        info = self.m.stage(pack, self.out)
        self.assertTrue(info["unchanged"])
        self.assertEqual((self.out / "stage.json").stat().st_mtime_ns, stamp)
        forced = self.m.stage(pack, self.out, force=True)
        self.assertFalse(forced["unchanged"])

    def test_dry_run_writes_nothing(self):
        pack = write_pack(self.root)
        info = self.m.stage(pack, self.out, dry_run=True)
        self.assertTrue(info["dry_run"])
        self.assertEqual(info["manifest_size"], len(b"fake manifest bytes"))
        self.assertFalse(self.out.exists())

    def test_manifest_name_option(self):
        pack = write_pack(self.root)
        (pack / "manifest.bin").rename(pack / "my-manifest.bin")
        info = self.m.stage(pack, self.out, manifest_name="my-manifest.bin")
        self.assertEqual(info["manifest_name"], "my-manifest.bin")
        self.assertTrue((self.out / "my-manifest.bin").is_file())

    def test_symlink_container_refused(self):
        if not hasattr(Path, "symlink_to"):
            self.skipTest("no symlinks")
        pack = write_pack(self.root)
        real = self.root / "outside.bin"
        real.write_bytes(b"fake pages")
        (pack / "pages.bin").unlink()
        try:
            (pack / "pages.bin").symlink_to(real)
        except (OSError, NotImplementedError):
            self.skipTest("symlinks not permitted")
        with self.assertRaises(self.m.Refused):
            self.m.stage(pack, self.out)


if __name__ == "__main__":
    unittest.main()
