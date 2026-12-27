#!/usr/bin/env python3
"""Tests of release-files.py: python3 scripts/test-release-files.py"""
import hashlib
import importlib.util
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "release-files.py"
spec = importlib.util.spec_from_file_location("release_files", SCRIPT)
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)
VERSION = "9.8.7"


class ReleaseFilesTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.folder = Path(self.temporary.name) / "files"
        self.folder.mkdir()
        self.notes = Path(self.temporary.name) / "notes.md"
        self.notes.write_text("Intro\n- One\n- Two\n")

    def apk(self, name=f"Inkpad++-{VERSION}.apk", abis=("arm64-v8a", "x86_64")):
        path = self.folder / name
        with zipfile.ZipFile(path, "w") as out:
            for entry in ["AndroidManifest.xml", "classes.dex", "resources.arsc", *(f"lib/{abi}/libinkpad.so" for abi in abis)]:
                out.writestr(entry, "x")
        return path

    def make(self, version=VERSION):
        return release.make(version, self.folder, self.notes)

    def refused(self, words, version=VERSION):
        with self.assertRaises(SystemExit) as stop:
            self.make(version)
        self.assertIn(words, str(stop.exception))
        self.assertFalse((self.folder / "latest.json").exists())

    def test_names_every_file_with_size_and_checksum(self):
        apk = self.apk()
        (self.folder / f"inkpad_{VERSION}_arm64.deb").write_bytes(b"deb")
        (self.folder / f"Inkpad++-{VERSION}.pkg").write_bytes(b"pkg")
        (self.folder / ".DS_Store").write_bytes(b"")
        self.make()
        self.make()  # an earlier latest.json is no stranger
        latest = json.loads((self.folder / "latest.json").read_text())
        self.assertEqual(latest["version"], VERSION)
        self.assertEqual(latest["notes"], ["One", "Two"])
        self.assertEqual([f["name"] for f in latest["files"]], [apk.name, f"Inkpad++-{VERSION}.pkg", f"inkpad_{VERSION}_arm64.deb"])
        self.assertEqual(latest["files"][0]["size"], apk.stat().st_size)
        self.assertEqual(latest["files"][0]["sha256"], hashlib.sha256(apk.read_bytes()).hexdigest())

    def test_the_apk_is_required(self):
        (self.folder / f"Inkpad++-{VERSION}.pkg").write_bytes(b"pkg")
        self.refused("is missing")

    def test_refuses_strange_files(self):
        self.apk()
        for name in [f"Inkpad-{VERSION}.apk", "Inkpad++-9.8.6.pkg", "app-release.apk", "notes.txt"]:
            stranger = self.folder / name
            stranger.write_bytes(b"x")
            self.refused(name)
            stranger.unlink()
        (self.folder / f"Inkpad++-{VERSION}.pkg").symlink_to(self.notes)
        self.refused(".pkg")

    def test_refuses_what_is_no_universal_apk(self):
        self.apk(abis=("arm64-v8a",))
        self.refused("x86_64")
        (self.folder / f"Inkpad++-{VERSION}.apk").write_bytes(b"not a zip")
        self.refused("not an Android app")
        (self.folder / f"Inkpad++-{VERSION}.apk").write_bytes(b"")
        self.refused("Empty")

    def test_refuses_a_bad_version(self):
        for version in ["1.2", "v1.2.3", "1.2.3-beta", "../1.2.3"]:
            self.refused("Not a version", version)

    def test_refuses_notes_the_app_would_drop(self):
        self.apk()
        for text in ["", "- See https://example.com", "- " + "a" * 161, "- a\n" * 6]:
            self.notes.write_text(text)
            self.refused("otes")

    def test_the_apps_own_changes_are_the_notes(self):
        first = json.loads(release.CHANGES.read_text())[0]
        self.assertEqual(release.read_notes(first["version"], None), first["lines"])
        with self.assertRaises(SystemExit):
            release.read_notes("9.9.9", None)


if __name__ == "__main__":
    unittest.main()
