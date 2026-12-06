#!/bin/sh
# Lab gate for the reviewed Ubuntu Noble amd64 daemon. --attest publishes its identity for the helper.
set -eu
export LC_ALL=C
case "$#:${1-}" in 0:|1:--attest|1:--wait-ready) ;; *) exit 1 ;; esac

daemon=/usr/sbin/usbguard-daemon
config=/etc/usbguard/usbguard-daemon.conf
main_pid() {
    /usr/bin/systemctl show usbguard.service --property=MainPID --value
}

foreground_command() {
    arguments=$(/usr/bin/tr '\000' '\n' < "/proc/$1/cmdline") || return 1
    expected=$(/usr/bin/printf '%s\n' "$daemon" -s -c "$config")
    [ "$arguments" = "$expected" ]
}

within_listener_deadline() {
    [ "$(($2 - $1))" -lt "$3" ]
}

uptime_seconds() {
    IFS=. read -r seconds remainder < /proc/uptime || return 1
    case "$seconds" in ''|*[!0-9]*) return 1 ;; esac
    printf '%s\n' "$seconds"
}

wait_for_listener() {
    pid=$(main_pid) || return 1
    case "$pid" in ''|0|*[!0-9]*) return 1 ;; esac
    started=$(uptime_seconds) || return 1
    now=$started
    while within_listener_deadline "$started" "$now" 30; do
        [ "$(/usr/bin/readlink "/proc/$pid/exe" 2>/dev/null)" = "$daemon" ] || return 1
        foreground_command "$pid" || return 1
        inode=$(/usr/bin/awk '$4 == "00010000" && $5 == "0001" && $6 == "01" && $8 ~ /^@usbguard@*$/ { print $7 }' /proc/net/unix) || return 1
        case "$inode" in
            ''|*[!0-9]*) ;;
            *)
                for descriptor in /proc/"$pid"/fd/*; do
                    if [ "$(/usr/bin/readlink "$descriptor" 2>/dev/null)" = "socket:[$inode]" ]; then
                        [ "$(main_pid)" = "$pid" ] && return 0
                        return 1
                    fi
                done
                ;;
        esac
        /usr/bin/sleep 0.25
        now=$(uptime_seconds) || return 1
    done
    return 1
}

if [ "${1-}" = --wait-ready ]; then
    if wait_for_listener; then exit 0; fi
    echo 'USBGuard MainPID did not open its IPC listener.' >&2
    exit 1
fi

check_version() {
    [ "$(/usr/bin/dpkg-query -W -f='${Version}' "$1" 2>/dev/null)" = "$2" ]
}
check_version usbguard '1.1.2+ds-6build2' || exit 1
check_version libusbguard1 '1.1.2+ds-6build2' || exit 1
check_version libqb100 '2.0.8-1ubuntu2' || exit 1

pid=$(main_pid) || exit 1
case "$pid" in ''|0|*[!0-9]*) exit 1 ;; esac
process_start() {
    /usr/bin/awk '{ sub(/^.*\) /, ""); if ($20 ~ /^[0-9]+$/) print $20 }' "/proc/$pid/stat"
}
start=$(process_start) || exit 1
[ -n "$start" ] || exit 1
[ "$(/usr/bin/readlink "/proc/$pid/exe")" = "$daemon" ] || exit 1
check_digest() {
    digest=$(/usr/bin/sha256sum "$1") || return 1
    [ "${digest%% *}" = "$2" ]
}
check_mapping() {
    path=$(/usr/bin/readlink -f "$1") || return 1
    check_digest "$path" "$2" || return 1
    inode=$(/usr/bin/stat -Lc %i "$path") || return 1
    /usr/bin/awk -v path="$path" -v inode="$inode" '
        $2 ~ /x/ && ("i" $5) == ("i" inode) && $6 == path && NF == 6 { live=1 }
        END { exit !live }
    ' "/proc/$pid/maps"
}
check_digest "/proc/$pid/exe" d4720b92fc23e18796e00018510cb6d57dfdbb1e722ba14a197fe1b10153c098 || exit 1
check_mapping /usr/lib/x86_64-linux-gnu/libusbguard.so.1.0.1 ea47156ded0893ac15a03ecfd852eb11590e3ce2709f6a04a55b7c3ec937e51a || exit 1
check_mapping /usr/lib/x86_64-linux-gnu/libqb.so.100.3.2 de018b49f05d15386dd978abc6b14b21758a8e6bd4a74507022fda6cf0779d7b || exit 1

foreground_command "$pid" || exit 1
[ ! -L "$config" ] && [ "$(/usr/bin/stat -c %u "$config")" = 0 ] || exit 1
/usr/bin/awk -F= '
    /^[[:space:]]*DeviceManagerBackend[[:space:]]*=/ {
        if (NF != 2) exit 1
        ++entries
        value=$2
        gsub(/^[[:space:]]+|[[:space:]]+$/, "", value)
    }
    END { exit !(entries == 1 && value == "uevent") }
' "$config" || exit 1

# Require a daemon started after the explicit backend was configured.
runtime=$(/usr/bin/ps -p "$pid" -o etimes=) || exit 1
mtime=$(/usr/bin/stat -c %Y "$config") || exit 1
[ "$mtime" -le "$(($(/usr/bin/date +%s) - runtime))" ] || exit 1
[ "$(main_pid)" = "$pid" ] || exit 1
[ "$(process_start)" = "$start" ] || exit 1

if [ "${1-}" = --attest ]; then
    [ ! -L /run ] && [ "$(/usr/bin/stat -c '%u:%a' /run)" = 0:755 ] || exit 1
    temporary=$(/usr/bin/mktemp /run/.usbshield-revoke-daemon.XXXXXXXX) || exit 1
    trap '/usr/bin/rm -f -- "$temporary"' 0
    /usr/bin/printf '%s %s\n' "$pid" "$start" > "$temporary"
    /usr/bin/chmod 0444 "$temporary"
    /usr/bin/mv -T -- "$temporary" /run/usbshield-revoke-daemon
fi
