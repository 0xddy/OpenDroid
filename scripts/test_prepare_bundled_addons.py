"""Source and cached ROMs must agree with the app's page-size rules."""
import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from prepare_bundled_addons import (
    BUNDLED_ROM_SPECS, inspect_bundled_rom, inspect_cached_vrom, optimize_vrom_to_cache, stage_bundled_roms,
)
from verify_bundled_roms import verify_apk


class BundledPageSizesTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.rom = Path(tmp.name) / "image.vrom"

    def write_rom(self, **fields):
        with ZipFile(self.rom, "w") as zf:
            zf.writestr("manifest.json", json.dumps(dict(kind="waydroid", apiLevel=36, **fields)))
            zf.writestr("system.img", b"image")

    def test_only_absent_field_defaults_to_4k(self):
        self.write_rom()
        self.assertEqual([4096], inspect_cached_vrom(self.rom, 36)[0]["pageSizes"])
        for pages in ([4096], [16384], [16384, 4096]):
            self.write_rom(pageSizes=pages)
            self.assertEqual(pages, inspect_cached_vrom(self.rom, 36)[0]["pageSizes"])

    def test_requires_both_clean_images_even_for_an_empty_cache(self):
        with self.assertRaisesRegex(RuntimeError, "Required VROM"):
            stage_bundled_roms(self.rom.parent, None, self.rom.parent / "out")
        self.write_rom(pageSizes=[4096, 16384], displayName="Android 16 GApps")
        spec = next(s for s in BUNDLED_ROM_SPECS if s["expectedApi"] == 36)
        with self.assertRaisesRegex(RuntimeError, "optional services"):
            inspect_bundled_rom(self.rom, spec)
        self.write_rom(pageSizes=[4096, 16384])
        with self.assertRaisesRegex(RuntimeError, "vendor.img"):
            inspect_bundled_rom(self.rom, spec)

    def test_apk_requires_the_entire_payload_of_each_vrom(self):
        cache = self.rom.parent / "roms"
        cache.mkdir()
        for spec in BUNDLED_ROM_SPECS:
            partitions = {"system.img": b"system", "vendor.img": b"vendor"}
            manifest = dict(kind="waydroid", apiLevel=spec["expectedApi"], pageSizes=spec["expectedPages"],
                            sha256={k: hashlib.sha256(v).hexdigest() for k, v in partitions.items()})
            with ZipFile(cache / spec["fileName"], "w") as rom:
                rom.writestr("manifest.json", json.dumps(manifest))
                for name, data in partitions.items():
                    rom.writestr(name, data)
        out = self.rom.parent / "out"
        entries = stage_bundled_roms(self.rom.parent, None, out)
        self.assertEqual({33, 36}, {entry["apiLevel"] for entry in entries})
        apk = self.rom.with_suffix(".apk")
        for mode in ("valid", "missing", "short", "corrupt"):
            with ZipFile(apk, "w") as zf:
                zf.writestr("assets/addons/manifest.json", json.dumps({"roms": entries}))
                for entry in entries:
                    payload = (out / entry["assetPath"]).read_bytes()
                    if entry["apiLevel"] == 33:
                        if mode == "missing":
                            continue
                        if mode == "short":
                            payload = payload[:-1]
                        if mode == "corrupt":
                            payload = b"!" + payload[1:]
                    zf.writestr("assets/" + entry["assetPath"], payload)
            if mode == "valid":
                verify_apk(apk)
            else:
                with self.subTest(mode=mode), self.assertRaises(ValueError):
                    verify_apk(apk)

    def test_invalid_source_and_cache_are_rejected_before_publication(self):
        dest = self.rom.with_name("cached.vrom")
        dest.write_bytes(b"previous")
        for pages in (None, [], 4096, [4096, 4096], [16384, 0], [8192], ["4096"], [4096.0]):
            with self.subTest(pages=pages):
                self.write_rom(pageSizes=pages)
                with self.assertRaisesRegex(RuntimeError, "pageSizes"):
                    inspect_cached_vrom(self.rom, 36)
                with self.assertRaisesRegex(RuntimeError, "pageSizes"):
                    optimize_vrom_to_cache(self.rom, dest, 36)
                self.assertEqual(b"previous", dest.read_bytes())


if __name__ == "__main__":
    unittest.main()
