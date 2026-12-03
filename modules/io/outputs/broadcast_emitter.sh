#!/system/bin/sh
# broadcast_emitter.sh - Dispatches external Android broadcast for an incoming event.
# Reads JSON event envelope from stdin.

read -r RAW_JSON || exit 0
[ -z "$RAW_JSON" ] && exit 0

URL=$(echo "$RAW_JSON" | grep -o '"url"[[:space:]]*:[[:space:]]*"[^"]*' | head -n 1 | cut -d'"' -f4)

if [ -n "$URL" ] && [ -x /system/bin/am ]; then
    # Reach whichever Antigravity edition is installed. AGY_APPLICATION_ID is
    # the current app; the fixed ids cover upstream and this zh-Hant edition.
    for pkg in ${AGY_APPLICATION_ID:-} com.agy.zhtw com.agy.zhtw.dev com.agy com.agy.dev; do
        [ -n "$pkg" ] || continue
        /system/bin/am broadcast -a com.agy.ACTION_OPEN_URL -p "$pkg" --es url "$URL" >/dev/null 2>&1 || true
    done
fi
exit 0
