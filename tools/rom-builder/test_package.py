#!/usr/bin/env python3
"""Exercise the actual ext4 reader, ELF gate and ZIP64 writer on small, synthetic partitions."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from configure import configure
from package import CRITICAL, compile_reader, guest_file, package

SDK = Path(os.environ.get("ANDROID_HOME", ""))
NDK = SDK / "ndk/27.3.13750724/toolchains/llvm/prebuilt"


def arm64(align=16384, machine=183):
    header = struct.pack("<16sHHIQQQIHHHHHH", b"\x7fELF\x02\x01\x01", 3, machine, 1, 120, 64,
                         0, 0, 64, 56, 1, 64, 0, 0)
    return header + struct.pack("<II6Q", 1, 5, 0, 0, 0, 124, 124, align) + bytes.fromhex("c0035fd6")


def ext4(root, image):
    tool = Path(shutil.which("mke2fs") or SDK / "platform-tools/mke2fs")
    env = os.environ.copy()
    if tool.with_suffix(".conf").exists():
        env["MKE2FS_CONFIG"] = str(tool.with_suffix(".conf"))
    subprocess.run([tool, "-q", "-F", "-t", "ext4", "-I", "256", "-O", "^has_journal",
                    "-b", "4096", "-d", root, image, "1024"], env=env, check=True, stdout=subprocess.DEVNULL)


class RomTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.reader = compile_reader(Path(tmp.name))
        cls.readelf = next(NDK.glob("*/bin/llvm-readelf"), shutil.which("llvm-readelf") or shutil.which("readelf"))
        if not cls.readelf:
            raise RuntimeError("need NDK llvm-readelf or system readelf")

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.out = self.base / "result.vrom"
        self.root = self.base / "source"
        self.files = {}
        for name in CRITICAL:
            location = name if not name.startswith("apex/") else "system/" + name
            if name == "system/bin/linker64":
                location = "system/apex/com.android.runtime/bin/linker64"
            path = self.root / location
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(arm64())
            path.chmod(0o755)
            self.files[name] = path
        (self.root / "system/bin/linker64").symlink_to("/apex/com.android.runtime/bin/linker64")
        self.props = self.root / "system/build.prop"
        self.props.write_text("ro.build.version.sdk=36\nro.build.version.release=16\n")
        (self.base / "vendor").mkdir()
        ext4(self.base / "vendor", self.base / "vendor.img")

    def pack(self, api=36):
        ext4(self.root, self.base / "system.img")
        with tempfile.TemporaryDirectory(dir=self.base) as td:
            package(self.base, self.out, api, self.readelf, Path(td), self.reader)

    def test_dual_page_zip(self):
        for api in [35, 36]:
            with self.subTest(api=api):
                self.out = self.base / f"android-{api}.vrom"
                self.props.write_text(f"ro.build.version.sdk={api}\nro.build.version.release={api-20}\n")
                # Trigger both ZIP64 directories on a small fixture, including the central directory.
                with patch("zipfile.ZIP64_LIMIT", 1024):
                    self.pack(api)
                with ZipFile(self.out) as archive:
                    self.assertEqual(sorted(archive.namelist()), ["manifest.json", "system.img", "vendor.img"])
                    data = json.loads(archive.read("manifest.json"))
                    self.assertEqual(data["pageSizes"], [4096, 16384])
                    self.assertEqual(data["apiLevel"], api)
                    self.assertEqual(data["androidVersion"], str(api - 20))
                    self.assertEqual(data["supportedAbis"], ["arm64-v8a"])
                    self.assertEqual(data["kind"], "waydroid")
                    for image in ["system.img", "vendor.img"]:
                        original = (self.base / image).read_bytes()
                        self.assertEqual(archive.read(image), original)
                        self.assertEqual(data["sha256"][image], hashlib.sha256(original).hexdigest())
                        self.assertGreaterEqual(archive.getinfo(image).extract_version, 45)
                self.out.unlink()

    def test_one_misaligned_load_blocks_each_critical_file(self):
        for name, path in self.files.items():
            with self.subTest(name=name):
                path.write_bytes(arm64(4096))
                with self.assertRaisesRegex(SystemExit, "PT_LOAD"):
                    self.pack()
                self.assertFalse(self.out.exists())
                path.write_bytes(arm64())

    def test_wrong_arch_and_version(self):
        with self.assertRaisesRegex(ValueError, "build.prop"):
            self.pack(35)
        self.files["system/bin/init"].write_bytes(arm64(machine=62))
        with self.assertRaisesRegex(ValueError, "ARM64"):
            self.pack()
        self.assertFalse(self.out.exists())

    def test_missing_elf_and_existing_output(self):
        self.files["apex/com.android.art/lib64/libart.so"].unlink()
        with self.assertRaisesRegex(ValueError, "libart"):
            self.pack()
        self.out.write_bytes(b"keep")
        with self.assertRaises(FileExistsError):
            self.pack()
        self.assertEqual(self.out.read_bytes(), b"keep")

    def test_links_never_resolve_on_host(self):
        alias = self.root / "alias"
        for target in ["/bin/sh", "../outside", "/alias"]:
            alias.symlink_to(target)
            with self.assertRaises(ValueError):
                guest_file(self.root, "alias")
            alias.unlink()

    def test_board_overrides_and_vanilla(self):
        board, product = self.base / "board.mk", self.base / "product.mk"
        for conditional in [False, True]:
            board.write_text("BOARD_SYSTEMIMAGE_FILE_SYSTEM_TYPE := erofs\n")
            gapps = "$(call inherit-product, vendor/gapps/arm64/arm64-vendor.mk)\n"
            product.write_text("PRODUCT_NAME := lineage_waydroid_arm64_only\n" +
                               ("ifeq ($(ANDROID_USE_GAPPS),true)\n" + gapps + "endif\n" if conditional else gapps))
            configure(product, board)
            self.assertNotIn("vendor/gapps/", product.read_text())
            self.assertIn("PRODUCT_MAX_PAGE_SIZE_SUPPORTED := 16384", product.read_text())
            self.assertIn("PRODUCT_NO_BIONIC_PAGE_SIZE_MACRO := true", product.read_text())
            self.assertIn("BOARD_SYSTEMIMAGE_FILE_SYSTEM_TYPE := ext4", board.read_text())


if __name__ == "__main__":
    unittest.main()
