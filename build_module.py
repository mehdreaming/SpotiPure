#!/usr/bin/env python3
"""Build, dex, zipalign, sign, and verify the SpotiPure LSPosed APK."""
import os
import shutil
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))


def _find_javac() -> str:
    env_jh = os.environ.get("JAVA_HOME")
    if env_jh:
        cand = os.path.join(env_jh, "bin", "javac.exe" if os.name == "nt" else "javac")
        if os.path.isfile(cand):
            return cand
    which = shutil.which("javac")
    if which:
        return which
    fallback = r"C:\Program Files\Microsoft\jdk-17.0.21.102-hotspot\bin\javac.exe"
    if os.path.isfile(fallback):
        return fallback
    raise RuntimeError("JDK 17 javac not found; set JAVA_HOME or add javac to PATH")


def _find_sdk() -> str:
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(var)
        if val and os.path.isdir(val):
            return val
    local_sdk = os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk")
    if os.path.isdir(local_sdk):
        return local_sdk
    raise RuntimeError("Android SDK not found; set ANDROID_HOME or ANDROID_SDK_ROOT")


JAVAC = _find_javac()
KEYTOOL = os.path.join(os.path.dirname(JAVAC), "keytool.exe" if os.name == "nt" else "keytool")
SDK = _find_sdk()
BT = os.path.join(SDK, "build-tools", "35.0.0")
ANDROID_JAR = os.path.join(SDK, "platforms", "android-35", "android.jar")
AAPT2 = os.path.join(BT, "aapt2.exe" if os.name == "nt" else "aapt2")
D8 = os.path.join(BT, "d8.bat" if os.name == "nt" else "d8")
ZIPALIGN = os.path.join(BT, "zipalign.exe" if os.name == "nt" else "zipalign")
APKSIGNER = os.path.join(BT, "apksigner.bat" if os.name == "nt" else "apksigner")
DEXDUMP = os.path.join(BT, "dexdump.exe" if os.name == "nt" else "dexdump")

BUILD = os.path.join(ROOT, "build")
GEN = os.path.join(BUILD, "gen")
CLASSES = os.path.join(BUILD, "classes")
DEX_DIR = os.path.join(BUILD, "dex")
OUT_APK = os.path.join(ROOT, "dist", "spotipure-lsposed-signed.apk")


def resolve_signing() -> tuple[str, str, str, str]:
    ks = os.environ.get("SPOTIPURE_KEYSTORE")
    if ks and os.path.isfile(ks):
        alias = os.environ.get("SPOTIPURE_KEY_ALIAS", "spotipure")
        ks_pass = os.environ.get("SPOTIPURE_KS_PASS", "android")
        key_pass = os.environ.get("SPOTIPURE_KEY_PASS", ks_pass)
        return ks, alias, ks_pass, key_pass

    debug_ks = os.path.join(BUILD, "debug.keystore")
    if not os.path.isfile(debug_ks):
        run([
            KEYTOOL, "-genkeypair", "-v",
            "-keystore", debug_ks,
            "-storepass", "android",
            "-alias", "androiddebugkey",
            "-keypass", "android",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "10000",
            "-dname", "CN=SpotiPure Debug,O=mehdreaming,C=US",
        ])
    return debug_ks, "androiddebugkey", "android", "android"


def run(cmd: list[str], capture: bool = False) -> subprocess.CompletedProcess:
    print("[*]", " ".join(cmd))
    res = subprocess.run(cmd, check=False, capture_output=capture, text=True)
    if res.returncode != 0:
        if capture:
            print(res.stdout)
            print(res.stderr)
        raise RuntimeError(f"Command failed ({res.returncode}): {' '.join(cmd)}")
    return res


def gather_files(base_dir: str, ext: str) -> list[str]:
    out = []
    if not os.path.isdir(base_dir):
        return out
    for dp, _, fns in os.walk(base_dir):
        for fn in fns:
            if fn.endswith(ext):
                out.append(os.path.join(dp, fn))
    return sorted(out)


def verify_no_xposed_stubs(apk_path: str) -> None:
    classes_dex = os.path.join(BUILD, "verify_classes.dex")
    with zipfile.ZipFile(apk_path, "r") as zf:
        with zf.open("classes.dex") as src, open(classes_dex, "wb") as dst:
            shutil.copyfileobj(src, dst)
    res = run([DEXDUMP, "-f", classes_dex], capture=True)
    class_descriptors = [
        line.strip()
        for line in res.stdout.splitlines()
        if line.strip().startswith("Class descriptor")
    ]
    stub_hits = [
        line for line in class_descriptors
        if "Lde/robv/android/xposed/" in line
    ]
    if stub_hits:
        raise RuntimeError(f"Xposed stub classes bundled in classes.dex: {stub_hits}")
    module_classes = [
        line for line in class_descriptors
        if "Lcom/mehdreaming/spotipure/" in line
    ]
    if not module_classes:
        raise RuntimeError("No com.mehdreaming.spotipure classes found in classes.dex")
    print(f"[+] dexdump check passed: {len(module_classes)} module classes, 0 Xposed stub classes in classes.dex")


def main() -> int:
    if os.path.exists(BUILD):
        shutil.rmtree(BUILD)
    os.makedirs(GEN, exist_ok=True)
    os.makedirs(CLASSES, exist_ok=True)
    os.makedirs(DEX_DIR, exist_ok=True)
    os.makedirs(os.path.dirname(OUT_APK), exist_ok=True)

    res_zip = os.path.join(BUILD, "res.zip")
    unaligned = os.path.join(BUILD, "unaligned.apk")
    aligned = os.path.join(BUILD, "aligned.apk")

    run([AAPT2, "compile", "--dir", os.path.join(ROOT, "res"), "-o", res_zip])
    run([
        AAPT2, "link",
        "-o", unaligned,
        "-I", ANDROID_JAR,
        "--manifest", os.path.join(ROOT, "AndroidManifest.xml"),
        "-A", os.path.join(ROOT, "assets"),
        "--java", GEN,
        res_zip,
    ])

    java_files = (
        gather_files(os.path.join(ROOT, "stubs"), ".java")
        + gather_files(os.path.join(ROOT, "src"), ".java")
        + gather_files(GEN, ".java")
    )
    run([
        JAVAC, "-encoding", "UTF-8", "-source", "11", "-target", "11",
        "-cp", ANDROID_JAR,
        "-d", CLASSES,
        *java_files,
    ])

    # Dex ONLY module classes (exclude de.robv.android.xposed stubs)
    dex_classes = gather_files(os.path.join(CLASSES, "com"), ".class")
    if not dex_classes:
        raise RuntimeError("No compiled module classes found under com/")
    classes_jar = os.path.join(BUILD, "classes.jar")
    with zipfile.ZipFile(classes_jar, "w", zipfile.ZIP_STORED) as zf:
        for cls in dex_classes:
            zf.write(cls, os.path.relpath(cls, CLASSES).replace("\\", "/"))
    run([
        D8, "--min-api", "31",
        "--lib", ANDROID_JAR,
        "--output", DEX_DIR,
        classes_jar,
    ])

    classes_dex = os.path.join(DEX_DIR, "classes.dex")
    with zipfile.ZipFile(unaligned, "a") as zf:
        zf.write(classes_dex, "classes.dex", compress_type=zipfile.ZIP_DEFLATED)

    run([ZIPALIGN, "-p", "-f", "4", unaligned, aligned])
    ks, alias, ks_pass, key_pass = resolve_signing()
    run([
        APKSIGNER, "sign",
        "--ks", ks,
        "--ks-key-alias", alias,
        "--ks-pass", f"pass:{ks_pass}",
        "--key-pass", f"pass:{key_pass}",
        "--v1-signing-enabled", "true",
        "--v2-signing-enabled", "true",
        "--v3-signing-enabled", "true",
        "--out", OUT_APK,
        aligned,
    ])
    run([ZIPALIGN, "-c", "-p", "4", OUT_APK])
    run([APKSIGNER, "verify", "--min-sdk-version", "31", "--verbose", OUT_APK])
    verify_no_xposed_stubs(OUT_APK)
    print("[+] Built:", OUT_APK)
    return 0


if __name__ == "__main__":
    sys.exit(main())
