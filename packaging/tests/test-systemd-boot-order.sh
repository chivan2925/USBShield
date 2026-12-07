#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
source "$repo/packaging/tests/agent-service-hardening.sh"
check_agent_hardening "$repo/packaging/systemd/usbshield-agent.service"
units=$(mktemp -d)
trap 'rm -rf -- "$units"' EXIT

install -m 0644 "$repo/packaging/revoke-helper/usbshield-revoke.socket" \
    "$repo/packaging/revoke-helper/usbshield-revoke@.service" \
    "$repo/packaging/systemd/usbshield-agent.service" "$units/"
cat > "$units/usbguard.service" <<'EOF'
[Service]
Type=exec
ExecStart=/usr/bin/true

[Install]
WantedBy=basic.target
EOF

add_want() {
    local unit=$1 dependency=$2
    mkdir -p "$units/$unit.d"
    printf '[Unit]\nWants=%s\n' "$dependency" > "$units/$unit.d/usbshield-test.conf"
}

verify() {
    SYSTEMD_UNIT_PATH="$units:" systemd-analyze verify --man=no default.target "$@"
}

cycle='ordering cycle|deleted to break'
add_want basic.target usbguard.service
add_want multi-user.target usbshield-agent.service

# Enable the legacy socket and reproduce its ordering dependencies first.
mv "$units/usbshield-revoke.socket" "$units/candidate.socket"
{
    printf '[Unit]\nRequires=usbguard.service\nAfter=usbguard.service\nPartOf=usbguard.service\n\n'
    sed -n '/^\[Socket\]/,/^\[Install\]/{ /^\[Install\]/!p; }' "$units/candidate.socket"
    printf '[Install]\nWantedBy=sockets.target\n'
} > "$units/usbshield-revoke.socket"
add_want sockets.target usbshield-revoke.socket
legacy_output=$(verify 2>&1) || :
if ! grep -Eiq "$cycle" <<< "$legacy_output"; then
    printf 'Legacy socket did not reproduce an ordering cycle.\n%s\n' "$legacy_output" >&2
    exit 1
fi
printf 'Negative control detected an ordering cycle.\n'

mv "$units/candidate.socket" "$units/usbshield-revoke.socket"
rm -- "$units/sockets.target.d/usbshield-test.conf"
socket_target=$(sed -n 's/^WantedBy=//p' "$units/usbshield-revoke.socket")
case "$socket_target" in
    sockets.target|usbguard.service) add_want "$socket_target" usbshield-revoke.socket ;;
    *) printf 'Unexpected socket WantedBy: %s\n' "$socket_target" >&2; exit 1 ;;
esac

verify_status=0
output=$(verify usbshield-agent.service 2>&1) || verify_status=$?
if grep -Eiq "$cycle" <<< "$output"; then
    printf 'Packaged units have an ordering cycle.\n%s\n' "$output" >&2
    exit 1
fi
if (( verify_status != 0 )); then
    printf 'systemd-analyze verify failed (%s).\n%s\n' "$verify_status" "$output" >&2
    exit 1
fi
if [[ $socket_target != usbguard.service ]]; then
    printf 'Socket must be enabled by usbguard.service.\n' >&2
    exit 1
fi
printf 'Packaged units passed boot-order verification.\n'
