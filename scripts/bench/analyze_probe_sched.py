#!/usr/bin/env python3
"""Estimate worker execution and wake sources during the Probe's first draw.

Input is an atrace sched dump filtered to GraphicsProbe and the matching
guest logcat (-v monotonic) timings and results. No adb or device changes.
"""
import argparse
import csv
import re
import sys
from pathlib import Path

TRACE = re.compile(
    r"-(\d+)\s+\(\s*([\d-]+)\)\s+\[\d+\]\s+\S+\s+(\d+)\.(\d{6}): (\w+): (.*)"
)


def read_trace(lines, kumquat_pid=None):
    events, kumquat = [], set()
    for line in lines:
        match = TRACE.search(line)
        if not match:
            continue
        _, group, second, fraction, event, args = match.groups()
        group = int(group) if group.isdigit() else None
        if group and "libvine_kumquat-" in line[:match.start() + 1]:
            kumquat.add(group)
        events.append((int(second) * 1_000_000 + int(fraction), group, event, args))
    if kumquat_pid is not None:
        if kumquat and kumquat_pid not in kumquat:
            raise ValueError("Kumquat pid disagrees with the trace")
        if not any(group == kumquat_pid for _, group, _, _ in events):
            raise ValueError("Supplied Kumquat pid does not occur in the trace")
        kumquat = {kumquat_pid}
    if not kumquat:
        raise ValueError("Missing Kumquat process identifier in the filtered trace")
    return events, kumquat


def analyze(events, kumquat, pid, tid, timing, late=False):
    # Account for idle CPU switches with an unknown (-----) group. A thread
    # can be selected from idle just as it can be selected from a busy core.
    def boundary(event):
        (stamp,) = [t for t, group, e, data in events
                    if e == event and group == pid and f"pid={tid} " in data]
        return stamp

    start = boundary("task_rename")
    finish = boundary("sched_process_exit")
    slack = finish - start - (timing["total"] - timing["queue"])
    if not 0 <= slack < 5000:
        raise ValueError(f"Worker lifetime differs from Probe timing by {slack} us")
    # No frame-loop markers. Bound both estimates by the worker lifetime.
    begin = start + timing["egl"] + timing["setup"] + (slack if late else 0)
    end = begin + timing["first_draw"]

    def overlap(a, b):
        return max(0, min(b, end) - max(a, begin))

    switched = wake = waker = None
    sleeping = runnable = kumquat_sleep = wakeups = kumquat_wakeups = 0
    for stamp, group, event, args in events:
        if not start <= stamp <= finish:
            continue
        if event == "sched_switch" and f"prev_pid={tid} " in args:
            if switched is not None:
                raise ValueError("Missing switch in")
            switched, wake, waker = stamp, None, None
            if "prev_state=R" in args:
                wake = stamp  # still runnable, including preemption (R+)
        elif event == "sched_waking" and f"pid={tid} " in args:
            waker = group
        elif event == "sched_wakeup" and f"pid={tid} " in args:
            wake = stamp
        elif event == "sched_switch" and f"next_pid={tid} " in args:
            if switched is None or wake is None or not switched <= wake <= stamp:
                raise ValueError("Missing switch out or wake event")
            sleeping += overlap(switched, wake)
            runnable += overlap(wake, stamp)
            if waker in kumquat:
                kumquat_sleep += overlap(switched, wake)
            if switched != wake and begin <= wake < end:
                wakeups += 1
                kumquat_wakeups += int(waker in kumquat)
            switched = None
    if switched is not None or sleeping + runnable > end - begin:
        raise ValueError("Incomplete scheduling trace")
    return dict(first_draw_us=end - begin, running_us=end - begin - sleeping - runnable,
                sleeping_us=sleeping, runnable_us=runnable, kumquat_sleep_us=kumquat_sleep,
                wakeups=wakeups, kumquat_wakeups=kumquat_wakeups, window_slack_us=slack)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", type=Path)
    parser.add_argument("timings", type=Path)
    parser.add_argument("--android", required=True)
    parser.add_argument("--kumquat-pid", type=int, help="Verified GPU server pid for traces with hidden task names")
    parser.add_argument("--late", action="store_true", help="Align the end of the worker instead of its start")
    args = parser.parse_args()
    events, kumquat = read_trace(args.trace.read_text().splitlines(), args.kumquat_pid)
    timing = {}
    rows = []
    for line in args.timings.read_text().splitlines():
        _, pid, tid, _, tag, msg = line.split(None, 5)
        key = int(pid), int(tid)
        if tag == "GraphicsTiming:":
            timing[key] = {k: int(x) for k, x in re.findall(r"(\w+)_us=(\d+)", msg)}
        elif tag == "GraphicsProbe:" and "12/12" in msg and "GFXStream" in msg:
            data = analyze(events, kumquat, *key, timing.pop(key), args.late)
            rows.append(dict(android=args.android, sample=len(rows) + 1, **data))
    if not rows or timing:
        raise ValueError("Expected matched successful Probe timings")
    writer = csv.DictWriter(sys.stdout, fieldnames=rows[0], lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)


if __name__ == "__main__":
    main()
