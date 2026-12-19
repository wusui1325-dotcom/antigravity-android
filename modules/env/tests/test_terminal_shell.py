#!/usr/bin/env python3
"""Regression checks for the Android built-in terminal shell selection."""
import os
import subprocess
import tarfile
import tempfile
import unittest

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(TESTS_DIR, "..", "..", ".."))
CORE_ENV = os.path.join(
    REPO_ROOT, "app", "src", "main", "java", "com", "agy", "core", "CoreEnvironment.java"
)
BRIDGE = os.path.join(
    REPO_ROOT, "app", "src", "main", "java", "com", "agy", "runtime", "ShellBridgeInstaller.java"
)
BOOTSTRAP = os.path.join(REPO_ROOT, "env", "bootstrap", "bootstrap.tar.gz")


def _read(path):
    with open(path, "r", encoding="utf-8") as fh:
        return fh.read()


class TestTerminalShell(unittest.TestCase):
    def test_core_environment_uses_runtime_bridge(self):
        src = _read(CORE_ENV)
        self.assertIn('new File(bin, "bash")', src)
        self.assertIn('env.put("SHELL", runtimeBash.getAbsolutePath())', src)
        self.assertIn('env.put("SHELL", "/system/bin/sh")', src)
        self.assertNotIn("prefixBash", src)
        self.assertIn('env.remove("LD_LIBRARY_PATH")', src)
        self.assertIn('env.remove("LD_PRELOAD")', src)

    def test_bridge_sets_bionic_library_path(self):
        src = _read(BRIDGE)
        self.assertIn('export LD_LIBRARY_PATH=\\"$PREFIX/lib\\"', src)
        self.assertIn('exec \\"$PREFIX/bin/', src)

    def test_bundled_bash_needs_prefix_libs(self):
        self.assertTrue(os.path.isfile(BOOTSTRAP), BOOTSTRAP)
        with tempfile.TemporaryDirectory() as tmp:
            with tarfile.open(BOOTSTRAP, "r:gz") as tar:
                tar.extract("./bin/bash", tmp, filter="data")
            bash = os.path.join(tmp, "bin", "bash")
            dynamic = subprocess.check_output(["readelf", "-d", bash], text=True)
        self.assertIn("libandroid-support.so", dynamic)
        self.assertIn("/data/data/com.termux/files/usr/lib", dynamic)
        self.assertNotIn("/data/data/com.agy/files/usr/lib", dynamic)


if __name__ == "__main__":
    unittest.main()
