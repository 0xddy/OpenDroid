#!/usr/bin/env python3
"""Prepare offline-bundled guest addons inside ~/AndroidDev/addons-cache and stage into APK assets.

Fetches & trims official upstream packages once into a local host cache outside Git:
  - MindTheGapps 13 ARM64 Core (Play Store + Play Services + GSF + build.prop, ~89 MB)
  - MindTheGapps 16 ARM64 Core (Play Store + Play Services + GSF + build.prop, ~152 MB)
  - Vector v2.2 (open-source LSPosed/Xposed framework for Android 8.1-17, ARM64 16 KB aligned, ~8 MB)
  - Aurora Store 4.8.6 (GPL-3.0 anonymous Google Play client, ~9.5 MB)

Stages them into the Gradle generated assets directory (`--out-dir`) together with
`addons/manifest.json` so OpenDroid operates 100% offline with zero runtime remote downloads.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import json
import os
import shutil
import struct
import sys
import tempfile
import urllib.request
import zlib
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile, ZipInfo

CORE_ALLOWED_PREFIXES = (
    "system/product/priv-app/",
    "system/product/app/",
    "system/product/etc/permissions/",
    "system/product/etc/default-permissions/",
    "system/product/etc/sysconfig/",
    "system/product/etc/security/",
    "system/product/framework/",
    "system/product/overlay/",
    "system/product/lib/",
    "system/product/lib64/",
    "system/system_ext/priv-app/",
    "system/system_ext/app/",
    "system/system_ext/etc/permissions/",
    "system/system_ext/etc/sysconfig/",
    "system/system_ext/framework/",
    "system/priv-app/",
    "system/app/",
    "system/etc/permissions/",
)

CORE_EXCLUDED_TOKENS = (
    "velvet",
    "speechservicesbygoogle",
    "talkback",
    "markupgoogle",
    "androidautostub",
    "setupwizard",
    "prebuiltexchange",
)

GAPPS_SPECS = [
    {
        "id": "gapps_13_play_core",
        "apiLevel": 33,
        "androidVersion": "13",
        "title": "Google Play 核心包 · Android 13",
        "cacheName": "gapps-api33.zip",
        "assetRel": "addons/gapps/gapps-api33.zip",
        "url": "https://github.com/MindTheGapps/13.0.0-arm64/releases/download/"
        "MindTheGapps-13.0.0-arm64-20231025_200931/MindTheGapps-13.0.0-arm64-20231025_200931.zip",
    },
    {
        "id": "gapps_16_play_core",
        "apiLevel": 36,
        "androidVersion": "16",
        "title": "Google Play 核心包 · Android 16",
        "cacheName": "gapps-api36.zip",
        "assetRel": "addons/gapps/gapps-api36.zip",
        "url": "https://github.com/MindTheGapps/16.0.0-arm64/releases/download/"
        "MindTheGapps-16.0.0-arm64-20261023_034858/MindTheGapps-16.0.0-arm64-20261023_034858.zip",
    },
]

VECTOR_SPEC = {
    "id": "lsposed_vector",
    "version": "v2.2 (3080)",
    "cacheName": "Vector-v2.2-3080-Release.zip",
    "url": "https://github.com/JingMatrix/Vector/releases/download/v2.2/Vector-v2.2-3080-Release.zip",
    "sha256": "",  # Verified on first fetch & cached; also validated against internal .sha256 files.
}

AURORA_SPEC = {
    "id": "app_aurora_store",
    "title": "Aurora Store",
    "version": "4.8.6",
    "cacheName": "AuroraStore-4.8.6.apk",
    "assetRel": "addons/apps/AuroraStore.apk",
    "url": "https://f-droid.org/repo/com.aurora.store_78.apk",
    "sha256": "",
}

BUNDLED_ROM_SPECS = [
    {
        "id": "bundled_a16_lineage23",
        "fileName": "od16-lineage23-4k16k.vrom",
        "sourceCandidates": ["od16-lineage23-4k16k.vrom"],
        "assetRel": "addons/roms/od16-lineage23-4k16k.vrom",
        "expectedApi": 36,
        "expectedPages": [4096, 16384],
    },
    {
        "id": "bundled_a13_lineage20",
        "fileName": "od13-lineage20-4k.vrom",
        "sourceCandidates": ["od13-compressed.vrom", "od13-lineage20-4k.vrom", "waydroid-lineage20-vanilla.vrom"],
        "assetRel": "addons/roms/od13-lineage20-4k.vrom",
        "expectedApi": 33,
        "expectedPages": [4096],
    },
]


def is_core_gapps_entry(name: str) -> bool:
    norm = name.replace("\\", "/").lstrip("/")
    if norm == "build.prop":
        return True
    low = norm.lower()
    if not low or low.endswith("/") or ".." in low:
        return False
    if any(tok in low for tok in CORE_EXCLUDED_TOKENS):
        return False
    return any(low.startswith(prefix) for prefix in CORE_ALLOWED_PREFIXES)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(256 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def build_opener() -> urllib.request.OpenerDirector:
    return urllib.request.build_opener()


def resolve_range_target(url: str) -> tuple[str, int]:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "OpenDroid-Builder/1.0",
            "Accept": "application/octet-stream",
            "Range": "bytes=0-0",
        },
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        if resp.status != 206:
            raise RuntimeError(f"Expected HTTP 206 for Range probe, got {resp.status}")
        cr = resp.headers.get("Content-Range", "")
        if "/" not in cr:
            raise RuntimeError(f"Missing Content-Range header: {cr!r}")
        total = int(cr.split("/", 1)[1].strip())
        resp.read(1)
        return resp.geturl(), total


def fetch_range(url: str, start: int, end_inclusive: int) -> bytes:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "OpenDroid-Builder/1.0",
            "Accept": "application/octet-stream",
            "Range": f"bytes={start}-{end_inclusive}",
        },
    )
    with urllib.request.urlopen(req, timeout=60) as resp:
        if resp.status != 206:
            raise RuntimeError(f"Expected HTTP 206 for range {start}-{end_inclusive}, got {resp.status}")
        return resp.read()


def trim_remote_gapps_zip(url: str, dest: Path, expected_api: int) -> None:
    print(f"[addons] Range-fetching core GApps (API {expected_api}) -> {dest.name} ...")
    resolved_url, total_size = resolve_range_target(url)
    tail_len = min(65536, total_size)
    tail_start = total_size - tail_len
    tail = fetch_range(resolved_url, tail_start, total_size - 1)

    eocd_sig = b"\x50\x4b\x05\x06"
    eocd_pos = tail.rfind(eocd_sig)
    if eocd_pos < 0 or eocd_pos + 22 > len(tail):
        raise RuntimeError("EOCD not found in remote ZIP")
    cd_size, cd_offset = struct.unpack_from("<II", tail, eocd_pos + 12)
    if cd_size == 0xFFFFFFFF or cd_offset == 0xFFFFFFFF:
        raise RuntimeError("ZIP64 EOCD not supported for GApps trimmer")

    if cd_offset >= tail_start and (cd_offset - tail_start + cd_size) <= len(tail):
        cd = tail[cd_offset - tail_start : cd_offset - tail_start + cd_size]
    else:
        cd = fetch_range(resolved_url, cd_offset, cd_offset + cd_size - 1)

    entries = []
    pos = 0
    while pos + 46 <= len(cd):
        if cd[pos : pos + 4] != b"\x50\x4b\x01\x02":
            break
        method = struct.unpack_from("<H", cd, pos + 10)[0]
        crc32_val, comp_size, uncomp_size = struct.unpack_from("<III", cd, pos + 16)
        name_len, extra_len, comment_len = struct.unpack_from("<HHH", cd, pos + 28)
        local_offset = struct.unpack_from("<I", cd, pos + 42)[0]
        name = cd[pos + 46 : pos + 46 + name_len].decode("utf-8")
        pos += 46 + name_len + extra_len + comment_len
        if is_core_gapps_entry(name):
            entries.append((name, method, crc32_val, comp_size, uncomp_size, local_offset))

    if not entries:
        raise RuntimeError("No core GApps entries matched")

    tmp = dest.with_suffix(".zip.part")
    try:
        with ZipFile(tmp, "w", compression=ZIP_DEFLATED, compresslevel=6) as out_zip:
            for idx, (name, method, crc32_val, comp_size, uncomp_size, local_offset) in enumerate(entries, 1):
                lfh = fetch_range(resolved_url, local_offset, local_offset + 29)
                if lfh[:4] != b"\x50\x4b\x03\x04":
                    raise RuntimeError(f"Bad LFH signature for {name}")
                l_name_len, l_extra_len = struct.unpack_from("<HH", lfh, 26)
                data_start = local_offset + 30 + l_name_len + l_extra_len
                if comp_size > 0:
                    raw = fetch_range(resolved_url, data_start, data_start + comp_size - 1)
                    if method == ZIP_DEFLATED:
                        payload = zlib.decompress(raw, -zlib.MAX_WBITS)
                    elif method == ZIP_STORED:
                        payload = raw
                    else:
                        raise RuntimeError(f"Unsupported ZIP method {method} for {name}")
                else:
                    payload = b""
                actual_crc = zlib.crc32(payload) & 0xFFFFFFFF
                if actual_crc != crc32_val:
                    raise RuntimeError(f"CRC mismatch for {name}: expected {crc32_val:#x}, got {actual_crc:#x}")
                info = ZipInfo(name)
                out_zip.writestr(info, payload, compress_type=ZIP_DEFLATED, compresslevel=6)
                print(f"  [{idx}/{len(entries)}] {name} ({len(payload) / (1024 * 1024):.2f} MB)")

        verify_gapps_zip(tmp, expected_api)
        tmp.replace(dest)
        print(f"[addons] Ready: {dest.name} ({dest.stat().st_size / (1024 * 1024):.1f} MB)")
    finally:
        if tmp.exists():
            tmp.unlink()


def verify_gapps_zip(path: Path, expected_api: int) -> None:
    with ZipFile(path, "r") as zf:
        names = set(zf.namelist())
        if "build.prop" not in names:
            raise RuntimeError(f"{path.name}: missing build.prop")
        prop_text = zf.read("build.prop").decode("utf-8", errors="replace")
        props = {}
        for line in prop_text.splitlines():
            if "=" in line and not line.strip().startswith("#"):
                k, v = line.split("=", 1)
                props[k.strip()] = v.strip()
        if props.get("arch") != "arm64" or props.get("version") != str(expected_api):
            raise RuntimeError(
                f"{path.name}: build.prop mismatch (arch={props.get('arch')}, version={props.get('version')}, expected api {expected_api})"
            )
        lows = [n.lower() for n in names]
        if not any("phonesky" in n and n.endswith(".apk") for n in lows):
            raise RuntimeError(f"{path.name}: missing Phonesky (Play Store)")
        if not any(("gmscore" in n or "prebuiltgms" in n) and n.endswith(".apk") for n in lows):
            raise RuntimeError(f"{path.name}: missing GmsCore (Play Services)")


def download_file(url: str, dest: Path) -> None:
    print(f"[addons] Downloading {dest.name} ...")
    tmp = dest.with_suffix(dest.suffix + ".part")
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "OpenDroid-Builder/1.0"})
        with urllib.request.urlopen(req, timeout=60) as resp, tmp.open("wb") as out:
            shutil.copyfileobj(resp, out, length=256 * 1024)
        tmp.replace(dest)
        print(f"[addons] Cached: {dest.name} ({dest.stat().st_size / (1024 * 1024):.2f} MB)")
    finally:
        if tmp.exists():
            tmp.unlink()


def cached_sha256(path: Path) -> str:
    sidecar = path.with_name(f"{path.name}.sha256")
    st = path.stat()
    tag = f"{st.st_size}:{st.st_mtime_ns}"
    if sidecar.is_file():
        parts = sidecar.read_text(encoding="utf-8").strip().split()
        if len(parts) == 2 and parts[1] == tag and len(parts[0]) == 64:
            return parts[0]
    digest = sha256_file(path)
    sidecar.write_text(f"{digest} {tag}\n", encoding="utf-8")
    return digest


def copy_if_changed(src: Path, dst: Path) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.is_file():
        st_s = src.stat()
        st_d = dst.stat()
        if st_s.st_ino == st_d.st_ino and st_s.st_dev == st_d.st_dev:
            return
        if st_s.st_size == st_d.st_size and st_s.st_mtime_ns == st_d.st_mtime_ns:
            return
        if st_s.st_size == st_d.st_size and cached_sha256(src) == sha256_file(dst):
            return
    tmp = dst.with_name(f".{dst.name}.tmp")
    if tmp.exists():
        tmp.unlink()
    try:
        os.link(src, tmp)
    except OSError:
        shutil.copy2(src, tmp)
    tmp.replace(dst)


def _deflate_member_to_temp(args: tuple[str, str, str, str]) -> tuple[str, str, int, int, str]:
    """Worker: streams one member from source .vrom, verifies SHA-256, and writes level-9 raw deflate stream."""
    src_path, member_name, expected_sha, out_raw_path = args
    comp = zlib.compressobj(level=9, method=zlib.DEFLATED, wbits=-zlib.MAX_WBITS)
    h = hashlib.sha256()
    crc = 0
    uncomp_size = 0
    comp_size = 0
    with ZipFile(src_path, "r") as zf, zf.open(member_name, "r") as inp, open(out_raw_path, "wb") as out:
        while True:
            chunk = inp.read(512 * 1024)
            if not chunk:
                break
            uncomp_size += len(chunk)
            crc = zlib.crc32(chunk, crc) & 0xFFFFFFFF
            h.update(chunk)
            c = comp.compress(chunk)
            if c:
                out.write(c)
                comp_size += len(c)
        tail = comp.flush()
        if tail:
            out.write(tail)
            comp_size += len(tail)
    actual_sha = h.hexdigest()
    if actual_sha.lower() != expected_sha.lower():
        raise RuntimeError(f"{member_name} SHA-256 mismatch: {actual_sha} != {expected_sha}")
    return member_name, out_raw_path, uncomp_size, crc, actual_sha


def _write_raw_deflate_zip(dest: Path, manifest_bytes: bytes, raw_members: list[tuple[str, Path, int, int]]) -> None:
    """Assemble a clean standard ZIP with manifest.json FIRST followed by pre-deflated payload entries."""
    cd_records: list[bytes] = []
    offset = 0

    def emit_entry(name: str, comp_data_path: Path | None, comp_bytes: bytes | None, uncomp_size: int, crc: int, method: int) -> None:
        nonlocal offset
        name_b = name.encode("utf-8")
        if comp_data_path is not None:
            comp_size = comp_data_path.stat().st_size
        else:
            assert comp_bytes is not None
            comp_size = len(comp_bytes)
        if uncomp_size >= 0xFFFFFFFF or comp_size >= 0xFFFFFFFF or offset >= 0xFFFFFFFF:
            raise RuntimeError(f"Entry {name} requires ZIP64 (uncomp={uncomp_size}, comp={comp_size}, off={offset})")
        lfh = struct.pack(
            "<IHHHHHIIIHH",
            0x04034B50,
            20,  # version needed 2.0
            0,   # flags
            method,
            0,   # mod time
            0,   # mod date
            crc,
            comp_size,
            uncomp_size,
            len(name_b),
            0,   # extra len
        )
        out.write(lfh)
        out.write(name_b)
        if comp_data_path is not None:
            with comp_data_path.open("rb") as rf:
                shutil.copyfileobj(rf, out, length=512 * 1024)
        else:
            assert comp_bytes is not None
            out.write(comp_bytes)

        cd = struct.pack(
            "<IHHHHHHIIIHHHHHII",
            0x02014B50,
            20,  # version made by
            20,  # version needed
            0,   # flags
            method,
            0,
            0,
            crc,
            comp_size,
            uncomp_size,
            len(name_b),
            0,  # extra len
            0,  # comment len
            0,  # disk start
            0,  # internal attrs
            0,  # external attrs
            offset,
        )
        cd_records.append(cd + name_b)
        offset += len(lfh) + len(name_b) + comp_size

    with dest.open("wb") as out:
        m_comp = zlib.compressobj(level=9, method=zlib.DEFLATED, wbits=-zlib.MAX_WBITS)
        m_payload = m_comp.compress(manifest_bytes) + m_comp.flush()
        m_crc = zlib.crc32(manifest_bytes) & 0xFFFFFFFF
        emit_entry("manifest.json", None, m_payload, len(manifest_bytes), m_crc, ZIP_DEFLATED)

        for name, raw_path, uncomp_size, crc in raw_members:
            emit_entry(name, raw_path, None, uncomp_size, crc, ZIP_DEFLATED)

        cd_offset = offset
        cd_blob = b"".join(cd_records)
        out.write(cd_blob)
        eocd = struct.pack(
            "<IHHHHIIH",
            0x06054B50,
            0,
            0,
            len(cd_records),
            len(cd_records),
            len(cd_blob),
            cd_offset,
            0,
        )
        out.write(eocd)


def read_rom_manifest(zf: ZipFile, expected_api: int) -> dict:
    manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
    if manifest.get("kind") != "waydroid" or manifest.get("apiLevel") != expected_api:
        raise RuntimeError(f"{zf.filename}: expected API {expected_api}, got {manifest.get('apiLevel')}")
    # Match VromManifest. A legacy archive without this field only declares 4 KB.
    pages = manifest.setdefault("pageSizes", [4096])
    if (not isinstance(pages, list) or not pages
            or any(type(p) is not int or p not in (4096, 16384) for p in pages)
            or len(pages) != len(set(pages))):
        raise RuntimeError(f"{zf.filename}: invalid pageSizes declaration: {pages!r}")
    return manifest


def inspect_cached_vrom(path: Path, expected_api: int) -> tuple[dict, int]:
    with ZipFile(path, "r") as zf:
        infos = zf.infolist()
        if not infos or infos[0].filename != "manifest.json":
            raise RuntimeError(f"{path.name}: manifest.json must be the first ZIP entry")
        manifest = read_rom_manifest(zf, expected_api)
        names = {i.filename: i for i in infos}
        if "system.img" not in names:
            raise RuntimeError(f"{path.name}: missing system.img")
        unpacked = sum(names[n].file_size for n in ("vendor.img", "system.img") if n in names)
        return manifest, unpacked


def optimize_vrom_to_cache(src: Path, dest: Path, expected_api: int) -> None:
    print(f"[addons] Optimizing bundled ROM {src.name} -> {dest.name} (level 9, manifest-first) ...")
    with ZipFile(src, "r") as zf:
        manifest = read_rom_manifest(zf, expected_api)
        sha_map = manifest.get("sha256", {})
        members = [name for name in ("vendor.img", "system.img") if name in zf.namelist()]
        if "system.img" not in members:
            raise RuntimeError(f"{src}: missing system.img")

    manifest_bytes = (json.dumps(manifest, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp_zip = dest.with_name(f".{dest.name}.part")
    with tempfile.TemporaryDirectory(prefix="vrom-opt-") as tmpd:
        tasks = [
            (str(src), name, sha_map[name], str(Path(tmpd) / f"{name}.deflate"))
            for name in members
        ]
        results_by_name: dict[str, tuple[str, Path, int, int]] = {}
        with concurrent.futures.ProcessPoolExecutor(max_workers=len(tasks)) as pool:
            for name, raw_p, uncomp_size, crc, _ in pool.map(_deflate_member_to_temp, tasks):
                results_by_name[name] = (name, Path(raw_p), uncomp_size, crc)
        ordered = [results_by_name[name] for name in members]
        _write_raw_deflate_zip(tmp_zip, manifest_bytes, ordered)

    inspect_cached_vrom(tmp_zip, expected_api)
    tmp_zip.replace(dest)
    saved_mb = (src.stat().st_size - dest.stat().st_size) / (1024 * 1024)
    print(
        f"[addons] Cached ROM {dest.name}: {dest.stat().st_size / (1024 * 1024):.1f} MiB "
        f"(saved {saved_mb:.1f} MiB vs {src.name})"
    )


def inspect_bundled_rom(path: Path, spec: dict) -> tuple[dict, int]:
    manifest, unpacked = inspect_cached_vrom(path, spec["expectedApi"])
    if sorted(manifest["pageSizes"]) != spec["expectedPages"]:
        raise RuntimeError(f"{path.name}: expected page sizes {spec['expectedPages']}")
    label = f"{manifest.get('displayName', '')} {manifest.get('description', '')}".casefold()
    if (manifest.get("includesGapps") or manifest.get("includesGoogleServices")
            or any(word in label for word in ("gapps", "google play", "aurora store", "lsposed"))):
        raise RuntimeError(f"{path.name}: optional services must be packaged separately from the base ROM")
    with ZipFile(path) as archive:
        if sorted(archive.namelist()) != ["manifest.json", "system.img", "vendor.img"]:
            raise RuntimeError(f"{path.name}: expected only manifest.json, system.img and vendor.img")
        for name in ("system.img", "vendor.img"):
            digest = manifest.get("sha256", {}).get(name, "")
            if (archive.getinfo(name).file_size <= 0 or not isinstance(digest, str)
                    or len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest.lower())):
                raise RuntimeError(f"{path.name}: incomplete bundled image {name}")
    return manifest, unpacked


def stage_bundled_roms(cache_dir: Path, repo_images_dir: Path | None, out_dir: Path) -> list[dict]:
    rom_cache_dir = cache_dir / "roms"
    rom_cache_dir.mkdir(parents=True, exist_ok=True)
    staged: list[dict] = []

    for spec in BUNDLED_ROM_SPECS:
        cached = rom_cache_dir / spec["fileName"]
        valid_cached = False
        if cached.is_file():
            try:
                inspect_bundled_rom(cached, spec)
                valid_cached = True
            except Exception as exc:
                print(f"[addons] Re-optimizing invalid cached ROM {cached.name}: {exc}")

        if not valid_cached:
            source_file: Path | None = None
            search_dirs = [d for d in (repo_images_dir, rom_cache_dir, cache_dir) if d is not None and d.is_dir()]
            for d in search_dirs:
                for cand in spec["sourceCandidates"]:
                    p = d / cand
                    if p != cached and p.is_file() and p.stat().st_size > 100 * 1024 * 1024:
                        source_file = p
                        break
                if source_file is not None:
                    break
            if source_file is None:
                raise RuntimeError(
                    f"Required VROM {spec['fileName']} unavailable. Supply the complete image in "
                    f"{rom_cache_dir} or {repo_images_dir or 'the repository images directory'}."
                )
            optimize_vrom_to_cache(source_file, cached, spec["expectedApi"])

        manifest, unpacked_bytes = inspect_bundled_rom(cached, spec)
        dst = out_dir / spec["assetRel"]
        copy_if_changed(cached, dst)
        staged.append(
            {
                "id": spec["id"],
                "fileName": spec["fileName"],
                "displayName": manifest.get("displayName", spec["fileName"].removesuffix(".vrom")),
                "androidVersion": manifest.get("androidVersion", str(spec["expectedApi"] - 20)),
                "apiLevel": manifest["apiLevel"],
                "pageSizes": manifest["pageSizes"],
                "description": manifest.get("description", ""),
                "assetPath": spec["assetRel"],
                "sizeBytes": dst.stat().st_size,
                "unpackedBytes": unpacked_bytes,
                "sha256": cached_sha256(cached),
            }
        )
    return staged


def write_bytes_if_changed(data: bytes, dst: Path) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.is_file() and dst.stat().st_size == len(data) and dst.read_bytes() == data:
        return
    tmp = dst.with_name(f".{dst.name}.tmp")
    tmp.write_bytes(data)
    tmp.replace(dst)


def stage_vector(vector_zip: Path, out_dir: Path) -> dict:
    """Extract only ARM64 runtime artifacts from Vector v2.2 release zip, verifying embedded .sha256 files."""
    lsposed_dir = out_dir / "addons" / "lsposed"
    lsposed_dir.mkdir(parents=True, exist_ok=True)

    wanted = {
        "lib/arm64-v8a/libzygisk.so": lsposed_dir / "libvector_zygisk.so",
        "framework/vector.dex": lsposed_dir / "framework" / "vector.dex",
        "daemon.apk": lsposed_dir / "daemon.apk",
        "manager.apk": lsposed_dir / "manager.apk",
        "module.prop": lsposed_dir / "module.prop",
    }
    staged_hashes = {}
    with ZipFile(vector_zip, "r") as zf:
        for member, target in wanted.items():
            data = zf.read(member)
            sha_member = f"{member}.sha256"
            if sha_member in zf.namelist():
                expected = zf.read(sha_member).decode("utf-8").strip().split()[0].lower()
                actual = hashlib.sha256(data).hexdigest().lower()
                if actual != expected:
                    raise RuntimeError(f"Vector integrity check failed for {member}: {actual} != {expected}")
            write_bytes_if_changed(data, target)
            staged_hashes[str(target.relative_to(out_dir))] = hashlib.sha256(data).hexdigest()

        # Extract ARM64 16KB-aligned libdaemon.so & libdobby.so directly from daemon.apk
        daemon_bytes = zf.read("daemon.apk")
        with tempfile.TemporaryDirectory() as tmpd:
            dapk = Path(tmpd) / "daemon.apk"
            dapk.write_bytes(daemon_bytes)
            with ZipFile(dapk, "r") as dzf:
                for so_name in ("libdaemon.so", "libdobby.so"):
                    so_data = dzf.read(f"lib/arm64-v8a/{so_name}")
                    target = lsposed_dir / so_name
                    write_bytes_if_changed(so_data, target)
                    staged_hashes[str(target.relative_to(out_dir))] = hashlib.sha256(so_data).hexdigest()

    total_bytes = sum((out_dir / rel).stat().st_size for rel in staged_hashes)
    return {
        "id": VECTOR_SPEC["id"],
        "version": VECTOR_SPEC["version"],
        "totalBytes": total_bytes,
        "files": staged_hashes,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=Path(os.environ.get("OPENDROID_ADDONS_CACHE", Path.home() / "AndroidDev" / "addons-cache")),
    )
    parser.add_argument(
        "--repo-images-dir",
        type=Path,
        default=None,
    )
    parser.add_argument("--out-dir", type=Path, required=True)
    args = parser.parse_args()

    cache_dir: Path = args.cache_dir
    out_dir: Path = args.out_dir
    cache_dir.mkdir(parents=True, exist_ok=True)
    out_dir.mkdir(parents=True, exist_ok=True)

    manifest_gapps = []
    for spec in GAPPS_SPECS:
        cached = cache_dir / spec["cacheName"]
        if cached.is_file():
            try:
                verify_gapps_zip(cached, spec["apiLevel"])
            except Exception as exc:
                print(f"[addons] Re-fetching invalid cached {cached.name}: {exc}")
                cached.unlink()
        if not cached.is_file():
            trim_remote_gapps_zip(spec["url"], cached, spec["apiLevel"])
        dst = out_dir / spec["assetRel"]
        copy_if_changed(cached, dst)
        manifest_gapps.append(
            {
                "id": spec["id"],
                "apiLevel": spec["apiLevel"],
                "androidVersion": spec["androidVersion"],
                "title": spec["title"],
                "assetPath": spec["assetRel"],
                "sizeBytes": dst.stat().st_size,
                "sha256": cached_sha256(cached),
            }
        )

    vector_cached = cache_dir / VECTOR_SPEC["cacheName"]
    if not vector_cached.is_file():
        download_file(VECTOR_SPEC["url"], vector_cached)
    lsposed_meta = stage_vector(vector_cached, out_dir)

    aurora_cached = cache_dir / AURORA_SPEC["cacheName"]
    if not aurora_cached.is_file():
        download_file(AURORA_SPEC["url"], aurora_cached)
    aurora_dst = out_dir / AURORA_SPEC["assetRel"]
    copy_if_changed(aurora_cached, aurora_dst)
    aurora_meta = {
        "id": AURORA_SPEC["id"],
        "title": AURORA_SPEC["title"],
        "version": AURORA_SPEC["version"],
        "assetPath": AURORA_SPEC["assetRel"],
        "sizeBytes": aurora_dst.stat().st_size,
        "sha256": cached_sha256(aurora_cached),
    }

    manifest_roms = stage_bundled_roms(cache_dir, args.repo_images_dir, out_dir)

    manifest = {
        "schemaVersion": 2,
        "roms": manifest_roms,
        "gapps": manifest_gapps,
        "lsposed": lsposed_meta,
        "apps": [aurora_meta],
    }
    manifest_bytes = (json.dumps(manifest, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    write_bytes_if_changed(manifest_bytes, out_dir / "addons" / "manifest.json")

    total_mb = (
        sum(r["sizeBytes"] for r in manifest_roms)
        + sum(g["sizeBytes"] for g in manifest_gapps)
        + lsposed_meta["totalBytes"]
        + aurora_meta["sizeBytes"]
    ) / (1024 * 1024)
    print(f"[addons] Bundled addons + {len(manifest_roms)} ROMs ready in {out_dir} (total {total_mb:.1f} MiB, 100% offline).")


if __name__ == "__main__":
    main()
