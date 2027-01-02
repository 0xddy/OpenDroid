#!/usr/bin/env python3
import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from benchmark_3d import (
    build_comparison,
    format_comparison_markdown,
    format_single_markdown,
    parse_summary_from_log,
)


class Benchmark3DTest(unittest.TestCase):
    def _sample_results(self, scale=1.0, hw=True):
        return [
            {
                "ok": True,
                "api": "cpu",
                "scene": "cpu_single",
                "offscreen": True,
                "renderer": "CPU (1 threads)",
                "hardware_gpu": True,
                "fps": round(100.0 * scale, 2),
                "p99_ms": 0.0,
                "one_pct_low_fps": 0.0,
                "primary_value": round(100.0 * scale, 2),
                "primary_unit": "work/s",
                "secondary_value": 250.0,
                "secondary_unit": "units",
                "tertiary_value": 0.0,
                "tertiary_unit": "",
                "score": int(5000 * scale),
                "pixel_ok": True,
            },
            {
                "ok": True,
                "api": "gles3",
                "scene": "pbr_offscreen",
                "width": 2560,
                "height": 1440,
                "offscreen": True,
                "renderer": "Adreno (TM) 650",
                "hardware_gpu": hw,
                "fps": round(25.0 * scale, 2),
                "p99_ms": round(44.0 / scale, 2),
                "one_pct_low_fps": round(22.0 * scale, 2),
                "draw_calls": 152,
                "triangles": 220000,
                "score": int(5500 * scale),
                "pixel_ok": True,
            },
            {
                "ok": True,
                "api": "vulkan",
                "scene": "draw_storm",
                "width": 1280,
                "height": 720,
                "offscreen": True,
                "renderer": "Adreno (TM) 650",
                "hardware_gpu": hw,
                "fps": round(80.0 * scale, 2),
                "p99_ms": round(14.0 / scale, 2),
                "one_pct_low_fps": round(70.0 * scale, 2),
                "draw_calls": 2001,
                "triangles": 340000,
                "score": int(8000 * scale),
                "pixel_ok": True,
            },
        ]

    def _sample_header(self, run_id, scale=1.0, hw=True):
        return {
            "run_id": run_id,
            "device_model": "OPPO PDHM00",
            "android_api": 33,
            "cpu_score": int(5000 * scale),
            "gles_score": int(5500 * scale),
            "vulkan_score": int(8000 * scale),
            "overall_score": int(6036 * scale),
            "all_verified": hw,
            "result_count": 3,
        }

    def test_parse_summary_reconstructs_results_from_per_line_records(self):
        old_res = self._sample_results(scale=0.5)
        new_res = self._sample_results(scale=1.0)
        lines = [f"01-02 14:20:01.000 100 100 I OdBench3D: RESULT old-run {json.dumps(r)}" for r in old_res]
        lines.append(f"01-02 14:20:05.000 100 100 I OdBench3D: SUMMARY {json.dumps(self._sample_header('old-run', 0.5))}")
        lines += [f"01-02 14:20:10.000 101 101 I OdBench3D: RESULT new-run {json.dumps(r)}" for r in new_res]
        lines.append(f"01-02 14:20:20.000 101 101 I OdBench3D: SUMMARY {json.dumps(self._sample_header('new-run', 1.0))}")

        parsed = parse_summary_from_log("\n".join(lines), "new-run")
        self.assertIsNotNone(parsed)
        self.assertEqual(parsed["run_id"], "new-run")
        self.assertEqual(parsed["cpu_score"], 5000)
        self.assertEqual(len(parsed["results"]), 3)
        self.assertEqual(parsed["results"][0]["scene"], "cpu_single")
        self.assertIsNone(parse_summary_from_log("\n".join(lines), "missing-run"))

    def test_comparison_and_markdown_formatting_for_cpu_and_gpu(self):
        host = dict(self._sample_header("host-1", 1.0), results=self._sample_results(1.0))
        guest = dict(self._sample_header("guest-1", 0.8), results=self._sample_results(0.8))
        comp = build_comparison(host, guest)
        self.assertEqual(comp["cpu_retention_pct"], 80.0)
        self.assertEqual(comp["gles_retention_pct"], 80.0)
        self.assertEqual(comp["vulkan_retention_pct"], 80.0)
        self.assertEqual(len(comp["rows"]), 3)
        self.assertTrue(comp["rows"][0]["is_cpu"])
        self.assertEqual(comp["rows"][0]["retention_pct"], 80.0)

        md = format_comparison_markdown(comp, host, guest)
        self.assertIn("**80.0%**", md)
        self.assertIn("`cpu_single`", md)
        self.assertIn("`pbr_offscreen`", md)
        single = format_single_markdown("Host", host)
        self.assertIn("work/s", single)
        self.assertIn("Adreno (TM) 650", single)


if __name__ == "__main__":
    unittest.main()
