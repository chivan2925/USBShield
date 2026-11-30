#!/usr/bin/env bash
set -euo pipefail
umask 077

# Only the canonical configuration is supported. Never edit a foreign administrator's grants.
config=/etc/usbguard/usbguard-daemon.conf
rules=/etc/usbguard/rules.conf
folder=/etc/usbguard/rules.d
base='allow with-interface none-of { 08:*:* }'

check_config() {
    awk -F= '
        /^[[:space:]]*#/ || NF == 0 { next }
        {
            key=$1; value=$2
            sub(/#.*/, "", value)
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", key)
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", value)
            if (key == "RuleFile" && (++file > 1 || value != "/etc/usbguard/rules.conf")) exit 1
            if (key == "RuleFolder" && (++dir > 1 || (value != "/etc/usbguard/rules.d/" && value != "/etc/usbguard/rules.d"))) exit 1
            if (key == "ImplicitPolicyTarget" && (++target > 1 || value != "block")) exit 1
            if (key == "PresentDevicePolicy" && (++present > 1 || value != "apply-policy")) exit 1
            if (key == "PresentControllerPolicy" && (++controller > 1 || value != "keep")) exit 1
        }
        END { if (!file || !target || !present || !controller) exit 1 }
    ' "$1"
}

safe_rules() {
    awk -v base="$base" '
        /^[[:space:]]*(#|$)/ { print; next }
        {
            text=$0
            sub(/[[:space:]]+#.*/, "", text)
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", text)
            if (text == base) { found++; print; next }
            if (text ~ /^[[:space:]]*allow hash "[a-zA-Z0-9+\/=_:.\-]+" label "usbshield-managed"$/) next
            if (text ~ /^(block|reject)([[:space:]]|$)/) { print; next }
            exit 1
        }
        END { if (found != 1) exit 1 }
    ' "$1"
}

no_attached_allowed_storage() {
    local devices
    devices="$(usbguard list-devices)" || return 1
    printf '%s\n' "$devices" | awk '
        /^[[:space:]]*$/ { next }
        $0 !~ /^[0-9]+: (allow|block|reject)([[:space:]]|$)/ { exit 1 }
        /^[0-9]+: allow / {
            gsub(/"([^"\\]|\\.)*"/, "")
            if (index($0, "\"") || !match($0, /[[:space:]]with-interface[[:space:]]+/)) exit 1
            data = substr($0, RSTART + RLENGTH)
            if (data ~ /^\{/) {
                if (!match(data, /^\{[^}]+\}([[:space:]]|$)/)) exit 1
                data = substr(data, 2, index(data, "}") - 2)
            } else { sub(/[[:space:]].*$/, "", data) }
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", data)
            n = split(data, items, /[[:space:]]+/)
            if (n == 0) exit 1
            for (i=1; i<=n; i++) {
                if (items[i] !~ /^[0-9a-fA-F][0-9a-fA-F]:([0-9a-fA-F][0-9a-fA-F]|\*):([0-9a-fA-F][0-9a-fA-F]|\*)$/ ||
                    items[i] ~ /^08:/) exit 1
            }
        }'
}

[[ "$EUID" == 0 ]] || exit 2
case "$#:${1-}" in
    0:|1:--check) ;;
    1:--check-no-allowed-storage) no_attached_allowed_storage; exit $? ;;
    *) exit 2 ;;
esac
for item in "$config" "$rules"; do
    [[ -f "$item" && ! -L "$item" && "$(stat -c '%u' "$item")" == 0 ]] || exit 1
    mode="$(stat -c '%f' "$item")"
    (( (16#$mode & 8#0022) == 0 )) || exit 1
done
if [[ -e "$folder" || -L "$folder" ]]; then
    [[ -d "$folder" && ! -L "$folder" && "$(stat -c '%u' "$folder")" == 0 ]] || exit 1
    mode="$(stat -c '%f' "$folder")"
    (( (16#$mode & 8#0022) == 0 )) || exit 1
    entries="$(find "$folder" -mindepth 1 -maxdepth 1 -print -quit)"
    [[ -z "$entries" ]] || exit 1
fi
check_config "$config"
if [[ "${1-}" == --check ]]; then
    safe_rules "$rules" > /dev/null
    exit
fi
temporary="$(mktemp /etc/usbguard/.usbshield-boot.XXXXXXXX)"
trap 'rm -f -- "$temporary"' EXIT
safe_rules "$rules" > "$temporary"
if ! cmp -s "$rules" "$temporary"; then
    chmod --reference="$rules" "$temporary"
    chown --reference="$rules" "$temporary"
    sync -f "$temporary"
    mv -T -- "$temporary" "$rules"
    sync -f /etc/usbguard
fi
