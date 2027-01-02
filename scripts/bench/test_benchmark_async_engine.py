import unittest

from benchmark_async_engine import probe_result


class ProbeResultTest(unittest.TestCase):
    timing = (
        "1.125 100 201 I GraphicsTiming: queue_us=1 egl_us=2 setup_us=3 draw_us=4 "
        "read_us=5 verify_us=6 release_us=7 total_us=30 cpu_us=15 first_draw_us=3 first_read_us=2"
    )
    result = "1.125 100 201 I GraphicsProbe: 12/12 帧 · ANGLE (Virtio-GPU GFXStream)"

    def test_pairs_worker_and_ignores_older_taps(self):
        log = "\n".join([self.result.replace("1.125", "0.125"), self.timing, self.result])
        parsed = probe_result(log, 1000, True, True)
        self.assertEqual(parsed["result_ms"], 125)
        self.assertEqual(parsed["timing_us"]["read"], 5)
        self.assertTrue(parsed["busy"])

    def test_requires_same_worker_and_consistent_stages(self):
        for timing in (self.timing.replace("201 I", "101 I"), self.timing.replace("total_us=30", "total_us=72")):
            with self.assertRaises(RuntimeError):
                probe_result(timing + "\n" + self.result, 1000, False, True)

    def test_old_probe_is_supported_but_never_reuses_stale_results(self):
        self.assertNotIn("timing_us", probe_result(self.result, 1000, False))
        with self.assertRaises(RuntimeError):
            probe_result(self.result, 1300, False)
        with self.assertRaises(RuntimeError):
            probe_result(self.result.replace("12/12", "10/12"), 1000, False)


if __name__ == "__main__":
    unittest.main()
