import unittest

from benchmark_pacing import display_stats, parse_completion, parse_cpu


class PaceTest(unittest.TestCase):
    def setUp(self):
        self.starts = [1000000000 + 16000000 * i for i in range(108)]
        self.log = "44.321 22 43 I OdPace  : done draws down=999 received=999999999 end=2800000000 starts="
        self.log += ",".join(str(x) for x in self.starts)

    def test_completion_requires_full_fresh_run(self):
        r = parse_completion(self.log, "draws")
        self.assertEqual(r["pid"], 22)
        with self.assertRaises(RuntimeError):
            parse_completion(self.log, "scroll")
        with self.assertRaises(ValueError):
            parse_completion(self.log.rsplit(",", 1)[0], "draws")
        with self.assertRaises(ValueError):
            parse_completion(self.log.replace("down=999", "down=1100"), "draws")

    def test_dropped_and_duplicate_presentation(self):
        r = parse_completion(self.log, "draws")
        log = "16666666\n0 9223372036854775807 0\n"
        log += "".join(f"1\t{x}\t1\n" for i, x in enumerate(self.starts) if i != 60)
        log += f"1 {self.starts[53]} 1\n"
        stats = display_stats(log, r)
        self.assertEqual(stats["present"]["count"], 94)
        self.assertEqual(stats["present"]["over25"], 1)
        self.assertEqual(stats["present"]["max_ms"], 32)
        self.assertEqual(stats["draw"]["count"], 95)
        with self.assertRaises(ValueError):
            display_stats("0 0 0\n", r)

    def test_cpu_ticks(self):
        line = "12 (test) worker) S " + " ".join(str(x) for x in range(4, 25))
        self.assertEqual(parse_cpu(line)[12], ("test) worker", 22, 29))


if __name__ == "__main__":
    unittest.main()
