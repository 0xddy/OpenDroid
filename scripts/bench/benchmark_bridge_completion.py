#!/usr/bin/env python3
"""Measure debug bridge round trips with 0 or 32 other idle connections.

AUDIO_STATUS only queries the broker. It never opens a microphone session.
All sockets and the temporary adb forward are closed on exit.
"""
import argparse
from contextlib import ExitStack
import json
from pathlib import Path
import re
import socket
import subprocess
import time

from benchmark_async_engine import Device, summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--instance", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"od-[0-9a-f]{8}", args.instance):
        parser.error("Invalid instance id")
    device = Device(args.serial, args.instance)
    desc = json.loads(device.shell("run-as io.opendroid.app cat files/instances/"
                                   + args.instance + "/rootless/data/vendor/.hw_bridge"))
    if desc["instanceId"] != args.instance or desc["host"] != "127.0.0.1":
        raise RuntimeError("Unexpected descriptor")
    pid = int(device.shell("pidof io.opendroid.app"))
    request = json.dumps({"version": 1, "type": "AUDIO_STATUS", "runId": desc["runId"]}).encode() + b"\n"

    def threads():
        return int(device.shell(f"run-as io.opendroid.app grep ^Threads: /proc/{pid}/status").split()[1])

    with ExitStack() as stack:
        forward = ["adb", "-s", args.serial, "forward"]
        port = int(subprocess.check_output(forward + ["tcp:0", f"tcp:{int(desc['port'])}"], text=True))
        stack.callback(subprocess.run, forward + ["--remove", f"tcp:{port}"], check=True)

        def connect():
            sock = stack.enter_context(socket.create_connection(("127.0.0.1", port), timeout=5))
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            return sock, stack.enter_context(sock.makefile("rb"))

        def query(peer):
            sock, stream = peer
            start = time.perf_counter_ns()
            sock.sendall(request)
            result = stream.readline(65536)
            elapsed = (time.perf_counter_ns() - start) / 1_000_000
            msg = json.loads(result)
            if msg["type"] != "AUDIO_STATUS" or msg["runId"] != desc["runId"] or not msg.get("ok", True):
                raise RuntimeError("Unexpected response")
            return round(elapsed, 3)

        active = connect()
        results = {}
        for n in (0, 32):
            for _ in range(n):
                query(connect())  # all peers validated and held open until scope exit
            for _ in range(20):
                query(active)
            time.sleep(0.5)
            count = threads()
            samples = [query(active) for _ in range(200)]
            results[n] = {"threads": count, "samples_ms": samples}
            print(n, "other peers,", count, "host threads,", summary(samples))
        args.output.write_text(json.dumps(results) + "\n")


if __name__ == "__main__":
    main()
