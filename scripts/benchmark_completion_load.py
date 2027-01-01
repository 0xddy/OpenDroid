#!/usr/bin/env python3
"""Time helper ping bursts on the device while guest sleeps are in flight."""
import argparse
import json
from pathlib import Path
import re
import shlex
import statistics

from benchmark_async_engine import Device


def measure(device, instance, count):
    # Keep adb and run-as out of the timed region. Each probe still includes
    # the --send client launch and its local socket round trip.
    client = device.helper.removeprefix("run-as io.opendroid.app ")
    script = f"""
set -e
pids=""
for i in { " ".join(map(str, range(count))) }; do
    (r=$({client}exec {instance} 5000 /system/bin/sleep 1.2) && [ "$(echo "$r" | head -n 1)" = exit=0 ]) &
    pids="$pids $!"
done
sleep 0.25
for pid in $pids; do kill -0 "$pid"; done
t0=$(date +%s%3N)
for i in 1 2 3 4 5 6 7 8; do
    [ "$({client}{device.ping})" = ok ]
done
echo $(( $(date +%s%3N) - t0 ))
for pid in $pids; do kill -0 "$pid"; done
for pid in $pids; do wait "$pid"; done
"""
    return int(device.shell("run-as io.opendroid.app sh -c " + shlex.quote(script)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--instance", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"od-[0-9a-f]{8}", args.instance):
        parser.error("Invalid instance id")
    device = Device(args.serial, args.instance)
    samples = {1: [], 8: []}
    for i in range(13):
        for n in ([1, 8] if i % 2 == 0 else [8, 1]):
            value = measure(device, args.instance, n)
            if i:
                samples[n].append(value)
    for n, values in samples.items():
        print(n, "jobs, 8 pings (ms)", statistics.median(values), "max", max(values))
    args.output.write_text(json.dumps(samples) + "\n")


if __name__ == "__main__":
    main()
