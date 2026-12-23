# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 VerseBox contributors
"""Watch one VerseBox instance with the local Android SDK. Stop with Ctrl+C.

Copy the command from that computer's detail page. The address is pinned to the
phone. DNS-SD is only a discovery hint. Run on a trusted LAN, never on public
Wi-Fi. No adb server restart or changes to global auto-connect preferences.
"""
import argparse
from ipaddress import IPv4Address
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time


def platform_tools():
    executable = "adb.exe" if os.name == "nt" else "adb"
    on_path = shutil.which(executable)
    if on_path:
        return on_path
    roots = [os.environ.get(k) for k in ("ANDROID_SDK_ROOT", "ANDROID_HOME")]
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        roots.append(Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk")
    for root in roots:
        if root:
            candidate = Path(root) / "platform-tools" / executable
            if candidate.is_file():
                return str(candidate)
    raise FileNotFoundError("Install Android SDK Platform-Tools or set ANDROID_HOME")


class Watch:
    def __init__(self, address, instance, computer, report=print):
        self.address = IPv4Address(address)
        if not (self.address.is_private and not self.address.is_loopback and
                not self.address.is_link_local and not self.address.is_unspecified):
            raise ValueError("A private LAN IPv4 address is required")
        for tag in (instance, computer):
            if not re.fullmatch("[a-f0-9]{16}", tag):
                raise ValueError("Copy the command from the computer detail page")
        self.name = re.compile(rf"adb-vb-{instance}-(all|{computer})-[a-f0-9]{{8}}")
        self.seen = set()
        self.retries = {}
        self.report = report
        self.pending = None
        self.last_status = None

    def status(self, endpoint, message):
        if (endpoint, message) != self.last_status:
            self.report(f"{endpoint}  {message}")
            self.last_status = (endpoint, message)

    def observe(self, endpoint, state):
        if state in {"unauthorized", "authorizing"}:
            self.pending = endpoint
            self.status(endpoint, "Waiting for authorization in VerseBox")
        elif state == "device":
            self.pending = None
            self.status(endpoint, "Connected")
        elif state == "offline":
            self.status(endpoint, "Offline")
        else:
            self.pending = None
            self.status(endpoint, "Connection closed")

    def records(self, listing):
        for line in listing.splitlines():
            fields = line.split()
            if len(fields) != 3 or fields[1].rstrip(".") != "_adb._tcp":
                continue
            name, _, endpoint = fields
            host, _, port = endpoint.rpartition(":")
            if (self.name.fullmatch(name) and host == str(self.address) and
                    re.fullmatch("[0-9]{1,5}", port) and 1024 <= int(port) <= 65535):
                yield name, f"{host}:{int(port)}"

    def tick(self, adb):
        records = set(self.records(adb("mdns", "services")))
        fresh = records - self.seen
        if not fresh and not self.pending:
            return
        states = dict(row.split()[:2] for row in adb("devices").splitlines()
                      if len(row.split()) >= 2)
        if self.pending:
            self.observe(self.pending, states.get(self.pending))
        if not fresh:
            return
        endpoints = {endpoint for _, endpoint in fresh}
        if len(endpoints) != 1:
            # Wait out stale DNS-SD entries on a port change.
            return
        endpoint = next(iter(endpoints))
        if states.get(endpoint) in {"device", "unauthorized", "authorizing"}:
            self.observe(endpoint, states[endpoint])
        else:
            result = adb("connect", endpoint)
            # The SDK can return before the user has answered the authorization dialog.
            if any(term in result.lower() for term in ("connected to", "authenticate", "unauthorized")):
                self.pending = endpoint
                self.status(endpoint, "Checking ADB transport")
            else:
                self.status(endpoint, result.strip() or "Connection failed")
                failures = self.retries.get(endpoint, 0) + 1
                self.retries[endpoint] = failures
                if failures < 3:
                    return
            self.retries.pop(endpoint, None)
        # Do not fight an explicit disconnect or rejection on the same listener.
        self.seen.update(fresh)
        if len(self.seen) > 256:
            self.seen = records


def self_test():
    address = "192.168.1.14"
    vm = "0" * 16
    pc = "1" * 16
    messages = []
    watcher = Watch(address, vm, pc, messages.append)
    calls = []
    listing = []
    devices = []

    def adb(*args):
        if args == ("mdns", "services"):
            return "\n".join(listing)
        if args == ("devices",):
            return "\n".join(devices)
        calls.append(args)
        return "failed to authenticate"

    def row(token, host=address, computer="all", instance=vm, port=16001):
        return f"adb-vb-{instance}-{computer}-{token}  _adb._tcp.\t{host}:{port}"

    listing.extend([row("22222222", host="192.168.1.99"), row("33333333", computer="2"*16),
                    row("44444444", instance="3"*16), row("55555555", port=22),
                    row("66666666").replace("_adb.", "_adb-tls-connect.")])
    watcher.tick(adb)
    assert not calls
    listing.append(row("aaaaaaaa"))
    watcher.tick(adb)
    watcher.tick(adb)
    assert calls == [("connect", "192.168.1.14:16001")]
    listing.append(row("bbbbbbbb", computer=pc))
    watcher.tick(adb)
    assert len(calls) == 2
    devices.append("192.168.1.14:16001\tunauthorized")
    listing.append(row("cccccccc"))
    watcher.tick(adb)
    assert messages[-1].endswith("Waiting for authorization in VerseBox")
    before = len(messages)
    watcher.tick(adb)
    assert len(messages) == before
    devices[:] = ["192.168.1.14:16001\tdevice"]
    watcher.tick(adb)
    assert messages[-1].endswith("Connected")
    assert watcher.pending is None
    devices.clear()
    watcher.tick(adb)
    assert len(calls) == 2
    listing[:] = [row("dddddddd", port=16002)]
    watcher.tick(adb)
    assert calls[-1] == ("connect", "192.168.1.14:16002")
    devices[:] = ["192.168.1.14:16002\tunauthorized"]
    watcher.tick(adb)
    devices.clear()
    watcher.tick(adb)
    assert messages[-1].endswith("Connection closed")
    assert len(calls) == 3 and watcher.pending is None
    print("VerseBox discovery tests passed")


def main():
    if sys.argv[1:] == ["--self-test"]:
        self_test()
        return
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phone")
    parser.add_argument("instance")
    parser.add_argument("computer")
    args = parser.parse_args()
    watcher = Watch(args.phone, args.instance, args.computer, lambda line: print(line, flush=True))
    executable = platform_tools()

    def adb(*command):
        result = subprocess.run([executable, *command], capture_output=True, text=True,
                                errors="replace", timeout=12)
        if result.returncode and command[0] != "connect":
            raise OSError(result.stderr.strip() or result.stdout.strip())
        return result.stdout + result.stderr

    print(adb("mdns", "check").strip())
    print(f"Watching {args.phone} for VerseBox ADB. Ctrl+C to stop.", flush=True)
    while True:
        try:
            watcher.tick(adb)
        except (OSError, subprocess.TimeoutExpired) as error:
            print(error, file=sys.stderr)
            time.sleep(4)
        time.sleep(2)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
    except (OSError, ValueError, subprocess.TimeoutExpired) as error:
        sys.exit(str(error))
