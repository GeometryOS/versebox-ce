#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Verify native startup inputs in the final CI APK."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import gzip
import struct
import zipfile

LIB = "lib/arm64-v8a/"
RENDERER = "liba15vm-desktop-window.so"
ALIAS = "liba10vm-desktop-window.so"
MANIFEST = "assets/native-display-inputs.json"


def verify_recovery(archive):
    image = archive.read("assets/recovery/skyward.img")
    expected, program = archive.read("assets/recovery/skyward.sha256").decode("ascii").splitlines()
    if hashlib.sha256(image).hexdigest() != expected or image[:8] != b"ANDROID!":
        raise ValueError("invalid recovery image")
    size = struct.unpack_from("<I", image, 12)[0]
    if struct.unpack_from("<I", image, 40)[0] != 3 or not size:
        raise ValueError("expected recovery boot v3 ramdisk")
    ramdisk = gzip.decompress(image[4096:4096 + size])
    files = {}
    pos = 0
    while pos < len(ramdisk):
        header = ramdisk[pos:pos + 110]
        if header[:6] != b"070701":
            raise ValueError("invalid recovery cpio header")
        length, namesize = int(header[54:62], 16), int(header[94:102], 16)
        pos += 110
        name = ramdisk[pos:pos + namesize - 1].decode("ascii")
        pos = (pos + namesize + 3) & ~3
        if name == "TRAILER!!!":
            break
        if name in files:
            raise ValueError("duplicate recovery member")
        files[name] = ramdisk[pos:pos + length]
        pos = (pos + length + 3) & ~3
    elf = files["system/bin/recovery"]
    if (hashlib.sha256(elf).hexdigest() != program or elf[:6] != b"\x7fELF\x02\x01"
            or elf[16:20] != b"\x03\x00\xb7\x00" or files["skyward/entry"] != b"home"):
        raise ValueError("recovery program or entry mismatch")
    for method in (b"open", b"step", b"close"):
        if b"Java_me_kanadex_geometryos_recovery_Skyward_" + method + b"\x00" not in elf:
            raise ValueError("missing Skyward JNI entry")
    for font in ("MiSansVF.ttf", "KirkMono-Regular.ttf"):
        if not files["skyward/" + font]:
            raise ValueError("missing recovery font")


def verify(apk: Path) -> None:
    with zipfile.ZipFile(apk) as archive:
        members = archive.namelist()
        unique = set(members)
        if len(members) != len(unique):
            raise ValueError("duplicate ZIP members")
        required = {MANIFEST, "assets/kanadex-rom/index.json", "assets/versebox-privacy.jar", LIB + RENDERER,
                    LIB + ALIAS, LIB + "libversebox_kanadex_logo.so",
                    LIB + "liba9vm-source-linker.so"}
        daemons = {LIB + f"libverse-adbd-{api}.so" for api in (28, 29, 35)}
        required.update(daemons)
        missing = sorted(required - unique)
        if missing:
            raise ValueError("missing required members: " + ", ".join(missing))
        for name in sorted(daemons):
            header = archive.read(name)[:20]
            if header[:7] != b"\x7fELF\x02\x01\x01" or header[16:20] != b"\x03\x00\xb7\x00":
                raise ValueError(f"{name} must be an AArch64 PIE")
        verify_recovery(archive)
        with zipfile.ZipFile(io.BytesIO(archive.read("assets/versebox-privacy.jar"))) as bridge:
            dex = bridge.read("classes.dex")
            if not dex.startswith(b"dex\n") or b"Lme/kanadex/geometryos/bridge/PrivacyBridge;" not in dex:
                raise ValueError("invalid guest privacy bridge")
        a9_linker = archive.read(LIB + "liba9vm-source-linker.so")
        if len(a9_linker) < 20 or a9_linker[:7] != b"\x7fELF\x02\x01\x01" or a9_linker[18:20] != b"\xb7\x00":
            raise ValueError("A9 resident linker is not a little-endian AArch64 ELF")
        if b"A10VM direct execution requires an absolute path" not in a9_linker:
            raise ValueError("A9 resident linker lacks direct execution; rebuild and publish the A9 ROM from source")
        manifest = json.loads(archive.read(MANIFEST))
        entries = manifest["files"]
        names = [entry["name"] for entry in entries]
        if RENDERER not in names or len(names) != len(set(names)):
            raise ValueError("renderer manifest must list the A15 window library exactly once")
        for entry in entries:
            name = entry["name"]
            if not re.fullmatch(r"lib[A-Za-z0-9_.+-]+.so", name):
                raise ValueError(f"invalid renderer manifest member: {name}")
            data = archive.read(LIB + name)
            if data[:7] != b"\x7fELF\x02\x01\x01" or data[18:20] != b"\xb7\x00":
                raise ValueError(f"{name} is not a little-endian AArch64 ELF")
            if len(data) != entry["bytes"] or hashlib.sha256(data).hexdigest() != entry["sha256"]:
                raise ValueError(f"{name} differs from its manifest size or SHA-256")
        renderer = archive.read(LIB + RENDERER)
        if not all(tag in renderer for tag in (b".renderer", b"Imagination Technologies", b"Nvidia")):
            raise ValueError("renderer lacks per-window GPU profiles")
        if archive.read(LIB + ALIAS) != renderer:
            raise ValueError("A10 renderer alias differs from the source-built A15 renderer")
        codec = manifest["codec"]
        if not re.fullmatch(r"[0-9a-f]{64}", codec) or codec.encode("ascii") not in renderer:
            raise ValueError("renderer does not contain its manifest codec")
        peer = LIB + "liba15vm-desktop-gpu-host.so"
        if peer in unique and codec.encode("ascii") not in archive.read(peer):
            raise ValueError("renderer codec differs from the packaged A15 desktop GPU host")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    args = parser.parse_args()
    try:
        verify(args.apk)
    except (OSError, ValueError, KeyError, TypeError, zipfile.BadZipFile) as error:
        parser.exit(1, f"{args.apk}: {error}\n")
    print(f"{args.apk}: native startup inputs verified")


if __name__ == "__main__":
    main()
