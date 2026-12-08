#!/usr/bin/env bash
set -euo pipefail

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
revoke_check="$repo/packaging/revoke-helper/usbshield-revoke-check.sh"
# Source only the pure function, without running the privileged script entry point.
source /dev/stdin <<< "$(sed -n '/^within_listener_deadline() {$/,/^}$/p' "$revoke_check")"
if ! declare -F within_listener_deadline >/dev/null; then
    printf 'Missing within_listener_deadline function.\n' >&2
    exit 1
fi

within_listener_deadline 1000 1000 30
within_listener_deadline 1000 1029 30
within_listener_deadline 1000 1002 3
for now in 1030 1031; do
    if within_listener_deadline 1000 "$now" 30; then
        printf 'IPC listener wait exceeded its deadline at uptime %s.\n' "$now" >&2
        exit 1
    fi
done
printf 'IPC listener deadline checks passed.\n'
