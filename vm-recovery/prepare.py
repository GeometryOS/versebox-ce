# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 VerseBox contributors
"""Stage pinned Skyward sources and build a kernel-less Android v3 boot image.
Only the VM adapter is compiled as an entry point. No phone firmware is used.
"""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import urllib.request
import zipfile
import zlib

BASE = Path(__file__).resolve().parent
BUILD = BASE / "build"
UPSTREAM = BUILD / "upstream"
COMMIT = "c5e09f6eb644e75e051b309f98d6745ccbc97d81"
TREE = "a35933b56dba86ababb90ac8fa53933dba490a6f8ebc103983fbd0f746c5361f"
TARGET = "aarch64-linux-android"
RUST = "1.100.0"
PAGE = 4096


def wanted(name):
    return name in ("Cargo.toml", "LICENSE") or (
        name.startswith(("crates/", "resources/fonts/"))
        and not name.startswith("crates/skyward-preview/")
        and name.endswith((".rs", ".toml", ".ttf", ".txt"))
    )


def tree_hash(root):
    digest = hashlib.sha256()
    names = sorted(file.relative_to(root).as_posix()
                   for region in ("crates", "resources/fonts")
                   for file in (root / region).rglob("*") if file.is_file())
    names = sorted(["Cargo.toml", "LICENSE"] + [name for name in names if wanted(name)])
    for name in names:
        digest.update(name.encode())
        digest.update(hashlib.sha256((root / name).read_bytes()).digest())
    return digest.hexdigest(), names


def stage(source, offline=False):
    if source is None and UPSTREAM.is_dir() and tree_hash(UPSTREAM)[0] == TREE:
        return
    BUILD.mkdir(parents=True, exist_ok=True)
    if source is None:
        archive = BUILD / ("skyward-" + COMMIT + ".zip")
        if not archive.is_file():
            if offline:
                raise FileNotFoundError("offline build needs cached Skyward or SKYWARD_SOURCE")
            with urllib.request.urlopen(f"https://codeload.github.com/kirklin/skyward/zip/{COMMIT}", timeout=120) as response:
                with archive.with_suffix(".part").open("wb") as out:
                    shutil.copyfileobj(response, out)
            archive.with_suffix(".part").replace(archive)
        source = BUILD / "download" / COMMIT
        with zipfile.ZipFile(archive) as z:
            for entry in z.infolist():
                name = entry.filename.removeprefix(f"skyward-{COMMIT}/")
                if not wanted(name):
                    continue
                path = source / name
                if not path.resolve().is_relative_to(source.resolve()):
                    raise ValueError(name)
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(z.read(entry))
    digest, names = tree_hash(source)
    if digest != TREE:
        raise ValueError(f"Skyward source mismatch: {digest} expected {TREE}")
    for name in names:
        dst = UPSTREAM / name
        dst.parent.mkdir(parents=True, exist_ok=True)
        if not dst.exists() or dst.read_bytes() != (source / name).read_bytes():
            shutil.copyfile(source / name, dst)
    if tree_hash(UPSTREAM)[0] != TREE:
        raise ValueError("unexpected files in staged Skyward sources")
    print(f"Skyward {COMMIT} source {digest}", flush=True)


def cpio(entries):
    out = bytearray()
    for ino, (name, data) in enumerate([*entries, ("TRAILER!!!", b"")], 1):
        mode = 0o100755 if name == "system/bin/recovery" else 0o100644
        fields = [ino, mode, 0, 0, 1, 0, len(data), 0, 0, 0, 0, len(name) + 1, 0]
        out += b"070701" + b"".join(b"%08x" % n for n in fields)
        out += name.encode("ascii") + b"\0"
        out += bytes(-len(out) % 4)
        out += data
        out += bytes(-len(out) % 4)
    return out


def image(binary, entry):
    fonts = UPSTREAM / "resources/fonts"
    entries = [
        ("system/bin/recovery", binary),
        ("skyward/MiSansVF.ttf", (fonts / "MiSansVF.ttf").read_bytes()),
        ("skyward/KirkMono-Regular.ttf", (fonts / "KirkMono-Regular.ttf").read_bytes()),
        ("skyward/KirkMono-OFL.txt", (fonts / "KirkMono-OFL.txt").read_bytes()),
        ("skyward/LICENSE", (UPSTREAM / "LICENSE").read_bytes()),
        ("skyward/entry", entry.encode("ascii")),
    ]
    encoder = zlib.compressobj(6, zlib.DEFLATED, 31)
    ramdisk = encoder.compress(cpio(entries)) + encoder.flush()
    header = bytearray(PAGE)
    struct.pack_into("<8sIIII4x12xI", header, 0, b"ANDROID!", 0, len(ramdisk), 0, 1580, 3)
    return header + ramdisk + bytes(-len(ramdisk) % PAGE)


def tools(ndk, windows):
    host = "windows-x86_64" if windows else "linux-x86_64"
    directory = ndk / "toolchains/llvm/prebuilt" / host / "bin"
    return (directory / (TARGET + "28-clang" + (".cmd" if windows else "")),
            directory / ("llvm-ar.exe" if windows else "llvm-ar"))


def build(ndk, offline, test):
    temp = BUILD / "tmp"
    temp.mkdir(exist_ok=True)
    env = dict(os.environ, CARGO_TARGET_DIR=str(BUILD / "cargo"), TEMP=str(temp), TMP=str(temp))
    args = ["cargo", "+" + RUST, "test" if test else "build", "--release", "--locked"]
    if offline:
        args.append("--offline")
    if not test:
        linker, ar = tools(ndk, sys.platform == "win32")
        if not linker.is_file() or not ar.is_file():
            raise ValueError(f"missing NDK tools: {linker}, {ar}")
        env.update(CC_aarch64_linux_android=str(linker), AR_aarch64_linux_android=str(ar),
                   CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=str(linker),
                   CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,--no-undefined")
        args += ["--target", TARGET]
    subprocess.run(args, cwd=BASE / "skyward", env=env, check=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", type=Path)
    parser.add_argument("--ndk", type=Path)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--stage", action="store_true")
    parser.add_argument("--test", action="store_true")
    parser.add_argument("--files-image", type=Path)
    args = parser.parse_args()
    stage(args.source, args.offline)
    if args.stage:
        return
    if args.test:
        build(None, args.offline, True)
        return
    if args.files_image is None:
        build(args.ndk, args.offline, False)
    binary = (BUILD / "cargo" / TARGET / "release/libversebox_recovery.so").read_bytes()
    if binary[:6] != b"\x7fELF\x02\x01" or binary[16:20] != b"\x03\0\xb7\0":
        raise ValueError("expected little-endian AArch64 ELF shared object")
    if args.files_image:
        args.files_image.write_bytes(image(binary, "files"))
        return
    assets = BUILD / "assets/recovery"
    assets.mkdir(parents=True, exist_ok=True)
    payload = image(binary, "home")
    (assets / "skyward.img").write_bytes(payload)
    (assets / "skyward.sha256").write_text(
        hashlib.sha256(payload).hexdigest() + "\n" + hashlib.sha256(binary).hexdigest() + "\n", encoding="ascii")
    print(f"Skyward {len(payload)} B sha256={hashlib.sha256(payload).hexdigest()}")


if __name__ == "__main__":
    main()
