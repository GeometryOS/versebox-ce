# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 VerseBox contributors
"""Build AOSP's TCP daemon as a PIE for each guest linker.
Only the NDK libraries enter the link. Native tools and objects stay local to the build.
"""
import argparse
import concurrent.futures
import hashlib
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
APIS = (28, 29, 35)


def toolchain(ndk, system=sys.platform):
    host = {"win32": "windows", "darwin": "darwin", "linux": "linux"}[system]
    return ndk / "toolchains/llvm/prebuilt" / (host + "-x86_64") / "bin", (
        ".exe" if host == "windows" else "")


def build(ndk, output, api):
    tools, suffix = toolchain(ndk)
    compiler = [str(tools / ("clang++" + suffix)), f"--target=aarch64-linux-android{api}"] if api else [
        "clang++", "-include", "cstring", "-include", "limits", "-include", "functional"
    ]
    flags = compiler + [
             "-std=c++20", "-DADB_HOST=0", "-D_GNU_SOURCE", "-O2", "-fPIE",
             "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden",
             "-Iaosp/adb", "-Iaosp/adb/daemon/include", "-Iaosp/base/include",
             "-Iaosp/libcutils/include", "-Wno-deprecated-declarations"]
    sources = sorted(ROOT.rglob("*.cpp"))
    obj = output.parent / "objects" / str(api)
    obj.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256(str(flags).encode())
    for header in sorted(ROOT.rglob("*.h")):
        digest.update(header.read_bytes())
    def compile_unit(source):
        name = source.relative_to(ROOT).as_posix()
        target = obj / (name.replace("/", "_") + ".o")
        stamp = target.with_suffix(".sha256")
        key = digest.copy()
        key.update(source.read_bytes())
        if not target.exists() or not stamp.exists() or stamp.read_text() != key.hexdigest():
            result = subprocess.run(flags + ["-c", name, "-o", str(target)], cwd=ROOT,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            if result.returncode:
                sys.stderr.buffer.write(result.stdout)
                return None
            stamp.write_text(key.hexdigest())
        return str(target)

    with concurrent.futures.ThreadPoolExecutor(max_workers=min(6, os.cpu_count() or 2)) as pool:
        objects = list(pool.map(compile_unit, sources))
    if None in objects:
        sys.exit(1)
    # A Linux owner can change metadata that an Android app's guest shell cannot.
    sync = obj / "aosp_adb_daemon_file_sync_service.cpp.o"
    nm = tools / ("llvm-nm" + suffix) if api else "nm"
    imports = subprocess.check_output([nm, "-u", str(sync)], text=True)
    ownership = {"chown", "fchown", "lchown", "fchownat"}.intersection(imports.split())
    if ownership:
        sys.exit(f"SYNC must preserve guest ownership: {sorted(ownership)}")
    if not api:
        output.mkdir(parents=True, exist_ok=True)
        subprocess.run(flags + objects + ["-pthread", "-Wl,--gc-sections", "-o", str(output / "adbd")],
                       cwd=ROOT, check=True)
        return
    dest = output / "arm64-v8a" / f"libverse-adbd-{api}.so"
    dest.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(flags + objects + ["-pie", "-static-libstdc++", "-llog", "-Wl,--gc-sections",
                   "-Wl,-z,max-page-size=16384", "-Wl,--no-undefined", "-Wl,-s", "-o", str(dest)],
                   cwd=ROOT, check=True)
    elf = subprocess.check_output([tools / ("llvm-readelf" + suffix), "-hld", dest], text=True)
    if not all(v in elf for v in ("ELF64", "AArch64", "INTERP", "DYN")) or "libc++_shared" in elf:
        raise RuntimeError(elf)
    print(dest, dest.stat().st_size, hashlib.sha256(dest.read_bytes()).hexdigest(), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("ndk", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("--linux-test", action="store_true")
    args = parser.parse_args()
    for guest_api in ((0,) if args.linux_test else APIS):
        build(args.ndk.resolve(), args.out.resolve(), guest_api)
