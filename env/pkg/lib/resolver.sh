#!/data/data/com.agy/files/usr/bin/bash
# resolver.sh -- strict dependency closure and install-order resolution.
# Requires index_lookup, index_provider, db_exists and deb_vercmp.

# ver_satisfies VER OP WANT
ver_satisfies() {
    local c; c="$(deb_vercmp "$1" "$3")"
    case "$2" in
        ">=")     [ "$c" != "-1" ] ;;
        "<=")     [ "$c" != "1" ] ;;
        "="|"==") [ "$c" = "0" ] ;;
        ">>"|">") [ "$c" = "1" ] ;;
        "<<"|"<") [ "$c" = "-1" ] ;;
        *)        return 0 ;;
    esac
}

valid_package_name() {
    [[ "$1" =~ ^[A-Za-z0-9][A-Za-z0-9+._-]*$ ]]
}

# choose_dep_meta TERM -> "op<TAB>ver<TAB>line" or empty
choose_dep_meta() {
    local term="$1" out="" alt nm con op ver line tab=$'\t'
    while IFS= read -r alt; do
        alt="$(printf '%s' "$alt" | sed 's/^ *//; s/ *$//')"
        [ -n "$alt" ] || continue
        nm="$(printf '%s' "$alt" | sed 's/(.*//; s/\[.*//; s/:.*//; s/[[:space:]]*$//')"
        con="$(printf '%s' "$alt" | sed -n 's/.*(\([^)]*\)).*/\1/p')"
        op="$(printf '%s' "$con" | awk '{print $1}')"
        ver="$(printf '%s' "$con" | awk '{print $2}')"
        [ -n "$nm" ] || continue
        line="$(index_lookup "$nm")"; line="${line#*"$tab"}"
        if [ -z "$line" ]; then
            line="$(index_provider "$nm")"; line="${line#*"$tab"}"
        fi
        if [ -z "$line" ]; then
            # Allow an already-installed package absent from the repo index to satisfy the dep.
            if db_exists "$nm"; then
                local cur_ver
                cur_ver="$(db_get "$nm" version)"
                if [ -z "$ver" ] || ver_satisfies "$cur_ver" "$op" "$ver"; then
                    out="${op}${tab}${ver}${tab}installed:${nm}"
                    break
                fi
            fi
            continue
        fi
        if [ -n "$ver" ]; then
            ver_satisfies "$(printf '%s' "$line" | cut -f2)" "$op" "$ver" || continue
        fi
        out="${op}${tab}${ver}${tab}${line}"; break
    done <<EOF
$(printf '%s' "$term" | tr '|' '\n')
EOF
    [ -n "$out" ] && printf '%s\n' "$out"
}

# choose_dep TERM -> package line (no repository prefix) or empty
choose_dep() {
    local meta tab=$'\t'
    meta="$(choose_dep_meta "$1")" || return 0
    [ -n "$meta" ] || return 0
    meta="${meta#*"$tab"}"
    meta="${meta#*"$tab"}"
    case "$meta" in
        installed:*) return 0 ;;
    esac
    printf '%s\n' "$meta"
}

# resolve NAME... -> complete install/upgrade order, dependencies & Pre-Depends first.
# Set RESOLVE_UPGRADE_ROOTS=1 to include outdated explicitly requested packages.
# Set RESOLVE_UPGRADE_DEPS=1 to also upgrade outdated installed dependencies even when
# the dependent declares an unversioned dependency (e.g. SONAME bumps like OpenSSL 3 -> 4).
# Fails closed for invalid names, unresolved dependencies, and cycles; no partial order leaks.
resolve() {
    local work="$PKG_ROOT/tmp/resolve.$$" name entry line provider rootname rootver cur_ver failed=0 tab=$'\t'
    local roots=()
    rm -rf "$work"; mkdir -p "$work/want" "$work/done" "$work/doing"
    for name in "$@"; do
        if ! valid_package_name "$name"; then
            warn "invalid package name: $name"
            failed=1; break
        fi
        entry="$(index_lookup "$name")"
        if [ -z "$entry" ]; then
            provider="$(index_provider "$name")"
            if [ -z "$provider" ]; then
                if db_exists "$name"; then
                    continue
                fi
                warn "unknown package or provider: $name"
                failed=1; break
            fi
            line="${provider#*"$tab"}"
        else
            line="${entry#*"$tab"}"
        fi
        rootname="$(printf '%s' "$line" | cut -f1)"
        rootver="$(printf '%s' "$line" | cut -f2)"
        if db_exists "$rootname"; then
            if [ "${RESOLVE_UPGRADE_ROOTS:-0}" != "1" ]; then
                continue
            fi
            cur_ver="$(db_get "$rootname" version)"
            if [ -z "$rootver" ] || ! deb_gt "$rootver" "$cur_ver"; then
                continue
            fi
        fi
        : > "$work/want/$rootname"
        roots+=("$rootname")
    done
    if [ "$failed" -eq 0 ]; then
        for rootname in "${roots[@]}"; do
            if ! r_visit "$rootname" "$work" 1; then
                failed=1; break
            fi
        done
    fi
    if [ "$failed" -eq 0 ] && [ -f "$work/order" ]; then
        cat "$work/order"
    fi
    rm -rf "$work"
    [ "$failed" -eq 0 ]
}

r_visit() {
    local name="$1" work="$2" force="${3:-0}" line pdeps ddeps deps term meta op ver cand cname cver cur_ver need_visit tab=$'\t'
    valid_package_name "$name" || { warn "invalid package name in index: $name"; return 1; }
    [ -f "$work/done/$name" ] && return 0
    if [ "$force" != "1" ] && [ ! -f "$work/want/$name" ] && db_exists "$name"; then
        return 0
    fi
    [ -f "$work/doing/$name" ] && { warn "dependency cycle at: $name"; return 1; }
    line="$(index_lookup "$name")"; line="${line#*"$tab"}"
    [ -n "$line" ] || { warn "unknown package in dependency closure: $name"; return 1; }
    : > "$work/doing/$name"
    ddeps="$(printf '%s' "$line" | cut -f5)"
    pdeps="$(printf '%s' "$line" | cut -f6)"
    deps="${pdeps},${ddeps}"
    while IFS= read -r term; do
        term="$(printf '%s' "$term" | sed 's/^ *//; s/ *$//')"
        [ -n "$term" ] || continue
        meta="$(choose_dep_meta "$term")"
        if [ -z "$meta" ]; then
            warn "cannot resolve dependency: $term (for $name)"
            rm -f "$work/doing/$name"
            return 1
        fi
        op="${meta%%"$tab"*}"; meta="${meta#*"$tab"}"
        ver="${meta%%"$tab"*}"; cand="${meta#*"$tab"}"
        case "$cand" in
            installed:*) continue ;;
        esac
        cname="$(printf '%s' "$cand" | cut -f1)"
        cver="$(printf '%s' "$cand" | cut -f2)"
        need_visit=0
        if ! db_exists "$cname" || [ -f "$work/want/$cname" ]; then
            need_visit=1
        else
            cur_ver="$(db_get "$cname" version)"
            if [ -n "$ver" ] && ! ver_satisfies "$cur_ver" "$op" "$ver"; then
                if [ -z "$cver" ] || ! deb_gt "$cver" "$cur_ver"; then
                    warn "installed $cname ($cur_ver) does not satisfy $term (for $name) and no newer version exists"
                    rm -f "$work/doing/$name"
                    return 1
                fi
                need_visit=1
            elif [ "${RESOLVE_UPGRADE_DEPS:-0}" = "1" ] && [ -n "$cver" ] && deb_gt "$cver" "$cur_ver"; then
                need_visit=1
            fi
        fi
        if [ "$need_visit" = "1" ]; then
            if ! r_visit "$cname" "$work" 1; then
                rm -f "$work/doing/$name"
                return 1
            fi
        fi
    done <<EOF
$(printf '%s' "$deps" | tr ',' '\n')
EOF
    rm -f "$work/doing/$name"
    : > "$work/done/$name"
    printf '%s\n' "$name" >> "$work/order"
}
