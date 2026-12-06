#!/usr/bin/env bash
set -euo pipefail

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
source <(sed -n '/^configure_revoke_socket() {$/,/^}$/p' "$repo/packaging/agent-deb/DEBIAN/postinst")
if ! declare -F configure_revoke_socket >/dev/null; then
    printf 'Missing configure_revoke_socket function.\n' >&2
    exit 1
fi

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
dropins="$work/usbshield-revoke.socket.d"
dropin="$dropins/10-boot-order.conf"
calls="$work/systemctl-calls"
cat > "$work/documented" <<'EOF'
[Unit]
DefaultDependencies=no
Requires=sysinit.target
After=sysinit.target
Conflicts=shutdown.target
Before=shutdown.target
EOF

systemctl() {
    printf '%s\n' "$*" >> "$calls"
}

configure_and_check_calls() {
    : > "$calls"
    configure_revoke_socket "$dropins" 2> "$work/warnings"
    diff -u "$calls" - <<'EOF'
daemon-reload
reenable usbshield-revoke.socket
start usbshield-revoke.socket
EOF
}

mkdir "$dropins"
cp "$work/documented" "$dropin"
configure_and_check_calls
[[ ! -e $dropins && ! -s $work/warnings ]]

mkdir "$dropins"
touch "$dropins/20-local.conf"
cp "$work/documented" "$dropin"
configure_and_check_calls
[[ ! -e $dropin && -f $dropins/20-local.conf && ! -s $work/warnings ]]

printf '%s' "$(cat "$work/documented")" > "$dropin"
configure_and_check_calls
[[ -f $dropin && -s $work/warnings ]]

rm -- "$dropin"
ln -s "$work/documented" "$dropin"
configure_and_check_calls
[[ -L $dropin && -s $work/warnings ]]

rm -- "$dropin" "$dropins/20-local.conf"
rmdir -- "$dropins"
mkdir "$work/admin-managed"
cp "$work/documented" "$work/admin-managed/10-boot-order.conf"
ln -s "$work/admin-managed" "$dropins"
configure_and_check_calls
[[ -L $dropins && -s $work/warnings ]]
cmp -- "$work/documented" "$work/admin-managed/10-boot-order.conf"
printf 'Revoke socket upgrade checks passed.\n'
