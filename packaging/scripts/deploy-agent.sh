#!/usr/bin/env bash
set -euo pipefail
umask 077
export LC_ALL=C

[[ "$EUID" == 0 && $# -ge 1 ]] || { echo 'Run this installer through sudo.' >&2; exit 1; }
. /etc/os-release
[[ "$ID" == ubuntu && "$VERSION_ID" == 24.04 && "$(dpkg --print-architecture)" == amd64 ]] ||
    { echo 'USBShield Agent requires Ubuntu 24.04 amd64.' >&2; exit 1; }

config=/etc/usbshield-agent
env_file="$config/agent.env"
runtime=/run/usbshield-agent
state=/var/lib/usbshield-agent
ca_path="$config/usbshield-ca.pem"
central_url=https://usbshield.lab

set_env() {
    local key="$1" value="$2" temporary
    temporary="$(mktemp "$config/.agent-env.XXXXXXXX")"
    if [[ -f "$env_file" ]]; then
        awk -v key="$key" '$0 !~ "^[[:space:]]*" key "[[:space:]]*=" {print}' "$env_file" > "$temporary"
    fi
    [[ -z "$value" ]] || printf '%s=%s\n' "$key" "$value" >> "$temporary"
    chmod 0600 "$temporary"
    mv -T -- "$temporary" "$env_file"
}

online() {
    local attempt
    for ((attempt=0; attempt<45; attempt++)); do
        if systemctl is-active --quiet usbshield-agent.service && [[ -s "$runtime/online" ]]; then
            if [[ "${1-}" != quiet ]]; then
                printf 'ONLINE_ENDPOINT='
                cat "$runtime/online"
            fi
            return 0
        fi
        sleep 1
    done
    echo 'Agent chưa gửi được heartbeat. Kiểm tra journalctl -u usbshield-agent và workspace của vé.' >&2
    return 1
}

seed_stock_usbguard() {
    local staging="$1" stock
    [[ ! -L /etc/usbguard ]] || return 1
    [[ -d /etc/usbguard ]] || install -d -m 0755 /etc/usbguard
    # Prepare the verified stock conffile before its postinst can first start the daemon.
    (cd "$staging"; apt-get download 'usbguard=1.1.2+ds-6build2')
    stock="$(find "$staging" -maxdepth 1 -type f -name 'usbguard_*_amd64.deb' -print -quit)"
    [[ -n "$stock" && "$(dpkg-deb -f "$stock" Version)" == 1.1.2+ds-6build2 &&
            "$(dpkg-deb -f "$stock" Package)" == usbguard ]] || return 1
    dpkg-deb --fsys-tarfile "$stock" | tar -xOf - './etc/usbguard/usbguard-daemon.conf' > "$staging/stock.conf"
    [[ "$(grep -cx 'IPCAllowedGroups=root plugdev' "$staging/stock.conf")" == 1 &&
            "$(grep -cx 'IPCAllowedUsers=root' "$staging/stock.conf")" == 1 ]] || return 1
    (set -o noclobber; sed 's/^IPCAllowedGroups=root plugdev$/IPCAllowedGroups=root/' "$staging/stock.conf" > /etc/usbguard/usbguard-daemon.conf)
    (set -o noclobber; printf 'allow with-interface none-of { 08:*:* }\n' > /etc/usbguard/rules.conf)
    apt-get -o Dpkg::Options::=--force-confold install -y "$stock"
    rm -f -- "$stock" "$staging/stock.conf"
}

prepare() {
    local input="$1" address="$2" digest="$3" downloaded status installed found attempt staging
    [[ "$input" =~ ^/tmp/usbshield-deploy\.[A-Za-z0-9]+$ && "$digest" =~ ^[a-f0-9]{64}$ ]] || exit 1
    [[ "$address" == '-' || "$address" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] || exit 1
    [[ -f "$input/usbshield-agent.deb" && -f "$input/central-ca.pem" ]] || exit 1
    # Work with a root-owned copy, including the payload used by privileged APT.
    staging="$(mktemp -d /var/tmp/usbshield-package.XXXXXXXX)"
    trap "find '$staging' -maxdepth 1 -type f -delete; rmdir -- '$staging'" EXIT
    chmod 0755 "$staging"
    install -m 0644 "$input/usbshield-agent.deb" "$staging/usbshield-agent.deb"
    install -m 0644 "$input/central-ca.pem" "$staging/central-ca.pem"
    downloaded="$(sha256sum "$staging/usbshield-agent.deb")"
    [[ "${downloaded%% *}" == "$digest" && "$(dpkg-deb -f "$staging/usbshield-agent.deb" Package)" == usbshield-agent ]] ||
        { echo 'Gói Agent sai checksum hoặc tên.' >&2; return 1; }
    if [[ "$address" != '-' ]] && ! getent ahostsv4 usbshield.lab >/dev/null; then
        printf '%s usbshield.lab # USBShield\n' "$address" >> /etc/hosts
    fi
    found="$(getent ahostsv4 usbshield.lab | awk '{print $1}' | sort -u)" || true
    [[ -n "$found" && ( "$address" == '-' || "$found" == "$address" ) ]] ||
        { echo 'Địa chỉ usbshield.lab đang thiếu hoặc xung đột.' >&2; return 1; }
    status="$(curl --silent --show-error --max-time 8 --noproxy '*' --cacert "$staging/central-ca.pem" \
        -o /dev/null -w '%{http_code}' -H 'X-USBShield-Protocol: 2' "$central_url/api/agent/policy")"
    [[ "$status" == 401 ]] || { echo "Central chưa sẵn sàng cho Agent qua HTTPS (HTTP $status)." >&2; return 1; }

    # Ubuntu USBGuard's first configure generates broad defaults when rules.conf is absent.
    # Seed the canonical rule only for a pristine endpoint.
    [[ ! -L "$env_file" && ! -L "$config" && ! -L "$ca_path" ]] || return 1
    install -d -m 0750 "$config"
    installed="$(dpkg-query -W -f='${db:Status-Status}' usbguard 2>/dev/null || true)"
    if [[ ( -z "$installed" || "$installed" == not-installed ) &&
            ! -e /etc/usbguard/rules.conf && ! -L /etc/usbguard/rules.conf &&
            ! -e /etc/usbguard/usbguard-daemon.conf && ! -L /etc/usbguard/usbguard-daemon.conf ]]; then
        seed_stock_usbguard "$staging"
    fi
    install -o root -g root -m 0644 "$staging/central-ca.pem" "$ca_path"
    set_env USBSHIELD_SERVER_URL "$central_url"
    set_env USBSHIELD_TLS_CA_CERTIFICATE "$ca_path"
    apt-get install -y "$staging/usbshield-agent.deb"
    # Reuse an existing enrollment without replacing its credential or issuing a new ticket.
    systemctl enable usbshield-agent.service
    systemctl restart usbshield-agent.service
    if [[ -s "$state/endpoint.json" ]]; then
        online
        return
    fi
    for ((attempt=0; attempt<30; attempt++)); do
        [[ -s "$state/installation-id.json" ]] && break
        sleep 1
    done
    [[ -s "$state/installation-id.json" ]] || { echo 'Agent chưa tạo Installation ID.' >&2; return 1; }
    printf 'MÁY UBUNTU: %s\nINSTALLATION_ID=' "$(hostname)"
    tr -d '"\r\n' < "$state/installation-id.json"
    printf '\n'
}

enroll() {
    local ticket
    [[ -t 0 && -f "$env_file" && ! -L "$env_file" && -s "$state/installation-id.json" ]] || return 1
    if [[ -s "$state/endpoint.json" ]]; then online; return; fi
    read -rsp 'Dán vé đăng ký một lần rồi nhấn Enter: ' ticket
    printf '\n'
    [[ "$ticket" =~ ^[A-Za-z0-9._-]{20,256}$ ]] || { echo 'Vé không đúng định dạng.' >&2; return 1; }
    trap 'set_env USBSHIELD_ENROLLMENT_TOKEN ""; systemctl restart usbshield-agent.service' EXIT
    set_env USBSHIELD_ENROLLMENT_TOKEN "$ticket"
    unset ticket
    systemctl restart usbshield-agent.service
    online quiet
    set_env USBSHIELD_ENROLLMENT_TOKEN ""
    systemctl restart usbshield-agent.service
    trap - EXIT
    online
}

case "$1:$#" in
    deploy:4)
        # Keep package staging cleanup separate from the enrollment credential cleanup.
        (prepare "$2" "$3" "$4")
        if [[ ! -s "$state/endpoint.json" ]]; then
            printf '%s\n' 'Trong USBShield Desktop, tạo slot bằng Installation ID ở trên và cấp vé.'
            enroll
        fi
        ;;
    *) exit 2 ;;
esac
