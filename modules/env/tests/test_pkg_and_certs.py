#!/usr/bin/env python3
"""Regression checks for pkg upgrade ordering, OpenSSL 4 compat bundle, and git CA config."""
import gzip
import hashlib
import json
import os
import subprocess
import tarfile
import tempfile
import unittest

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(TESTS_DIR, "..", "..", ".."))
PKG_SCRIPT = os.path.join(REPO_ROOT, "env", "pkg", "pkg")
PKG_LIB = os.path.join(REPO_ROOT, "env", "pkg", "lib")
COMPAT_TAR = os.path.join(REPO_ROOT, "env", "compat", "openssl4-libs.tar.gz")
DIST_MANIFEST = os.path.join(REPO_ROOT, "env", "dist", "env", "manifest.json")
BRIDGE_JAVA = os.path.join(
    REPO_ROOT, "app", "src", "main", "java", "com", "agy", "runtime", "ShellBridgeInstaller.java"
)
CORE_ENV_JAVA = os.path.join(
    REPO_ROOT, "app", "src", "main", "java", "com", "agy", "core", "CoreEnvironment.java"
)
REPAIR_JAVA = os.path.join(
    REPO_ROOT, "app", "src", "main", "java", "com", "agy", "install", "EnvCompatRepair.java"
)
ENV_INSTALLER_JAVA = os.path.join(
    REPO_ROOT, "app", "src", "main", "java", "com", "agy", "install", "EnvInstaller.java"
)
ENV_MANIFEST_JAVA = os.path.join(
    REPO_ROOT, "app", "src", "main", "java", "com", "agy", "install", "EnvBundleManifest.java"
)
FIXTURE_DEB = os.path.join(REPO_ROOT, "env", "tests", "fixtures", "hello.deb")


def _read(path):
    with open(path, "r", encoding="utf-8") as fh:
        return fh.read()


def _sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


class TestPkgAndCerts(unittest.TestCase):
    def test_shell_bridges_and_core_env_export_git_ca_bundle(self):
        bridge = _read(BRIDGE_JAVA)
        self.assertIn('export GIT_SSL_CAINFO=\\"$PREFIX/etc/tls/cert.pem\\"', bridge)
        self.assertIn('export CURL_CA_BUNDLE=\\"$PREFIX/etc/tls/cert.pem\\"', bridge)
        self.assertIn('export SSL_CERT_FILE=\\"$PREFIX/etc/tls/cert.pem\\"', bridge)
        self.assertIn("private static final int BRIDGE_FORMAT = 3;", bridge)

        core_env = _read(CORE_ENV_JAVA)
        self.assertIn('env.put("SSL_CERT_FILE", rm.getCertFile().getAbsolutePath());', core_env)
        self.assertIn('env.put("CURL_CA_BUNDLE", rm.getCertFile().getAbsolutePath());', core_env)
        self.assertIn('env.put("GIT_SSL_CAINFO", rm.getCertFile().getAbsolutePath());', core_env)

        pkg_src = _read(PKG_SCRIPT)
        self.assertIn('export GIT_SSL_CAINFO="\\$PREFIX/etc/tls/cert.pem"', pkg_src)
        self.assertIn('export CURL_CA_BUNDLE="\\$PREFIX/etc/tls/cert.pem"', pkg_src)
        self.assertIn("rish|xdg-open|open|open_helper", pkg_src)

    def test_openssl4_compat_archive_contains_only_so4_libs(self):
        self.assertTrue(os.path.isfile(COMPAT_TAR), COMPAT_TAR)
        with tarfile.open(COMPAT_TAR, "r:gz") as tar:
            names = sorted(m.name for m in tar.getmembers())
            self.assertEqual(names, ["./lib/libcrypto.so.4", "./lib/libssl.so.4"])
            for member in tar.getmembers():
                self.assertTrue(member.isfile(), member.name)
                self.assertEqual(member.mode & 0o777, 0o755, member.name)
                raw = tar.extractfile(member).read()
                self.assertGreater(len(raw), 100000, member.name)
                self.assertEqual(raw[:4], b"\x7fELF", member.name)
                # ELF64 little-endian AArch64 (e_machine = 183)
                self.assertEqual(raw[4], 2, member.name)
                self.assertEqual(raw[5], 1, member.name)
                self.assertEqual(int.from_bytes(raw[18:20], "little"), 183, member.name)

        if os.path.isfile(DIST_MANIFEST):
            manifest = json.loads(_read(DIST_MANIFEST))
            self.assertEqual(manifest.get("openssl4CompatSha256"), _sha256(COMPAT_TAR))

    def test_installer_wires_offline_repair_and_cert_guard(self):
        installer = _read(ENV_INSTALLER_JAVA)
        self.assertIn("EnvCompatRepair.ensureOpenSsl4Libs", installer)
        self.assertIn("EnvCompatRepair.ensureOpenSsl4AndCoreutils", installer)
        self.assertIn('new File(prefix, "etc/tls/cert.pem")', installer)

        manifest_java = _read(ENV_MANIFEST_JAVA)
        self.assertIn("openssl4CompatSha256", manifest_java)

        repair_java = _read(REPAIR_JAVA)
        self.assertIn('"lib/libcrypto.so.4"', repair_java)
        self.assertIn('"lib/libssl.so.4"', repair_java)
        self.assertNotIn("ossl-modules/legacy.so", repair_java)
        self.assertIn("restoreCoreutilsFromBootstrap", repair_java)

    def test_db_sync_dpkg_handles_status_before_version_and_no_trailing_blank_line(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = os.path.join(tmp, "usr")
            status = os.path.join(prefix, "var", "lib", "dpkg", "status")
            os.makedirs(os.path.dirname(status), exist_ok=True)
            with open(status, "w", encoding="utf-8") as fh:
                fh.write(
                    "Package: git\n"
                    "Status: install ok installed\n"
                    "Architecture: aarch64\n"
                    "Version: 2.56.0\n\n"
                    "Package: openssl\n"
                    "Version: 1:3.6.3\n"
                    "Architecture: aarch64\n"
                    "Status: install ok installed"
                )
            script = (
                f'PREFIX="{prefix}"; export PREFIX; '
                f'PKG_LIB="{PKG_LIB}"; '
                '. "$PKG_LIB/util.sh"; . "$PKG_LIB/db.sh"; '
                'db_sync_dpkg; '
                'echo "git=$(db_get git version)"; '
                'echo "openssl=$(db_get openssl version)"'
            )
            out = subprocess.check_output(["bash", "-c", script], text=True)
            self.assertIn("git=2.56.0", out)
            self.assertIn("openssl=1:3.6.3", out)

    def test_resolver_orders_openssl3_openssl_before_coreutils_and_nodejs(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = os.path.join(tmp, "usr")
            idx_dir = os.path.join(prefix, "var", "lib", "pkg", "index")
            db_dir = os.path.join(prefix, "var", "lib", "pkg", "installed")
            os.makedirs(idx_dir, exist_ok=True)
            os.makedirs(db_dir, exist_ok=True)

            packages = (
                "Package: ca-certificates\nVersion: 1:2026.12.03\nArchitecture: all\n"
                "Filename: pool/ca.deb\nSize: 1\nSHA256: aa\n\n"
                "Package: openssl3\nVersion: 3.6.5\nArchitecture: aarch64\n"
                "Depends: ca-certificates\nFilename: pool/openssl3.deb\nSize: 1\nSHA256: bb\n\n"
                "Package: openssl\nVersion: 1:4.1.1\nArchitecture: aarch64\n"
                "Pre-Depends: openssl3\nDepends: ca-certificates, openssl3\n"
                "Filename: pool/openssl.deb\nSize: 1\nSHA256: cc\n\n"
                "Package: coreutils\nVersion: 9.12-1\nArchitecture: aarch64\nEssential: yes\n"
                "Pre-Depends: openssl (>= 1:4.1.1)\nDepends: openssl (>= 1:4.1.1)\n"
                "Filename: pool/coreutils.deb\nSize: 1\nSHA256: dd\n\n"
                "Package: nodejs\nVersion: 26.15.1\nArchitecture: aarch64\n"
                "Depends: openssl\nFilename: pool/nodejs.deb\nSize: 1\nSHA256: ee\n"
            )
            with open(os.path.join(idx_dir, "repo.1.Packages"), "w", encoding="utf-8") as fh:
                fh.write(packages)
            for name, ver in [("ca-certificates", "1:2026.08.13"), ("openssl", "1:3.6.3"), ("coreutils", "9.11-1")]:
                with open(os.path.join(db_dir, f"{name}.meta"), "w", encoding="utf-8") as fh:
                    fh.write(f"name={name}\nversion={ver}\narch=aarch64\n")

            script = (
                f'PREFIX="{prefix}"; export PREFIX; '
                f'PKG_LIB="{PKG_LIB}"; '
                '. "$PKG_LIB/util.sh"; . "$PKG_LIB/version.sh"; '
                '. "$PKG_LIB/index.sh"; . "$PKG_LIB/db.sh"; . "$PKG_LIB/resolver.sh"; '
                'ensure_dirs; index_rebuild_all; '
                'echo "---UPG---"; '
                'RESOLVE_UPGRADE_ROOTS=1 RESOLVE_UPGRADE_DEPS=1 resolve coreutils openssl ca-certificates; '
                'echo "---NODE---"; '
                'RESOLVE_UPGRADE_ROOTS=1 RESOLVE_UPGRADE_DEPS=1 resolve nodejs; '
                'echo "---OSSL---"; '
                'RESOLVE_UPGRADE_ROOTS=1 RESOLVE_UPGRADE_DEPS=1 resolve openssl'
            )
            out = subprocess.check_output(["bash", "-c", script], text=True)
            _, rest = out.split("---UPG---\n", 1)
            upg, rest = rest.split("---NODE---\n", 1)
            node, ossl = rest.split("---OSSL---\n", 1)
            self.assertEqual(upg.splitlines(), ["ca-certificates", "openssl3", "openssl", "coreutils"])
            self.assertEqual(node.splitlines(), ["ca-certificates", "openssl3", "openssl", "nodejs"])
            self.assertEqual(ossl.splitlines(), ["ca-certificates", "openssl3", "openssl"])

    def test_pkg_upgrade_two_phase_aborts_before_unpack_on_fetch_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = os.path.join(tmp, "usr")
            mock_bin = os.path.join(tmp, "mockbin")
            idx_dir = os.path.join(prefix, "var", "lib", "pkg", "index")
            db_dir = os.path.join(prefix, "var", "lib", "pkg", "installed")
            os.makedirs(mock_bin, exist_ok=True)
            os.makedirs(idx_dir, exist_ok=True)
            os.makedirs(db_dir, exist_ok=True)
            log_path = os.path.join(tmp, "events.log")

            sha = _sha256(FIXTURE_DEB)
            packages = (
                "Package: openssl3\nVersion: 3.6.5\nArchitecture: aarch64\n"
                f"Filename: pool/openssl3.deb\nSize: 100\nSHA256: {sha}\n\n"
                "Package: openssl\nVersion: 1:4.1.1\nArchitecture: aarch64\n"
                "Pre-Depends: openssl3\nDepends: openssl3\n"
                f"Filename: pool/openssl.deb\nSize: 100\nSHA256: {sha}\n\n"
                "Package: coreutils\nVersion: 9.12-1\nArchitecture: aarch64\n"
                "Pre-Depends: openssl (>= 1:4.1.1)\nDepends: openssl (>= 1:4.1.1)\n"
                f"Filename: pool/coreutils.deb\nSize: 100\nSHA256: {sha}\n"
            )
            with open(os.path.join(idx_dir, "repo.1.Packages"), "w", encoding="utf-8") as fh:
                fh.write(packages)
            with open(os.path.join(idx_dir, "repo.1.url"), "w", encoding="utf-8") as fh:
                fh.write("https://example.invalid\n")
            with open(os.path.join(db_dir, "openssl.meta"), "w", encoding="utf-8") as fh:
                fh.write("name=openssl\nversion=1:3.6.3\narch=aarch64\n")
            with open(os.path.join(db_dir, "coreutils.meta"), "w", encoding="utf-8") as fh:
                fh.write("name=coreutils\nversion=9.11-1\narch=aarch64\n")

            mock_curl = os.path.join(mock_bin, "curl")
            with open(mock_curl, "w", encoding="utf-8") as fh:
                fh.write(
                    "#!/usr/bin/env bash\n"
                    'out=""; url=""\n'
                    'while [ $# -gt 0 ]; do\n'
                    '  case "$1" in -o) out="$2"; shift 2 ;; *) url="$1"; shift ;; esac\n'
                    'done\n'
                    f'echo "fetch:$url" >> "{log_path}"\n'
                    'case "$url" in *coreutils.deb) exit 22 ;; esac\n'
                    f'cp "{FIXTURE_DEB}" "$out"\n'
                )
            os.chmod(mock_curl, 0o755)

            env = os.environ.copy()
            env["PREFIX"] = prefix
            env["PATH"] = mock_bin + ":" + env["PATH"]
            res = subprocess.run(["bash", PKG_SCRIPT, "upgrade"], env=env, text=True, capture_output=True)
            self.assertNotEqual(res.returncode, 0)
            events = _read(log_path).splitlines()
            self.assertEqual(
                events,
                [
                    "fetch:https://example.invalid/pool/openssl3.deb",
                    "fetch:https://example.invalid/pool/openssl.deb",
                    "fetch:https://example.invalid/pool/coreutils.deb",
                ],
            )
            # Zero packages were unpacked or mutated after coreutils download failed.
            self.assertFalse(os.path.exists(os.path.join(db_dir, "openssl3.meta")))
            self.assertIn("version=1:3.6.3", _read(os.path.join(db_dir, "openssl.meta")))
            self.assertIn("version=9.11-1", _read(os.path.join(db_dir, "coreutils.meta")))

    def test_pkg_install_upgrades_outdated_installed_package_and_deps(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = os.path.join(tmp, "usr")
            mock_bin = os.path.join(tmp, "mockbin")
            idx_dir = os.path.join(prefix, "var", "lib", "pkg", "index")
            db_dir = os.path.join(prefix, "var", "lib", "pkg", "installed")
            os.makedirs(mock_bin, exist_ok=True)
            os.makedirs(idx_dir, exist_ok=True)
            os.makedirs(db_dir, exist_ok=True)
            log_path = os.path.join(tmp, "events.log")

            sha = _sha256(FIXTURE_DEB)
            packages = (
                "Package: openssl3\nVersion: 3.6.5\nArchitecture: aarch64\n"
                f"Filename: pool/openssl3.deb\nSize: 100\nSHA256: {sha}\n\n"
                "Package: openssl\nVersion: 1:4.1.1\nArchitecture: aarch64\n"
                "Pre-Depends: openssl3\nDepends: openssl3\n"
                f"Filename: pool/openssl.deb\nSize: 100\nSHA256: {sha}\n"
            )
            with open(os.path.join(idx_dir, "repo.1.Packages"), "w", encoding="utf-8") as fh:
                fh.write(packages)
            with open(os.path.join(idx_dir, "repo.1.url"), "w", encoding="utf-8") as fh:
                fh.write("https://example.invalid\n")
            with open(os.path.join(db_dir, "openssl.meta"), "w", encoding="utf-8") as fh:
                fh.write("name=openssl\nversion=1:3.6.3\narch=aarch64\n")

            mock_curl = os.path.join(mock_bin, "curl")
            with open(mock_curl, "w", encoding="utf-8") as fh:
                fh.write(
                    "#!/usr/bin/env bash\n"
                    'out=""; url=""\n'
                    'while [ $# -gt 0 ]; do\n'
                    '  case "$1" in -o) out="$2"; shift 2 ;; *) url="$1"; shift ;; esac\n'
                    'done\n'
                    f'echo "fetch:$url" >> "{log_path}"\n'
                    f'cp "{FIXTURE_DEB}" "$out"\n'
                )
            os.chmod(mock_curl, 0o755)

            env = os.environ.copy()
            env["PREFIX"] = prefix
            env["PATH"] = mock_bin + ":" + env["PATH"]
            res = subprocess.run(
                ["bash", PKG_SCRIPT, "install", "openssl"], env=env, text=True, capture_output=True
            )
            self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
            events = _read(log_path).splitlines()
            self.assertEqual(
                events,
                [
                    "fetch:https://example.invalid/pool/openssl3.deb",
                    "fetch:https://example.invalid/pool/openssl.deb",
                ],
            )
            self.assertTrue(os.path.isfile(os.path.join(db_dir, "openssl3.meta")))
            self.assertTrue(os.path.isfile(os.path.join(db_dir, "openssl.meta")))
            self.assertIn("Unpacking openssl3 (", res.stdout)
            self.assertIn("Unpacking openssl (", res.stdout)
            self.assertLess(res.stdout.index("Unpacking openssl3 ("), res.stdout.index("Unpacking openssl ("))
            self.assertIn("1 upgraded, 1 newly installed", res.stdout)


if __name__ == "__main__":
    unittest.main()
