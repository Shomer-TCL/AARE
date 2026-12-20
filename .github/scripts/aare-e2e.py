#!/usr/bin/env python3
"""Check the stock Android installation boundary, not physical USB projection."""

from pathlib import Path
import subprocess

PACKAGE = "com.shomer.aare"
AUTHORITY = "content://com.shomer.aare.carapps/apps"
PERMISSION = "com.shomer.aare.permission.CAR_APPS"


def adb(*args, check=True):
    return subprocess.run(
        ["adb", *args], check=check, text=True,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=40,
    ).stdout.strip()


def main():
    if adb("shell", "getprop", "ro.kernel.qemu") != "1":
        raise RuntimeError("This smoke test requires a disposable Android emulator.")
    apk = Path("app/build/outputs/apk/debug/app-debug.apk")
    if not apk.is_file() or "Success" not in adb("install", str(apk)):
        raise AssertionError("The AARE debug APK did not install.")
    if not adb("shell", "pm", "path", PACKAGE).startswith("package:"):
        raise AssertionError(f"Package manager does not see {PACKAGE}.")

    # Shell is not a same-signed ROM Settings caller. Require the explicit IPC permission denial:
    # a missing provider, bad URI, app crash, or empty result must not count as a pass.
    result = adb("shell", "content", "query", "--uri", AUTHORITY, check=False)
    if "Permission Denial" not in result or PERMISSION not in result:
        raise AssertionError(f"Expected protected provider to deny shell, got: {result}")
    print("AARE installed as com.shomer.aare; stock shell was denied the Car apps provider.")


if __name__ == "__main__":
    main()
