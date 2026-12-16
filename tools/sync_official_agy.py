#!/usr/bin/env python3
"""
tools/sync_official_agy.py - Automated official Antigravity (AGY) upstream sync tool.

Modes:
  --check        Check https://antigravity.google/download for the latest official
                 Linux ARM64 release and compare with modules/core/spec/version.env.
                 Exits 0 if up-to-date, 10 if a newer version is available.
  --ensure-core  Verify modules/core/pristine/language_server.tar.gz matches
                 modules/core/spec/checksums.json; if missing or mismatched,
                 download OFFICIAL_DOWNLOAD_URL from version.env and pack it.
  --apply        Download the latest official Linux ARM64 Antigravity archive,
                 extract language_server + embedded web assets, update specs &
                 checksums, re-apply web/i18n/zh-TW.overrides.json, rebuild web
                 bundles, and dry-run verify binary patches.
"""

import argparse
import gzip
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
import zipfile

DOWNLOAD_PAGE_URL = "https://antigravity.google/download"
USER_AGENT = "Mozilla/5.0 (compatible; Google-Agent; +https://developers.google.com/crawling/docs/crawlers-fetchers/google-agent)"
ARM64_URL_RE = re.compile(
    r"https://storage\.googleapis\.com/antigravity-public/antigravity-hub/"
    r"([0-9]+\.[0-9]+\.[0-9]+)-([0-9]+)/linux-arm/Antigravity\.tar\.gz"
)


def repo_root():
    return os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def http_get_text(url, timeout=30):
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": USER_AGENT,
            "Accept-Encoding": "gzip",
            "Accept": "text/html,application/xhtml+xml,*/*",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        data = resp.read()
        if resp.headers.get("Content-Encoding", "").lower() == "gzip":
            data = gzip.decompress(data)
        return data.decode("utf-8", errors="replace")


def download_file(url, dest_path, max_retries=5):
    done = 0
    total = 0
    mode = "wb"
    for attempt in range(1, max_retries + 1):
        headers = {"User-Agent": USER_AGENT}
        if done > 0:
            headers["Range"] = f"bytes={done}-"
            mode = "ab"
        req = urllib.request.Request(url, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=180) as resp, open(dest_path, mode) as out:
                cl = int(resp.headers.get("Content-Length", "0") or "0")
                if done == 0 and cl > 0:
                    total = cl
                elif done > 0 and resp.status == 200:
                    # Server ignored Range; restart cleanly
                    done = 0
                    total = cl
                    out.seek(0)
                    out.truncate()
                while True:
                    chunk = resp.read(1024 * 1024)
                    if not chunk:
                        break
                    out.write(chunk)
                    done += len(chunk)
                    if total > 0 and done % (20 * 1024 * 1024) < len(chunk):
                        pct = (done * 100.0) / total
                        print(f"[sync] Downloaded {done / (1024*1024):.1f} / {total / (1024*1024):.1f} MiB ({pct:.1f}%)")
            if total == 0 or done >= total:
                return dest_path
            print(f"[sync] Short read ({done}/{total} bytes), resuming (attempt {attempt}/{max_retries})...")
        except Exception as e:
            if attempt >= max_retries:
                raise
            print(f"[sync] Download interrupted ({e}), resuming from {done} bytes (attempt {attempt}/{max_retries})...")
    raise RuntimeError(f"Download incomplete after {max_retries} attempts ({done}/{total} bytes)")


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def read_env_file(path):
    env = {}
    if not os.path.isfile(path):
        return env
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            s = line.strip()
            if not s or s.startswith("#") or "=" not in s:
                continue
            k, v = s.split("=", 1)
            env[k.strip()] = v.strip()
    return env


def discover_latest_official():
    html = http_get_text(DOWNLOAD_PAGE_URL)
    matches = ARM64_URL_RE.findall(html)
    if not matches:
        # Also search linked JS bundles on the download page if inline URLs moved
        js_urls = re.findall(r'src="([^"]+\.js)"', html)
        for js_rel in js_urls[:8]:
            js_url = js_rel if js_rel.startswith("http") else f"https://antigravity.google/{js_rel.lstrip('/')}"
            try:
                js_text = http_get_text(js_url, timeout=20)
                matches = ARM64_URL_RE.findall(js_text)
                if matches:
                    break
            except Exception:
                continue
    if not matches:
        raise RuntimeError("Could not locate official Linux ARM64 Antigravity download URL on download page")

    # Pick highest semantic version
    def ver_key(item):
        return tuple(int(x) for x in item[0].split("."))

    version, build_id = sorted(matches, key=ver_key)[-1]
    url = (
        f"https://storage.googleapis.com/antigravity-public/antigravity-hub/"
        f"{version}-{build_id}/linux-arm/Antigravity.tar.gz"
    )
    return {"version": version, "build_id": build_id, "url": url}


def extract_language_server_from_tarball(tar_path, out_bin_path):
    with tarfile.open(tar_path, "r:gz") as tf:
        candidates = [
            m for m in tf.getmembers()
            if m.isfile() and os.path.basename(m.name) in ("language_server", "language_server_linux_arm")
        ]
        if not candidates:
            raise RuntimeError("language_server binary not found inside official Antigravity.tar.gz")
        # Prefer the largest executable binary
        member = max(candidates, key=lambda m: m.size)
        src = tf.extractfile(member)
        with open(out_bin_path, "wb") as dst:
            shutil.copyfileobj(src, dst, 1024 * 1024)
    os.chmod(out_bin_path, 0o755)
    return out_bin_path


def extract_embedded_web_zip(bin_path, out_web_dir):
    """Locate the embedded web ZIP (containing main.js) inside language_server."""
    with open(bin_path, "rb") as f:
        data = f.read()

    # Search for ZIP local file headers near main.js or end-of-central-directory records
    eocd_sig = b"PK\x05\x06"
    pos = len(data)
    while True:
        idx = data.rfind(eocd_sig, 0, pos)
        if idx == -1:
            break
        pos = idx
        try:
            # Parse EOCD: cd_size (offset 12, 4B), cd_offset (offset 16, 4B)
            if idx + 22 > len(data):
                continue
            cd_size = int.from_bytes(data[idx + 12 : idx + 16], "little")
            cd_offset = int.from_bytes(data[idx + 16 : idx + 20], "little")
            zip_start = idx - cd_size - cd_offset
            if zip_start < 0:
                continue
            if data[zip_start : zip_start + 4] != b"PK\x03\x04":
                continue
            zf = zipfile.ZipFile(io.BytesIO(data[zip_start : idx + 22]))
            names = zf.namelist()
            if "main.js" in names or any(n.endswith("/main.js") for n in names):
                os.makedirs(out_web_dir, exist_ok=True)
                zf.extractall(out_web_dir)
                return len(names)
        except Exception:
            continue
    raise RuntimeError("Embedded web assets ZIP (containing main.js) not found inside language_server")


def pack_language_server_tar_gz(bin_path, tar_gz_path):
    os.makedirs(os.path.dirname(tar_gz_path), exist_ok=True)
    with tarfile.open(tar_gz_path, "w:gz", compresslevel=6) as tf:
        tf.add(bin_path, arcname="language_server")
    return tar_gz_path


def cmd_check(as_json=False):
    root = repo_root()
    spec = read_env_file(os.path.join(root, "modules", "core", "spec", "version.env"))
    current = spec.get("CORE_VERSION", "0.0.0")
    latest = discover_latest_official()

    def parse_ver(v):
        return tuple(int(x) for x in v.split("."))

    has_update = parse_ver(latest["version"]) > parse_ver(current)
    info = {
        "current_version": current,
        "latest_version": latest["version"],
        "build_id": latest["build_id"],
        "download_url": latest["url"],
        "update_available": has_update,
    }
    if as_json:
        print(json.dumps(info, indent=2))
    else:
        print(f"目前核心版本: {current}")
        print(f"官方最新版本: {latest['version']} (build {latest['build_id']})")
        print(f"官方下載網址: {latest['url']}")
        print("狀態: " + ("有新版本可供更新" if has_update else "已是最新官方版本"))
    return 10 if has_update else 0


def cmd_ensure_core():
    root = repo_root()
    spec = read_env_file(os.path.join(root, "modules", "core", "spec", "version.env"))
    checksums_path = os.path.join(root, "modules", "core", "spec", "checksums.json")
    tar_gz_path = os.path.join(root, "modules", "core", "pristine", "language_server.tar.gz")

    expected_tar_sha = None
    expected_bin_sha = None
    if os.path.isfile(checksums_path):
        with open(checksums_path, "r", encoding="utf-8") as f:
            cs = json.load(f)
        expected_tar_sha = (cs.get("archive") or {}).get("sha256") or cs.get("language_server_tar_gz")
        expected_bin_sha = (cs.get("binary") or {}).get("sha256") or cs.get("language_server_bin")

    if os.path.isfile(tar_gz_path) and expected_tar_sha:
        actual = sha256_file(tar_gz_path)
        if actual == expected_tar_sha:
            print(f"[sync] language_server.tar.gz verified ({actual[:16]}...)")
            return 0

    url = spec.get("OFFICIAL_DOWNLOAD_URL") or (cs.get("official_download_url") if os.path.isfile(checksums_path) else None)
    if not url:
        latest = discover_latest_official()
        url = latest["url"]

    print(f"[sync] Fetching official Antigravity ARM64 package: {url}")
    tmp = tempfile.mkdtemp(prefix="agy_core_")
    try:
        dl_path = os.path.join(tmp, "Antigravity.tar.gz")
        download_file(url, dl_path)
        bin_path = os.path.join(tmp, "language_server")
        extract_language_server_from_tarball(dl_path, bin_path)
        bin_sha = sha256_file(bin_path)
        if expected_bin_sha and bin_sha != expected_bin_sha:
            print(
                f"[sync] WARNING: downloaded language_server SHA-256 ({bin_sha}) "
                f"differs from checksums.json ({expected_bin_sha})",
                file=sys.stderr,
            )
        pack_language_server_tar_gz(bin_path, tar_gz_path)
        tar_sha = sha256_file(tar_gz_path)
        print(f"[sync] Packed {tar_gz_path} (bin={bin_sha[:16]}..., tar={tar_sha[:16]}...)")
        return 0
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def cmd_apply(force=False, bump_app_version=False):
    root = repo_root()
    spec_path = os.path.join(root, "modules", "core", "spec", "version.env")
    checksums_path = os.path.join(root, "modules", "core", "spec", "checksums.json")
    app_env_path = os.path.join(root, "config", "app.env")
    spec = read_env_file(spec_path)
    current = spec.get("CORE_VERSION", "0.0.0")
    latest = discover_latest_official()

    if latest["version"] == current and not force:
        print(f"[sync] Already at latest official Antigravity {current}. Use --force to re-sync.")
        return 0

    print(f"[sync] Updating official Antigravity core: {current} -> {latest['version']}")
    tmp = tempfile.mkdtemp(prefix="agy_sync_")
    try:
        dl_path = os.path.join(tmp, "Antigravity.tar.gz")
        download_file(latest["url"], dl_path)

        bin_path = os.path.join(tmp, "language_server")
        extract_language_server_from_tarball(dl_path, bin_path)
        bin_sha = sha256_file(bin_path)

        # 1. Dry-run binary patch pipeline before mutating repo
        dry = subprocess.run(
            [
                sys.executable,
                os.path.join(root, "modules", "patches", "pipeline.py"),
                "--input", bin_path,
                "--dry-run", "--skip-gates", "--allow-missing",
            ],
            cwd=root,
        )
        if dry.returncode != 0:
            raise RuntimeError("Binary patch pipeline dry-run failed on new official language_server")

        # 2. Pack language_server.tar.gz
        tar_gz_path = os.path.join(root, "modules", "core", "pristine", "language_server.tar.gz")
        pack_language_server_tar_gz(bin_path, tar_gz_path)
        tar_sha = sha256_file(tar_gz_path)

        # 3. Extract embedded web assets and sync into web/
        web_tmp = os.path.join(tmp, "web")
        file_count = extract_embedded_web_zip(bin_path, web_tmp)
        print(f"[sync] Extracted {file_count} embedded web files from language_server")

        web_dir = os.path.join(root, "web")
        # Preserve local customizations while refreshing upstream web assets
        preserve_top = {
            "index.html", "patch_main.py", "src.manifest", "build.sh",
            "src", "generated", "tests", "docs", "antigravity-icon.png",
        }
        for entry in os.listdir(web_tmp):
            if entry in preserve_top:
                continue
            src_item = os.path.join(web_tmp, entry)
            dst_item = os.path.join(web_dir, entry)
            if entry == "i18n" and os.path.isdir(src_item):
                os.makedirs(dst_item, exist_ok=True)
                for fn in os.listdir(src_item):
                    if fn.endswith(".overrides.json"):
                        continue
                    shutil.copy2(os.path.join(src_item, fn), os.path.join(dst_item, fn))
            elif os.path.isdir(src_item):
                if os.path.exists(dst_item):
                    shutil.rmtree(dst_item)
                shutil.copytree(src_item, dst_item)
            else:
                shutil.copy2(src_item, dst_item)

        # 4. Re-apply Traditional Chinese overrides & rebuild web bundles
        subprocess.run(
            [sys.executable, os.path.join(root, "tools", "apply_zh_tw_overrides.py"), root],
            check=True,
        )
        subprocess.run(["bash", os.path.join(web_dir, "build.sh")], check=True)

        # 5. Update specs & checksums
        with open(spec_path, "w", encoding="utf-8") as f:
            f.write(
                "# Core Version & Environment Spec\n"
                f"CORE_VERSION={latest['version']}\n"
                f"CORE_BUILD_TAG=official-{latest['version']}-arm64\n"
                "TARGET_ARCH=aarch64\n"
                "LOADER_NAME=ld-linux-aarch64.so.1\n"
                "CORE_BIN_NAME=language_server\n"
                f"OFFICIAL_DOWNLOAD_URL={latest['url']}\n"
            )

        with open(checksums_path, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "archive": {
                        "filename": "language_server.tar.gz",
                        "sha256": tar_sha,
                    },
                    "binary": {
                        "filename": "language_server",
                        "sha256": bin_sha,
                        "size": os.path.getsize(bin_path),
                    },
                    "official_download_url": latest["url"],
                },
                f,
                indent=2,
            )
            f.write("\n")

        # Update CORE_VERSION (and optionally bump APP_VERSION_CODE) in config/app.env
        if os.path.isfile(app_env_path):
            with open(app_env_path, "r", encoding="utf-8") as f:
                app_env = f.read()
            app_env = re.sub(r"(?m)^CORE_VERSION=.*$", f"CORE_VERSION={latest['version']}", app_env)
            if bump_app_version:
                m_code = re.search(r"(?m)^APP_VERSION_CODE=(\d+)$", app_env)
                if m_code:
                    new_code = int(m_code.group(1)) + 1
                    app_env = re.sub(r"(?m)^APP_VERSION_CODE=\d+$", f"APP_VERSION_CODE={new_code}", app_env)
                m_name = re.search(r"(?m)^APP_VERSION_NAME=(\d+)\.(\d+)\.(\d+)$", app_env)
                if m_name:
                    new_name = f"{m_name.group(1)}.{m_name.group(2)}.{int(m_name.group(3)) + 1}"
                    app_env = re.sub(r"(?m)^APP_VERSION_NAME=.*$", f"APP_VERSION_NAME={new_name}", app_env)
            with open(app_env_path, "w", encoding="utf-8") as f:
                f.write(app_env)

        print(f"[sync] Successfully synced to official Antigravity {latest['version']}!")
        return 0
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def main():
    parser = argparse.ArgumentParser(description="Official Antigravity (AGY) upstream sync tool")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--check", action="store_true", help="Check if a newer official version exists")
    group.add_argument("--ensure-core", action="store_true", help="Ensure pristine language_server.tar.gz is present")
    group.add_argument("--apply", action="store_true", help="Sync repo to latest official Antigravity release")
    parser.add_argument("--json", action="store_true", help="Output JSON (for --check)")
    parser.add_argument("--force", action="store_true", help="Force re-sync even if version matches")
    parser.add_argument("--bump-app-version", action="store_true", help="Bump APP_VERSION_NAME/CODE on --apply")
    args = parser.parse_args()

    if args.check:
        return cmd_check(as_json=args.json)
    if args.ensure_core:
        return cmd_ensure_core()
    if args.apply:
        return cmd_apply(force=args.force, bump_app_version=args.bump_app_version)
    return 0


if __name__ == "__main__":
    sys.exit(main())
