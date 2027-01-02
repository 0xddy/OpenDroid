#!/usr/bin/env python3
"""Automated Host vs OpenDroid Guest CPU + Heavy 3D benchmark runner for OpenDroid Bench3D.

Examples:
  python3 scripts/bench/benchmark_3d.py --serial c2cfa0b4 --host --suite all
  python3 scripts/bench/benchmark_3d.py --serial c2cfa0b4 --instance od-89a7b030 --suite all
  python3 scripts/bench/benchmark_3d.py --serial c2cfa0b4 --compare od-89a7b030 --stop-guest-before-host --suite all
"""
import argparse
import json
import re
import shlex
import subprocess
import sys
import time
from pathlib import Path

BENCH_PKG = "io.opendroid.bench3d"
BENCH_ACTIVITY = f"{BENCH_PKG}/.BenchActivity"
HOST_APP = "io.opendroid.app"
ROOT = Path(__file__).resolve().parents[2]


def find_bench3d_apk(explicit_apk=None):
    if explicit_apk:
        p = Path(explicit_apk)
        if not p.is_file():
            raise FileNotFoundError(f"APK not found: {p}")
        return p
    candidates = [
        ROOT / "samples/bench3d/build/outputs/apk/debug/bench3d-debug.apk",
        Path.home() / "AndroidDev/builds/OpenDroid/samples/bench3d/outputs/apk/debug/bench3d-debug.apk",
    ]
    existing = [p for p in candidates if p.is_file()]
    if not existing:
        raise FileNotFoundError(
            "bench3d-debug.apk not found. Run: ./gradlew :samples:bench3d:assembleDebug"
        )
    return max(existing, key=lambda p: p.stat().st_mtime)


def parse_summary_from_log(log_text, run_id=None):
    """Reconstruct complete Bench3D summary from compact SUMMARY + per-task RESULT logcat lines.

    Each logcat line stays well under Android's 4068-byte truncation limit.
    """
    header = None
    results_by_run = {}
    for line in log_text.splitlines():
        m_res = re.search(r"OdBench3D\s*:\s*RESULT\s+(\S+)\s+(\{.*\})\s*$", line)
        if m_res:
            rid, raw = m_res.group(1), m_res.group(2)
            try:
                results_by_run.setdefault(rid, []).append(json.loads(raw))
            except json.JSONDecodeError:
                pass
            continue

        m_sum = re.search(r"OdBench3D\s*:\s*SUMMARY\s+(\{.*\})\s*$", line)
        if m_sum:
            try:
                obj = json.loads(m_sum.group(1))
            except json.JSONDecodeError:
                continue
            if run_id is None or obj.get("run_id") == run_id:
                header = obj

    if header is None:
        return None
    rid = header.get("run_id")
    if "results" not in header:
        header = dict(header)
        header["results"] = results_by_run.get(rid, [])
    return header


def build_comparison(host_summary, guest_summary):
    """Pair Host and Guest results by (api, scene) and compute retention percentages."""
    host_map = {(r["api"], r["scene"]): r for r in host_summary.get("results", [])}
    guest_map = {(r["api"], r["scene"]): r for r in guest_summary.get("results", [])}

    ordered_keys = []
    for r in host_summary.get("results", []):
        k = (r["api"], r["scene"])
        if k not in ordered_keys:
            ordered_keys.append(k)
    for r in guest_summary.get("results", []):
        k = (r["api"], r["scene"])
        if k not in ordered_keys:
            ordered_keys.append(k)

    rows = []
    for api, scene in ordered_keys:
        h = host_map.get((api, scene))
        g = guest_map.get((api, scene))
        is_cpu = (api == "cpu")
        h_val = (h.get("primary_value", h["fps"]) if is_cpu else h["fps"]) if h and h.get("ok") else 0.0
        g_val = (g.get("primary_value", g["fps"]) if is_cpu else g["fps"]) if g and g.get("ok") else 0.0
        unit = ((g or h or {}).get("primary_unit") or "FPS") if is_cpu else "FPS"
        retention = round((g_val / h_val) * 100.0, 1) if h_val > 0.0 and g_val > 0.0 else None

        rows.append({
            "api": api,
            "scene": scene,
            "is_cpu": is_cpu,
            "unit": unit,
            "offscreen": bool((g or h or {}).get("offscreen", False)),
            "host_metric": h_val,
            "guest_metric": g_val,
            "retention_pct": retention,
            "host_fps": h["fps"] if h and h.get("ok") else 0.0,
            "guest_fps": g["fps"] if g and g.get("ok") else 0.0,
            "host_p99_ms": h["p99_ms"] if h and h.get("ok") else 0.0,
            "guest_p99_ms": g["p99_ms"] if g and g.get("ok") else 0.0,
            "host_1pct_low": h["one_pct_low_fps"] if h and h.get("ok") else 0.0,
            "guest_1pct_low": g["one_pct_low_fps"] if g and g.get("ok") else 0.0,
            "host_sec": h.get("secondary_value", 0.0) if h and h.get("ok") else 0.0,
            "guest_sec": g.get("secondary_value", 0.0) if g and g.get("ok") else 0.0,
            "sec_unit": (g or h or {}).get("secondary_unit", ""),
            "host_tert": h.get("tertiary_value", 0.0) if h and h.get("ok") else 0.0,
            "guest_tert": g.get("tertiary_value", 0.0) if g and g.get("ok") else 0.0,
            "tert_unit": (g or h or {}).get("tertiary_unit", ""),
            "host_score": h["score"] if h and h.get("ok") else 0,
            "guest_score": g["score"] if g and g.get("ok") else 0,
            "host_verified": bool(h and h.get("ok") and h.get("hardware_gpu") and h.get("pixel_ok")),
            "guest_verified": bool(g and g.get("ok") and g.get("hardware_gpu") and g.get("pixel_ok")),
            "host_renderer": (h or {}).get("renderer", ""),
            "guest_renderer": (g or {}).get("renderer", ""),
        })

    def score_ret(g_val, h_val):
        return round((g_val / h_val) * 100.0, 1) if h_val > 0 and g_val > 0 else None

    return {
        "rows": rows,
        "host_cpu_score": host_summary.get("cpu_score", 0),
        "guest_cpu_score": guest_summary.get("cpu_score", 0),
        "cpu_retention_pct": score_ret(guest_summary.get("cpu_score", 0), host_summary.get("cpu_score", 0)),
        "host_gles_score": host_summary.get("gles_score", 0),
        "guest_gles_score": guest_summary.get("gles_score", 0),
        "gles_retention_pct": score_ret(guest_summary.get("gles_score", 0), host_summary.get("gles_score", 0)),
        "host_vulkan_score": host_summary.get("vulkan_score", 0),
        "guest_vulkan_score": guest_summary.get("vulkan_score", 0),
        "vulkan_retention_pct": score_ret(guest_summary.get("vulkan_score", 0), host_summary.get("vulkan_score", 0)),
        "host_overall_score": host_summary.get("overall_score", 0),
        "guest_overall_score": guest_summary.get("overall_score", 0),
        "overall_retention_pct": score_ret(guest_summary.get("overall_score", 0), host_summary.get("overall_score", 0)),
    }


def format_single_markdown(title, summary):
    lines = [
        f"### {title} — {summary.get('device_model', '')} (API {summary.get('android_api', 0)})",
        f"- **综合得分**: `{summary.get('overall_score', 0)}` "
        f"(CPU `{summary.get('cpu_score', 0)}` · GLES `{summary.get('gles_score', 0)}` · Vulkan `{summary.get('vulkan_score', 0)}`) · "
        f"校验: `{'PASS' if summary.get('all_verified') else 'FAIL'}`",
        "",
        "| 类别 | 测试项 | 规格 | 主指标 | 副指标 / p99 | Score | 设备 / 校验 |",
        "| --- | --- | --- | ---: | --- | ---: | --- |",
    ]
    for r in summary.get("results", []):
        if r["api"] == "cpu":
            extra = f"{r.get('secondary_value', 0):.2f} {r.get('secondary_unit', '')}".strip()
            if r.get("tertiary_unit"):
                extra += f" · {r.get('tertiary_value', 0):.2f} {r['tertiary_unit']}"
            lines.append(
                f"| `cpu` | `{r['scene']}` | {r.get('renderer', '')} | "
                f"{r.get('primary_value', r['fps']):.2f} {r.get('primary_unit', '')} | "
                f"{extra} | {r['score']} | {'OK' if r.get('ok') else 'FAIL'} |"
            )
        else:
            mode = "Off" if r.get("offscreen") else "On"
            spec = f"{r.get('width', 0)}x{r.get('height', 0)} {mode} · {r.get('draw_calls', 0)}d/{r.get('triangles', 0)//1000}kΔ"
            px = "OK" if (r.get("ok") and r.get("hardware_gpu") and r.get("pixel_ok")) else f"FAIL({r.get('error') or 'px/sw'})"
            lines.append(
                f"| `{r['api']}` | `{r['scene']}` | {spec} | {r['fps']:.2f} FPS | "
                f"1%Low {r['one_pct_low_fps']:.1f} · p99 {r['p99_ms']:.2f}ms | {r['score']} | "
                f"{r.get('renderer', '')} · {px} |"
            )
    return "\n".join(lines)


def format_comparison_markdown(comp, host_summary, guest_summary):
    def fmt_ret(val):
        return f"**{val:.1f}%**" if val is not None else "—"

    lines = [
        "### Host vs OpenDroid Guest — Bench3D 全栈对比（CPU + 内存 + 容器损耗 + 重负载 3D）",
        f"- **综合得分**: Host `{comp['host_overall_score']}` vs Guest `{comp['guest_overall_score']}` (保留率 {fmt_ret(comp['overall_retention_pct'])})",
        f"- **CPU / 系统**: Host `{comp['host_cpu_score']}` vs Guest `{comp['guest_cpu_score']}` (保留率 {fmt_ret(comp['cpu_retention_pct'])})",
        f"- **GLES 3.0**: Host `{comp['host_gles_score']}` vs Guest `{comp['guest_gles_score']}` (保留率 {fmt_ret(comp['gles_retention_pct'])})",
        f"- **Vulkan 1.1**: Host `{comp['host_vulkan_score']}` vs Guest `{comp['guest_vulkan_score']}` (保留率 {fmt_ret(comp['vulkan_retention_pct'])})",
        "",
        "| 类别 | 测试项 | Host | Guest | 保留率 | 细节对照 | Host Score | Guest Score | 校验 |",
        "| --- | --- | ---: | ---: | ---: | --- | ---: | ---: | --- |",
    ]
    for row in comp["rows"]:
        ok = "PASS" if (row["host_verified"] and row["guest_verified"]) else "CHECK"
        if row["is_cpu"]:
            detail = ""
            if row["sec_unit"]:
                detail = f"{row['sec_unit']}: {row['host_sec']:.1f} vs {row['guest_sec']:.1f}"
            if row["tert_unit"]:
                detail += f"; {row['tert_unit']}: {row['host_tert']:.1f} vs {row['guest_tert']:.1f}"
            lines.append(
                f"| `cpu` | `{row['scene']}` | {row['host_metric']:.2f} {row['unit']} | "
                f"{row['guest_metric']:.2f} {row['unit']} | {fmt_ret(row['retention_pct'])} | "
                f"{detail} | {row['host_score']} | {row['guest_score']} | {ok} |"
            )
        else:
            detail = f"p99: {row['host_p99_ms']:.1f}ms vs {row['guest_p99_ms']:.1f}ms"
            lines.append(
                f"| `{row['api']}` | `{row['scene']}` | {row['host_fps']:.2f} FPS | "
                f"{row['guest_fps']:.2f} FPS | {fmt_ret(row['retention_pct'])} | "
                f"{detail} | {row['host_score']} | {row['guest_score']} | {ok} |"
            )
    return "\n".join(lines)


class AdbRunner:
    def __init__(self, serial=None):
        self.base = ["adb"] + (["-s", serial] if serial else [])

    def run(self, args, timeout=60):
        return subprocess.check_output(self.base + args, text=True, timeout=timeout).strip()

    def shell(self, cmd, timeout=60):
        return self.run(["shell", "-T", cmd], timeout=timeout)

    def helper_prefix(self):
        apk = self.shell(f"pm path {HOST_APP}").splitlines()[0].split(":", 1)[1]
        lib = apk.rsplit("/", 1)[0] + "/lib/arm64/libvine_helper.so"
        return (
            f"run-as {HOST_APP} {shlex.quote(lib)} "
            f"--send /data/user/0/{HOST_APP}/files/opendroid-rootless.sock "
        )

    def install_host(self, apk_path):
        self.run(["install", "-r", str(apk_path)], timeout=120)

    def install_guest(self, instance_id, apk_path):
        helper = self.helper_prefix()
        status = self.shell(helper + f"status {instance_id}", timeout=15)
        if not status.startswith("state=running"):
            raise RuntimeError(f"Guest instance {instance_id} is not running ({status})")
        remote_tmp = "/data/local/tmp/opendroid_bench3d.apk"
        self.run(["push", str(apk_path), remote_tmp], timeout=120)
        guest_tmp = f"files/instances/{instance_id}/rootless/data/local/tmp/opendroid_bench3d.apk"
        self.shell(f"run-as {HOST_APP} cp {remote_tmp} {guest_tmp}", timeout=30)
        size = apk_path.stat().st_size
        out = self.shell(
            helper + f"exec {instance_id} 60000 /system/bin/sh -c "
            + shlex.quote(f"pm install -r -S {size} < /data/local/tmp/opendroid_bench3d.apk"),
            timeout=90,
        )
        if "Success" not in out:
            raise RuntimeError(f"Guest pm install failed:\n{out}")

    def stop_guest(self, instance_id):
        helper = self.helper_prefix()
        return self.shell(helper + f"stop {instance_id}", timeout=25)

    def run_host_suite(self, suite, warmup_ms, duration_ms, cpu_ms, timeout_s):
        run_id = f"host-{int(time.time())}"
        self.shell("input keyevent 224; wm dismiss-keyguard")
        self.shell(f"am force-stop {BENCH_PKG}")
        self.shell("logcat -c")
        self.shell(
            f"am start -W -n {BENCH_ACTIVITY} "
            f"--es suite {shlex.quote(suite)} "
            f"--ei warmup_ms {warmup_ms} --ei duration_ms {duration_ms} --ei cpu_duration_ms {cpu_ms} "
            f"--ez auto_run true --es run_id {shlex.quote(run_id)}"
        )
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            time.sleep(2.0)
            log = self.shell("logcat -d -s OdBench3D:I", timeout=20)
            summary = parse_summary_from_log(log, run_id)
            if summary is not None:
                return summary
        raise TimeoutError(f"Timed out waiting for host Bench3D SUMMARY (run_id={run_id})")

    def run_guest_suite(self, instance_id, suite, warmup_ms, duration_ms, cpu_ms, timeout_s):
        helper = self.helper_prefix()
        status = self.shell(helper + f"status {instance_id}", timeout=15)
        if not status.startswith("state=running"):
            raise RuntimeError(f"Guest instance {instance_id} is not running ({status})")

        def gexec(cmd, to_ms=15000):
            return self.shell(helper + f"exec {instance_id} {to_ms} /system/bin/{cmd}", timeout=max(20, to_ms // 1000 + 10))

        self.shell("input keyevent 224; wm dismiss-keyguard")
        run_id = f"guest-{instance_id}-{int(time.time())}"
        gexec(f"am force-stop {BENCH_PKG}")
        gexec("logcat -c")
        gexec(
            f"am start -W -n {BENCH_ACTIVITY} "
            f"--es suite {suite} --ei warmup_ms {warmup_ms} --ei duration_ms {duration_ms} --ei cpu_duration_ms {cpu_ms} "
            f"--ez auto_run true --es run_id {run_id}",
            to_ms=20000,
        )
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            time.sleep(2.5)
            log = gexec("logcat -d -s OdBench3D:I", to_ms=15000)
            summary = parse_summary_from_log(log, run_id)
            if summary is not None:
                return summary
        raise TimeoutError(f"Timed out waiting for guest Bench3D SUMMARY (run_id={run_id})")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="adb device serial")
    parser.add_argument("--apk", help="Path to bench3d-debug.apk (auto-detected if omitted)")
    parser.add_argument("--skip-install", action="store_true", help="Do not reinstall Bench3D APK")
    parser.add_argument("--host", action="store_true", help="Run benchmark on physical host device")
    parser.add_argument("--instance", help="Run benchmark inside the specified running OpenDroid instance")
    parser.add_argument("--compare", help="Run on BOTH host and the specified running OpenDroid instance")
    parser.add_argument("--stop-guest-before-host", action="store_true",
                        help="Stop the guest instance before running the Host baseline in --compare mode")
    parser.add_argument("--cooldown-s", type=int, default=10,
                        help="Thermal cooldown seconds between Guest and Host runs in --compare mode")
    parser.add_argument("--suite", default="all", help="Suite preset (all, cpu, gpu, gles, vulkan, offscreen) or api:scene list")
    parser.add_argument("--warmup-ms", type=int, default=1500, help="Per-GPU-scene warmup duration in ms")
    parser.add_argument("--duration-ms", type=int, default=5000, help="Per-GPU-scene measured duration in ms")
    parser.add_argument("--cpu-ms", type=int, default=2500, help="Per-CPU-test duration in ms")
    parser.add_argument("--timeout-s", type=int, default=300, help="Per-target timeout in seconds")
    parser.add_argument("--out", help="Write full JSON output to this path")
    args = parser.parse_args()

    if not (args.host or args.instance or args.compare):
        parser.error("Specify one of --host, --instance <id>, or --compare <id>")

    adb = AdbRunner(args.serial)
    apk_path = None if args.skip_install else find_bench3d_apk(args.apk)
    payload = {
        "suite": args.suite,
        "warmup_ms": args.warmup_ms,
        "duration_ms": args.duration_ms,
        "cpu_ms": args.cpu_ms,
    }

    run_host = args.host or bool(args.compare)
    guest_id = args.compare or args.instance

    host_summary = None
    guest_summary = None

    if guest_id:
        if apk_path:
            print(f"[Guest {guest_id}] Installing {apk_path.name}...", file=sys.stderr)
            adb.install_guest(guest_id, apk_path)
        print(f"[Guest {guest_id}] Running Bench3D suite={args.suite}...", file=sys.stderr)
        guest_summary = adb.run_guest_suite(
            guest_id, args.suite, args.warmup_ms, args.duration_ms, args.cpu_ms, args.timeout_s
        )
        payload["guest"] = guest_summary
        print(format_single_markdown(f"Guest ({guest_id})", guest_summary))
        print()
        if run_host and args.stop_guest_before_host:
            print(f"[Guest {guest_id}] Stopping before Host run for clean baseline...", file=sys.stderr)
            adb.stop_guest(guest_id)
        if run_host and args.cooldown_s > 0:
            print(f"[Compare] Cooling down {args.cooldown_s}s before Host run...", file=sys.stderr)
            time.sleep(args.cooldown_s)

    if run_host:
        if apk_path:
            print(f"[Host] Installing {apk_path.name}...", file=sys.stderr)
            adb.install_host(apk_path)
        print(f"[Host] Running Bench3D suite={args.suite}...", file=sys.stderr)
        host_summary = adb.run_host_suite(
            args.suite, args.warmup_ms, args.duration_ms, args.cpu_ms, args.timeout_s
        )
        payload["host"] = host_summary
        print(format_single_markdown("Host", host_summary))
        print()

    if host_summary and guest_summary:
        comp = build_comparison(host_summary, guest_summary)
        payload["comparison"] = comp
        print(format_comparison_markdown(comp, host_summary, guest_summary))

    if args.out:
        out_path = Path(args.out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n")
        print(f"\nSaved JSON report to {out_path}", file=sys.stderr)


if __name__ == "__main__":
    main()
