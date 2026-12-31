#!/usr/bin/env python3
"""Inventory Gfxstream host calls against Khronos vk.xml. No device writes."""
import argparse
from collections import Counter, defaultdict
import csv
import json
from pathlib import Path
import re
import tempfile
import xml.etree.ElementTree as ET

from build_gfxstream import prepare_source

VERSIONS = ("1.1", "1.2", "1.3", "1.4")
CALL = re.compile(r"\b(\w+)\s*(?:->|\.)\s*(vk[A-Z]\w+)\s*\(")


def includes_vulkan(node, attr="api"):
    return "vulkan" in node.get(attr, "vulkan").split(",")


def registry(path):
    root = ET.parse(path).getroot()
    core = {}
    extensions = defaultdict(set)
    aliases = defaultdict(set)
    for command in root.findall("commands/command[@alias]"):
        if includes_vulkan(command):
            aliases[command.get("alias")].add(command.get("name"))
            aliases[command.get("name")].add(command.get("alias"))
    for feature in root.findall("feature"):
        if includes_vulkan(feature):
            for req in feature.findall("require"):
                if includes_vulkan(req):
                    for cmd in req.findall("command"):
                        if includes_vulkan(cmd):
                            core.setdefault(cmd.get("name"), feature.get("number"))
    for ext in root.findall("extensions/extension"):
        if includes_vulkan(ext, "supported"):
            for req in ext.findall("require"):
                if includes_vulkan(req):
                    for cmd in req.findall("command"):
                        if includes_vulkan(cmd):
                            extensions[cmd.get("name")].add(ext.get("name"))
    return core, extensions, aliases


def calls(source):
    sites = defaultdict(list)
    for path in sorted(source.rglob("*.cpp")):
        name = path.relative_to(source).as_posix()
        if "test" in name or "snapshot" in name or name.startswith("cereal/"):
            continue
        # Exclude snapshot()->vkFoo(), which records an opcode without calling the driver.
        code = re.sub(r"/\*.*?\*/|//[^\n]*", lambda m: "\n" * m[0].count("\n"),
                      path.read_text(), flags=re.S)
        for match in CALL.finditer(code):
            if match[1] != "mImpl":
                sites[match[2]].append(f"{name}:{code.count(chr(10), 0, match.start()) + 1}")
    if not sites:
        raise ValueError(f"No Vulkan dispatch calls found under {source}")
    return sites


def read_device(path):
    data = json.loads(path.read_text())
    if len(data["devices"]) != 1:
        raise ValueError("Supply one physical device per profile")
    return data, data["devices"][0]


def api_version(number):
    v = int(number)
    return f"{(v >> 22) & 127}.{(v >> 12) & 1023}.{v & 4095}"


def names(obj):
    return {e["extensionName"] for e in obj["extensions"]}


def profile(data, device):
    version = api_version(device["properties"]["apiVersion"]).rsplit(".", 1)[0]
    return version, names(data) | names(device)


def compare(host, guest):
    # vkjson includes identifying fields. Report only capabilities. A virtual
    # extension may be implemented by the loader or the bridge, so flag for review.
    h, g = host[1], guest[1]
    lines = []
    for label, (data, device) in (("host", host), ("guest", guest)):
        lines.append(f"{label} loader={api_version(data['apiVersion'])} "
                     f"physical={api_version(device['properties']['apiVersion'])} "
                     f"extensions={len(names(device))}")
    lines.append(f"common device extensions={len(names(h) & names(g))}")
    for label, left, right in (("guest", g, h), ("host", h, g)):
        for ext in sorted(names(left) - names(right)):
            lines.append(f"{label} only: {ext}")
    for key in sorted(h["features"].keys() | g["features"].keys()):
        if h["features"].get(key) != g["features"].get(key):
            lines.append(f"feature {key}: {h['features'].get(key)} -> {g['features'].get(key)}")
    hf, gf = dict(h["formats"]), dict(g["formats"])
    lines.append(f"format counts: {len(hf)} -> {len(gf)}")
    for fmt in sorted(hf.keys() | gf.keys()):
        if hf.get(fmt) != gf.get(fmt):
            lines.append(f"format {int(fmt)}: {hf.get(fmt)} -> {gf.get(fmt)}")
    return "\n".join(lines) + "\n"


def inventory(source, xml, out, device=None):
    core, extensions, aliases = registry(xml)
    sites = calls(source)
    counts = Counter()
    writer = csv.writer(out, delimiter="\t", lineterminator="\n")
    writer.writerow(["command", "core_since", *VERSIONS, "extension", "aliases",
                     "profile_candidates", "call_sites"])
    for name in sorted(sites):
        since = core.get(name)
        counts[max("1.1", since) if since else "extension" if extensions[name] else "other"] += 1
        candidates = []
        if device:
            version, available = device
            for fn in sorted({name} | aliases[name]):
                if (fn in core and core[fn] <= version) or extensions[fn] & available:
                    candidates.append(fn)
        writer.writerow([name, since or "-", *("core" if since and since <= v else "-" for v in VERSIONS),
                         ",".join(sorted(extensions[name])), ",".join(sorted(aliases[name])),
                         ",".join(candidates), ",".join(sites[name])])
    print(f"{len(sites)} unique commands, {sum(map(len, sites.values()))} sites", dict(counts))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--backend", type=Path, help="Patched Gfxstream checkout")
    source.add_argument("--cache", type=Path, help="Local cache containing gfxstream.tgz")
    parser.add_argument("--xml", type=Path, help="Defaults to the pinned Gfxstream registry")
    parser.add_argument("--vkjson", type=Path, help="Optional output of adb shell cmd gpu vkjson")
    parser.add_argument("--guest-vkjson", type=Path, help="Compare a guest capture with --vkjson")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    host = read_device(args.vkjson) if args.vkjson else None
    if args.guest_vkjson:
        if not host:
            parser.error("--guest-vkjson requires --vkjson")
        print(compare(host, read_device(args.guest_vkjson)), end="")
    with tempfile.TemporaryDirectory() as tmp, args.out.open("w", newline="") as output:
        backend = args.backend or prepare_source(args.cache.resolve(), Path(tmp))
        inventory(backend / "host/vulkan",
                  args.xml or backend / "third_party/vulkan_docs/xml/vk.xml",
                  output, profile(*host) if host else None)
