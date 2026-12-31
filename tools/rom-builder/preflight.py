#!/usr/bin/env python3
"""Check a Linux build machine, including limits that may be lower than host capacity."""
import argparse
from pathlib import Path
import os
import platform
import shutil
import sys


def limit(path):
    try:
        return int(Path(path).read_text().strip())
    except (OSError, ValueError):
        return sys.maxsize


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("workspace", type=Path, nargs="?", default=Path.cwd())
    p.add_argument("--synced", action="store_true", help="sources already present")
    args = p.parse_args()
    workspace = args.workspace.resolve()
    while not workspace.exists():
        workspace = workspace.parent
    disk = shutil.disk_usage(workspace).free
    ram = min(os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES"),
              limit("/sys/fs/cgroup/memory.max"), limit("/sys/fs/cgroup/memory/memory.limit_in_bytes"))
    print(f"{platform.system()} {platform.machine()}, {os.cpu_count()} CPUs, "
          f"{ram / 2**30:.1f} GiB memory, {disk / 2**30:.1f} GiB free at {workspace}")
    problems = []
    if platform.system() != "Linux" or platform.machine() != "x86_64":
        problems.append("full Android builds require Linux x86_64")
    if ram < 64 * 10**9 or disk < (150 if args.synced else 400) * 10**9:
        print("Capacity warning: AOSP recommends 64 GB RAM, 250 GB for source and 150 GB for output.")
    required = ["git", "cc", "c++", "make", "flock"]
    if not args.synced:
        required += ["git-lfs", "repo"]
    missing = [name for name in required if not shutil.which(name)]
    if not any(shutil.which(name) for name in ("llvm-readelf", "readelf")):
        missing.append("llvm-readelf or readelf")
    if missing:
        problems.append("missing tools: " + ", ".join(missing))
    if problems:
        raise SystemExit("\n".join(problems))


if __name__ == "__main__":
    main()
