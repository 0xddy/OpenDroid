#!/usr/bin/env python3
"""Observe a foreground SuperTuxKart race. Never inject input or change system settings."""
import argparse
import asyncio
import json
from pathlib import Path
import re
import shlex
import subprocess

GAME = "org.supertuxkart.stk"
APP = "io.opendroid.app"


def frames(text):
    # actualPresentTime is column two. Exclude invalid and pending fences.
    return sorted({int(n) for n in re.findall(r"(?m)^\d+[ \t]+(\d+)[ \t]+\d+$", text)
                   if 0 < int(n) < (1 << 63) - 1})


def counters(text, package):
    if not re.search("topResumedActivity=.* " + re.escape(package) + "/", text):
        raise RuntimeError("Foreground changed")
    thermal = text.split("Current temperatures from HAL:")[-1]
    sensors = re.findall(r"Temperature\{mValue=([\d.-]+), mType=\d+, mName=(\w+),", thermal)
    temperatures = {key: float(val) for val, key in sensors
                    if re.fullmatch("CPU[0-9]+|GPU[0-9]+|skin|battery", key)}
    state = int(re.search(r"Thermal Status: (\d+)", text)[1])
    battery = int(re.search(r"temperature: (\d+)", text)[1]) / 10
    busy = re.search(r"(?m)^\s*(\d+)\s+(\d+)\s*$", text)
    rows = [line.split(None, 4) for line in text.splitlines() if
            re.match(r"^\S+\s+\d+\s+[\d:]+\.\d+\s+\d+\s+", line)]
    uids = {row[0] for row in rows if row[-1] == package}
    if len(uids) != 1:
        raise RuntimeError("Expected one active UID for " + package)
    uid, = uids
    processes = {}
    for user, pid, elapsed, rss, name in rows:
        if user == uid:
            t = 0
            for n in elapsed.split(":"):
                t = 60 * t + float(n)
            processes[pid] = [name, round(t * 1000), int(rss)]
    return dict(cpu=processes, temp=temperatures, battery=battery, thermal=state,
                gpu=[int(busy[1]), int(busy[2])] if busy else None)


async def collect(serial, guest, seconds, output):
    def shell(command):
        return subprocess.check_output(["adb", "-s", serial, "shell", "-T", command],
                                       text=True, timeout=12)
    package = APP if guest else GAME
    layers = shell("dumpsys SurfaceFlinger --list").splitlines()
    prefix = "wayondroid-gpu#" if guest else "SurfaceView[" + GAME + "/"
    layer, = [name for name in layers if name.startswith(prefix) and (guest or "(BLAST)" in name)]
    query = "dumpsys SurfaceFlinger --latency " + shlex.quote(layer)
    # External measurement clock. SurfaceFlinger retains 128 frames on the test phone.
    # Fetch overlapping windows, reject gaps in coverage. Counters every 10 seconds.
    loop = asyncio.get_running_loop()
    base = loop.time()
    last = None
    with output.open("x") as out:
        for i in range(seconds + 1):
            if i:
                tick = loop.create_future()
                loop.call_at(base + i, tick.set_result, None)
                await tick
            snap = i % 10 == 0 or i == seconds
            cmd = query
            if snap:
                cmd += ("; echo SAMPLE; dumpsys activity activities | grep topResumedActivity;"
                        " dumpsys thermalservice; dumpsys battery; cat /sys/class/kgsl/kgsl-3d0/gpubusy;"
                        " ps -A -o USER,PID,TIME+,RSS,NAME")
            result, _, extra = shell(cmd).partition("SAMPLE")
            window = frames(result)
            if not window or (last is not None and last not in window):
                raise RuntimeError("No overlapping SurfaceFlinger samples at second " + str(i))
            added = window[-1:] if last is None else [t for t in window if t > last]
            last = window[-1]
            row = dict(sec=i, t=round(loop.time() - base, 4), presented=added)
            if snap:
                row.update(counters(extra, package))
                print(i, len(added), row["temp"].get("skin"), row["battery"], row["gpu"], flush=True)
            print(json.dumps(row), file=out, flush=True)
            if snap and row["thermal"] >= 3:
                raise RuntimeError("Severe thermal state")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--guest", action="store_true")
    parser.add_argument("--seconds", type=int, default=600)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.seconds < 1:
        parser.error("--seconds must be positive")
    asyncio.run(collect(args.serial, args.guest, args.seconds, args.output))
