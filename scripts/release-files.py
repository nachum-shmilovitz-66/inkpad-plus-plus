#!/usr/bin/env python3
"""Writes latest.json, which every release must carry: the installed Android apps read it to learn about a new version.

  scripts/release-files.py <version> <folder with the built files> [--notes <file.md>]

The folder holds what the release gets: Inkpad++-<version>.apk (required), and when they were built the Mac's .pkg and the Linux
packages. latest.json is written into the folder: {"version", "notes": [...], "files": [{"name", "size", "sha256"}]}. The notes are the
version's lines in the app's changes-en.json, or the "- " lines of <file.md>. Publish latest.json together with the files it names, and
make it again when one of them changes: the apps refuse a file that doesn't match it. A release without it, or without the APK, only
makes them say that they couldn't check.
"""
import argparse
import hashlib
import json
import re
import sys
import zipfile
from pathlib import Path

CHANGES = Path(__file__).resolve().parent.parent / "Android/app/src/main/assets/help/changes-en.json"
MAX_APK = 100 * 1024 * 1024  # Updates.MAX_APK in the app
MAX_NOTES, MAX_NOTE = 5, 160


def names(version):
    """Every file a release may have. GitHub keeps the "+" of a name; in an address it is %2B."""
    linux = [f"inkpad_{version}_{arch}.deb" for arch in ("amd64", "arm64")]
    linux += [f"Inkpad++-{version}-{arch}.AppImage" for arch in ("x86_64", "aarch64")]
    return [f"Inkpad++-{version}.apk", f"Inkpad++-{version}.pkg", *linux]


def read_notes(version, file):
    if file:
        lines = [line[2:].strip() for line in Path(file).read_text(encoding="utf-8").splitlines() if line.startswith("- ")]
    else:
        entries = json.loads(CHANGES.read_text(encoding="utf-8"))
        if entries[0]["version"] != version:
            sys.exit(f"{CHANGES.name} starts with {entries[0]['version']}, not {version}: write what changed first")
        lines = entries[0]["lines"]
    lines = [line for line in lines if line]
    if not lines:
        sys.exit("There are no notes for this version")
    # The app would drop or cut these without a word.
    wrong = [line for line in lines if len(line) > MAX_NOTE or re.search(r"https?://|www\.|\.apk|sha256", line, re.I)]
    if wrong or len(lines) > MAX_NOTES:
        sys.exit(f"Notes must be at most {MAX_NOTES} plain lines of {MAX_NOTE} characters, without links or file names: {wrong or len(lines)}")
    return lines


def check_apk(path):
    if path.stat().st_size > MAX_APK:
        sys.exit(f"{path.name} is larger than the app downloads ({MAX_APK >> 20} MB)")
    try:
        with zipfile.ZipFile(path) as apk:
            inside = set(apk.namelist())
    except zipfile.BadZipFile:
        inside = set()
    if not {"AndroidManifest.xml", "classes.dex", "resources.arsc"} <= inside:
        sys.exit(f"{path.name} is not an Android app")
    missing = [abi for abi in ("arm64-v8a", "x86_64") if not any(name.startswith(f"lib/{abi}/") for name in inside)]
    if missing:
        sys.exit(f"{path.name} is not the universal APK: nothing for {', '.join(missing)}")


def about(path):
    digest = hashlib.sha256()
    with path.open("rb") as file:
        while block := file.read(1 << 20):
            digest.update(block)
    return {"name": path.name, "size": path.stat().st_size, "sha256": digest.hexdigest()}


def make(version, folder, notes=None):
    if not re.fullmatch(r"\d{1,9}\.\d{1,9}\.\d{1,9}", version):
        sys.exit(f"Not a version: {version}")
    if not folder.is_dir():
        sys.exit(f"No such folder: {folder}")
    known = names(version)
    files = [path for path in folder.iterdir() if path.name != "latest.json" and not path.name.startswith(".")]
    strange = sorted(path.name for path in files if path.name not in known or path.is_symlink() or not path.is_file())
    if strange:
        sys.exit(f"Not a file of version {version}: {', '.join(strange)}")
    if known[0] not in {path.name for path in files}:
        sys.exit(f"{known[0]} is missing: the installed Android apps couldn't check for updates")
    empty = [path.name for path in files if path.stat().st_size == 0]
    if empty:
        sys.exit(f"Empty: {', '.join(empty)}")
    check_apk(folder / known[0])
    files.sort(key=lambda path: known.index(path.name))
    latest = {"version": version, "notes": read_notes(version, notes), "files": [about(path) for path in files]}
    (folder / "latest.json").write_text(json.dumps(latest, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    return latest


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("version")
    parser.add_argument("folder", type=Path)
    parser.add_argument("--notes", help="a Markdown file with one “- ” line for each note")
    given = parser.parse_args()
    for entry in make(given.version, given.folder, given.notes)["files"]:
        print(f"{entry['name']}  {entry['size']}  {entry['sha256']}")
