#!/usr/bin/env python3
"""Verify the complete offline ROM catalog in each OpenDroid host APK."""
import argparse
import hashlib
import json
from pathlib import Path
from zipfile import ZIP_STORED, BadZipFile, ZipFile

from prepare_bundled_addons import BUNDLED_ROM_SPECS


def verify_apk(path: Path) -> None:
    with ZipFile(path) as apk:
        catalog = "assets/addons/manifest.json"
        names = apk.namelist()
        if names.count(catalog) != 1:
            raise ValueError("Missing or duplicate offline catalog")
        entries = json.loads(apk.read(catalog))["roms"]
        for spec in BUNDLED_ROM_SPECS:
            name = "assets/" + spec["assetRel"]
            matches = [entry for entry in entries if entry["id"] == spec["id"]]
            if len(matches) != 1 or names.count(name) != 1:
                raise ValueError(f"Missing or duplicate VROM: {name}")
            entry = matches[0]
            info = apk.getinfo(name)
            if (entry["assetPath"] != spec["assetRel"] or entry["fileName"] != spec["fileName"]
                    or entry["apiLevel"] != spec["expectedApi"]
                    or sorted(entry["pageSizes"]) != spec["expectedPages"]
                    or info.compress_type != ZIP_STORED or info.file_size != entry["sizeBytes"]
                    or info.file_size <= 0):
                raise ValueError(f"Incorrect VROM metadata or size: {name}")
            digest = hashlib.sha256()
            with apk.open(info) as source:
                for chunk in iter(lambda: source.read(1024 * 1024), b""):
                    digest.update(chunk)
            if digest.hexdigest() != entry["sha256"]:
                raise ValueError(f"VROM SHA-256 mismatch: {name}")
            print(f"OK: {path.name} contains {name} ({info.file_size} bytes, SHA-256 verified)")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path, help="APK or Gradle APK output directory")
    path = parser.parse_args().path
    apks = [p for p in path.glob("*.apk") if not p.name.startswith(".")] if path.is_dir() else [path]
    if not apks:
        parser.error(f"No APK found in {path}")
    for apk in apks:
        try:
            verify_apk(apk)
        except (OSError, BadZipFile, KeyError, TypeError, ValueError) as error:
            parser.error(f"{apk}: {error}")


if __name__ == "__main__":
    main()
