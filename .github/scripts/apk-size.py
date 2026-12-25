#!/usr/bin/env python3
"""Report what takes up space in an APK: by area and by largest file. Usage: apk-size.py <apk> [label]"""
import collections
import os
import re
import sys
import zipfile

apk, label = sys.argv[1], (sys.argv[2] if len(sys.argv) > 2 else "apk")


def area(name):
    parts = name.split("/")
    if len(parts) == 1:
        return "dex" if name.endswith(".dex") else name
    if parts[0] == "lib":
        return "/".join(parts[:2])
    if parts[0] == "assets":
        return "assets/" + ("/".join(parts[1:3]) if len(parts) > 2 else parts[1])
    return parts[0]


packed, raw, locales = collections.Counter(), collections.Counter(), collections.Counter()
entries = zipfile.ZipFile(apk).infolist()
for e in entries:
    packed[area(e.filename)] += e.compress_size
    raw[area(e.filename)] += e.file_size
    m = re.search(r"/values-([a-zA-Z-]+)/|/i18n/[a-z]+-([a-zA-Z-]+)\.json$", e.filename)
    if m:
        locales[m.group(1) or m.group(2)] += e.compress_size

print(f"SIZE {label} total {os.path.getsize(apk)}")
for name, size in packed.most_common(30):
    print(f"SIZE {label} area {size} {raw[name]} {name}")
for name, size in locales.most_common():
    print(f"SIZE {label} locale {size} {name}")
for e in sorted(entries, key=lambda e: -e.compress_size)[:45]:
    print(f"SIZE {label} file {e.compress_size} {e.file_size} {e.filename}")


# --- code by package --------------------------------------------------------------------------------------
# What each package contributes to the dex: its class records, member lists and bytecode. Strings, types and
# debug info are shared between classes and stay unattributed. R8 renames classes, so pass its mapping.txt.
def uleb(b, p):
    value = shift = 0
    while True:
        c = b[p]
        p += 1
        value |= (c & 0x7F) << shift
        if c < 0x80:
            return value, p
        shift += 7


def class_sizes(dex):
    u32 = lambda at: int.from_bytes(dex[at:at + 4], "little")
    strings, types, defs, count = u32(0x3C), u32(0x44), u32(0x64), u32(0x60)
    for at in range(defs, defs + 32 * count, 32):
        _, start = uleb(dex, u32(strings + 4 * u32(types + 4 * u32(at))))
        name = dex[start:dex.index(0, start)].decode("utf-8", "replace")[1:-1].replace("/", ".")
        size, p = 32, u32(at + 24)
        if p:
            begin = p
            fields_static, p = uleb(dex, p)
            fields, p = uleb(dex, p)
            direct, p = uleb(dex, p)
            virtual, p = uleb(dex, p)
            for _ in range(fields_static + fields):
                _, p = uleb(dex, p)
                _, p = uleb(dex, p)
            for _ in range(direct + virtual):
                _, p = uleb(dex, p)
                _, p = uleb(dex, p)
                code, p = uleb(dex, p)
                if code:
                    tries = int.from_bytes(dex[code + 6:code + 8], "little")
                    size += 16 + 2 * u32(code + 12) + 8 * tries
            size += p - begin
        yield name, size


if len(sys.argv) > 3 and os.path.exists(sys.argv[3]):
    original = {}
    with open(sys.argv[3], encoding="utf-8") as mapping:
        for line in mapping:
            if line[0] not in " #" and line.rstrip().endswith(":"):
                before, _, after = line.rstrip()[:-1].partition(" -> ")
                original[after] = before
else:
    original = {}

packages, classes, total = collections.Counter(), collections.Counter(), 0
with zipfile.ZipFile(apk) as z:
    for e in entries:
        if "/" not in e.filename and e.filename.endswith(".dex"):
            for name, size in class_sizes(z.read(e)):
                parts = original.get(name, name).split(".")[:-1]
                total += size
                for depth in range(1, 5):
                    if len(parts) >= depth:
                        packages[".".join(parts[:depth])] += size
                        classes[".".join(parts[:depth])] += 1
print(f"SIZE {label} code-attributed {total}")
for name, size in packages.most_common(170):
    print(f"SIZE {label} package {size} {classes[name]} {name}")
