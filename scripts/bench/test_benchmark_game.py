import unittest

from benchmark_game import APP, counters, frames
from summarize_game import HWC, report, samples


class GameTimingTest(unittest.TestCase):
    def test_physical_timestamps_only(self):
        self.assertEqual(frames("16666666\n1 30 31\n2 0 0\n3 9223372036854775807 0\n"
                                "4 20 28\n5 20 29\n"), [20, 30])

    def test_counters_are_uid_scoped_and_current(self):
        sample = f"""topResumedActivity=ActivityRecord{{abc u0 {APP}/.MainActivity}}
Thermal Status: 1
Temperature{{mValue=39, mType=3, mName=skin, mStatus=0}}
Current temperatures from HAL:
Temperature{{mValue=36.1, mType=3, mName=skin, mStatus=0}}
temperature: 310
420000 1000000
u0_a5 12 1:02:03.45 99 {APP}
system 13 0:50.00 87 surfaceflinger
u0_a5 14 0:01.23 50 surfaceflinger
"""
        result = counters(sample, APP)
        self.assertEqual(result["temp"], {"skin": 36.1})
        self.assertEqual(result["battery"], 31)
        self.assertEqual(result["gpu"], [420000, 1000000])
        self.assertEqual(result["thermal"], 1)
        self.assertEqual(result["cpu"], {"12": [APP, 3723450, 99], "14": ["surfaceflinger", 1230, 50]})
        with self.assertRaises(RuntimeError):
            counters(sample, "other.package")

    def test_intervals_use_physical_time_and_cpu_uses_observation_time(self):
        def row(i, times):
            return dict(sec=i, t=i+.2, presented=times, temp={"skin": 33+i}, thermal=0,
                        gpu=None, cpu={"2": [HWC, 1500*i, 1], "3": ["surfaceflinger", 300*i, 2]})
        a = row(0, [1])
        a["cpu"]["4"] = ["exited", 1234, 1]
        b = row(1, [])
        b["cpu"]["4"] = ["new", 12345, 1]
        c = row(2, [25_000_001, 75_000_001, 150_000_001])
        r = report([a, b, c])
        self.assertEqual((r["fps"], r["frames"], r["p99_ms"]), (20, 3, 75))
        self.assertEqual((r["p50_ms"], r["gt50_seconds"]), (50, 0.075))
        self.assertEqual((r["gt25_pct"], r["gt50_pct"]), (66.67, 33.33))
        self.assertEqual(r["longest_gt25"], 2)
        self.assertEqual((r["cpu_pct"], r["sf_pct"], r["hwc_pct"]), (180, 30, 150))
        self.assertEqual((r["cpu_ms_per_frame"], r["sf_ms_per_frame"],
                          r["hwc_ms_per_frame"]), (1200, 200, 1000))
        self.assertIsNone(r["gpu_pct"])
        self.assertEqual(r["skin_peak"], 35)
        compact = list(samples("test", [a, b, c]))
        self.assertEqual([x["intervals_ns"] for x in compact], ["", "", "25000000 50000000 75000000"])
        self.assertEqual([x["cpu_ms"] for x in compact], [0, 1800, 1800])
        with self.assertRaises(ValueError):
            report([a, c])
        with self.assertRaises(ValueError):
            report([a, row(1, [1, 2])])
        with self.assertRaises(ValueError):
            report([a, b])


if __name__ == "__main__":
    unittest.main()
