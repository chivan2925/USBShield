#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
source_unit="$repo/packaging/file-monitor/usbshield-file-monitor.service"
binary=${1:-"$repo/target/usbshield-file-monitor/usbshield-file-monitor"}
if [[ ! -x $binary ]]; then
    echo 'Build the native file monitor before verifying the unit.' >&2
    exit 1
fi
grep -Fxq 'ExecStart=/usr/libexec/usbshield/usbshield-file-monitor' "$source_unit"
grep -Fxq 'CapabilityBoundingSet=CAP_SYS_ADMIN CAP_DAC_READ_SEARCH CAP_SYS_PTRACE' "$source_unit"
if grep -Eq '^(DefaultDependencies=no|Requires=|BindsTo=|StateDirectory=|ProtectProc=)' "$source_unit"; then
    echo 'Unexpected file monitor dependency or hardening directive.' >&2
    exit 1
fi
units=$(mktemp -d)
trap 'rm -rf -- "$units"' EXIT
install -m 0755 "$binary" "$units/helper"
sed "s|^ExecStart=.*|ExecStart=$units/helper|" "$source_unit" > "$units/usbshield-file-monitor.service"
SYSTEMD_UNIT_PATH="$units:" systemd-analyze verify --man=no "$units/usbshield-file-monitor.service"
echo 'PASS file monitor unit verified'
