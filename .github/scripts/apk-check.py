#!/usr/bin/env python3
"""Fail the build when the APK lost something it needs, or regained something this fork removed.

Usage: apk-check.py <apk> <mapping.txt> <abi> <limit in MB, counted in millions like the SIZE report>. Passing says the parts are in the box, not that they
work: a feature that reaches a class by name is only proven by running it (:ide-android-e2e).
"""
import os
import re
import sys
import zipfile

apk, mapping, abi, limit = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4]) * 1_000_000
archive = zipfile.ZipFile(apk)
names = archive.namelist()
problems = []

# What creating a project, completing code and building an APK on the device reads from the APK.
for needed in (
    r"assets/android\.jar",
    r"assets/r8\.dex\.zip",
    r"assets/kotlinc-resources\.zip",
    r"assets/index-prebuilt\.zip",
    rf"lib/{abi}/libaapt2\.so",
    rf"lib/{abi}/libsandboxexec\.so",
    r"kotlin-stdlib\.jar",
    r"kotlin-compose-compiler-plugin\.jar",
    r"processors/room\.zip",
    r"assets/composeResources/dev\.ide\.ui\.generated\.resources/values/strings\..*",
    r"assets/composeResources/dev\.ide\.ui\.generated\.resources/values-de/strings\..*",
    r"assets/composeResources/dev\.ide\.agent\.ui\.generated\.resources/values-de/strings\..*",
    r"assets/composeResources/dev\.ide\.vcs\.ui\.generated\.resources/values-de/strings\..*",
    r"assets/composeResources/dev\.ide\.ui\.generated\.resources/files/i18n/backend-de\.json",
):
    if not any(re.fullmatch(needed, n) for n in names):
        problems.append(f"missing: {needed}")

for n in names:
    language = re.search(r"/values-([a-zA-Z-]+)/|/i18n/backend-([a-z]+)\.json$", n)
    if language and (language.group(1) or language.group(2)) != "de":
        problems.append(f"language that is not offered: {n}")
    if n.startswith("lib/") and not n.startswith(f"lib/{abi}/"):
        problems.append(f"other ABI: {n}")
    if n.startswith("assets/audience_network"):
        problems.append(f"ad SDK file: {n}")

# Upstream's servers; gradle.properties blanks them.
servers = (b"lqlpkeummmmglikumotx", b"codeassist-judge.vercel.app", b"lucena-tyronscott.workers.dev")
for n in names:
    if "/" not in n and n.endswith(".dex"):
        code = archive.read(n)
        problems += [f"upstream server {s.decode()} in {n}" for s in servers if s in code]

classes = set()
with open(mapping, encoding="utf-8") as lines:
    for line in lines:
        if line[0] not in " #" and line.rstrip().endswith(":"):
            classes.add(line.split(" -> ", 1)[0])
removed = ("com.google.android.gms.ads.", "com.google.firebase.", "com.applovin.", "com.bytedance.", "com.mbridge.",
           "com.unity3d.", "com.facebook.ads.", "com.google.android.play.core.integrity.")
for prefix in removed:
    hits = sum(c.startswith(prefix) for c in classes)
    if hits:
        problems.append(f"{hits} classes from {prefix}*")
for name in ("dev.ide.android.MainActivity", "org.eclipse.jdt.internal.compiler.Compiler",
             "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "com.android.tools.r8.D8"):
    if name not in classes:
        problems.append(f"missing class: {name}")

size = os.path.getsize(apk)
if size > limit:
    problems.append(f"{size / 1e6:.1f} MB is over the limit of {sys.argv[4]} MB")

for p in problems[:40]:
    print("CHECK", p)
print(f"CHECK {'failed' if problems else 'ok'}: {len(names)} files, {len(classes)} classes, {size / 1e6:.1f} MB")
sys.exit(1 if problems else 0)
