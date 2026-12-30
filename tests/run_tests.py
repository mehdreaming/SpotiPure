#!/usr/bin/env python3
"""Compile-check HookLogicTest against compiled module classes and run unit assertions."""
import os
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
import build_module  # noqa: E402

JAVAC = build_module.JAVAC
JAVA = os.path.join(os.path.dirname(JAVAC), "java.exe" if os.name == "nt" else "java")
ANDROID_JAR = build_module.ANDROID_JAR
CLASSES = os.path.join(ROOT, "build", "classes")
TEST_OUT = os.path.join(ROOT, "build", "test_classes")


def main() -> int:
    subprocess.run([sys.executable, os.path.join(ROOT, "build_module.py")], check=True)
    os.makedirs(TEST_OUT, exist_ok=True)
    sep = ";" if os.name == "nt" else ":"
    cp = f"{CLASSES}{sep}{ANDROID_JAR}"
    subprocess.run([
        JAVAC, "-encoding", "UTF-8", "-cp", cp, "-d", TEST_OUT,
        os.path.join(ROOT, "tests", "HookLogicTest.java"),
    ], check=True)
    subprocess.run([
        JAVA, "-cp", f"{TEST_OUT}{sep}{CLASSES}{sep}{ANDROID_JAR}",
        "com.mehdreaming.spotipure.HookLogicTest",
    ], check=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
