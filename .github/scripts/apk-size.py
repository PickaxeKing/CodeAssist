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
