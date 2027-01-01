#!/usr/bin/env python3
"""Summarize benchmark_game.py captures, including display stalls and per-UID CPU."""
import argparse
import csv
import json
import math
from pathlib import Path
import sys

HWC = "android.hardware.graphics.composer@2.1-service"


def blocks(rows):
    """Partition at counter boundaries. Share the endpoint but count each interval once."""
    last = None
    for i, row in enumerate(rows):
        if i != row["sec"] or (i and row["t"] <= rows[i - 1]["t"]):
            raise ValueError("Missing or out-of-order sample")
        if "cpu" in row:
            if last is not None:
                yield rows[last:i + 1]
            last = i
    if last is None or last == 0 or last != len(rows) - 1 or "cpu" not in rows[0]:
        raise ValueError("Incomplete counter window")


def cpu_times(before, after):
    """Count CPU milliseconds only for processes seen at both endpoints."""
    names = {}
    for pid, (name, ticks, _) in before.items():
        sample = after.get(pid)
        if sample and sample[0] == name and sample[1] >= ticks:
            names[name] = names.get(name, 0) + sample[1] - ticks
    return names


def samples(run, rows):
    """Export relative intervals and aggregate counters without device PIDs or absolute times."""
    previous = None
    last = None
    gaps = []
    for row in rows:
        for t in row["presented"]:
            if last is not None:
                gaps.append(t - last)
            last = t
        if "cpu" not in row:
            continue
        cpu = cpu_times(previous or {}, row["cpu"])
        previous = row["cpu"]
        busy, period = row["gpu"] or (None, None)
        sample = dict(run=run, sec=row["sec"], elapsed_s=row["t"], cpu_ms=sum(cpu.values()),
                      sf_ms=cpu.get("surfaceflinger", 0), hwc_ms=cpu.get(HWC, 0),
                      kumquat_ms=cpu.get("libvine_kumquat.so", 0), gpu_busy=busy,
                      gpu_period=period, thermal=row["thermal"])
        for sensor in ("skin", "battery", "CPU", "GPU"):
            sample[sensor] = max((v for k, v in row["temp"].items() if k.startswith(sensor)),
                                 default=None)
        sample["intervals_ns"] = " ".join(map(str, gaps))
        yield sample
        gaps = []


def report(rows):
    names = {}
    for block in blocks(rows):
        for name, delta in cpu_times(block[0]["cpu"], block[-1]["cpu"]).items():
            names[name] = names.get(name, 0) + delta
    elapsed = rows[-1]["t"] - rows[0]["t"]
    timestamps = [t for row in rows for t in row["presented"]]
    gaps = [b - a for a, b in zip(timestamps, timestamps[1:])]
    if not gaps or min(gaps) <= 0:
        raise ValueError("Expected consecutive physical presentation timestamps")
    ordered = sorted(gaps)
    streak = worst = 0
    for gap in gaps:
        streak = streak + 1 if gap > 25_000_000 else 0
        worst = max(worst, streak)

    def percentile(q):
        return ordered[math.ceil(q * len(gaps)) - 1] / 1e6

    samples = [r for r in rows if "cpu" in r]
    busy = [r["gpu"] for r in samples if r["gpu"] and r["gpu"][1]]
    # A few very slow intervals can account for much more of the race than
    # their share of frame count. Keep both measures, with strict thresholds.
    duration = sum(gaps)
    result = dict(seconds=elapsed, frames=len(gaps), fps=1e9 * len(gaps) / duration,
                  p50_ms=percentile(.5),
                  p95_ms=percentile(.95), p99_ms=percentile(.99), max_ms=max(gaps) / 1e6,
                  gt25_pct=100 * sum(n > 25_000_000 for n in gaps) / len(gaps),
                  gt50_pct=100 * sum(n > 50_000_000 for n in gaps) / len(gaps),
                  gt50_seconds=sum(n for n in gaps if n > 50_000_000) / 1e9,
                  longest_gt25=worst,
                  gpu_pct=100 * sum(b for b, _ in busy) / sum(t for _, t in busy) if busy else None,
                  max_thermal=max(r["thermal"] for r in samples))
    for label, ms in (("cpu", sum(names.values())), ("sf", names.get("surfaceflinger", 0)),
                      ("hwc", names.get(HWC, 0)), ("kumquat", names.get("libvine_kumquat.so", 0))):
        result[label + "_pct"] = ms / (10 * elapsed)
        result[label + "_ms_per_frame"] = ms / len(gaps)
    for sensor in ("skin", "battery", "CPU", "GPU"):
        temps = [max((v for key, v in r["temp"].items() if key.startswith(sensor)), default=None)
                 for r in samples]
        valid = [v for v in temps if v is not None]
        result.update({sensor + "_start": temps[0], sensor + "_end": temps[-1],
                       sensor + "_peak": max(valid) if valid else None})
    return {k: round(v, 3 if k == "gt50_seconds" else 2) if isinstance(v, float) else v
            for k, v in result.items()}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", nargs="+", type=Path)
    parser.add_argument("--samples", action="store_true", help="emit timing intervals and counters")
    args = parser.parse_args()
    writer = None
    for path in args.files:
        capture = [json.loads(line) for line in path.read_text().splitlines()]
        summary = report(capture)
        records = samples(path.stem, capture) if args.samples else [dict(run=path.stem, **summary)]
        for row in records:
            if writer is None:
                writer = csv.DictWriter(sys.stdout, fieldnames=row.keys(), lineterminator="\n")
                writer.writeheader()
            writer.writerow(row)
