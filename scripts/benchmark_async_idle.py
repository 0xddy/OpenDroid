#!/usr/bin/env python3
"""Record three idle intervals for a foreground Probe and the rootless engine."""
import argparse
import json
from pathlib import Path
import re
import shlex
import struct
import subprocess
import time

from benchmark_async_engine import Device


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--instance", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"od-[0-9a-f]{8}", args.instance):
        parser.error("Invalid instance id")
    device = Device(args.serial, args.instance)
    ps = [p.split() for p in device.shell("ps -A -o PID,PPID,NAME").splitlines()]
    host = int(device.shell("pidof io.opendroid.app"))
    helper = next(int(p[0]) for p in ps if p[1] == str(host) and p[-1] == "libvine_helper.so")
    wl = next(int(p[0]) for p in ps if p[1] == str(helper) and p[-1] == "libvine_wl.so")

    def snapshot():
        header = subprocess.check_output([
            "adb", "-s", args.serial, "exec-out", "run-as", "io.opendroid.app", "head", "-c64",
            "files/instances/" + args.instance + "/shared/vinefb",
        ], timeout=10)
        counts = {}
        command = (f'for d in /proc/{host}/task/* /proc/{helper} /proc/{wl}; do echo "$d"; '
                   'grep -E "^(Name|voluntary_ctxt_switches):" "$d/status" 2>/dev/null; done')
        for line in device.shell("run-as io.opendroid.app sh -c " + shlex.quote(command)).splitlines():
            if line.startswith("/proc/"):
                tid = int(line.split("/")[-1])
            elif line.startswith("Name:"):
                name = line.split(":")[1].strip()
            elif line.startswith("voluntary_ctxt_switches:"):
                counts[tid] = (name, int(line.split(":")[1]))
        return time.monotonic(), struct.unpack("<16I", header), counts

    samples = [snapshot()]
    for _ in range(3):
        time.sleep(10)
        samples.append(snapshot())
        (t1, a, s1), (t2, b, s2) = samples[-2:]
        print("seconds", round(t2 - t1, 2), "frames", b[9] - a[9], "helper",
              s2[helper][1] - s1[helper][1], "wl", s2[wl][1] - s1[wl][1], flush=True)
    args.output.write_text(json.dumps(samples) + "\n")


if __name__ == "__main__":
    main()
