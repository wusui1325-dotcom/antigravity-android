#!/usr/bin/env python3
"""
tools/apply_zh_tw_overrides.py - Merge Traditional Chinese overrides into web/i18n/zh-TW.json.

Validates placeholder/ICU token parity against web/i18n/en.json so upstream
updates can safely re-apply our zero-blind-spot Traditional Chinese translations.
"""

import json
import os
import re
import sys

PLACEHOLDER_RE = re.compile(r"\{[A-Za-z0-9_]+\}|\$[0-9]+|%[sd]")


def extract_placeholders(text):
    if not isinstance(text, str):
        return set()
    # Skip complex ICU plural/select blocks for simple token check
    if ", plural," in text or ", select," in text:
        return set()
    return set(PLACEHOLDER_RE.findall(text))


def apply_overrides(repo_root=None):
    if repo_root is None:
        repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    i18n_dir = os.path.join(repo_root, "web", "i18n")
    en_path = os.path.join(i18n_dir, "en.json")
    zh_path = os.path.join(i18n_dir, "zh-TW.json")
    ov_path = os.path.join(i18n_dir, "zh-TW.overrides.json")

    if not os.path.isfile(zh_path):
        print(f"[i18n] zh-TW.json not found: {zh_path}", file=sys.stderr)
        return False
    if not os.path.isfile(ov_path):
        print(f"[i18n] zh-TW.overrides.json not found: {ov_path}", file=sys.stderr)
        return False

    with open(zh_path, "r", encoding="utf-8") as f:
        zh = json.load(f)
    with open(ov_path, "r", encoding="utf-8") as f:
        overrides = json.load(f)

    en = {}
    if os.path.isfile(en_path):
        with open(en_path, "r", encoding="utf-8") as f:
            en = json.load(f)

    applied = 0
    skipped = 0
    for key, val in overrides.items():
        if key.startswith("_"):
            continue
        if isinstance(val, dict):
            msg = val.get("message", "")
        else:
            msg = str(val)
        if not msg:
            skipped += 1
            continue

        # Validate placeholders against en.json if present
        if key in en:
            en_msg = en[key].get("message", "") if isinstance(en[key], dict) else str(en[key])
            en_ph = extract_placeholders(en_msg)
            zh_ph = extract_placeholders(msg)
            if en_ph and not en_ph.issubset(zh_ph):
                print(
                    f"[i18n] WARNING: placeholder mismatch for key {key}: "
                    f"en={sorted(en_ph)} zh={sorted(zh_ph)} (skipped)",
                    file=sys.stderr,
                )
                skipped += 1
                continue

        if key in zh and isinstance(zh[key], dict):
            zh[key]["message"] = msg
        else:
            zh[key] = {"message": msg}
        applied += 1

    with open(zh_path, "w", encoding="utf-8") as f:
        json.dump(zh, f, ensure_ascii=False, indent=2)
        f.write("\n")

    print(f"[i18n] Applied {applied} Traditional Chinese override(s) to web/i18n/zh-TW.json (skipped={skipped}, total={len(zh)})")
    return True


if __name__ == "__main__":
    root = sys.argv[1] if len(sys.argv) > 1 else None
    sys.exit(0 if apply_overrides(root) else 1)
