"""Source and cached ROMs must agree with the app's page-size rules."""
import json
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from prepare_bundled_addons import inspect_cached_vrom, optimize_vrom_to_cache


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
