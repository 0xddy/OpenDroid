#!/usr/bin/env python3
"""Prepare a selected Android host for OpenDroid Debug using authorized adb."""
import argparse
import gzip
import io
import re
import subprocess
import sys
import time
import zlib

FLAG = "settings_enable_monitor_phantom_procs"
CAP = "activity_manager max_phantom_processes"
LIMIT = "160"
APP = "io.opendroid.app"
INFO = "files/kernel-info"
BACKUP = "files/original-phantom-monitor"
VERIFIED = "files/verified-phantom-limit"


def validate_kernel(stamp, policy, config):
    if not re.fullmatch(rb"[^\r\n]{1,64}\n[^\r\n]{1,64}\n", stamp):
        raise ValueError("invalid uname output")
    if not re.fullmatch(rb"[1-9][0-9]{0,3}\n?", policy):
        raise ValueError("cannot read the host SELinux policy version")
    if not config.startswith(b"\x1f\x8b") or len(config) > 1024 * 1024:
        raise ValueError("/proc/config.gz unavailable or invalid")
    limit = 4 * 1024 * 1024
    with gzip.GzipFile(fileobj=io.BytesIO(config)) as stream:
        raw = stream.read(limit + 1)
    if len(raw) > limit or b"\nCONFIG_ARM64=y\n" not in raw:
        raise ValueError("expected the running arm64 kernel configuration")


class Host:
    def __init__(self, serial):
        self.adb = ["adb", "-s", serial]

    def shell(self, command, data=b""):
        result = subprocess.run([*self.adb, "shell", "-T", command], input=data,
                                stdout=subprocess.PIPE, check=True, timeout=20)
        return result.stdout

    def private(self, command, data=b""):
        # Only fixed paths and commands go in the shell. File contents use stdin.
        return self.shell(f"run-as {APP} sh -c 'umask 077; {command}'", data)

    def write(self, path, data):
        self.private(f"cat > {path}.tmp && mv {path}.tmp {path}", data)
        if self.private(f"cat {path}") != data:
            raise ValueError(f"failed to verify {path}")

    def snapshot(self):
        stamp = self.shell("uname -r && uname -v")
        policy = self.shell("cat /sys/fs/selinux/policyvers")
        config = self.shell("cat /proc/config.gz")
        validate_kernel(stamp, policy, config)
        self.private(f"mkdir -p {INFO} && rm -f {INFO}/kernel")
        self.write(f"{INFO}/config.gz", config)
        self.write(f"{INFO}/policyvers", policy)
        self.write(f"{INFO}/kernel", stamp)
        print("Verified kernel snapshot for", stamp.splitlines()[0].decode())

    def monitor(self):
        return self.shell(f"settings get global {FLAG}").strip().decode()

    def verify_active_limit(self):
        # Match HostSetup. A successful DeviceConfig write alone does not
        # mean ActivityManager has adopted the new value.
        for attempt in range(9):
            if attempt:
                time.sleep(0.25)
            dump = self.shell("dumpsys activity settings")
            match = re.search(rb"^\s*max_phantom_processes=(\d+)\s*$", dump, re.M)
            if match and int(match[1]) >= int(LIMIT):
                boot = self.shell("settings get global boot_count").strip()
                if boot.isdigit():
                    self.write(VERIFIED, boot + b":" + LIMIT.encode())
                print("ActivityManager confirmed the process limit.")
                return
        raise ValueError("ActivityManager did not confirm the limit, retained the backup")

    def change_limit(self, restore):
        def read():
            return self.shell(f"device_config get {CAP}").decode().strip()

        self.private(f"rm -f {VERIFIED}")
        current = read()
        if restore:
            if current == "null":
                self.private(f"rm -f {BACKUP}")
                return
            if current != LIMIT:
                raise ValueError("limit changed externally, refusing to overwrite")
            command = f"device_config delete {CAP}"
        else:
            if current != "null":
                raise ValueError("custom process limit already set, refusing to overwrite")
            self.private("mkdir -p files")
            self.write(BACKUP, b"cap-null")
            command = f"device_config put {CAP} {LIMIT}"
        try:
            self.shell(command)
        except subprocess.CalledProcessError:
            pass
        actual = read()
        if not restore and actual == current:
            self.private(f"rm -f {BACKUP}")
            raise ValueError("process limit unchanged")
        if actual != ("null" if restore else LIMIT):
            raise ValueError("cannot verify process limit, retained the backup")
        if restore:
            self.private(f"rm -f {BACKUP}")
        else:
            self.verify_active_limit()
        print(f"Verified {CAP} override = {actual}")

    def change_monitor(self, restore, raise_limit=False):
        current = self.monitor()
        original = self.private(f"if test -f {BACKUP}; then cat {BACKUP}; else echo absent; fi").strip().decode()
        if restore and original == "cap-null":
            return self.change_limit(True)
        if raise_limit and original == "cap-null":
            self.private(f"rm -f {VERIFIED}")
            if self.shell(f"device_config get {CAP}").decode().strip() != LIMIT:
                raise ValueError("limit changed externally, refusing to overwrite")
            return self.verify_active_limit()
        if raise_limit and original == "absent":
            return self.change_limit(False)
        if original not in ("absent", "true", "1", "null"):
            raise ValueError("unexpected saved setting")
        if restore:
            if original == "absent":
                print("No saved setting. Unchanged.")
                return
            if current == original:
                self.private(f"rm -f {BACKUP}")
                print("Original setting already active. Removed stale backup.")
                return
            if current != "false":
                raise ValueError("setting has changed since preparation, refusing to overwrite")
            target = original
        else:
            if current in ("false", "0"):
                print("Monitor already disabled. Unchanged.")
                return
            if original != "absent" or current not in ("true", "1", "null"):
                raise ValueError("unexpected setting or outstanding backup, refusing to overwrite")
            # A fresh APK may never have requested Context.filesDir. --snapshot is optional.
            self.private("mkdir -p files")
            self.write(BACKUP, current.encode())
            target = "false"
        try:
            self.shell(f"settings delete global {FLAG}" if target == "null"
                       else f"settings put global {FLAG} {target}")
        except subprocess.CalledProcessError:
            # A failed shell exit alone cannot tell us if the write took effect.
            pass
        after = self.monitor()
        if not restore and after == current:
            self.private(f"rm -f {BACKUP}")
            raise ValueError("host did not apply the change, verified unchanged. Check Developer options.")
        if after != target:
            raise ValueError("cannot verify the setting, retained the backup")
        if restore:
            self.private(f"rm -f {BACKUP}")
        print(f"Host-wide {FLAG} changed from {current} to {target}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="one device serial from adb devices")
    parser.add_argument("--snapshot", action="store_true", help="copy kernel metadata into Debug app storage")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--raise-limit", action="store_true", help="set the host process limit to 160, keeping monitoring")
    mode.add_argument("--disable-limit", action="store_true", help="disable phantom monitoring for ALL host apps")
    mode.add_argument("--restore-limit", action="store_true", help="restore the saved host setting before uninstall")
    args = parser.parse_args()
    host = Host(args.serial)
    print(f"{args.serial} global {FLAG} = {host.monitor()}")
    if args.snapshot:
        host.snapshot()
    if args.disable_limit or args.restore_limit or args.raise_limit:
        host.change_monitor(args.restore_limit, args.raise_limit)


if __name__ == "__main__":
    try:
        main()
    except (OSError, EOFError, ValueError, subprocess.SubprocessError, zlib.error) as exc:
        sys.exit(f"Preparation failed: {exc}")
