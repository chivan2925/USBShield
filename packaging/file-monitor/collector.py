#!/usr/bin/python3
"""Opt-in Linux Audit collector for an enrolled endpoint and one approved host root."""
import datetime as dt
import grp
import json
import os
import pwd
import re
import signal
import stat
import subprocess
import tempfile
import time
import uuid
from pathlib import Path


CONFIG = Path("/etc/usbshield-agent/file-monitor.json")
STATE = Path("/var/lib/usbshield-file-activity")
BINDING = Path("/run/usbshield-agent/file-activity-binding")
AUDIT_LOG = Path("/var/log/audit/audit.log")
KEY = "usbshield_f1"
VOLUMES = 4
MAX_FILES = 10_000
MAX_BYTES = 64 * 1024 * 1024
ITEMS = 64
AUDIT_EVENT = re.compile(r"^type=(\w+) msg=audit\(([\d.]+):(\d+)\): (.*)$")
FIELD = re.compile(r'(\w+)=("(?:[^"\\]|\\.)*"|\S+)')
TOKEN = re.compile(r'"(?:[^"\\]|\\.)*"|\S+')
ENDPOINT = re.compile(r"[A-Za-z0-9_-]{1,100}")
REVISION = re.compile(r"[a-f0-9]{64}")
HASH = re.compile(r"(?=.*[A-Za-z0-9])[A-Za-z0-9+/=_:.\-]{1,255}")
STOP = False


def stop(_signal, _frame):
    global STOP
    STOP = True


def command(*words):
    return subprocess.run(words, text=True, check=True, timeout=4,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL).stdout


def audit(*flags):
    return command("/usr/sbin/auditctl", *flags)


def setup_dir(path, uid, gid, mode):
    path.mkdir(exist_ok=True, mode=mode)
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != uid:
        raise ValueError("Untrusted collector directory")
    os.chown(path, uid, gid)
    path.chmod(mode)


def sync_directory(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def atomic(path, data, permissions):
    with tempfile.NamedTemporaryFile(prefix=".write-", dir=path.parent, delete=False) as output:
        temp = Path(output.name)
        try:
            os.fchmod(output.fileno(), permissions)
            output.write(data)
            output.flush()
            os.fsync(output.fileno())
            os.replace(temp, path)
            sync_directory(path.parent)
        finally:
            temp.unlink(missing_ok=True)


def trusted_read(path, maximum):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as input_file:
        info = os.fstat(input_file.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_mode & 0o022 or info.st_size > maximum:
            raise ValueError("Untrusted collector input")
        data = input_file.read(maximum + 1)
        if len(data) > maximum:
            raise ValueError("Oversized collector input")
        return data, info.st_uid


def protected_chain(path):
    for directory in (path, *path.parents):
        info = directory.lstat()
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o022:
            return False
    return True


def configured_root():
    data, owner = trusted_read(CONFIG, 4096)
    if owner != 0:
        raise ValueError("Collector config must belong to root")
    path = Path(json.loads(data)["hostRoot"])
    # Delegate access inside the pilot root while keeping the root and its ancestors under IT control.
    if not (path.parts[:2] == ("/", "srv") and len(path.parts) >= 3
            and path.resolve(strict=True) == path and protected_chain(path)):
        raise ValueError("Configure a root-owned, canonical pilot directory under /srv")
    return path


def decode_mount_path(value):
    return re.sub(r"\\([0-7]{3})", lambda match: chr(int(match.group(1), 8)), value)


def mounts():
    rows = []
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        left, right = line.split(" - ", 1)
        fields, tail = left.split(), right.split()
        rows.append((int(fields[0]), fields[2], Path(decode_mount_path(fields[4])), tail[0], fields[3]))
    return rows


def allowed_ports():
    ports = {}
    for row in command("/usr/bin/usbguard", "list-devices").splitlines():
        tokens = TOKEN.findall(row)
        if tokens[1:2] != ["allow"]:
            continue
        values = {}
        for name in ("via-port", "hash"):
            indices = [index + 1 for index, value in enumerate(tokens) if value == name]
            if len(indices) == 1 and indices[0] < len(tokens) and tokens[indices[0]].startswith('"'):
                values[name] = tokens[indices[0]][1:-1]
        port, fingerprint = values.get("via-port"), values.get("hash", "")
        if port and HASH.fullmatch(fingerprint) and not re.fullmatch(r"[0-9A-Fa-f]{4}:[0-9A-Fa-f]{4}", fingerprint):
            ports[port] = fingerprint if port not in ports else None
    return ports


def eligible(rows, allowed):
    result = []
    for mount_id, device, path, driver, mounted_root in rows:
        if driver != "ntfs3" or mounted_root != "/" or path.parts[:2] != ("/", "media") or len(path.parts) < 4:
            continue
        try:
            if path.resolve(strict=True) != path or not protected_chain(path.parent):
                continue
            block = (Path("/sys/dev/block") / device).resolve(strict=True)
            parent = next((node for node in block.parents
                           if (node / "idVendor").is_file() and (node / "authorized").is_file()), None)
            fingerprint = allowed.get(parent.name) if parent and (parent / "authorized").read_text().strip() == "1" else None
            if fingerprint:
                result.append((mount_id, device, path, fingerprint))
        except OSError:
            continue
    return sorted(result)


def mount_id(fd):
    with open(f"/proc/self/fdinfo/{fd}", encoding="ascii") as stream:
        return next(int(line.split()[1]) for line in stream if line.startswith("mnt_id:"))


def portable_path(name):
    return (0 < len(name) <= 512 and "\\" not in name and not re.match(r"[A-Za-z]:", name)
            and all(part not in ("", ".", "..") for part in name.split("/"))
            and all(ord(char) >= 32 and not 127 <= ord(char) <= 159 and
                    not 0xD800 <= ord(char) <= 0xDFFF for char in name))


def iso(epoch):
    return dt.datetime.fromtimestamp(epoch, dt.timezone.utc).isoformat()


def inventory(path, expected_mount):
    items = []
    budget = time.monotonic() + 0.25
    partial = False

    def scan(fd, prefix, depth):
        nonlocal partial
        with os.scandir(fd) as entries:
            for entry in entries:
                if len(items) >= ITEMS or time.monotonic() >= budget:
                    partial = True
                    break
                name = prefix + entry.name
                if not portable_path(name) or entry.is_symlink():
                    partial = True
                    continue
                try:
                    # O_PATH holds even non-readable metadata without opening file content.
                    child = os.open(entry.name, os.O_PATH | os.O_NOFOLLOW, dir_fd=fd)
                    try:
                        meta = os.fstat(child)
                        if mount_id(child) != expected_mount:
                            partial = True
                            continue
                        directory = stat.S_ISDIR(meta.st_mode)
                        if not directory and not stat.S_ISREG(meta.st_mode):
                            continue
                        items.append({"relativePath": name, "kind": "DIRECTORY" if directory else "FILE",
                                      "size": None if directory else meta.st_size, "modifiedAt": iso(meta.st_mtime)})
                        if directory and depth < 4:
                            directory_fd = os.open(f"/proc/self/fd/{child}", os.O_RDONLY | os.O_DIRECTORY)
                            try:
                                scan(directory_fd, name + "/", depth + 1)
                            finally:
                                os.close(directory_fd)
                        elif directory:
                            partial = True
                    finally:
                        os.close(child)
                except (OSError, ValueError, OverflowError):
                    partial = True

    try:
        root = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            if mount_id(root) != expected_mount:
                return [], True
            scan(root, "", 0)
        finally:
            os.close(root)
    except OSError:
        partial = True
    return items, partial


def audit_name(encoded):
    if encoded.startswith('"') and encoded.endswith('"'):
        return encoded[1:-1]
    try:
        return bytes.fromhex(encoded).decode("utf-8")
    except (ValueError, UnicodeError):
        return None


def scoped_path(raw, roots, host):
    if not raw or not raw.startswith("/"):
        return None
    path = Path(raw)
    if os.path.normpath(raw) != raw:
        return None
    # Refuse symlink escapes including a replaced parent. A missing leaf is normal after DELETE.
    try:
        if path.resolve(strict=False) != path:
            return None
        for root, metadata in roots.items():
            if root in path.parents:
                relative = path.relative_to(root).as_posix()
                if not portable_path(relative):
                    return None
                current = path if path.exists() else path.parent
                fd = os.open(current, os.O_PATH | os.O_NOFOLLOW)
                try:
                    if mount_id(fd) != metadata[0]:
                        return None
                finally:
                    os.close(fd)
                return {"side": "USB", "relativePath": relative}, metadata
        if host in path.parents:
            relative = path.relative_to(host).as_posix()
            if portable_path(relative):
                parent_fd = os.open(host, os.O_PATH | os.O_NOFOLLOW)
                try:
                    child_fd = os.open(path if path.exists() else path.parent, os.O_PATH | os.O_NOFOLLOW)
                    try:
                        if mount_id(parent_fd) == mount_id(child_fd):
                            return {"side": "HOST", "relativePath": relative}, None
                    finally:
                        os.close(child_fd)
                finally:
                    os.close(parent_fd)
    except (OSError, RuntimeError):
        return None
    return None


def event(fields, epoch, metadata, operation, result, evidence, source, destination, start=None):
    pid = int(fields.get("pid", "0"))
    uid = int(fields.get("uid", "-1"))
    auid = int(fields.get("auid", "-1"))
    return {"eventId": str(uuid.uuid4()), "observedAt": iso(epoch), "usbHash": metadata[3],
            "volumeId": metadata[1], "mountGeneration": metadata[4],
            "uid": uid if 0 <= uid < 4294967295 else None, "auditUid": auid if 0 <= auid < 4294967295 else None,
            "process": {"pid": pid, "startTicks": start} if 0 < pid < 2**31 else None,
            "operation": operation, "result": result, "evidence": evidence,
            "source": source, "destination": destination}


def process_start(pid, epoch):
    try:
        data = Path(f"/proc/{pid}/stat").read_text()
        start = int(data[data.rfind(")") + 2:].split()[19])
        boot = next(int(line.split()[1]) for line in Path("/proc/stat").read_text().splitlines()
                    if line.startswith("btime "))
        # Use a conservative bound because btime is only precise to a second.
        return start if boot + start / os.sysconf("SC_CLK_TCK") + 1 <= epoch else None
    except (OSError, ValueError, IndexError, StopIteration):
        return None


class CopyEvidence:
    def __init__(self):
        self.opened = {}

    def clear(self):
        self.opened.clear()

    def remember(self, fields, epoch, raw, writable):
        if fields.get("success") != "yes" or not raw:
            return
        pid = int(fields.get("pid", "0"))
        fd = int(fields.get("exit", "-1"))
        if pid < 1 or fd < 0:
            return
        self.opened = {key: value for key, value in self.opened.items() if 0 <= epoch - value[0] <= 3}
        if len(self.opened) >= 512:
            self.opened.clear()
        start = process_start(pid, epoch)
        if start:
            self.opened[(pid, start, fields.get("uid"), fd)] = (epoch, raw, writable)

    def correlate(self, fields, epoch, roots, host):
        if fields.get("success") != "yes" or int(fields.get("exit", "0")) <= 0:
            return None
        pid = int(fields.get("pid", "0"))
        if pid < 1:
            return None
        start = process_start(pid, epoch)
        if not start:
            return None
        paths = []
        for argument, writable in (("a0", False), ("a2", True)):
            fd = int(fields.get(argument, "-1"), 16)
            known = self.opened.get((pid, start, fields.get("uid"), fd))
            if not known or not 0 <= epoch - known[0] <= 3 or writable != known[2]:
                return None
            try:
                if os.readlink(f"/proc/{pid}/fd/{fd}") != known[1]:
                    return None
            except OSError:
                return None
            paths.append(scoped_path(known[1], roots, host))
        if any(path is None for path in paths) or paths[0][0]["side"] == paths[1][0]["side"]:
            return None
        source, destination = paths
        inferred = event(fields, epoch, source[1] or destination[1], "COPY", "UNKNOWN", "INFERRED",
                         source[0], destination[0], start)
        return dict(inferred, correlationId=str(uuid.uuid4()))


def observation(group, roots, host, copy):
    fields, _, paths, epoch = group
    if fields.get("arch") != "c000003e":
        return None
    syscall = fields.get("syscall")
    if syscall == "326":
        return copy.correlate(fields, epoch, roots, host)
    cwd_calls = {"2", "76", "82", "83", "85", "87"}
    at_cwd = fields.get("a0") in {"ffffff9c", "ffffffffffffff9c"}
    if syscall in ("264", "316"):
        at_cwd = at_cwd and fields.get("a2") in {"ffffff9c", "ffffffffffffff9c"}
    if fields.get("_cwd") and (syscall in cwd_calls or at_cwd):
        paths = [(kind, str(Path(fields["_cwd"]) / raw) if raw and not raw.startswith("/") else raw)
                 for kind, raw in paths]
    observed = [(kind, scoped_path(path, roots, host)) for kind, path in paths]
    observed = [(kind, value) for kind, value in observed if value]
    if syscall in ("2", "257", "85"):
        if syscall == "85":
            writing = True
        else:
            flags = fields.get("a2" if syscall == "257" else "a1", "")
            if not re.fullmatch(r"[a-fA-F0-9]{1,16}", flags):
                return None
            flags = int(flags, 16)
            if flags & os.O_PATH or flags & os.O_ACCMODE == os.O_ACCMODE:
                return None
            writing = bool(flags & (os.O_ACCMODE | os.O_CREAT | os.O_TRUNC))
        # Retain only a single, validated path locally while the descriptor can be verified.
        if len(paths) == 1 and len(observed) == 1:
            copy.remember(fields, epoch, paths[0][1], writing)
    usb = [value for _, value in observed if value[1] is not None]
    if not usb or any(value[1] != usb[0][1] for value in usb):
        return None
    metadata = usb[0][1]
    result = {"yes": "SUCCEEDED", "no": "FAILED"}.get(fields.get("success"), "UNKNOWN")
    source, destination = usb[0][0], None
    if syscall in ("82", "264", "316"):
        source = next((value[0] for kind, value in observed if kind == "DELETE"), None)
        destination = next((value[0] for kind, value in observed if kind == "CREATE"), None)
        if not any(ref and ref["side"] == "USB" for ref in (source, destination)):
            return None
        if source and destination and source["side"] != destination["side"] and result == "SUCCEEDED":
            return None
        operation = "RENAME"
    elif syscall in ("87", "263"):
        operation = "DELETE"
    elif syscall in ("2", "257", "85"):
        operation = "OPEN_WRITE" if writing else "OPEN_READ"
    elif syscall in ("83", "258"):
        operation = "CREATE"
    elif syscall == "76":
        operation = "MODIFY"
    else:
        return None
    return event(fields, epoch, metadata, operation, result,
                 "OBSERVED" if result != "UNKNOWN" else "UNKNOWN", source, destination)


class Queue:
    def __init__(self, state):
        self.state = state
        self.exchange = state / "exchange"
        self.cursor = state / "cursor.json"
        self.bootstrap_request = self.exchange / "bootstrap.json"
        self.bootstrap_nonce = None
        self.binding_uid = pwd.getpwnam("usbshield").pw_uid
        self.usage = None
        setup_dir(state, 0, 0, 0o755)
        setup_dir(self.exchange, 0, grp.getgrnam("usbshield").gr_gid, 0o2770)
        if self.cursor.exists():
            raw, owner = trusted_read(self.cursor, 4096)
            if owner != 0:
                raise ValueError("Invalid cursor owner")
            self.checkpoint = json.loads(raw)
            owner_endpoint = self.checkpoint.get("endpointId")
            if (set(self.checkpoint) != {"sequence", "gaps", "lastGapAt", "endpointId"} or
                    owner_endpoint is not None and
                    (not isinstance(owner_endpoint, str) or not ENDPOINT.fullmatch(owner_endpoint)) or
                    any(type(self.checkpoint[key]) is not int or not 0 <= self.checkpoint[key] < 2**63 - 1
                        for key in ("sequence", "gaps"))):
                raise ValueError("Invalid collector cursor")
            self.gap()  # capture continuity across downtime is unknown
            self.bootstrap_request.unlink(missing_ok=True)
        else:
            if any(self.exchange.glob("[0-9]*.json")) or (self.exchange / "snapshot.json").exists():
                raise ValueError("Missing collector cursor for existing evidence")
            self.checkpoint = {"sequence": 0, "gaps": 0, "lastGapAt": None, "endpointId": None}
            self.bootstrap_nonce = uuid.uuid4().hex
            atomic(self.bootstrap_request, json.dumps({"nonce": self.bootstrap_nonce}).encode(), 0o640)

    def save(self):
        atomic(self.cursor, json.dumps(self.checkpoint).encode(), 0o600)

    def gap(self):
        self.checkpoint["gaps"] += 1
        self.checkpoint["lastGapAt"] = iso(time.time())
        if self.bootstrap_nonce is None:
            self.save()

    def bootstrap(self, endpoint, nonce, sequence):
        if (self.bootstrap_nonce is None or nonce != self.bootstrap_nonce
                or type(sequence) is not int or not 0 <= sequence < 2**63 - 2):
            return False
        self.checkpoint.update(sequence=sequence, endpointId=endpoint)
        if sequence > 0:
            self.gap()
        self.save()
        self.bootstrap_nonce = None
        self.bootstrap_request.unlink(missing_ok=True)
        return True

    def binding(self):
        try:
            data, owner = trusted_read(BINDING, 384)
            value = json.loads(data)
            if owner == self.binding_uid and isinstance(value, dict):
                endpoint, revision = value.get("endpointId"), value.get("revision")
                if (isinstance(endpoint, str) and ENDPOINT.fullmatch(endpoint)
                        and isinstance(revision, str) and REVISION.fullmatch(revision)):
                    if self.bootstrap_nonce is not None and not self.bootstrap(
                            endpoint, value.get("bootstrapNonce"), value.get("sequenceFloor")):
                        return None
                    return endpoint, revision
        except (OSError, ValueError):
            pass
        return None

    def accept_endpoint(self, endpoint):
        if self.bootstrap_nonce is not None:
            return False
        previous = self.checkpoint["endpointId"]
        if previous == endpoint:
            return True
        self.recount()
        if self.usage[0]:
            return False
        self.checkpoint.update(endpointId=endpoint, gaps=0, lastGapAt=None)
        self.save()
        return True

    def endpoint_gaps(self, endpoint):
        if self.checkpoint["endpointId"] != endpoint:
            return 0, None
        return self.checkpoint["gaps"], self.checkpoint["lastGapAt"]

    def recount(self):
        count = size = 0
        for item in self.exchange.glob("[0-9]*.json"):
            try:
                size += item.lstat().st_size
                count += 1
            except FileNotFoundError:
                pass
        self.usage = count, size

    def put(self, endpoint, data, revision=None):
        self.checkpoint["sequence"] += 1
        sequence = self.checkpoint["sequence"]
        envelope = {"endpointId": endpoint, "sequence": sequence}
        if revision is not None:
            gaps, last_gap_at = self.endpoint_gaps(endpoint)
            data = dict(data, sequence=sequence, gaps=gaps, lastGapAt=last_gap_at)
            envelope["revision"] = revision
        envelope["payload"] = data
        encoded = json.dumps(envelope, separators=(",", ":"), ensure_ascii=False).encode()
        if revision is None:
            if self.usage is None:
                self.recount()
            count, size = self.usage
            if count >= MAX_FILES or size + len(encoded) > MAX_BYTES or len(encoded) > 8192:
                self.gap()
                return
        elif len(encoded) > 650_000:
            self.gap()
            return
        self.save()  # a crash may skip a number, but must never reuse one
        name = "snapshot.json" if revision is not None else f"{sequence:019}.json"
        atomic(self.exchange / name, encoded, 0o640)
        if revision is None:
            self.usage = count + 1, size + len(encoded)


class Collector:
    def __init__(self, queue, host):
        self.queue = queue
        self.host = host
        self.host_identity = self.host_key()
        self.roots = {}
        self.binding = None
        self.groups = {}
        self.copy = CopyEvidence()
        self.previous_lost = None
        self.reported_gaps = None, 0
        self.stream = None
        self.skipping_line = False

    def host_key(self):
        if self.host.resolve(strict=True) != self.host or not protected_chain(self.host):
            raise ValueError("Unsafe pilot host root")
        info = self.host.stat()
        return info.st_dev, info.st_ino

    def reset_rules(self):
        audit("-D", "-k", KEY)
        self.groups.clear()
        self.copy.clear()
        self.skipping_line = False
        if self.stream:
            self.stream.close()
            self.stream = None

    def installed_paths(self):
        paths = set()
        for row in audit("-l", "-k", KEY).splitlines():
            match = re.search(r" -F dir=(.+?)(?: -F | -S | -k |$)", row)
            if match:
                paths.add(Path(decode_mount_path(match.group(1).strip('"'))))
        return paths

    def refresh(self):
        if self.host_key() != self.host_identity:
            raise ValueError("Host root identity changed")
        binding = self.queue.binding()
        # Re-evaluate the exchange even after IT has archived a retired endpoint's queue.
        blocked = binding is not None and not self.queue.accept_endpoint(binding[0])
        state = dict(line.split(maxsplit=1) for line in audit("-s").splitlines() if " " in line)
        if state.get("enabled") != "1" or int(state.get("pid", 0)) <= 0:
            raise ValueError("Linux Audit is inactive or its rules are locked")
        lost = int(state.get("lost", 0))
        if self.previous_lost is not None and lost != self.previous_lost:
            self.groups.clear()
            self.copy.clear()
            self.queue.gap()
        self.previous_lost = lost
        active = eligible(mounts(), allowed_ports()) if binding and not blocked else []
        over_limit = len(active) > VOLUMES
        desired = {row[2]: row for row in active[:VOLUMES]}
        changed = binding != self.binding or desired != {path: row[:4] for path, row in self.roots.items()}
        expected = {self.host, *desired.keys()} if desired else set()
        missing = self.installed_paths() != expected
        if changed or missing or (desired and self.stream is None):
            if self.roots and (changed or missing):
                self.queue.gap()
            self.reset_rules()
            if desired:
                self.stream = AUDIT_LOG.open("r", encoding="utf-8", errors="replace")
                self.stream.seek(0, os.SEEK_END)
                for path in (self.host, *desired.keys()):
                    audit("-a", "always,exit", "-F", "arch=b64", "-F", f"dir={path}", "-F", "perm=rwa", "-k", KEY)
                if (self.host_key() != self.host_identity
                        or eligible(mounts(), allowed_ports())[:VOLUMES] != list(desired.values())
                        or self.installed_paths() != expected):
                    self.reset_rules()
                    raise ValueError("Audit scope changed during registration")
            self.roots = {path: (*row, self.roots[path][4] if path in self.roots and self.roots[path][:4] == row
                                 else str(uuid.uuid4())) for path, row in desired.items()}
            self.binding = binding
        if blocked:
            return "BLOCKED_QUEUE_SCOPE"
        return "DEGRADED" if over_limit else ("ACTIVE" if desired else "IDLE")

    def read(self):
        if not self.stream or not self.binding:
            return
        descriptor = os.fstat(self.stream.fileno())
        if descriptor.st_ino != AUDIT_LOG.stat().st_ino or descriptor.st_size < self.stream.tell():
            self.queue.gap()
            self.groups.clear()
            self.copy.clear()
            self.skipping_line = False
            self.stream.close()
            self.stream = AUDIT_LOG.open("r", encoding="utf-8", errors="replace")
        for _ in range(512):
            offset = self.stream.tell()
            line = self.stream.readline(16_384)
            if not line:
                break
            if self.skipping_line:
                self.skipping_line = not line.endswith("\n")
                continue
            if not line.endswith("\n") and len(line) == 16_384:
                self.skipping_line = True
                self.groups.clear()
                self.copy.clear()
                self.queue.gap()
                continue
            if not line.endswith("\n"):
                self.stream.seek(offset)
                break
            self.group_line(line)
        self.flush_groups(time.monotonic())

    def group_line(self, line):
        match = AUDIT_EVENT.match(line)
        if not match:
            return
        kind, timestamp, serial, payload = match.groups()
        key = timestamp, serial
        if kind == "SYSCALL":
            fields = dict(FIELD.findall(payload))
            if fields.get("key") not in (KEY, f'"{KEY}"'):
                return
            if len(self.groups) >= 1024:
                self.groups.clear()
                self.copy.clear()
                self.queue.gap()
            items = fields.get("items", "")
            if key in self.groups or not re.fullmatch(r"[0-8]", items):
                self.groups.pop(key, None)
                self.copy.clear()
                self.queue.gap()
                return
            fields["_expected_items"] = int(items)
            fields["_path_ids"] = set()
            self.groups[key] = (fields, time.monotonic(), [], float(timestamp))
        elif key in self.groups:
            fields, _, paths, _ = self.groups[key]
            if kind == "PATH":
                path_data = dict(FIELD.findall(payload))
                index = path_data.get("item", "")
                if (not re.fullmatch(r"[0-7]", index) or int(index) >= fields["_expected_items"]
                        or index in fields["_path_ids"]):
                    self.groups.pop(key)
                    self.copy.clear()
                    self.queue.gap()
                    return
                fields["_path_ids"].add(index)
                if path_data.get("nametype") != "PARENT":
                    paths.append((path_data.get("nametype"), audit_name(path_data.get("name", ""))))
            elif kind == "CWD":
                cwd = audit_name(dict(FIELD.findall(payload)).get("cwd", ""))
                if cwd and cwd.startswith("/"):
                    fields["_cwd"] = cwd

    def flush_groups(self, now):
        expired = [key for key, (fields, started, _, _) in self.groups.items()
                   if now - started >= 3 and len(fields["_path_ids"]) != fields["_expected_items"]]
        for key in expired:
            self.groups.pop(key)
        if expired:
            self.copy.clear()
            self.queue.gap()
        due = [key for key, (fields, started, _, _) in self.groups.items()
               if now - started >= 0.4 and len(fields["_path_ids"]) == fields["_expected_items"]]
        if due:
            self.queue.recount()
        for key in due:
            group = self.groups.pop(key)
            try:
                event = observation(group, self.roots, self.host, self.copy)
            except (ValueError, OverflowError):
                self.queue.gap()
                continue
            if event:
                self.queue.put(self.binding[0], event)

    def snapshot(self, status):
        if not self.binding:
            return
        volumes = []
        for mount_id_value, device, path, fingerprint, generation in self.roots.values():
            items, partial = inventory(path, mount_id_value)
            volumes.append({"usbHash": fingerprint, "volumeId": device, "mountGeneration": generation,
                            "partial": partial, "items": items})
        endpoint, revision = self.binding
        gaps, _ = self.queue.endpoint_gaps(endpoint)
        previous_endpoint, previous_gaps = self.reported_gaps
        if gaps > (previous_gaps if previous_endpoint == endpoint else 0) and status in ("ACTIVE", "IDLE"):
            status = "DEGRADED"
        self.queue.put(endpoint, {"observedAt": iso(time.time()), "status": status,
                                  "volumes": volumes}, revision=revision)
        self.reported_gaps = endpoint, gaps


def main():
    import sys

    if sys.argv[1:] == ["--cleanup"]:
        audit("-D", "-k", KEY)
        return
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    collector = Collector(Queue(STATE), configured_root())
    collector.reset_rules()
    refresh_after = snapshot_after = 0
    status = "IDLE"
    try:
        while not STOP:
            now = time.monotonic()
            try:
                if now >= refresh_after:
                    status = collector.refresh()
                    refresh_after = now + 1
                collector.read()
                if now >= snapshot_after:
                    collector.snapshot(status)
                    snapshot_after = now + 10
            except (OSError, ValueError, subprocess.SubprocessError):
                try:
                    collector.reset_rules()
                except (OSError, subprocess.SubprocessError):
                    pass
                collector.roots = {}
                collector.queue.gap()
                collector.snapshot("DEGRADED")
                refresh_after = time.monotonic() + 3
                time.sleep(1)
            time.sleep(0.2)
    finally:
        collector.reset_rules()


if __name__ == "__main__":
    main()
