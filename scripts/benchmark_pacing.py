#!/usr/bin/env python3
"""Measure real display intervals for the debug Probe on Android or in a running guest."""
import argparse
import json
import math
import re
import shlex
import statistics
import subprocess
import struct
import time
from pathlib import Path

from benchmark_async_engine import Device

PROBE = "io.opendroid.probe"
HOST = "io.opendroid.app"
ACTIVITY = PROBE + "/.PaceActivity"
SCENES = ("scroll", "spheres", "draws")


def parse_completion(log, scene):
    match = re.search(r"(\d+)\s+\d+\s+I OdPace\s*:\s*done (\w+) down=(\d+) received=(\d+) "
                      r"end=(\d+) starts=([\d,]+)", log)
    if not match or match[2] != scene:
        raise RuntimeError("Missing or unexpected completion: " + log[-220:])
    pid, down, received, end = (int(match[k]) for k in (1, 3, 4, 5))
    starts = [int(x) for x in match[6].split(",")]
    if (len(starts) != 108 or starts != sorted(set(starts)) or
            not down * 1000000 <= received <= starts[0] < starts[-1] <= end):
        raise ValueError("Malformed Probe timestamps")
    return dict(pid=pid, down=down, received=received, end=end, starts=starts)


def interval_stats(frames):
    gaps = [(b - a) / 1e6 for a, b in zip(frames, frames[1:])]
    return dict(fps=round(1000 / statistics.mean(gaps), 2), count=len(gaps),
                p95_ms=round(sorted(gaps)[math.ceil(len(gaps) * .95) - 1], 2),
                max_ms=round(max(gaps), 2), over25=sum(x > 25 for x in gaps),
                over50=sum(x > 50 for x in gaps))


def display_stats(latency, result):
    starts = result["starts"]
    # SurfaceFlinger may include records from the launch transition and a pending fence.
    times = {int(b) for _, b, _ in re.findall(r"(?m)^([0-9]+)\s+([0-9]+)\s+([0-9]+)$", latency)
             if starts[0] <= int(b) < result["end"] + 500000000}
    # Trim the startup burst and tail drain on the producer's monotonic clock.
    visible = [x for x in sorted(times) if starts[8] <= x <= starts[-5]]
    if len(visible) < 10:
        raise ValueError("Too few layer presentation timestamps")
    return dict(draw=interval_stats(starts[8:-4]), present=interval_stats(visible),
                visible_ns=visible, first_ms=round((min(times) - result["received"]) / 1e6, 2))


def parse_cpu(text):
    stats = {}
    for line in text.splitlines():
        p = re.fullmatch(r"(\d+) \((.*)\) (.*)", line)
        if p:
            fields = p[3].split()
            stats[int(p[1])] = (p[2], int(fields[19]), int(fields[11]) + int(fields[12]))
    return stats


class Pacing:
    def __init__(self, serial, instance):
        self.adb = ["adb", "-s", serial, "shell", "-T"]
        self.guest = Device(serial, instance) if instance else None
        self.package = HOST if instance else PROBE
        self.hz = int(self.shell("getconf CLK_TCK"))
        size = re.findall(r"(\d+)x(\d+)", self.shell("wm size"))[-1]
        self.tap = "input tap %d %d" % tuple(int(x) // 2 for x in size)

    def shell(self, command):
        return subprocess.check_output(self.adb + [command], text=True, timeout=30).strip()

    def target(self, command):
        if not self.guest:
            return self.shell(command)
        cmd = self.guest.execute.replace(" 5000 ", " 18000 ") + command
        output = self.shell(self.guest.helper + cmd)
        if not output.startswith("exit=0"):
            raise RuntimeError(output[-400:])
        return output

    def foreground(self):
        if self.package + "/" not in self.shell("dumpsys activity activities | grep topResumedActivity"):
            raise RuntimeError("Wrong host foreground package")
        focus = self.target("dumpsys window") if self.guest else self.shell("dumpsys window | grep mCurrentFocus")
        if not re.search(r"mCurrentFocus=.*io\.opendroid\.probe/.*PaceActivity", focus):
            raise RuntimeError("PaceActivity must be focused")

    def layer(self, scene):
        layers = self.shell("dumpsys SurfaceFlinger --list").splitlines()
        if self.guest:
            candidates = [x for x in layers if x.startswith("wayondroid-gpu#")]
            if candidates:
                if len(candidates) != 1:
                    raise RuntimeError("Ambiguous GPU layers")
                return candidates[0]
        if self.guest or scene != "scroll":
            names = [x for x in layers if x.startswith("SurfaceView[" + self.package) and "(BLAST)" in x]
        else:
            names = [x for x in layers if x.startswith(PROBE + "/") and "PaceActivity#" in x]
        if len(names) != 1:
            raise RuntimeError("Ambiguous display layer: " + str(names))
        return names[0]

    def processes(self):
        rows = [x.split() for x in self.shell("ps -A -o USER,PID,NAME").splitlines()]
        uid, = [x[0] for x in rows if x[-1] == self.package]
        return " ".join("/proc/" + x[1] + "/stat" for x in rows if x[0] == uid and x[1].isdigit())

    def cpu(self, paths):
        return parse_cpu(self.shell("run-as " + self.package + " cat " + paths + " 2>/dev/null || true"))

    def snapshot(self, instance):
        paths = self.processes()
        data = subprocess.check_output([
            *self.adb[:-2], "exec-out", "run-as", HOST, "head", "-c64",
            f"files/instances/{instance}/shared/vinefb",
        ], timeout=10)
        return dict(t=time.monotonic(), frame=struct.unpack("<16I", data), cpu=self.cpu(paths), hz=self.hz)

    def measure(self, scene):
        self.foreground()
        layer = self.layer(scene)
        paths = self.processes()
        before = self.cpu(paths)
        stamp = self.shell("date +%s.%3N; " + self.tap).splitlines()[0]
        log = self.target("logcat -v epoch -m 1 -T " + stamp + " -s OdPace:I")
        row = parse_completion(log, scene)
        after = self.cpu(paths)
        if row["pid"] not in before or row["pid"] not in after:
            raise RuntimeError("Cannot read Probe CPU time")
        row["cpu_ms"] = {}
        for pid, (name, born, ticks) in before.items():
            if pid not in after or after[pid][1] != born:
                continue
            key = "probe" if pid == row["pid"] else name
            row["cpu_ms"][key] = row["cpu_ms"].get(key, 0) + (after[pid][2] - ticks) * 1000 / self.hz
        row["uid_ms"] = sum(row["cpu_ms"].values())
        latency = self.shell("dumpsys SurfaceFlinger --latency " + shlex.quote(layer))
        row.update(display_stats(latency, row), layer=layer)
        self.foreground()
        return row

    def run(self, scene, rounds):
        # Restart only the debug Probe so setup never overlaps a recorded tap.
        self.target("am start -S -W -n " + ACTIVITY + " --es scene " + scene)
        warmup = self.measure(scene)
        renderer = ""
        if scene != "scroll":
            log = self.target("logcat -d -v epoch -s OdPace:I")
            pattern = str(warmup["pid"]) + r"\s+\d+\s+I OdPace\s*:\s*surface 720x1600 (.*)"
            renderer = re.findall(pattern, log)[-1].strip()
            if self.guest and "GFXStream" not in renderer:
                raise RuntimeError("Wrong guest renderer: " + renderer)
        print(scene, warmup["layer"], renderer, flush=True)
        rows = []
        for _ in range(rounds):
            row = self.measure(scene)
            print(row["draw"]["fps"], row["present"], row["uid_ms"], flush=True)
            rows.append(row)
        return dict(renderer=renderer, rows=rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--instance", help="omit to run natively on the phone")
    parser.add_argument("--rounds", type=int, default=5)
    parser.add_argument("--snapshot", action="store_true",
                        help="capture only a single idle CPU and frame snapshot without touching the UI")
    parser.add_argument("--scenes", nargs="+", default=SCENES, choices=SCENES)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.instance is not None and not re.fullmatch("od-[a-f0-9]{8}", args.instance):
        parser.error("Invalid instance")
    if args.rounds < 1:
        parser.error("At least one measured round required")
    if args.snapshot and not args.instance:
        parser.error("--snapshot needs a running guest")
    device = Pacing(args.serial, args.instance)
    if args.snapshot:
        args.output.write_text(json.dumps(device.snapshot(args.instance)) + "\n")
        return
    result = {}
    for scene in args.scenes:
        result[scene] = device.run(scene, args.rounds)
        args.output.write_text(json.dumps(result, indent=2) + "\n")


if __name__ == "__main__":
    main()
