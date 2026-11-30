#!/usr/bin/env bash
set -euo pipefail

root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
postinst="$root/packaging/agent-deb/DEBIAN/postinst"
# Execute the exact preflight function without running package setup or touching NSS.
source <(sed -n '/^safe_service_identity() {$/,/^}$/p' "$postinst")

getent() {
    case "$1:${2-}" in
        passwd:usbshield) [[ -n "$fixture_account" ]] || return 2; printf '%s\n' "$fixture_account" ;;
        group:usbshield) [[ -n "$fixture_group" ]] || return 2; printf '%s\n' "$fixture_group" ;;
        passwd:) printf '%s\n' "$fixture_account" "$fixture_other_account" ;;
        group:) printf '%s\n' "$fixture_group" "$fixture_other_group" ;;
        shadow:usbshield) printf 'usbshield:%s:20000::::::\n' "$fixture_password" ;;
        *) return 2 ;;
    esac
}

expect() {
    local wanted="$1" description="$2" actual=allowed
    if ! safe_service_identity usbshield; then actual=rejected; fi
    if [[ "$actual" != "$wanted" ]]; then
        printf 'FAIL %s (expected %s, got %s)\n' "$description" "$wanted" "$actual" >&2
        exit 1
    fi
    printf 'PASS %s\n' "$description"
}

fixture_account='' fixture_group='' fixture_other_account='' fixture_other_group='' fixture_password='!'
expect allowed 'fresh endpoint with both names available'
fixture_group='usbshield:x:444:'
expect allowed 'reserved system group without a login'
fixture_account='usbshield:x:444:444::/var/lib/usbshield-agent:/usr/sbin/nologin'
expect allowed 'expected locked service login on upgrade'
fixture_password=''
expect rejected 'passwordless account even with a nologin shell'
fixture_password='!'
fixture_account='usbshield:x:1200:444::/home/usbshield:/bin/bash'
expect rejected 'ordinary login reusing the reserved name'
fixture_account='usbshield:x:444:445::/var/lib/usbshield-agent:/usr/sbin/nologin'
expect rejected 'mismatched primary group'
fixture_account='usbshield:x:444:444::/var/lib/usbshield-agent:/usr/sbin/nologin'
fixture_group='usbshield:x:444:fixture-user'
expect rejected 'separate supplementary member'
fixture_group='usbshield:x:444:'
fixture_other_account='fixture-user:x:1200:444::/home/fixture-user:/bin/bash'
expect rejected 'unrelated user with the service primary group'
fixture_other_account='fixture-user:x:444:1200::/home/fixture-user:/bin/bash'
expect rejected 'second account using the service UID'
fixture_other_account=''
fixture_other_group='fixture-group:x:444:fixture-user'
expect rejected 'second group using the service GID'
