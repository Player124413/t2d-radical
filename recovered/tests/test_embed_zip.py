"""Tests for scripts/android/embed_zip.py on synthetic zips only — no network, no game.

    python -I -B -m unittest discover -s recovered/tests -p "test_embed_zip.py" -v

- A `lib/<abi>/libgame.so` member lands in `jniLibs/<abi>/libgame.so` and its loadable base name
  goes to `assets/embedded/libs.txt`.
- A bare `engine.so` whose ELF header says aarch64 is placed by its e_machine, not by folder
  guesses; a library without the `lib` prefix is renamed to one.
- A zip-slip member (`../evil.so`) is refused before anything is written.
- Unity `*_Data/` content is reported always, copied only with `--data`, and only under the size
  cap; past the cap it is skipped with the reason kept in the report.
- A zip with neither libraries nor data is refused.
"""

import importlib.util
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
MODULE_PATH = REPO / "scripts" / "android" / "embed_zip.py"


def load_module():
    spec = importlib.util.spec_from_file_location("embed_zip", MODULE_PATH)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def elf_header(machine: int) -> bytes:
    """A minimal ELF header: magic, padding, e_machine at offset 18 (little-endian)."""
    header = bytearray(64)
    header[0:4] = b"\x7fELF"
    struct.pack_into("<H", header, 18, machine)
    return bytes(header)


def make_zip(path: Path, members: dict[str, bytes]) -> Path:
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as zf:
        for name, data in members.items():
            zf.writestr(name, data)
    return path


class EmbedZipTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.m = load_module()

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="t2d-embed-")
        self.root = Path(self._tmp.name)
        self.app = self.root / "app"
        (self.app / "src" / "main").mkdir(parents=True)

    def tearDown(self):
        self._tmp.cleanup()

    def test_lib_by_folder_and_elf(self):
        zip_path = make_zip(self.root / "g.zip", {
            "lib/arm64-v8a/libgame.so": elf_header(183) + b"\0" * 64,
            "lib/armeabi-v7a/libgame.so": elf_header(40) + b"\0" * 64,
        })
        report = self.m.embed(zip_path, self.app)
        self.assertTrue(report["written"])
        self.assertTrue((self.app / "src/main/jniLibs/arm64-v8a/libgame.so").is_file())
        self.assertTrue((self.app / "src/main/jniLibs/armeabi-v7a/libgame.so").is_file())
        libs_txt = (self.app / "src/main/assets/embedded/libs.txt").read_text()
        self.assertEqual(libs_txt.strip().splitlines(), ["game"])

    def test_bare_so_placed_by_elf_machine(self):
        zip_path = make_zip(self.root / "g.zip", {
            "engine.so": elf_header(183) + b"\0" * 8,
        })
        self.m.embed(zip_path, self.app)
        self.assertTrue((self.app / "src/main/jniLibs/arm64-v8a/libengine.so").is_file())
        libs_txt = (self.app / "src/main/assets/embedded/libs.txt").read_text()
        self.assertIn("engine", libs_txt)

    def test_unknown_abi_refused(self):
        zip_path = make_zip(self.root / "g.zip", {
            "weird/engine.so": b"not an elf at all",
        })
        with self.assertRaises(self.m.Refused):
            self.m.embed(zip_path, self.app)

    def test_zip_slip_refused(self):
        zip_path = make_zip(self.root / "g.zip", {
            "../evil.so": elf_header(183),
        })
        with self.assertRaises(self.m.Refused):
            self.m.embed(zip_path, self.app)
        self.assertFalse((self.root / "evil.so").exists())
        self.assertFalse((self.app / "src/main/jniLibs").exists())

    def test_data_copied_only_with_flag_and_under_cap(self):
        members = {
            "Terminator 2D NO FATE_Data/level0": b"x" * 100,
            "readme.txt": b"hi",
        }
        zip_path = make_zip(self.root / "g.zip", members)

        # Without --data: reported, never copied.
        report = self.m.embed(zip_path, self.app, with_data=False)
        self.assertEqual(report["data_members"], 1)
        self.assertIsNotNone(report["data_skipped"])
        self.assertFalse((self.app / "src/main/assets/game").exists())

        # With --data under the cap: copied, keeping the *_Data folder at the root of assets.
        report = self.m.embed(zip_path, self.app, with_data=True,
                              max_data_bytes=1024 * 1024)
        self.assertIsNone(report["data_skipped"])
        copied = self.app / "src/main/assets/game/Terminator 2D NO FATE_Data/level0"
        self.assertEqual(copied.read_bytes(), b"x" * 100)

        # Past the cap: skipped with the reason in the report.
        report = self.m.embed(zip_path, self.app, with_data=True, max_data_bytes=10)
        self.assertIsNotNone(report["data_skipped"])
        self.assertIn("exceeds", report["data_skipped"])

    def test_data_path_kept_from_data_folder_down(self):
        # Junk above the data folder (a wrapper directory) is dropped.
        zip_path = make_zip(self.root / "g.zip", {
            "game/Terminator 2D NO FATE_Data/sub/a": b"a",
        })
        self.m.embed(zip_path, self.app, with_data=True, max_data_bytes=1024)
        copied = self.app / "src/main/assets/game/Terminator 2D NO FATE_Data/sub/a"
        self.assertTrue(copied.is_file())

    def test_nothing_to_embed_refused_main(self):
        zip_path = make_zip(self.root / "g.zip", {"readme.txt": b"hello"})
        self.assertEqual(self.m.main([str(zip_path), "--app", str(self.app)]), 1)

    def test_dry_run_writes_nothing(self):
        zip_path = make_zip(self.root / "g.zip", {
            "lib/arm64-v8a/libgame.so": elf_header(183),
        })
        report = self.m.embed(zip_path, self.app, dry_run=True)
        self.assertFalse(report["written"])
        self.assertEqual(len(report["libs"]), 1)
        self.assertFalse((self.app / "src/main/jniLibs").exists())

    def test_not_a_zip_refused(self):
        plain = self.root / "not.zip"
        plain.write_bytes(b"PK\x03\x04 but not really")
        # zipfile.is_zipfile may still accept a crafted header; use a clearly wrong file.
        plain.write_bytes(b"hello")
        with self.assertRaises(self.m.Refused):
            self.m.embed(plain, self.app)


if __name__ == "__main__":
    unittest.main()
