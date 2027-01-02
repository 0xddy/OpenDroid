#!/usr/bin/env python3
"""Compare two builds using a running debug guest. No installation or setup changes.

Pass --probe-tap X Y only with the guest Probe GLES button at that host
coordinate. Verify the foreground before each series. Run once per build.
"""
import argparse
import json
import math
import re
import shlex
import statistics
import subprocess
import time
from pathlib import Path


def summary(samples):
    return {"n": len(samples), "p50_ms": round(statistics.median(samples), 2),
            "p95_ms": sorted(samples)[math.ceil(len(samples) * 0.95) - 1]}


STAGES = ("queue", "egl", "setup", "draw", "read", "verify", "release")


def probe_result(log, stamp, busy, require_timing=False):
    # Match by process and worker thread. A prior tap's successful check
    # must never satisfy a later tap, even if the renderer is identical.
    timings = {}
    for line in log.splitlines():
        fields = line.split(None, 5)
        if len(fields) != 6 or fields[4] not in ("GraphicsTiming:", "GraphicsProbe:"):
            continue
        clock, pid, tid, _, tag, value = fields
        if float(clock) * 1000 < stamp:
            continue
        if tag == "GraphicsTiming:":
            timings[pid, tid] = dict((k, int(v)) for k, v in re.findall(r"(\w+)_us=(\d+)", value))
            continue
        if "12/12" not in value or "GFXStream" not in value:
            continue
        row = {"busy": busy, "result_ms": round(float(clock) * 1000) - stamp, "renderer": value.strip()}
        timing = timings.get((pid, tid))
        if timing is not None:
            required = set(STAGES) | {"total", "first_draw", "first_read", "cpu"}
            if not required.issubset(timing) or not (
                0 <= timing["total"] - sum(timing[k] for k in STAGES) < len(STAGES)
                and timing["first_draw"] <= timing["draw"] and timing["first_read"] <= timing["read"]
            ):
                raise RuntimeError("Invalid GraphicsTiming breakdown")
            row["timing_us"] = timing
        elif require_timing:
            raise RuntimeError("No matching timing record. Install the instrumented Probe")
        return row
    raise RuntimeError("No fresh GFXStream 12/12 readback. Check the button position and logs")


class Device:
    def __init__(self, serial, instance):
        self.adb = ["adb", "-s", serial, "shell", "-T"]
        apk = self.shell("pm path io.opendroid.app").splitlines()[0].split(":", 1)[1]
        lib = apk.rsplit("/", 1)[0] + "/lib/arm64/libvine_helper.so"
        self.helper = ("run-as io.opendroid.app " + shlex.quote(lib) +
                       " --send /data/user/0/io.opendroid.app/files/opendroid-rootless.sock ")
        self.execute = f"exec {instance} 5000 /system/bin/"
        self.ping = f"agent {instance} 1500 ping"
        if not self.shell(self.helper + "status " + instance).startswith("state=running"):
            raise RuntimeError("Start the selected guest first")

    def shell(self, cmd):
        return subprocess.check_output(self.adb + [cmd], timeout=20, text=True).strip()

    def guest(self, cmd):
        text = self.shell(self.helper + self.execute + cmd)
        if not text.startswith("exit=0"):
            raise RuntimeError("Guest command failed: " + cmd)
        return text

    def overlap(self, duration, lead):
        child = subprocess.Popen(self.adb + [self.helper + self.execute + f"sleep {duration}"],
                                 stdout=subprocess.PIPE, text=True)
        time.sleep(lead)
        if child.poll() is not None:
            raise RuntimeError("No overlap with slow command")
        return child

    @staticmethod
    def reap(child):
        if not child.communicate(timeout=8)[0].startswith("exit=0") or child.returncode:
            raise RuntimeError("Slow command failed")

    def control(self):
        def ping():
            start = time.perf_counter()
            if self.shell(self.helper + self.ping) != "ok":
                raise RuntimeError("No ping reply")
            return round(1000 * (time.perf_counter() - start), 2)

        for _ in range(3):
            ping()
        samples = {"idle_ping": [], "guest_true": [], "overlap_ping": [], "guest_sleep": []}
        for _ in range(24):
            samples["idle_ping"].append(ping())
            start = time.perf_counter()
            self.guest("true")
            samples["guest_true"].append(round(1000 * (time.perf_counter() - start), 2))
            start = time.perf_counter()
            child = self.overlap(0.35, 0.08)
            try:
                samples["overlap_ping"].append(ping())
            finally:
                self.reap(child)
            samples["guest_sleep"].append(round(1000 * (time.perf_counter() - start), 2))
        return samples

    def probe(self, x, y, pairs=12, require_timing=False):
        def check_focus():
            host = self.shell("dumpsys activity activities | grep topResumedActivity")
            focus = self.guest("dumpsys window")
            if "io.opendroid.app/" not in host or not any(
                    "mCurrentFocus=" in line and "io.opendroid.probe/" in line for line in focus.splitlines()):
                raise RuntimeError("Bring OpenDroid and the guest Probe to the foreground")

        check_focus()
        rows = []
        for i in range(2 * (pairs + 1)):
            check_focus()
            child = self.overlap(0.50, 0.15) if i % 2 else None
            try:
                stamp = int(self.shell(f"date +%s%3N; input tap {x} {y}").splitlines()[0])
            finally:
                if child:
                    self.reap(child)
            time.sleep(0.22 if child else 0.55)
            log = self.guest("logcat -d -v epoch -s GraphicsProbe:I GraphicsTiming:I")
            rows.append(probe_result(log, stamp, bool(child), require_timing))
        return rows[2:]  # one warm-up pair


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--instance", required=True)
    parser.add_argument("--probe-tap", type=int, nargs=2, metavar=("X", "Y"))
    parser.add_argument("--pairs", type=int, default=12, help="Measured pairs after one warm-up pair")
    parser.add_argument("--graphics-only", action="store_true", help="Skip the helper control benchmark")
    parser.add_argument("--require-timing", action="store_true", help="Require matching per-stage Probe timings")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.pairs < 1 or ((args.require_timing or args.graphics_only) and not args.probe_tap):
        parser.error("Use at least one pair and supply --probe-tap for graphics measurements")
    if not re.fullmatch(r"od-[0-9a-f]{8}", args.instance):
        parser.error("Expected an OpenDroid instance id")
    device = Device(args.serial, args.instance)
    result = {}
    if args.probe_tap:
        rows = device.probe(*args.probe_tap, pairs=args.pairs, require_timing=args.require_timing)
        result["probe"] = rows
        for busy in (False, True):
            print("overlap_probe" if busy else "idle_probe", summary([r["result_ms"] for r in rows if r["busy"] == busy]))
    if not args.graphics_only:
        result["control"] = device.control()
        for name, samples in result["control"].items():
            print(name, summary(samples))
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
