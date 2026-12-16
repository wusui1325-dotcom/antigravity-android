#!/usr/bin/env python3
"""
web/patch_main.py - Dynamic, upstream-resilient patcher for official web/main.js.

Applies three surgical patches to the staged web/generated/main.js:
  1. Force-enable official i18n ("enable-i18n" gate -> always return !0) so
     Traditional Chinese (zh-TW.json) activates immediately without a server flag.
  2. Fix Lexical KEY_ENTER_COMMAND so Enter inserts a newline by default on
     Android (Ctrl/Cmd+Enter or Send button submits), with CJK IME composition
     protection (isComposing / keyCode === 229).
  3. Inject Traditional Chinese toggles into Appearance settings:
     - 桌面模式 (ag_desktop_mode)
     - Enter 鍵換行（防誤送） (ag_enter_newline, default true)

Safe, idempotent, and resilient to minifier symbol renames across official
Antigravity updates.
"""

import os
import re
import sys


def patch_force_i18n(content):
    if "/*ag_i18n_forced*/" in content:
        print("[web-patch] i18n force-enable already present")
        return content, True

    # Matches official v2.41.1+ async function MQe(a,b){... "enable-i18n" ... finally{d()}}
    pat = re.compile(
        r'async function ([A-Za-z0-9_$]+)\([^)]*\)\{'
        r'[^;]{0,600}"enable-i18n"[\s\S]{0,900}?'
        r'return [A-Za-z0-9_$]+\([^,]+,"enable-i18n"\)\}finally\{[^}]*\}\}'
    )
    m = pat.search(content)
    if not m:
        # Fallback: replace any direct Oj(x,"enable-i18n") call
        fallback_pat = re.compile(r'return ([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+),"enable-i18n"\)')
        if fallback_pat.search(content):
            content = fallback_pat.sub("return /*ag_i18n_forced*/!0", content)
            print("[web-patch] Force-enabled i18n via fallback flag replacement")
            return content, True
        print("[web-patch] WARNING: enable-i18n gate not found (may already be always-on)", file=sys.stderr)
        return content, False

    fn_name = m.group(1)
    replacement = f"async function {fn_name}(){{/*ag_i18n_forced*/return !0}}"
    content = content[:m.start()] + replacement + content[m.end():]
    print(f"[web-patch] Force-enabled official i18n gate ({fn_name} -> return !0)")
    return content, True


def patch_enter_newline(content):
    if "/*ag_enter_newline*/" in content:
        print("[web-patch] Lexical Enter-newline patch already present")
        return content, True

    # Matches Lexical KEY_ENTER_COMMAND handler:
    # var m=l.shiftKey&&(l.metaKey||l.ctrlKey);if(l.shiftKey&&!m)return!1;l.preventDefault();a(l,d);return!0
    pat = re.compile(
        r'var ([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\.shiftKey&&\(\2\.metaKey\|\|\2\.ctrlKey\);'
        r'if\(\2\.shiftKey&&!\1\)return!1;'
        r'\2\.preventDefault\(\);([A-Za-z0-9_$]+)\(\2,([A-Za-z0-9_$]+)\);return!0'
    )
    m = pat.search(content)
    if not m:
        print("[web-patch] ERROR: Lexical KEY_ENTER_COMMAND pattern not matched", file=sys.stderr)
        return content, False

    tmp_var, ev, on_enter, editor = m.group(1), m.group(2), m.group(3), m.group(4)
    replacement = (
        f"/*ag_enter_newline*/"
        f"if({ev}.isComposing||{ev}.keyCode===229)return!1;"
        f"if(window.__AG_ENTER_NEWLINE__!==!1){{"
        f"if({ev}.metaKey||{ev}.ctrlKey){{{ev}.preventDefault();{on_enter}({ev},{editor});return!0}}"
        f"return!1}}"
        f"var {tmp_var}={ev}.shiftKey&&({ev}.metaKey||{ev}.ctrlKey);"
        f"if({ev}.shiftKey&&!{tmp_var})return!1;"
        f"{ev}.preventDefault();{on_enter}({ev},{editor});return!0"
    )
    content = content[:m.start()] + replacement + content[m.end():]
    print(f"[web-patch] Patched Lexical Enter handler (Enter=newline, Ctrl/Cmd+Enter=send, IME-guarded)")
    return content, True


def patch_appearance_toggles(content):
    if "ag_desktop_mode" in content and "ag_enter_newline" in content:
        print("[web-patch] Appearance toggles already present in main.js")
        return content, True

    # Detect setting row component (cU) and switch component (fU) dynamically
    item_comp = "cU"
    switch_comp = "fU"
    react_id = "H"

    item_m = re.search(
        r'var ([A-Za-z0-9_$]+)=\(\{label:[A-Za-z0-9_$]+,description:[A-Za-z0-9_$]+,rightElement:',
        content,
    )
    if item_m:
        item_comp = item_m.group(1)

    sw_m = re.search(
        r'rightElement:([A-Za-z0-9_$]+)\.createElement\(([A-Za-z0-9_$]+),\{checked:[A-Za-z0-9_$]+,onCheckedChange:',
        content,
    )
    if sw_m:
        react_id = sw_m.group(1)
        switch_comp = sw_m.group(2)

    # Strategy A: Official v2.41.1+ i18n-based Appearance block (id:"theme")
    # Locate: return H.createElement(H.Fragment,null,H.createElement(dU,{title:R,id:"theme"},H.createElement(bU,null,
    theme_block_pat = re.compile(
        r'(return\s+([A-Za-z0-9_$]+)\.createElement\(\2\.Fragment,null,'
        r'\2\.createElement\([A-Za-z0-9_$]+,\{title:[A-Za-z0-9_$]+,id:"theme"\},'
        r'\2\.createElement\([A-Za-z0-9_$]+,null,)'
    )
    tb_match = theme_block_pat.search(content)

    if tb_match:
        react_id = tb_match.group(2)
        state_hooks = (
            f"var [isDesktop,setIsDesktop]=(0,{react_id}.useState)(()=>{{"
            "try{if(window.Android&&typeof window.Android.isDesktopMode==='function')return window.Android.isDesktopMode();"
            "var s=localStorage.getItem('ag_desktop_mode');return s===null?!1:s==='true'}catch(_){return !1}});"
            f"var onDesktopToggle=(0,{react_id}.useCallback)(v=>{{"
            "setIsDesktop(v);try{localStorage.setItem('ag_desktop_mode',String(v));"
            "if(window.Android&&typeof window.Android.setDesktopMode==='function')window.Android.setDesktopMode(v)}catch(_){}},[]);"
            f"var [enterNewline,setEnterNewline]=(0,{react_id}.useState)(()=>{{"
            "try{var s=localStorage.getItem('ag_enter_newline');return s===null?!0:s==='true'}catch(_){return !0}});"
            f"var onEnterNewlineToggle=(0,{react_id}.useCallback)(v=>{{"
            "setEnterNewline(v);window.__AG_ENTER_NEWLINE__=v;"
            "try{localStorage.setItem('ag_enter_newline',String(v))}catch(_){}},[]);"
        )
        toggles_jsx = (
            f'{react_id}.createElement({item_comp},{{label:"Enter \\u9375\\u63db\\u884c\\uff08\\u9632\\u8aa4\\u9001\\uff09",'
            f'description:"\\u6309\\u4e0b Enter \\u6642\\u63d2\\u5165\\u63db\\u884c\\u800c\\u975e\\u7acb\\u5373\\u9001\\u51fa\\u8a0a\\u606f\\uff08\\u4f7f\\u7528\\u9001\\u51fa\\u6309\\u9215\\u6216 Ctrl/Cmd+Enter \\u9001\\u51fa\\uff09",'
            f'rightElement:{react_id}.createElement({switch_comp},{{checked:enterNewline,onCheckedChange:onEnterNewlineToggle}})}}),'
            f'{react_id}.createElement({item_comp},{{label:"\\u684c\\u9762\\u6a21\\u5f0f",'
            f'description:"\\u4f7f\\u7528\\u684c\\u9762\\u7248\\u6aa2\\u8996\\u8207 User-Agent \\u986f\\u793a\\u5de5\\u4f5c\\u5340",'
            f'rightElement:{react_id}.createElement({switch_comp},{{checked:isDesktop,onCheckedChange:onDesktopToggle}})}}),'
        )
        replacement = state_hooks + tb_match.group(1) + toggles_jsx
        content = content[:tb_match.start()] + replacement + content[tb_match.end():]
        print(f"[web-patch] Injected Desktop Mode & Enter-Newline toggles into Appearance settings (item={item_comp}, switch={switch_comp})")
        return content, True

    # Strategy B: Legacy fallback for older main.js ({label:"Theme"})
    hook_pattern = re.compile(
        r'(var\s+[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==3,\s*[A-Za-z0-9_$]+=[A-Za-z0-9_$]+!==2,'
        r'\s*[A-Za-z0-9_$]+=[A-Za-z0-9_$]+=>\s*[A-Za-z0-9_$]+=>\{.*?\};)'
    )
    hook_match = hook_pattern.search(content)
    theme_idx = content.find('{label:"Theme"')
    theme_match = None
    if theme_idx != -1:
        window_text = content[max(0, theme_idx - 100):min(len(content), theme_idx + 500)]
        theme_match = re.search(
            r'([A-Za-z0-9_$]+)\.createElement\(([A-Za-z0-9_$]+),\{label:"Theme",.*?onSelect:[A-Za-z0-9_$]+\}\)',
            window_text,
        )
        if theme_match:
            react_id = theme_match.group(1)

    if hook_match and theme_match:
        orig_hook = hook_match.group(1)
        injected_hook = (
            f"var [isDesktop,setIsDesktop]=(0,{react_id}.useState)(()=>{{"
            "try{if(window.Android&&typeof window.Android.isDesktopMode==='function')return window.Android.isDesktopMode();"
            "var s=localStorage.getItem('ag_desktop_mode');return s===null?!1:s==='true'}catch(_){return !1}});"
            f"var onDesktopToggle=(0,{react_id}.useCallback)(v=>{{"
            "setIsDesktop(v);try{localStorage.setItem('ag_desktop_mode',String(v));"
            "if(window.Android&&typeof window.Android.setDesktopMode==='function')window.Android.setDesktopMode(v)}catch(_){}},[]);"
            + orig_hook
        )
        orig_theme = theme_match.group(0)
        injected_theme = (
            orig_theme
            + f',{react_id}.createElement({item_comp},{{label:"\\u684c\\u9762\\u6a21\\u5f0f",'
            + f'description:"\\u4f7f\\u7528\\u684c\\u9762\\u7248\\u6aa2\\u8996\\u8207 User-Agent \\u986f\\u793a\\u5de5\\u4f5c\\u5340",'
            + f'rightElement:{react_id}.createElement({switch_comp},{{checked:isDesktop,onCheckedChange:onDesktopToggle}})}})'
        )
        content = content.replace(orig_hook, injected_hook, 1)
        content = content.replace(orig_theme, injected_theme, 1)
        print("[web-patch] Injected Desktop Mode toggle via legacy Appearance pattern")
        return content, True

    print("[web-patch] ERROR: Appearance settings pattern not matched", file=sys.stderr)
    return content, False


def patch_main(file_path):
    if not os.path.isfile(file_path):
        print(f"[web-patch] file not found: {file_path}", file=sys.stderr)
        return False

    with open(file_path, "r", encoding="utf-8") as f:
        content = f.read()

    content, ok_i18n = patch_force_i18n(content)
    content, ok_enter = patch_enter_newline(content)
    content, ok_ui = patch_appearance_toggles(content)

    if not (ok_enter and ok_ui):
        return False

    with open(file_path, "w", encoding="utf-8") as f:
        f.write(content)

    print("[web-patch] All web/main.js patches applied successfully")
    return True


if __name__ == "__main__":
    path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), "main.js")
    if not patch_main(path):
        sys.exit(1)
