#!/usr/bin/env python3
"""Cross-platform (macOS + Linux) NDK builder for Wayondroid's tawcroot and binderd.

Reads sources ONLY from the staged copy of third_party/wayondroid under build/ and
writes libtawcroot.so and libbinderd.so into the Gradle generated jniLibs directory.
Never modifies third_party/wayondroid.
"""

from __future__ import annotations

import argparse
import os
import platform
import re
import shutil
import subprocess
import sys
from pathlib import Path

SRC_C_PROD = [
    "src/sysv_sem.c",
    "src/sysv_shm.c",
    "src/proc_tcp.c",
    "src/namespace.c",
    "src/cgroup.c",
    "src/bpf.c",
    "src/mounts.c",
    "src/uts.c",
    "src/netemu.c",
    "src/blocking.c",
    "src/ports.c",
    "src/main.c",
    "src/io.c",
    "src/strings.c",
    "src/filter.c",
    "src/filter_build.c",
    "src/handler.c",
    "src/dispatch.c",
    "src/rescue.c",
    "src/path.c",
    "src/path_scratch.c",
    "src/path_fold.c",
    "src/path_orchestrate.c",
    "src/path_resolve.c",
    "src/pathcache.c",
    "src/fdpath.c",
    "src/linkobjs.c",
    "src/fastpath.c",
    "src/stats.c",
    "src/proc_rewrite.c",
    "src/proc_shadow.c",
    "src/identity.c",
    "src/syscalls_fs.c",
    "src/syscalls_fd.c",
    "src/gamepad.c",
    "src/binder.c",
    "src/owners.c",
    "src/linkstore.c",
    "src/dirent_filter.c",
    "src/syscalls_control.c",
    "src/chroot.c",
    "src/shm.c",
    "src/signal_shadow.c",
    "src/syscalls_socket.c",
    "src/usercopy.c",
    "src/loader_elf.c",
    "src/loader_map.c",
    "src/loader_stack.c",
    "src/loader_io_prod.c",
    "src/loader_exec.c",
    "src/proctitle.c",
    "src/exec_state.c",
    "src/exec_handler.c",
    "src/syscalls_exec.c",
    "src/supervisor.c",
]

ABI_CONFIG = {
    "arm64-v8a": {
        "clang": "aarch64-linux-android29-clang",
        # Keep the fixed runner below the 16 KiB arm64 ASan shadow.
        "base": 0x800000000,
        "extra_cflags": ["-mno-outline-atomics"],
        "asm": [
            "src/arch/aarch64_stub.S",
            "src/arch/aarch64_loader_jump.S",
            "src/arch/aarch64_fastpath.S",
        ],
    },
    "x86_64": {
        "clang": "x86_64-linux-android29-clang",
        "base": 0x40000000,
        "extra_cflags": [],
        "asm": [
            "src/arch/x86_64_stub.S",
            "src/arch/x86_64_loader_jump.S",
        ],
    },
}

COMMON_CFLAGS = [
    "-O2",
    "-fno-strict-aliasing",
    "-fno-stack-protector",
    "-fvisibility=hidden",
    "-fno-exceptions",
    "-fno-asynchronous-unwind-tables",
    "-ffreestanding",
    "-Wall",
    "-Wextra",
    "-Werror",
    "-Wframe-larger-than=1024",
]

COMMON_LDFLAGS = [
    "-static",
    "-nostdlib",
    "-nostartfiles",
    "-Wl,--build-id=none",
    "-Wl,-z,noexecstack",
    "-Wl,-z,relro",
    "-Wl,-z,max-page-size=16384",
]


def find_ndk_bin(ndk_dir: Path) -> Path:
    prebuilt_root = ndk_dir / "toolchains" / "llvm" / "prebuilt"
    if not prebuilt_root.is_dir():
        raise SystemExit(f"NDK LLVM prebuilt directory missing: {prebuilt_root}")
    candidates = []
    sys_name = platform.system().lower()
    if sys_name == "darwin":
        candidates.extend(["darwin-arm64", "darwin-x86_64"])
    elif sys_name == "linux":
        candidates.extend(["linux-x86_64", "linux-aarch64"])
    for child in sorted(prebuilt_root.iterdir()):
        if child.is_dir() and child.name not in candidates:
            candidates.append(child.name)
    for name in candidates:
        bin_dir = prebuilt_root / name / "bin"
        if (bin_dir / "llvm-readelf").is_file():
            return bin_dir
    raise SystemExit(f"Could not find NDK LLVM toolchain under {prebuilt_root}")


def run(cmd: list[str]) -> str:
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if proc.returncode != 0:
        sys.stderr.write(f"Command failed ({proc.returncode}): {' '.join(cmd)}\n")
        sys.stderr.write(proc.stdout)
        raise SystemExit(proc.returncode)
    return proc.stdout


def verify_handler_imports(nm: Path, objects: list[Path]) -> None:
    """SIGSYS handlers run without libc. Keep the NDK path subject to the same rule as host tests."""
    handlers = {"handler", "syscalls_fs", "syscalls_control", "syscalls_socket", "mounts", "namespace", "bpf"}
    allowed = {"memcmp", "memcpy", "memmove", "memset", "strlen", "_GLOBAL_OFFSET_TABLE_"}
    for obj in objects:
        name = obj.name.removesuffix(".c.o")
        if name not in handlers:
            continue
        symbols = run([str(nm), "-u", "--format=just-symbols", str(obj)]).splitlines()
        unexpected = [s for s in symbols if not s.startswith(("tawc_", "tawcroot_")) and s not in allowed]
        if unexpected:
            raise SystemExit(f"{obj.name}: unexpected signal-handler imports: {unexpected}")
        handlers.remove(name)
    if handlers:
        raise SystemExit(f"Missing signal-handler objects: {sorted(handlers)}")


def verify_tawcroot_elf(readelf: Path, binary: Path, base: int) -> None:
    hdr = run([str(readelf), "-h", str(binary)])
    phdrs = run([str(readelf), "-l", str(binary)])

    type_m = re.search(r"Type:\s+(\S+)", hdr)
    entry_m = re.search(r"Entry point address:\s+(0x[0-9a-fA-F]+)", hdr)
    if not type_m or not type_m.group(1).startswith("EXEC"):
        raise SystemExit(f"libtawcroot.so ELF type invariant failed: {type_m.group(1) if type_m else 'unknown'}")
    if "INTERP" in phdrs:
        raise SystemExit("libtawcroot.so must not have PT_INTERP")
    if not entry_m:
        raise SystemExit("Could not parse entry point address from libtawcroot.so")
    entry = int(entry_m.group(1), 16)
    if entry < base or entry > base + 0x100000:
        raise SystemExit(f"libtawcroot.so entry {hex(entry)} out of range for base {hex(base)}")


def build_abi(staged_dir: Path, ndk_bin: Path, abi: str, obj_root: Path, out_root: Path) -> None:
    if abi not in ABI_CONFIG:
        raise SystemExit(f"Unsupported ABI for tawcroot: {abi}")
    cfg = ABI_CONFIG[abi]
    tawcroot_dir = staged_dir / "tawcroot"
    include_dir = tawcroot_dir / "include"
    cc = ndk_bin / cfg["clang"]
    strip = ndk_bin / "llvm-strip"
    readelf = ndk_bin / "llvm-readelf"

    if not cc.is_file():
        raise SystemExit(f"Missing NDK compiler: {cc}")

    abi_obj = obj_root / abi
    abi_obj.mkdir(parents=True, exist_ok=True)
    abi_out = out_root / abi
    abi_out.mkdir(parents=True, exist_ok=True)

    objs: list[Path] = []
    sources = [tawcroot_dir / rel for rel in SRC_C_PROD + cfg["asm"]]
    for src in sources:
        if not src.is_file():
            raise SystemExit(f"Missing staged tawcroot source: {src}")
        obj = abi_obj / (src.name + ".o")
        cmd = [
            str(cc),
            *COMMON_CFLAGS,
            *cfg["extra_cflags"],
            f"-I{include_dir}",
            "-c",
            str(src),
            "-o",
            str(obj),
        ]
        run(cmd)
        objs.append(obj)

    verify_handler_imports(ndk_bin / "llvm-nm", objs)
    tawcroot_tmp = abi_obj / "libtawcroot.so"
    base_hex = hex(cfg["base"])
    run([
        str(cc),
        *COMMON_LDFLAGS,
        f"-Wl,--image-base={base_hex}",
        "-Wl,-soname,libtawcroot.so",
        *[str(o) for o in objs],
        "-o",
        str(tawcroot_tmp),
    ])
    run([str(strip), str(tawcroot_tmp)])
    verify_tawcroot_elf(readelf, tawcroot_tmp, cfg["base"])
    shutil.copyfile(tawcroot_tmp, abi_out / "libtawcroot.so")

    binderd_src = tawcroot_dir / "binderd" / "binderd.c"
    if not binderd_src.is_file():
        raise SystemExit(f"Missing staged binderd source: {binderd_src}")
    binderd_tmp = abi_obj / "libbinderd.so"
    run([
        str(cc),
        "-std=gnu11",
        "-O2",
        "-Wall",
        "-Wextra",
        "-Werror",
        "-fPIE",
        "-pie",
        f"-ffile-prefix-map={staged_dir}/=",
        f"-I{include_dir}",
        "-Wl,-z,max-page-size=16384",
        "-Wl,--build-id=none",
        str(binderd_src),
        "-o",
        str(binderd_tmp),
    ])
    run([str(strip), str(binderd_tmp)])
    shutil.copyfile(binderd_tmp, abi_out / "libbinderd.so")
    print(f"Built libtawcroot.so & libbinderd.so for {abi} -> {abi_out}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--staged-dir", required=True, type=Path)
    parser.add_argument("--ndk-dir", required=True, type=Path)
    parser.add_argument("--obj-dir", required=True, type=Path)
    parser.add_argument("--out-dir", required=True, type=Path)
    parser.add_argument("--abis", nargs="+", default=["arm64-v8a"])
    args = parser.parse_args()

    ndk_bin = find_ndk_bin(args.ndk_dir)
    for abi in args.abis:
        build_abi(args.staged_dir, ndk_bin, abi, args.obj_dir, args.out_dir)


if __name__ == "__main__":
    main()
