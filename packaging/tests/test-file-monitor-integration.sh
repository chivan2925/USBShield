#!/usr/bin/env bash
# Synthetic loop-device check. The production unit sees fixture USB ancestry
# through a private bind mount. Nothing is installed on a native workstation.
set -euo pipefail

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
name=usbshield-file-monitor-test.service
store=/var/lib/usbshield-file-monitor
lab_user=usbshield-fm-fixture

skip() {
    printf 'NOT EXECUTED: %s\n' "$1"
    exit 0
}

stage() {
    step=$1
    printf 'fixture: %s\n' "$step" >&2
}

stage 'Check runner and fixture prerequisites'
[[ $(id -u) == 0 ]] || skip 'integration fixture requires root'
[[ $(ps -p 1 -o comm=) == systemd ]] || skip 'runner has no systemd'
if ! grep -qw ntfs3 /proc/filesystems; then
    modprobe ntfs3 2>/dev/null || skip 'runner has no ntfs3 module'
fi
for needed in mkfs.ntfs losetup mount umount runuser python3 systemd-tmpfiles dd findmnt; do
    command -v "$needed" >/dev/null || skip "runner lacks $needed"
done
losetup --find >/dev/null 2>&1 || skip 'runner has no usable loop device'

binary=${1:-"$repo/target/usbshield-file-monitor/usbshield-file-monitor"}
[[ -x "$binary" ]]
[[ ! -e $store && ! -L $store && ! -e /run/systemd/system/$name ]]
if getent passwd "$lab_user" >/dev/null || [[ -e /home/$lab_user ]]; then
    echo 'Fixture account or its home already exists.' >&2
    exit 1
fi

stage 'Create fixture workspace on a mount that allows execution'
# The fixture unit executes the helper from this directory.
work=$(mktemp -d /var/tmp/usbshield-fm-test.XXXXXXXX)
mountpoint="/media/${work##*/}"
zero_mount="$mountpoint-zero"
unit="/run/systemd/system/$name"
loop=''
zero_loop=''
created_agent=0
created_lab=0
created_store=0
summarize_queue() {
    python3 - "$1" <<'PY'
from collections import Counter
import json
from pathlib import Path
import re
import sys

fields = ('type', 'direction', 'state', 'cause')
counts = Counter()
malformed = unreadable = 0

def label(value):
    if value is None or value == '':
        return '-'
    if isinstance(value, str) and re.fullmatch(r'[A-Z][A-Z0-9_]{0,31}', value):
        return value
    return '<invalid>'

for segment in Path(sys.argv[1]).glob('*.jsonl'):
    try:
        with segment.open('rb') as records:
            for line in records:
                try:
                    record = json.loads(line)
                except (ValueError, RecursionError):
                    malformed += 1
                    continue
                if not isinstance(record, dict):
                    malformed += 1
                    continue
                counts[tuple(label(record.get(field)) for field in fields)] += 1
    except OSError:
        unreadable += 1

for labels, count in sorted(counts.items()):
    dimensions = ' '.join(f'{field}={value}' for field, value in zip(fields, labels))
    print(f'fixture: queue {dimensions} count={count}')
print(f'fixture: queue total={sum(counts.values())} malformed={malformed} unreadable_segments={unreadable}')
PY
}

cleanup() {
    local status=$?
    if [[ $status -ne 0 ]]; then
        printf 'fixture: failed (%s) during %s\n' "$status" "$step" >&2
        systemctl show -p Result,ExecMainCode,ExecMainStatus "$name" >&2 || :
    fi
    if [[ -n ${live_copy:-} ]]; then
        kill "$live_copy" 2>/dev/null || :
        wait "$live_copy" 2>/dev/null || :
    fi
    systemctl stop "$name" 2>/dev/null || :
    if [[ $status -ne 0 ]]; then
        journalctl -u "$name" -b --no-pager >&2 || :
        if [[ $created_store == 1 ]]; then summarize_queue "$store/queue" >&2 || :; fi
        printf 'fixture: recent NTFS3 and fanotify kernel messages (up to 40)\n' >&2
        dmesg 2>/dev/null | grep -iE 'ntfs3|fanotify' | tail -n 40 >&2 || :
    fi
    if mountpoint -q -- "$zero_mount"; then umount -- "$zero_mount" || :; fi
    if mountpoint -q -- "$mountpoint"; then umount -- "$mountpoint" || :; fi
    if [[ -n $zero_loop ]]; then losetup -d "$zero_loop" || :; fi
    if [[ -n $loop ]]; then losetup -d "$loop" || :; fi
    rm -f -- "$unit" "$unit.d/fixture.conf"
    rmdir -- "$unit.d" "$mountpoint" "$zero_mount" 2>/dev/null || :
    systemctl daemon-reload
    if [[ $created_store == 1 ]]; then rm -rf -- "$store"; fi
    if [[ $created_lab == 1 ]]; then userdel -r "$lab_user" 2>/dev/null || :; fi
    if [[ $created_agent == 1 ]]; then userdel usbshield || :; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
work_options=$(findmnt -no OPTIONS --target "$work")
if [[ ,$work_options, == *,noexec,* ]]; then
    printf 'fixture: %s is on a noexec mount\n' "$work" >&2
    exit 1
fi

stage 'Prepare fixture accounts, mount points and queue'
chmod 0755 "$work"
mkdir -- "$mountpoint" "$zero_mount"
if ! getent passwd usbshield >/dev/null; then
    useradd --system --user-group usbshield
    created_agent=1
fi
useradd --create-home --user-group --shell /bin/bash "$lab_user"
created_lab=1
lab_home="/home/$lab_user"
created_store=1
systemd-tmpfiles --create "$repo/packaging/file-monitor/usbshield-file-monitor.conf"
printf '1\n' > "$store/agent/enabled"
chown usbshield:usbshield "$store/agent/enabled"
chmod 0640 "$store/agent/enabled"
stage 'Format and attach the primary NTFS image'
truncate -s 128M "$work/fixture.img"
mkfs.ntfs -F -Q "$work/fixture.img" >"$work/mkfs.log" 2>&1
loop=$(losetup --find --show "$work/fixture.img")
stage 'Format and attach the zero-serial NTFS image'
truncate -s 96M "$work/zero-serial.img"
mkfs.ntfs -F -Q "$work/zero-serial.img" >"$work/mkfs-zero.log" 2>&1
# Change only the synthetic image, before it is attached to a loop device.
dd if=/dev/zero of="$work/zero-serial.img" bs=1 count=8 seek=$((0x48)) conv=notrunc status=none
zero_loop=$(losetup --find --show "$work/zero-serial.img")
fixture_device() {
    local block=$1 port=$2 serial=$3 device_id ancestry
    device_id=$(cat "/sys/class/block/${block##*/}/dev")
    ancestry="$work/sys/fixture/$port/$port:1.0/block"
    mkdir -p "$ancestry"
    printf '1234\n' > "$ancestry/../../idVendor"
    printf 'abcd\n' > "$ancestry/../../idProduct"
    printf '08\n' > "$ancestry/../bInterfaceClass"
    printf '%s\n' "$serial" > "$ancestry/../../serial"
    ln -s "fixture/$port/$port:1.0/block" "$work/sys/$device_id"
}
stage 'Install the fixture unit, helper and synthetic USB ancestry'
fixture_device "$loop" 5-1 test-device
fixture_device "$zero_loop" 5-2 zero-serial-device
mkdir -p "$unit.d"
install -m 0755 "$binary" "$work/helper"
install -m 0644 "$repo/packaging/file-monitor/usbshield-file-monitor.service" "$unit"
cat > "$unit.d/fixture.conf" <<EOF
[Service]
ExecStart=
ExecStart=$work/helper
BindReadOnlyPaths=$work/sys:/sys/dev/block
EOF

stage 'Reload the systemd fixture unit'
systemctl daemon-reload
stage 'Start fixture unit'
systemctl start "$name"
stage 'Check fixture unit state and capture its process identity'
systemctl is-active --quiet "$name"
invocation=$(systemctl show -p InvocationID --value "$name")
helper_pid=$(systemctl show -p MainPID --value "$name")
same_helper() {
    systemctl is-active --quiet "$name" &&
    [[ $(systemctl show -p MainPID --value "$name") == "$helper_pid" &&
       $(systemctl show -p InvocationID --value "$name") == "$invocation" ]]
}
ntfs_options="rw,exec,uid=$(id -u "$lab_user"),gid=$(id -g "$lab_user"),umask=0077"
stage 'Mount the primary NTFS3 volume'
mount -t ntfs3 -o "$ntfs_options" "$loop" "$mountpoint"
sleep 2
stage 'Mount the zero-serial NTFS3 volume'
mount -t ntfs3 -o "$ntfs_options" "$zero_loop" "$zero_mount"
stage 'Check the zero-serial notice and fixture process identity'
python3 - "$store/queue" <<'PY'
import json
import pathlib
import sys
import time

queue = pathlib.Path(sys.argv[1])
for _ in range(100):
    rows = [json.loads(line) for p in queue.glob('*.jsonl') for line in p.read_bytes().split(b'\n')[:-1]]
    if any(r['type'] == 'UNSUPPORTED' and r['device'].get('serial') == 'zero-serial-device' for r in rows):
        break
    time.sleep(0.05)
else:
    raise AssertionError('missing UNSUPPORTED record for zero-serial NTFS volume')
PY
same_helper

stage 'Exercise copy to USB, read, rename, delete and exec on the primary volume'
runuser -u "$lab_user" -- bash -eu -c '
    usb=$1
    head -c 16777216 /dev/zero > "$HOME/fixture-source"
    cp "$HOME/fixture-source" "$usb/fixture-copy"
    cat "$usb/fixture-copy" >/dev/null
    mkdir "$usb/fixture-listing"
    ls "$usb/fixture-listing" >/dev/null
    printf abc > "$usb/x.tmp"
    mv "$usb/x.tmp" "$usb/x"
    sleep 3
    mv "$usb/x" "$usb/y"
    rm "$usb/y"
    cp /usr/bin/sleep "$usb/fixture-exec"
    printf "#!/bin/sh\nsleep 1\n" > "$usb/fixture-script"
    chmod 700 "$usb/fixture-exec" "$usb/fixture-script"
    "$usb/fixture-exec" 1
    "$usb/fixture-script"
' fixture "$mountpoint"
same_helper

stage 'Try a UTF-8 filename above 255 bytes'
long_name_status=$(runuser -u "$lab_user" -- python3 - "$mountpoint" <<'PY'
import errno
import pathlib
import sys

path = pathlib.Path(sys.argv[1]) / ('fixture-long-' + '\u4e2d' * 100)
try:
    path.write_bytes(b'fixture')
except OSError as error:
    if error.errno != errno.ENAMETOOLONG:
        raise
    print('rejected')
else:
    print('accepted')
PY
)
if [[ $long_name_status == rejected ]]; then
    echo 'NOT EXECUTED: ntfs3 rejected the UTF-8 name above 255 bytes'
fi
same_helper

stage 'Copy from USB to home'
runuser -u "$lab_user" -- python3 - "$mountpoint/fixture-copy" "$lab_home/fixture-copy" <<'PY'
import shutil
import sys
import time

with open(sys.argv[1], 'rb') as source:
    time.sleep(0.5)
    with open(sys.argv[2], 'wb') as destination:
        shutil.copyfileobj(source, destination)
        source.close()
        time.sleep(0.3)
    time.sleep(0.5)
PY

home_count() {
    journalctl "_SYSTEMD_INVOCATION_ID=$invocation" --no-pager -o cat |
        sed -n 's/.*file-monitor home_mark_removed home_events=\([0-9][0-9]*\)$/\1/p' | tail -n 1
}
home_mark_absent() {
    same_helper || return 1
    python3 - "$helper_pid" <<'PY' || return 1
import pathlib
import re
import sys

entries = list((pathlib.Path('/proc') / sys.argv[1] / 'fdinfo').iterdir())
assert entries, 'helper fdinfo is empty'
for entry in entries:
    try:
        text = entry.read_text()
    except FileNotFoundError:
        # The helper may close a short-lived descriptor during the scan.
        continue
    if re.search(r'^fanotify .* mask:0*8(?:\s|$)', text, re.M):
        sys.exit(1)
PY
    same_helper
}

wait_for_home_mark_removal() {
    local deadline=$((SECONDS + 60))
    local count
    while (( SECONDS < deadline )); do
        same_helper || return 1
        count=$(home_count) || return 1
        if [[ $count =~ ^[0-9]+$ ]] && home_mark_absent; then
            printf '%s\n' "$count"
            return 0
        fi
        sleep 1
    done
    printf 'fixture: timed out after 60 s waiting for home_mark_removed and an absent home mark\n' >&2
    return 1
}

stage 'Copy 64 MiB from USB to home with cp'
cp_source="$mountpoint/fixture-terminal-copy"
head -c 67108864 /dev/urandom > "$cp_source"
cp_home="$lab_home/fixture-terminal-copy"
runuser -u "$lab_user" -- cp -- "$cp_source" "$cp_home"
same_helper

stage 'Copy 64 MiB from USB to /var/tmp with cp'
cp_var_tmp=''
if [[ $(stat -c %d /home) == "$(stat -c %d /var/tmp)" ]]; then
    install -d -m 0750 -o "$lab_user" -g "$lab_user" "$work/cp-destination"
    cp_var_tmp="$work/cp-destination/fixture-terminal-copy"
    runuser -u "$lab_user" -- cp -- "$cp_source" "$cp_var_tmp"
    same_helper
else
    echo 'SKIP cp to /var/tmp: /var/tmp and /home have different st_dev'
fi

stage 'Wait for home mark removal'
before=$(wait_for_home_mark_removal)
stage 'Check the terminal cp records'
python3 - "$store/queue" "$cp_home" "$cp_var_tmp" <<'PY'
import json
import pathlib
import sys

queue = pathlib.Path(sys.argv[1])
paths = [path for path in sys.argv[2:] if path]
copies = [row for segment in queue.glob('*.jsonl')
          for line in segment.read_bytes().split(b'\n')[:-1] if line
          for row in (json.loads(line),)
          if row.get('fileName') == 'fixture-terminal-copy' and row['direction'] == 'USB_TO_HOST'
          and row['operation'] == 'COPY']
recorded = [row.get('homePath') for row in copies]
print(f'fixture: terminal cp homePath={recorded}', flush=True)
assert sorted(path or '' for path in recorded) == sorted(paths), 'expected one USB_TO_HOST COPY per cp destination'
print('PASS cp USB to home')
if sys.argv[3]:
    print('PASS cp USB to /var/tmp')
PY
rm -f -- "$cp_home"
if [[ -n $cp_var_tmp ]]; then rm -f -- "$cp_var_tmp"; fi
stage 'Copy an unrelated home file after home mark removal'
runuser -u "$lab_user" -- cp "$lab_home/fixture-source" "$lab_home/fixture-unrelated"
home_mark_absent
after=$(home_count)
[[ $after == "$before" ]]
printf 'PASS unrelated large home copy: home events added = %s\n' "$((after - before))"

stage 'Check final USB activity and release of USB descriptors'
rm -f -- "$cp_source"
runuser -u "$lab_user" -- mkdir "$mountpoint/fixture-detach"
python3 - "$store/queue" "$helper_pid" "$mountpoint" <<'PY'
import json
import pathlib
import sys
import time

queue = pathlib.Path(sys.argv[1])
fds = pathlib.Path('/proc') / sys.argv[2] / 'fd'
mount = sys.argv[3]

def usb_fds_open():
    for fd in fds.iterdir():
        try:
            target = str(fd.readlink())
        except FileNotFoundError:
            continue
        if target == mount or target.startswith(mount + '/'):
            return True
    return False

for _ in range(100):
    present = False
    for segment in queue.glob('*.jsonl'):
        for line in segment.read_bytes().split(b'\n')[:-1]:
            record = json.loads(line)
            if record.get('fileName') == 'fixture-detach':
                present = True
                break
        if present:
            break
    if present and not usb_fds_open():
        break
    time.sleep(0.05)
else:
    raise AssertionError('final USB event or descriptor release not observed before unmount')
PY
same_helper
stage 'Observe incoming progress without holding the primary USB mount'
runuser -u "$lab_user" -- python3 - "$mountpoint/fixture-copy" "$lab_home" <<'PY' &
import pathlib
import sys
import time

home = pathlib.Path(sys.argv[2])
incoming = home / "incoming"
incoming.mkdir(exist_ok=True)

def wait_for(name):
    deadline = time.monotonic() + 40
    while not (home / name).exists():
        if time.monotonic() >= deadline:
            raise TimeoutError("incoming copy fixture timed out")
        time.sleep(0.05)

with open(sys.argv[1], "rb") as source, (incoming / "fixture-copy").open("wb") as destination:
    content = source.read()
    destination.write(content[:1])
    destination.flush()
    wait_for(".live-sampled")
    # The copier must release its own source fd before ordinary umount can succeed.
    # It keeps the home destination open and finishes writing after unmount.
    source.close()
    (home / ".live-source-closed").touch()
    wait_for(".live-unmounted")
    destination.write(content[1:])
PY
live_copy=$!
python3 - "$lab_home" <<'PY'
import json
import pathlib
import sys
import time

home = pathlib.Path(sys.argv[1])
snapshot = pathlib.Path("/run/usbshield-file-monitor/live.json")
for _ in range(160):
    try:
        data = json.loads(snapshot.read_text())
    except FileNotFoundError:
        data = {"items": []}
    if any(row["direction"] == "USB_TO_HOST" and row.get("homePath") == str(home / "incoming" / "fixture-copy")
           and row["bytesDone"] == 1 and row["bytesTotal"] > 1 for row in data["items"]):
        (home / ".live-sampled").touch()
        break
    time.sleep(0.1)
else:
    raise AssertionError("incoming live progress was not published")

for _ in range(100):
    if (home / ".live-source-closed").exists():
        break
    time.sleep(0.05)
else:
    raise AssertionError("the copy fixture did not release its source")
PY
umount -- "$mountpoint"
touch "$lab_home/.live-unmounted"
wait "$live_copy"
live_copy=
same_helper
systemctl stop "$name"
journalctl -u "$name" -b --since '-3 min' --no-pager -o cat |
    awk '/file-monitor stopped: home_events=[0-9]+/ { print }'

stage 'Verify the final queue records'
python3 - "$store/queue" "$long_name_status" <<'PY'
import json
import pathlib
import sys

segments = sorted(pathlib.Path(sys.argv[1]).glob('*.jsonl'))
rows = [json.loads(line) for p in segments for line in p.read_bytes().split(b'\n') if line]
unsupported = [r for r in rows if r['type'] == 'UNSUPPORTED' and r['device'].get('serial') == 'zero-serial-device']
assert len(unsupported) == 1, 'zero-serial NTFS volume must produce exactly one UNSUPPORTED'
assert unsupported[0]['operation'] == 'UNSUPPORTED_FANOTIFY_MARK', 'unexpected reason for rejecting the zero-serial volume'
assert any(r.get('fileName') == 'fixture-detach' and r['device'].get('serial') == 'test-device' for r in rows), (
    'the first volume stopped producing records after the second mount'
)
if sys.argv[2] == 'accepted':
    long_rows = [r for r in rows if r.get('fileName', '').startswith('fixture-long-')]
    assert long_rows and all(r.get('truncated') and len(r['fileName'].encode()) <= 255 for r in long_rows), (
        'NTFS3 accepted a long name but the helper did not record a truncated name'
    )
assert any(r['type'] == 'OP' and r['operation'] == 'RENAME' and r.get('usbPath') == 'y'
           and r.get('previousUsbPath') == 'x' for r in rows), 'missing old USB path on x to y rename'
assert any(r['direction'] == 'HOST_TO_USB' for r in rows), 'missing HOST_TO_USB'
fixture_rows = [r for r in rows if r.get('fileName') == 'fixture-copy']
to_usb = [r for r in fixture_rows if r['direction'] == 'HOST_TO_USB']
starts = [r for r in to_usb if r['type'] == 'START']
finishes = [r for r in to_usb if r['type'] == 'FINISH']
assert len(starts) == 1 and len(finishes) == 1, 'fixture-copy must have one HOST_TO_USB START and one FINISH'
assert starts[0]['transferId'] and starts[0]['transferId'] == finishes[0]['transferId'], 'fixture-copy transfer IDs differ'
assert finishes[0]['state'] == 'DONE', 'fixture-copy must finish DONE'
assert all(r['cause'] != 'STALE' for r in fixture_rows), 'fixture-copy has a duplicate stale transfer'
has_identity = bool(finishes[0].get('linuxUsername') and finishes[0].get('program'))
print('fixture-copy identity: ' + ('present' if has_identity else 'absent'))
assert any(r['direction'] == 'USB_TO_HOST' for r in rows), 'missing USB_TO_HOST'
assert any(r['direction'] == 'READ' for r in rows), 'missing READ'
assert sum(r.get('fileName') == 'x' for r in rows) == 1, 'temporary-write/rename duplicate'
assert not any(r['direction'] == 'READ' and r.get('fileName') == 'fixture-listing' for r in rows), 'directory emitted READ'
for name in ('fixture-exec', 'fixture-script'):
    assert sum(r['direction'] == 'EXEC' and r.get('fileName') == name for r in rows) == 1, 'missing or duplicate EXEC'
    assert not any(r['direction'] == 'READ' and r.get('fileName') == name for r in rows), 'EXEC emitted READ'
assert not any(r['type'] == 'GAP' and r['operation'] == 'home' for r in rows), 'home fanotify overflow'
assert not any(r.get('fileName') == 'fixture-unrelated' for r in rows), 'unrelated home write recorded'
print('PASS simulated USB workflow, short-lived handles and post-start mount')
PY
