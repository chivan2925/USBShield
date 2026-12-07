#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

if (( EUID != 0 )) || [[ $(ps -p 1 -o comm=) != systemd ]]; then
    printf 'NOT EXECUTED: requires root and systemd as PID 1.\n' >&2
    exit 77
fi

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
source "$repo/packaging/tests/agent-service-hardening.sh"
policy="$repo/packaging/usbguard/40-usbshield-boot-policy.conf"
if ! grep -Fxq 'RestartMode=direct' "$policy"; then
    printf 'Shipped USBGuard policy is missing RestartMode=direct.\n' >&2
    exit 1
fi
work=$(mktemp -d /run/usbshield-boot-test.XXXXXXXX)
units=/run/systemd/system
prefix=${work##*/}
daemon=$prefix-usbguard.service
socket=$prefix-revoke.socket
agent=$prefix-agent.service
request=$prefix-revoke@.service
drop_in="$units/$daemon.d/40-usbshield-boot-policy.conf"

cleanup() {
    systemctl stop "$agent" "$socket" "$daemon" 2>/dev/null || :
    systemctl reset-failed "$agent" "$socket" "$daemon" 2>/dev/null || :
    rm -f -- "$units/$agent" "$units/$socket" "$units/$daemon" "$units/$request" \
        "$drop_in" "$units/$daemon.wants/$socket"
    rmdir -- "$units/$daemon.d" "$units/$daemon.wants" 2>/dev/null || :
    systemctl daemon-reload
    rm -rf -- "$work"
}
trap cleanup EXIT

work_mount_options=$(findmnt -no OPTIONS --target "$work")
printf 'Work %s mount options: %s\n' "$work" "$work_mount_options"

mkdir "$units/$daemon.d" "$units/$daemon.wants"
ln -s "$units/$socket" "$units/$daemon.wants/$socket"
cat > "$units/$daemon" <<'EOF'
[Service]
Type=exec
ExecStart=/usr/bin/sleep infinity

[Install]
WantedBy=basic.target
EOF

sed -e "s/usbguard\.service/$daemon/g" \
    -e "s@^ListenStream=.*@ListenStream=$work/revoke.sock@" \
    -e 's/^SocketGroup=.*/SocketGroup=root/' \
    "$repo/packaging/revoke-helper/usbshield-revoke.socket" > "$units/$socket"
cat > "$units/$request" <<'EOF'
[Service]
ExecStart=/usr/bin/true
EOF

sed -n '/^\[Unit\]$/,/^\[Service\]$/p' "$repo/packaging/systemd/usbshield-agent.service" |
    sed -e "s/usbguard\.service/$daemon/g" -e "s/usbshield-revoke\.socket/$socket/g" > "$units/$agent"
cat >> "$units/$agent" <<'EOF'
Type=simple
ExecStart=/usr/bin/sleep infinity
Restart=on-failure
RestartSec=2s
EOF

cat > "$work/readiness" <<'EOF'
#!/bin/sh
if [ ! -e "$1" ]; then
    touch "$1"
    exit 1
fi
EOF
systemctl daemon-reload

active() {
    local unit
    for unit in "$@"; do
        systemctl is-active --quiet "$unit" || return 1
    done
}

show_states() {
    local unit
    for unit in "$daemon" "$socket" "$agent"; do
        printf '%s ' "$unit"
        systemctl show --property=ActiveState,SubState,Result,NRestarts "$unit" | paste -sd ' '
    done
}

daemon_restarted() {
    local restarts
    restarts=$(systemctl show --property=NRestarts --value "$daemon") || return 1
    [[ $restarts =~ ^[0-9]+$ ]] && (( restarts > 0 ))
}

wait_recovered() {
    local deadline=$((SECONDS + 30))
    while (( SECONDS < deadline )); do
        if active "$daemon" "$socket" "$agent" && daemon_restarted; then
            return 0
        fi
        sleep 0.25
    done
    return 1
}

run_case() {
    local mode=$1 trigger=$2
    systemctl stop "$agent" "$socket" "$daemon" || return 1
    systemctl reset-failed "$agent" "$socket" "$daemon" 2>/dev/null || :
    rm -f -- "$work/readiness-failed" || return 1

    # Use the shipped timing/restart settings and substitute only daemon commands.
    sed '/^ExecStart/d; /^PIDFile=/d' "$policy" > "$drop_in" || return 1
    if [[ $mode == normal ]]; then
        sed -i '/^RestartMode=/d' "$drop_in" || return 1
    fi
    if [[ $trigger == readiness ]]; then
        printf 'ExecStartPost=+/bin/sh %s %s\n' "$work/readiness" "$work/readiness-failed" >> "$drop_in" || return 1
    fi
    systemctl daemon-reload || return 1

    if [[ $trigger == readiness ]]; then
        systemctl start --no-block "$agent" || return 1
    else
        systemctl start "$agent" || return 1
        if ! active "$daemon" "$socket" "$agent"; then
            printf 'FAIL (%s/%s): units did not reach active before kill.\n' "$mode" "$trigger" >&2
            show_states
            return 1
        fi
        systemctl kill -s KILL --kill-whom=main "$daemon" || return 1
    fi

    if wait_recovered; then
        printf '%s/%s: all three units returned to active.\n' "$mode" "$trigger"
    else
        printf '%s/%s: units did not recover within 30 seconds.\n' "$mode" "$trigger"
        show_states
        systemctl show -p ExecStartPost "$daemon"
        if [[ -e $work/readiness-failed ]]; then
            printf 'readiness-failed flag: present\n'
        else
            printf 'readiness-failed flag: absent\n'
        fi
        journalctl -u "$daemon" -b --no-pager -n 40
        [[ $mode == normal ]] && active "$daemon" && daemon_restarted
    fi
}

smoke_agent_hardening() {
    check_agent_hardening "$repo/packaging/systemd/usbshield-agent.service" || return 1
    local java python property
    java=$(command -v java) || { printf 'Java is required for the Agent hardening smoke test.\n' >&2; return 1; }
    python=$(command -v python3) || return 1
    local -a properties=(-p User=nobody)
    for property in "${agent_hardening[@]}"; do
        properties+=(-p "$property")
    done
    systemd-run --wait --collect --pipe "${properties[@]}" /bin/sh -ec '
        "$1" -version
        "$2" -c "import socket
with socket.socket(socket.AF_UNIX), socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, socket.NETLINK_ROUTE):
    print(\"Agent sandbox opened AF_UNIX and AF_NETLINK.\")"
    ' smoke "$java" "$python"
}

status=0
for trigger in readiness kill; do
    run_case direct "$trigger" || status=1
    run_case normal "$trigger" || status=1
done
smoke_agent_hardening || status=1
exit "$status"
