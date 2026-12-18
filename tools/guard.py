#!/usr/bin/env python3
"""Reversible per-user controls for the reviewed HY300 Ultra build."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time


ROOT = Path(__file__).resolve().parents[1]
APKS = {
    "com.htc.eventuploadservice": "27dd85d4c823599347a0f97c8060a14fcae14b7c45e80f8b040c2a768255332e",
    "com.hotack.screensaversdk": "94985ebe8e3c953b57cb9e37139400b933791df510cc66f2ebea4968e53a7c76",
    "com.htc.storeos": "c3da2a4f65dd2257a7175081e19c0defb3574c4cae5cc1cc000f57e8af5381fe",
}
SERVICES = (
    "com.softwinner.vis/.HdmiInputService",
    "com.hysd.vafocus/.LocalService",
    "com.htc.closedialog/.ManualFocusService",
    "com.htc.htcbluetoothremotecontrol/com.htc.bluetoothremotecontrol.service.RemoteControlService",
)
HOME = "com.htc.luminaos/.activity.MainActivity"
ALLOWED_HOMES = (HOME, "local.astra.screen/.Home")
PRIVATE = ROOT / "private"
BACKUP = PRIVATE / "guard-original"


def require(condition, why):
    if not condition:
        raise RuntimeError(why)


def run(*args):
    return subprocess.check_output(args, timeout=30)


class Device:
    def __init__(self, port):
        target = run(ROOT / "tools/connect.sh", port).decode().strip()
        self.adb = ("adb", "-P", "5041", "-s", target)
        require(self.shell("am get-current-user") == "0", "Unexpected Android user")
        require(self.shell("getprop ro.build.product") == "h726-p2", "Unexpected board")
        serial = self.shell("getprop ro.serialno")
        require(serial and serial != "unknown", "Missing device identifier")
        self.identity = hashlib.sha256(serial.encode()).hexdigest()

    def shell(self, command):
        return run(*self.adb, "shell", command).decode(errors="replace").strip()

    def state(self, package):
        info = self.shell("dumpsys package " + package)
        match = re.search(r"User 0:.*?installed=true.*? enabled=(\d+)\b", info)
        require(match, "Cannot determine state of " + package)
        return int(match[1])

    def verify_apk(self, package):
        path = self.shell("pm path " + package).removeprefix("package:")
        require(re.fullmatch(r"/(?:product|data)/app/[\w.~=/+-]+\.apk", path) and ".." not in path,
                "Unexpected APK path for " + package)
        require(self.shell("sha256sum " + path).startswith(APKS[package] + " "),
                "Package has changed. Review it first: " + package)

    def geometry(self):
        props = self.shell("getprop").splitlines()
        keep = sorted(line for line in props if line.startswith("[persist.") and
                      re.search(r"keystone|focus|zoom|hdmisource|panelvalue", line, re.I))
        for corner in ("lt", "lb", "rt", "rb"):
            for axis in "xy":
                key = f"[persist.display.keystone_{corner}{axis}]"
                require(any(s.startswith(key) for s in keep), "Missing " + key)
        return "\n".join(keep)

    def health(self):
        home = self.shell("cmd package resolve-activity --brief -a android.intent.action.MAIN"
                          " -c android.intent.category.HOME")
        require(any(home.endswith(h) for h in ALLOWED_HOMES), "Unexpected home activity")
        services = self.shell("dumpsys activity services | grep 'ServiceRecord{'")
        for service in SERVICES:
            require(service in services, "Missing control service " + service)
        require(self.shell("pm path local.astra.settings").startswith("package:"),
                "Recovery helper missing")
        return services

    def change(self, package, disable):
        require(package in APKS, "Package outside reviewed list")
        command = "disable-user" if disable else "default-state"
        print(self.shell(f"pm {command} --user 0 {package}"), flush=True)
        require(self.state(package) == (3 if disable else 0), "State change failed")


def snapshot(device, folder):
    folder.mkdir(mode=0o700)
    (folder / "geometry.txt").write_text(device.geometry())
    sensor = run(*device.adb, "exec-out", "cat", "/oem/gsensor_data")
    require(len(sensor) == 10, "Unexpected tilt calibration size")
    (folder / "gsensor.bin").write_bytes(sensor)
    for name, command in {
        "disabled": "pm list packages -d --user 0",
        "audio": "dumpsys audio | grep -A6 '^- STREAM_MUSIC:'",
        "display": "wm size; cat /vendor/etc/dispconfigs/default.json",
        "screensaver": "settings get secure screensaver_components",
        "services": "dumpsys activity services | grep 'ServiceRecord{'",
        "board": "for p in ro.build.product ro.build.flavor ro.product.board ro.hardware "
                 "ro.product.cpu.abilist ro.treble.enabled ro.boot.slot_suffix "
                 "ro.build.ab_update ro.virtual_ab.enabled ro.product.firmware "
                 "ro.boot.verifiedbootstate ro.boot.flash.locked ro.boot.vbmeta.device_state; "
                 'do echo "$p=$(getprop "$p")"; done',
    }.items():
        (folder / (name + ".txt")).write_text(device.shell(command))
    (folder / "identity").write_text(device.identity)


def apply(device, backup):
    device.health()
    for package in APKS:
        device.verify_apk(package)
        require(device.state(package) == 0, "Expected factory default for " + package)
    require(not backup.exists(), "Original snapshot exists. Use status or restore.")
    with tempfile.TemporaryDirectory(dir=backup.parent) as tmp:
        stage = Path(tmp) / "before"
        snapshot(device, stage)
        stage.rename(backup)
    print("Saved controls and original package states in", backup, flush=True)
    changes = []
    try:
        for package in APKS:
            changes.append(package)
            device.change(package, True)
            time.sleep(2)
            services = device.health()
            require(package + "/" not in services, "Service still active: " + package)
        require(device.geometry() == (backup / "geometry.txt").read_text(),
                "Picture configuration changed")
    except (Exception, KeyboardInterrupt):
        print("Attempting rollback. Check status afterwards.", file=sys.stderr)
        for package in reversed(changes):
            try:
                device.change(package, False)
            except Exception as error:
                print("Rollback failed for", package, error, file=sys.stderr)
        raise


def restore(device, backup):
    require((backup / "identity").read_text() == device.identity,
            "Backup belongs to a different projector")
    for package in reversed(APKS):
        state = device.state(package)
        if state == 3:
            device.verify_apk(package)
            device.change(package, False)
        else:
            require(state == 0, "Unexpected state, refusing to overwrite " + package)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["status", "apply", "restore"], default="status", nargs="?")
    parser.add_argument("--port", default="5555")
    args = parser.parse_args()
    os.umask(0o077)
    PRIVATE.mkdir(exist_ok=True)
    device = Device(args.port)
    if args.action == "apply":
        apply(device, BACKUP)
    elif args.action == "restore":
        restore(device, BACKUP)
    for package in APKS:
        state = device.state(package)
        print(package, {0: "default", 3: "disabled for user 0"}.get(state, state))
    device.health()
    print("Home, settings helper, HDMI, focus and remote service checks passed")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.SubprocessError) as exc:
        sys.exit(str(exc))
