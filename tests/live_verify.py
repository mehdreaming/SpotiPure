#!/usr/bin/env python3
"""Live ADB verification for com.mehdreaming.spotipure + com.spotify.music on HIMVFAAMIZIJ69LV."""
import os
import shutil
import subprocess
import sys
import time

ADB = shutil.which("adb") or os.path.join(
    os.environ.get("ANDROID_HOME") or os.environ.get("LOCALAPPDATA", "") + r"\Android\Sdk",
    "platform-tools", "adb.exe" if os.name == "nt" else "adb"
)
SERIAL = os.environ.get("ANDROID_SERIAL", "")


def adb(*args: str, check: bool = True) -> str:
    cmd = [ADB] + (["-s", SERIAL] if SERIAL else []) + [*args]
    res = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
    if check and res.returncode != 0:
        raise RuntimeError(f"adb failed ({res.returncode}): {' '.join(cmd)}\n{res.stdout}\n{res.stderr}")
    return (res.stdout or "") + (res.stderr or "")


def main() -> int:
    print("[1] Checking device & root...")
    print(adb("shell", "id", check=False).strip())
    su_out = adb("shell", "su", "-c", "id", check=False).strip()
    print("su:", su_out or "denied/unavailable")

    print("[2] Syncing SpotiPure config (verboseHookLog=true) & restarting com.spotify.music...")
    adb("shell", "am", "start", "-n", "com.mehdreaming.spotipure/.MainActivity")
    time.sleep(1.5)
    adb(
        "shell", "content", "insert",
        "--uri", "content://com.mehdreaming.spotipure.bridge/config",
        "--bind", "masterEnabled:b:true",
        "--bind", "filterAudioVideoAds:b:true",
        "--bind", "autoSkipFailsafe:b:true",
        "--bind", "filterSponsoredCards:b:true",
        "--bind", "verboseHookLog:b:true",
    )
    adb("shell", "am", "force-stop", "com.spotify.music")
    adb("logcat", "-c")
    adb("shell", "monkey", "-p", "com.spotify.music", "-c", "android.intent.category.LAUNCHER", "1")
    time.sleep(5)

    print("[3] Checking BridgeProvider /status & /logs after launch...")
    print(adb("shell", "content", "query", "--uri", "content://com.mehdreaming.spotipure.bridge/status", check=False).strip())
    print(adb("shell", "content", "query", "--uri", "content://com.mehdreaming.spotipure.bridge/logs", check=False).strip())

    print("[4] Playing & skipping tracks (KEYCODE_MEDIA_PLAY + 6x KEYCODE_MEDIA_NEXT)...")
    adb("shell", "input", "keyevent", "126")  # KEYCODE_MEDIA_PLAY
    time.sleep(2)
    for i in range(6):
        adb("shell", "input", "keyevent", "87")  # KEYCODE_MEDIA_NEXT
        time.sleep(2)

    print("[5] Post-skip BridgeProvider /status & /logs...")
    status = adb("shell", "content", "query", "--uri", "content://com.mehdreaming.spotipure.bridge/status", check=False).strip()
    logs = adb("shell", "content", "query", "--uri", "content://com.mehdreaming.spotipure.bridge/logs", check=False).strip()
    print("STATUS:", status)
    print("LOGS:", logs)

    print("[6] Media session state:")
    ms = adb("shell", "dumpsys", "media_session", check=False)
    for line in ms.splitlines():
        if any(k in line for k in ("spotify", "metadata:", "state=PlaybackState")):
            print(" ", line.strip())

    print("[7] Logcat (SpotiPure / Vector / AndroidRuntime:E):")
    lc = adb("logcat", "-d", check=False)
    for line in lc.splitlines():
        if any(k in line for k in ("SpotiPure", "Vector", "LSPosed", "AndroidRuntime")) and ("spotify" in line.lower() or "spotipure" in line.lower() or "SpotiPure" in line or "AndroidRuntime" in line or "VectorModuleManager" in line):
            print(" ", line)

    return 0


if __name__ == "__main__":
    sys.exit(main())
