# USB file activity helper

The Ubuntu service observes metadata on mounted USB Mass Storage filesystems using the kernel `ntfs3` driver. It runs independently of Agent and USBGuard. It reads no file contents and accepts no commands or network requests. The Agent sync slice consumes the durable queue and maps the USB port, VID:PID and serial to an Agent-owned USBGuard HASH. Ambiguous device matches remain unidentified.

## Queue and Agent files

The package creates `/var/lib/usbshield-file-monitor` with tmpfiles. Queue segments are named `<20-digit-decimal-segment-id>.jsonl`. Read segment IDs in ascending numerical order. Each UTF-8 JSON line ends in LF and uses schema `1`. Ignore a last line without LF. Use a byte offset measured immediately after the last processed LF.

After processing, the Agent atomically renames a regular file into `agent/cursor`. Its contents are the decimal segment ID, one ASCII space, the decimal byte offset and an optional LF. The queue helper removes acknowledged segments and retains the prefix needed to recover any unmatched `START`. The active segment advances to a new ID before an acknowledged active segment is removed. The helper syncs each append and the directory entries for new or removed segments. It truncates an incomplete tail after a restart and records a matching `FINISH` with state `UNKNOWN` and cause `RESTART` for unmatched `START` records.

The queue is limited to 64 MiB or 20,000 records. Admission reserves one maximum-sized line for each pending `FINISH` and space for a `GAP`. Saturation records a `GAP` with `operation=queue` and `cause=QUEUE_FULL`, then drops new activity until space becomes available. Transfer completions use the reserved space. USB queue overflow ends active copies with `UNKNOWN/OVERFLOW`. Home overflow affects inference only. The `usb` and `home` GAP operations use `cause=OVERFLOW`.

The Agent atomically writes `agent/enabled` with `0` or `1` and optional LF. Only regular files owned by the `usbshield` user and at most 64 bytes can supply these Agent inputs. The last valid flag is stored in `state/enabled`. With neither flag the helper starts inactive. Disabling finishes active transfers as `UNKNOWN/DISABLED` and removes marks.

## Live transfers

The helper atomically replaces `/run/usbshield-file-monitor/live.json` at most once per second when its contents change. Systemd creates the directory as root:usbshield with mode 0750. The file has mode 0640. Its schema is `{"schema":1,"generation":n,"items":[...]}`. An empty list clears the view. The file is limited to 64 items and 256 KiB. Each item carries the transfer UUID, copy direction, byte counts, times and available path, actor and device metadata. Strings use the same escaping, truncation and lossy encoding as queue records.

For host-to-USB copies, progress uses the existing write transfer. For USB-to-host copies, the helper looks for the same process's unique writable regular file under `/home/<user>`, `/tmp`, or `/var/tmp`. Temporary paths must be on the filesystem containing `/home`. The helper then checks that the candidate has the same basename as the open USB source. Both `/proc` lookups (the host source and the live host destination) exclude files inside hidden directories before checking for a unique candidate. The sampler keeps metadata and releases all USB descriptors within the event batch. The Agent reads snapshots separately from the durable queue.

## Record contract

| Field | Meaning |
| --- | --- |
| `schema`, `eventId`, `transferId`, `type` | Schema 1, a UUID per record, a shared UUID for START/FINISH, and `START`, `FINISH`, `OP`, `GAP` or `UNSUPPORTED`. A `COPY` OP in direction `USB_TO_HOST` may carry its live transfer UUID. Other records have an empty transfer ID. |
| `operation`, `direction`, `evidence` | Copy, folder summary, read, exec, directory creation, delete or move operation. Direction is `HOST_TO_USB`, `USB_TO_HOST`, `READ`, `EXEC` or `ON_USB`. Evidence is `OBSERVED`, `INFERRED` or `UNKNOWN`. |
| `state`, `cause` | Transfer status and reason, including `ACTIVE`, `DONE`, `INCOMPLETE`, `INTERRUPTED/UNKNOWN` and `UNKNOWN` with `RESTART`, `DISABLED`, `OVERFLOW` or `STALE`. A `USB_TO_HOST` `COPY` OP can be `INTERRUPTED/UNKNOWN` if the copy had live progress when the volume disappeared. |
| `usbPath`, `homePath`, `fileName` | Path relative to the USB mount, absolute path on the host when inferred, and basename. |
| `previousUsbPath` | Optional old path relative to the USB mount for a paired `RENAME` or `MOVE`. |
| `sizeBytes`, `sourceSizeBytes` | Byte counts when available. |
| `linuxUsername`, `program`, `exe`, `occurredAt` | Optional Linux attribution and UTC event time. |
| `groupId`, `fileCount` | Group identifier shared by file details and their folder summary. The summary records file count and total bytes. Its state is `DONE` unless a file finishes in another state, in which case the summary keeps the state and cause of the most recently finalized file with a non-`DONE` state. |
| `device` | Every record has this object with boolean `ambiguous` and optional fields `port`, `vidPid`, `serial`. Their `Lossy` and `B64` fields also belong inside this object. A `GAP` has only `ambiguous: false` in its `device` object. |

`FINISH` repeats the transfer metadata so it can be processed independently of `START`. Empty strings and absent optional fields indicate unknown or inapplicable values. `UNSUPPORTED` with operation `UNSUPPORTED_FILESYSTEM` reports a USB mount outside the supported driver. Operation `UNSUPPORTED_FANOTIFY_MARK` reports an NTFS3 mount that could not be watched. The helper skips that mount until it is removed and continues to watch other mounts.

The serializer escapes C0 controls, U+007F, U+2028, U+2029, quotes and backslashes with `\uXXXX`. Each invalid UTF-8 byte is replaced by U+FFFD, which uses three UTF-8 bytes. The affected field also has `<field>Lossy: true` and `<field>B64` containing the retained original bytes. Limits apply to the original bytes and the UTF-8 text after JSON decoding. File names have a limit of 255 bytes, paths 4,096, `program`, `exe` and `linuxUsername` 256 each, `groupId` 64, `device.port` and `device.serial` 255 each, and `device.vidPid` 9. The entire line is at most 16 KiB including LF. When a limit requires cutting a field, the record has `truncated: true`.

## Observation limits

- USB and home events are asynchronous. A PID recycled before the helper reads `/proc/<pid>/stat` can be attributed to the new process. Later events use the pair of PID and observed start time. A `CLOSE_WRITE` without a start time can finish a transfer only if exactly one transfer matches its volume and FID, that transfer is still open, its writer has a known start time and the same positive PID, that writer is the most recent cached generation with a known start time for the PID, and `/proc/<pid>/stat` verifies that the writer is gone. If an unobserved process reuses the PID, writes to the same file and exits before the helper handles the close while the transfer is still open, the close can keep the previous writer's identity, program and source path. Record `/proc/sys/kernel/pid_max` during native acceptance.
- The process cache keeps at most 4,096 entries and 16,384 cached read or execution handles in total. Either limit evicts whole least-recently-used process entries. Within an entry, an execution handle remains available to suppress later open and read-close events.
- The 60-second standalone `READ` deduplication window does not suppress copy inference. A repeated USB read still supplies a five-second candidate for a separate `USB_TO_HOST` record.
- The helper suppresses standalone `READ` records from `nautilus` (Files) and reads of files whose names start with `.goutputstream-`. A USB-to-host copy by `nautilus` whose destination cannot be inferred, for example because source matching is ambiguous or the destination is outside the monitored user area or in a hidden directory, no longer leaves a fallback `READ` record.
- Malformed fanotify notices are discarded and counted in `malformed_notices`. If the event length cannot frame the notice, the helper discards the unframeable tail of that batch.
- The kernel on the CI runner omitted the fanotify name for NTFS3 filenames longer than 255 bytes and logged a warning. For USB file events, `CREATE` and `MOVED_TO`, the helper can recover a current path from the object's handle when the kernel omits the name. That path can refer to a different hard link to the same object. The encoder bounds the filename to 255 bytes and sets `truncated` when cutting it. `DELETE` and `MOVED_FROM` events without a name are discarded and counted in `dropped_no_name`.
- The service marks the filesystem containing `/home` temporarily. A copy destination in a supported host path is inferred from the same process within five seconds and matching basename or size. Directories with hidden names are excluded from destination matching. When procfs no longer has a process, the helper can recover its cached identity for a host close or a USB read close if it verifies that generation has exited. A very small copy can finish before the mark is set and appear as `READ` if the read passes the filter.
- The marks are independent of USBGuard. File and mount descriptors used to resolve events are scoped to one batch. Safe removal is a separate native acceptance check.
