#!/usr/bin/env python3
"""Export the minimal, self-contained builder for a separate Linux machine."""
import argparse
from pathlib import Path
import tarfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
FORK = ROOT / "third_party/wayondroid"
SRC = FORK / "app/src/main/cpp/rootless"


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("output", type=Path)
    args = p.parse_args()
    files = [HERE / name for name in ("README.md", "build.sh", "configure.py", "preflight.py",
                                      "extract.cpp", "package.py", "test_package.py")]
    files += [ROOT / "LICENSE", ROOT / "scripts/verify_elf_alignment.py", FORK / "LICENSE",
              FORK / "tawcroot/LICENSE.MIT", FORK / "tawcroot/include/owners_table.h"]
    files += [SRC / name for name in ("ext4_extract.h", "ext4_extract.c", "rootless_apex.cpp",
                                     "rootless_apex.h", "rootless_apex_zip.h", "rootless_apex_zip.cpp")]
    for path in files:
        if not path.is_file() or path.is_symlink():
            p.error(f"missing file: {path}")
    with tarfile.open(args.output, "x:gz") as tar:
        for path in files:
            info = tar.gettarinfo(str(path), str(Path("opendroid-rom") / path.relative_to(ROOT)))
            info.uid = info.gid = 0
            info.uname = info.gname = ""
            info.mode = 0o755 if path.name == "build.sh" else 0o644
            with path.open("rb") as f:
                tar.addfile(info, f)
    print(args.output)


if __name__ == "__main__":
    main()
