#!/usr/bin/env bash
# Shared assertions for static boot-order verification and the transient service smoke test.

agent_hardening=(
    'ProtectSystem=full'
    'ProtectHome=read-only'
    'NoNewPrivileges=true'
    'PrivateTmp=yes'
    'ProtectKernelTunables=yes'
    'ProtectKernelModules=yes'
    'ProtectKernelLogs=yes'
    'ProtectControlGroups=yes'
    'RestrictSUIDSGID=yes'
    'RestrictRealtime=yes'
    'RestrictNamespaces=yes'
    'LockPersonality=yes'
    'CapabilityBoundingSet='
    'SystemCallArchitectures=native'
    'RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6 AF_NETLINK'
)

check_agent_hardening() {
    local unit=$1 property
    for property in "${agent_hardening[@]}"; do
        if ! grep -Fxq -- "$property" "$unit"; then
            printf 'Agent unit is missing %s.\n' "$property" >&2
            return 1
        fi
    done
}
