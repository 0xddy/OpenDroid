#!/usr/bin/env python3
"""Fail the build if any packaged native library or guest ELF needs 4 KiB pages."""

import argparse
import shutil
import subprocess
import tempfile
from pathlib import Path
from zipfile import ZipFile

PAGE = 16384


def verify_load_segments(readelf: Path, path: Path, name: str) -> None:
    report = subprocess.run([str(readelf), "-lW", str(path)], capture_output=True, text=True)
    if report.returncode:
        raise SystemExit(f"ERROR: {name}: {report.stderr.strip()}")
    loads = [line.split() for line in report.stdout.splitlines() if line.strip().startswith("LOAD ")]
    if not loads:
        raise SystemExit(f"ERROR: {name}: no PT_LOAD segments")
    for index, row in enumerate(loads):
        offset, vaddr, align = (int(row[i], 0) for i in (1, 2, -1))
        if align < PAGE or align & (align - 1) or (offset - vaddr) % PAGE:
            raise SystemExit(
                f"ERROR: {name} PT_LOAD[{index}] incompatible with 16 KB pages: "
                f"offset={offset:#x} vaddr={vaddr:#x} align={align:#x}"
            )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--ndk-dir", type=Path, required=True)
    parser.add_argument("--required", nargs="*", default=[])
    args = parser.parse_args()
    readelf = next(args.ndk_dir.glob("toolchains/llvm/prebuilt/*/bin/llvm-readelf"), None)
    if not readelf:
        raise SystemExit(f"ERROR: llvm-readelf missing under {args.ndk_dir}")
    checked = set()
    with ZipFile(args.apk) as apk, tempfile.TemporaryDirectory() as tmp:
        binary = Path(tmp) / "binary"
        for entry in apk.infolist():
            name = entry.filename
            if not name.endswith(".so") and not name.startswith("assets/guest/"):
                continue
            with apk.open(entry) as stream:
                magic = stream.read(4)
                if magic != b"\x7fELF":
                    if name.endswith(".so") or name in args.required:
                        raise SystemExit(f"ERROR: {name} is not an ELF")
                    continue
                with binary.open("wb") as out:
                    out.write(magic)
                    shutil.copyfileobj(stream, out)
            verify_load_segments(readelf, binary, name)
            checked.add(name)
    missing = set(args.required) - checked
    if not checked or missing:
        raise SystemExit(f"ERROR: missing ELF inputs: {sorted(missing)}")
    print(f"OK: {len(checked)} packaged ELFs have 16 KB compatible PT_LOAD segments.")


if __name__ == "__main__":
    main()
