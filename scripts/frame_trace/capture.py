#!/usr/bin/env python3
"""Record one short diagnostic window. Use only on a disposable guest."""
import argparse
from pathlib import Path
import re
import struct
import subprocess

APP = "io.opendroid.app"
GAME = "org.supertuxkart.stk"
FILE = "od-frame-v1.bin"


def record(serial, instance, prefix, seconds, wakeup=False):
    if not 1 <= seconds <= 120:
        raise ValueError("use a bounded capture of 1–120 seconds")
    def adb(*args, **kw):
        return subprocess.check_output(["adb", "-s", serial, *args], **kw)

    package = APP if instance else GAME
    focus = adb("shell", "dumpsys", "activity", "activities").decode()
    if not re.search("topResumedActivity=.* " + re.escape(package) + "/", focus):
        raise RuntimeError("unexpected foreground")
    paths = {}
    if instance:
        if not re.fullmatch(r"od-[0-9a-f]{8}", instance):
            raise ValueError("invalid instance id")
        paths = {"host": "files/" + FILE,
                 "guest": f"files/instances/{instance}/rootless/data/local/tmp/{FILE}"}

    def header(path):
        data = adb("exec-out", "run-as", APP, "head", "-c", "8", path)
        if len(data) != 8:
            raise RuntimeError(f"missing diagnostic log {path}")
        return struct.unpack("<II", data)

    def toggle(path, enabled):
        adb("shell", "-T", f"run-as {APP} dd of={path} bs=4 count=1 conv=notrunc",
            input=struct.pack("<I", enabled), stderr=subprocess.DEVNULL)
        if header(path)[0] != enabled:
            raise RuntimeError(f"cannot set capture flag for {path}")

    cfg = (Path(__file__).resolve().parent.parent / "game_profile.pbtxt").read_text()
    size_kb = min(262144, max(65536, 7168 * seconds))
    cfg = cfg.replace("32768", str(size_kb)).replace("11000", str(seconds * 1000))
    cfg = cfg.replace(f'atrace_apps: "{APP}"', f'atrace_apps: "{APP}"\n   atrace_apps: "{GAME}"')
    if wakeup:
        cfg = cfg.replace('ftrace_events: "sched/sched_waking"',
                          'ftrace_events: "sched/sched_waking"\n'
                          '   ftrace_events: "sched/sched_wakeup"\n'
                          '   ftrace_events: "sched/sched_migrate_task"')
    for path in paths.values():
        if header(path)[0]:
            raise RuntimeError("a capture is already armed")
    prefix.parent.mkdir(parents=True, exist_ok=True)
    with prefix.with_suffix(".pftrace").open("xb") as out:
        try:
            for path in paths.values():
                toggle(path, 1)
            subprocess.run(["adb", "-s", serial, "shell", "-T", "perfetto", "--txt", "-c", "-", "-o", "-"],
                           input=cfg.encode(), stdout=out, check=True, timeout=seconds + 40)
        finally:
            failures = []
            for path in paths.values():
                try:
                    toggle(path, 0)
                except Exception as exc:
                    failures.append(str(exc))
            if failures:
                raise RuntimeError(failures)
    for key, path in paths.items():
        count = header(path)[1]
        size = 64 + count * 48
        if size > 64 << 20:
            raise RuntimeError("overflow, discard this capture")
        data = adb("exec-out", "run-as", APP, "head", "-c", str(size), path)
        if len(data) != size:
            raise RuntimeError("incomplete capture")
        prefix.with_suffix(f".{key}").write_bytes(data)
        print(key, count, flush=True)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("serial")
    cli.add_argument("prefix", type=Path)
    cli.add_argument("--instance")
    cli.add_argument("--seconds", type=int, default=10)
    cli.add_argument("--wakeup", action="store_true")
    args = cli.parse_args()
    record(args.serial, args.instance, args.prefix, args.seconds, args.wakeup)
