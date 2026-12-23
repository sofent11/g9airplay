#!/usr/bin/env python3
"""Check the wired VPN while ICCOA runs on a dedicated Android SDK emulator with the debug APK."""
from pathlib import Path
from runpy import run_path
import socket
import subprocess
import sys
import tempfile
import threading

if len(sys.argv) != 2 or not sys.argv[1].startswith("emulator-"):
    raise SystemExit("usage: check-vpn.py emulator-5554   (use a disposable SDK emulator)")
adb = ["adb", "-s", sys.argv[1]]
if subprocess.check_output(adb + ["shell", "getprop", "ro.kernel.qemu"]).strip() != b"1":
    raise SystemExit("an Android SDK emulator is required")

with socket.socket() as server:
    server.bind(("127.0.0.1", 0))
    server.listen(3)
    server.settimeout(110)
    port = str(server.getsockname()[1])
    replies = []

    def respond():
        for _ in range(3):
            client, _ = server.accept()
            with client:
                client.settimeout(3)
                if client.recv(1) == b"G":
                    client.sendall(b"G")
                    replies.append(True)

    thread = threading.Thread(target=respond, daemon=True)
    thread.start()
    print("Approve the VPN request on the test emulator if asked.", flush=True)
    result = subprocess.check_output(adb + [
        "shell", "am", "instrument", "-w", "-e", "vpnEchoPort", port,
        "-e", "class", "dev.carbridge.FieldTest#ipv4AndCarLinkRemainAvailableDuringUsbTunnel",
        "dev.carbridge.g9.m6.test/androidx.test.runner.AndroidJUnitRunner"
    ], timeout=130, text=True)
    print(result)
    if "OK (1 test)" not in result or len(replies) != 3:
        raise SystemExit("VPN instrumentation or IPv4 echo failed")

with tempfile.TemporaryDirectory() as directory:
    capture = Path(directory) / "g9-vpn.ts"
    with capture.open("wb") as f:
        subprocess.run(adb + ["exec-out", "run-as", "dev.carbridge.g9.m6", "cat", "cache/g9-vpn.ts"],
                       stdout=f, check=True)
    run_path(str(Path(__file__).with_name("check-m5.py")))["check_grid"](capture, "59")
