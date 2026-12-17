#include "core.hpp"

#include <algorithm>
#include <charconv>
#include <sstream>
#include <utility>

namespace monitor {
namespace {

constexpr Seconds copyWindow = 5;
constexpr Seconds renameWindow = 2;
constexpr Seconds readWindow = 60;
constexpr Seconds staleWindow = 30;
constexpr std::size_t maxProcesses = 4096;
constexpr std::size_t maxPending = 4096;
constexpr std::size_t maxLive = 64;
constexpr unsigned maxDestinationMisses = 5;
constexpr std::size_t maxCachedHandles = 16'384;

std::string nameOf(const std::string& path) {
    const auto separator = path.rfind('/');
    return separator == std::string::npos ? path : path.substr(separator + 1);
}

std::string parentOf(const std::string& path) {
    const auto separator = path.rfind('/');
    return separator == std::string::npos ? std::string{} : path.substr(0, separator);
}

Record observed(const Event& event, const Process& actor, std::string direction, std::string operation) {
    Record record{};
    record.type = "OP";
    record.direction = std::move(direction);
    record.operation = std::move(operation);
    record.evidence = "OBSERVED";
    record.state = "DONE";
    record.usbPath = event.path;
    record.fileName = nameOf(event.path);
    record.size = event.size;
    record.actor = actor;
    record.timestamp = event.timestamp;
    record.device = event.device;
    return record;
}

} // namespace

std::optional<std::uint64_t> parseStartTime(const std::string& stat) {
    const auto end = stat.rfind(')');
    if (end == std::string::npos) return {};
    std::istringstream fields(stat.substr(end + 1));
    std::string field;
    for (int index = 3; index <= 22; ++index) if (!(fields >> field)) return {};
    std::uint64_t start = 0;
    const auto parsed = std::from_chars(field.data(), field.data() + field.size(), start);
    if (parsed.ec != std::errc{} || parsed.ptr != field.data() + field.size()) return {};
    return start;
}

bool enabledFlag(std::optional<bool> current, std::optional<bool> saved) {
    return current.value_or(saved.value_or(false));
}

bool inUserArea(const Process& process, const std::string& path) {
    if (process.uid.value_or(0) < 1000 || process.username.empty()) return false;
    if (path.compare(0, 5, "/tmp/") == 0) return path.size() > 5;
    if (path.compare(0, 9, "/var/tmp/") == 0) return path.size() > 9;
    const auto prefix = "/home/" + process.username + "/";
    return path.size() > prefix.size() && path.compare(0, prefix.size(), prefix) == 0;
}

bool hiddenDirectory(const std::string& path) {
    for (auto i = path.find('/', 1); i != std::string::npos; i = path.find('/', i + 1)) {
        if (i + 1 < path.size() && path[i + 1] == '.' && path.find('/', i + 1) != std::string::npos) return true;
    }
    return false;
}

Core::Core(Sink sink, Id id, Gone gone) : sink_(std::move(sink)), id_(std::move(id)), gone_(std::move(gone)) {}

Core::ProcessKey Core::processKey(const Process& process, Seconds now) {
    auto key = ProcessKey(process.pid, process.start.has_value(), process.start.value_or(0));
    if (!process.start) std::get<2>(key) = ++unknown_;
    auto position = processes_.find(key);
    if (position != processes_.end()) {
        recent_.splice(recent_.begin(), recent_, position->second.recency);
        position->second.lastUsb = now;
        return key;
    }
    if (processes_.size() >= maxProcesses) evictLeastRecentProcess();
    recent_.push_front(key);
    const Process actor = process.start ? process : Process{process.pid, {}, {}, {}, {}, {}};
    processes_.emplace(key, ProcessEntry{actor, {}, {}, now, recent_.begin()});
    return key;
}

void Core::evictLeastRecentProcess() {
    const auto oldest = processes_.find(recent_.back());
    cachedHandles_ -= oldest->second.executions.size() + oldest->second.reads.size();
    for (auto open = openReads_.lower_bound({oldest->first, {}});
         open != openReads_.end() && open->first.first == oldest->first;)
        open = openReads_.erase(open);
    processes_.erase(oldest);
    recent_.pop_back();
}

Core::ProcessEntry* Core::latestProcess(int pid) {
    for (const auto& key : recent_) if (std::get<0>(key) == pid) return &processes_.at(key);
    return nullptr;
}

bool Core::continuesExecution(const Event& event, const FileKey& file, const ProcessEntry* process) const {
    return (event.kind == Kind::open || event.kind == Kind::closeRead) && process &&
           process->executions.find(file) != process->executions.end();
}

void Core::handle(const Event& event) {
    if (event.path.empty() || event.handle.empty()) return;
    if (event.directory && (event.kind == Kind::open || event.kind == Kind::execute || event.kind == Kind::closeRead ||
                            event.kind == Kind::closeWrite || event.kind == Kind::modify || event.kind == Kind::homeClose)) return;
    const FileKey file{event.volume, event.handle};
    if (event.kind == Kind::closeWrite && !event.process.start && mergeUnknownClose(file, event)) return;
    if (event.kind == Kind::homeClose) {
        if (!event.process.start) return;
        const ProcessKey process{event.process.pid, true, *event.process.start};
        auto entry = processes_.find(process);
        if (entry != processes_.end() && (event.now - entry->second.lastUsb <= copyWindow || tracksRead(process)))
            observeHome({process, file}, event, entry->second.actor);
        return;
    }
    if (!event.process.start && continuesExecution(event, file, latestProcess(event.process.pid))) return;
    const auto key = processKey(event.process, event.now);
    auto& process = processes_.at(key);
    const ActivityKey activity{key, file};
    if (continuesExecution(event, file, &process)) return;

    switch (event.kind) {
        case Kind::execute: {
            const auto last = process.executions.find(file);
            if (last == process.executions.end() || event.now - last->second >= readWindow) {
                sink_(observed(event, process.actor, "EXEC", "EXEC"));
                cachedHandles_ += process.executions.insert_or_assign(file, event.now).second;
            }
            reads_.erase(activity);
            openReads_.erase(activity);
            break;
        }
        case Kind::open:
            if (event.process.start && process.actor.uid.value_or(0) >= 1000 && !process.actor.username.empty()
                && openReads_.size() < maxPending) {
                auto record = observed(event, process.actor, "USB_TO_HOST", "COPY");
                record.sourceSize = std::exchange(record.size, std::nullopt);
                openReads_.try_emplace(activity, OpenRead{{std::move(record), event.timestamp}, event.now});
            }
            break;
        case Kind::closeRead: {
            auto record = observed(event, process.actor, "READ", "READ");
            if (auto open = openReads_.extract(activity); !open.empty()) {
                record.transferId = std::move(open.mapped().live.record.transferId);
            }
            observeRead(activity, std::move(record), event.now);
            for (auto pending = homeWrites_.lower_bound({key, {}}); pending != homeWrites_.end() && pending->first.first == key;) {
                const auto& write = pending->second;
                if (event.now - write.now > copyWindow ||
                    (nameOf(event.path) != nameOf(write.path) && (!event.size || event.size != write.size))) {
                    ++pending;
                    continue;
                }
                auto delayed = write;
                const auto homeKey = pending->first;
                homeWrites_.erase(pending);
                delayed.now = event.now;
                observeHome(homeKey, delayed, process.actor);
                break;
            }
            break;
        }
        case Kind::modify:
        case Kind::closeWrite:
            openReads_.erase(activity);
            observeWrite(activity, event, process.actor);
            break;
        case Kind::create:
        case Kind::remove:
        case Kind::movedFrom:
        case Kind::movedTo:
            directoryEvent(activity, event);
            break;
        case Kind::homeClose:
            break;
    }
    while (cachedHandles_ > maxCachedHandles) evictLeastRecentProcess();
}

bool Core::mergeUnknownClose(const FileKey& file, const Event& event) {
    auto match = transfers_.end();
    for (auto entry = transfers_.begin(); entry != transfers_.end(); ++entry) {
        if (entry->first.second != file) continue;
        if (match != transfers_.end()) return false;
        match = entry;
    }
    if (match == transfers_.end() || match->second.closedAt) return false;

    const auto& writer = match->first.first;
    const auto [pid, known, start] = writer;
    if (!known || pid <= 0 || pid != event.process.pid) return false;
    const auto newest = std::find_if(recent_.begin(), recent_.end(), [pid](const ProcessKey& key) {
        return std::get<0>(key) == pid && std::get<1>(key);
    });
    if (newest == recent_.end() || *newest != writer || !gone_(pid, start)) return false;

    applyWrite(match->second, event);
    return true;
}

void Core::emitRead(Record record) {
    if (record.fileName.rfind(".goutputstream-", 0) == 0) return;
    if (record.actor.program == "nautilus") return;
    record.transferId.clear();
    sink_(record);
}

void Core::observeRead(const ActivityKey& key, Record record, Seconds now) {
    auto& process = processes_.at(key.first);
    const auto last = process.reads.find(key.second);
    const bool reportRead = last == process.reads.end() || now - last->second >= readWindow;
    if (reportRead) cachedHandles_ += process.reads.insert_or_assign(key.second, now).second;

    const auto until = now + copyWindow;
    auto existing = reads_.find(key);
    if (existing != reads_.end()) {
        auto& read = existing->second;
        if (now <= read.until) {
            // Refresh the copy window without postponing an earlier standalone READ.
            read.until = until;
            if (!record.transferId.empty()) read.record = std::move(record);
            if (reportRead && !read.reportAt) read.reportAt = until;
            return;
        }
        if (read.reportAt) emitRead(read.record);
        reads_.erase(existing);
    }
    if (reads_.size() >= maxPending) {
        if (reportRead) emitRead(std::move(record));
        return;
    }
    reads_.emplace(key, Read{std::move(record), until, reportRead ? std::optional<Seconds>(until) : std::nullopt});
}

void Core::observeHome(const ActivityKey& key, const Event& event, const Process& actor) {
    if (!inUserArea(actor, event.path) || hiddenDirectory(event.path)) return;
    auto match = reads_.end();
    for (auto read = reads_.lower_bound({key.first, {}}); read != reads_.end() && read->first.first == key.first; ++read) {
        if (event.now > read->second.until) continue;
        const auto& record = read->second.record;
        if (record.fileName != nameOf(event.path) && (!record.size || record.size != event.size)) continue;
        if (match != reads_.end()) return; // Leave ambiguous sources for standalone READ handling.
        match = read;
    }
    if (match == reads_.end()) {
        if (homeWrites_.size() < maxPending) homeWrites_[key] = event;
        return;
    }
    Event groupEvent = event;
    groupEvent.volume = match->first.second.first;
    auto record = std::move(match->second.record);
    reads_.erase(match);
    record.direction = "USB_TO_HOST";
    record.operation = "COPY";
    record.evidence = "INFERRED";
    record.homePath = event.path;
    record.sourceSize = record.size;
    record.size = event.size;
    record.timestamp = event.timestamp;
    if (record.size && record.sourceSize && *record.size < *record.sourceSize) record.state = "INCOMPLETE";
    auto group = assignGroup(key.first, groupEvent, record);
    finish({record, event.now, {}, group}, record.state, {}, event.timestamp, event.now);
}

std::optional<Core::GroupKey> Core::assignGroup(const ProcessKey& process, const Event& event, Record& record) {
    auto usb = parentOf(record.usbPath);
    auto home = parentOf(record.homePath);
    if (usb.empty() || home.empty() || !std::get<1>(process)) return {};
    while (nameOf(usb) == nameOf(home)) {
        auto usbParent = parentOf(usb);
        auto homeParent = parentOf(home);
        if (usbParent.empty() || !inUserArea(record.actor, homeParent)) break;
        usb = std::move(usbParent);
        home = std::move(homeParent);
    }
    const GroupKey key{process, event.volume, record.direction, usb, home};
    auto group = groups_.find(key);
    if (group == groups_.end()) {
        if (groups_.size() >= maxPending) return {};
        auto summary = record;
        summary.type = "OP";
        summary.operation = "COPY_DIRECTORY";
        summary.state = "DONE";
        summary.cause.clear();
        summary.transferId.clear();
        summary.fileName = nameOf(usb);
        summary.usbPath = usb;
        summary.homePath = home;
        summary.groupId = id_();
        summary.size = 0;
        summary.sourceSize.reset();
        group = groups_.emplace(key, Group{std::move(summary), event.now + copyWindow, 0}).first;
    }
    ++group->second.active;
    record.groupId = group->second.record.groupId;
    return key;
}

void Core::observeWrite(const ActivityKey& key, const Event& event, const Process& actor) {
    // An unknown MODIFY cannot establish a transfer a separate sample owns.
    // An unmatched close still records a transfer, with only its own identity.
    if (!event.process.start && event.kind == Kind::modify) return;
    auto found = transfers_.find(key);
    if (found == transfers_.end()) {
        if (transfers_.size() >= maxPending) return;
        auto record = observed(event, actor, "HOST_TO_USB", "COPY");
        record.type = "START";
        record.state = "ACTIVE";
        record.transferId = id_();
        record.evidence = "UNKNOWN";
        if (event.source && inUserArea(actor, event.source->path)) {
            record.homePath = event.source->path;
            record.sourceSize = event.source->size;
            record.evidence = "INFERRED";
        }
        auto group = assignGroup(key.first, event, record);
        if (!sink_(record)) {
            if (group) --groups_.at(*group).active;
            return;
        }
        found = transfers_.emplace(key, Transfer{std::move(record), event.now, {}, group, event.timestamp}).first;
    }
    applyWrite(found->second, event);
}

void Core::applyWrite(Transfer& transfer, const Event& event) {
    if (transfer.closedAt && event.kind == Kind::modify) transfer.closedAt.reset();
    transfer.record.device.ambiguous |= event.device.ambiguous;
    transfer.record.size = event.size;
    transfer.lastActivity = event.now;
    transfer.record.timestamp = event.timestamp;
    if (event.kind == Kind::closeWrite) transfer.closedAt = event.now;
}

void Core::directoryEvent(const ActivityKey& key, const Event& event) {
    const auto& actor = processes_.at(key.first).actor;
    if (event.kind == Kind::create && !event.directory) return;
    if (event.kind == Kind::movedFrom) {
        if (moves_.size() < maxPending) {
            auto from = event;
            from.process = actor;
            moves_[key.second] = std::move(from);
        }
        return;
    }
    if (event.kind == Kind::movedTo) {
        auto transfer = transfers_.end();
        bool tied = false;
        for (auto pending = transfers_.begin(); pending != transfers_.end(); ++pending) {
            if (pending->first.second != key.second || event.now - pending->second.lastActivity > renameWindow) continue;
            const bool closed = pending->second.closedAt.has_value();
            if (transfer == transfers_.end() || (closed && !transfer->second.closedAt)) {
                transfer = pending;
                tied = false;
            } else if (closed == transfer->second.closedAt.has_value()) {
                tied = true;
            }
        }
        if (transfer != transfers_.end() && !tied) {
            transfer->second.record.usbPath = event.path;
            transfer->second.record.fileName = nameOf(event.path);
            moves_.erase(key.second);
            return;
        }
        auto previous = moves_.find(key.second);
        const auto change = previous == moves_.end() ? "MOVE_TO"
            : parentOf(previous->second.path) == parentOf(event.path) ? "RENAME" : "MOVE";
        auto record = observed(event, actor, "ON_USB", change);
        if (previous != moves_.end()) {
            record.previousUsbPath = std::move(previous->second.path);
            moves_.erase(previous);
        }
        sink_(record);
        return;
    }
    sink_(observed(event, actor, "ON_USB", event.kind == Kind::create ? "CREATE_DIRECTORY" : "DELETE"));
}

void Core::finish(Transfer transfer, const std::string& state, const std::string& cause,
                  const std::string& timestamp, Seconds now) {
    auto& record = transfer.record;
    if (record.type == "START") record.type = "FINISH";
    record.state = state;
    record.cause = cause;
    record.timestamp = timestamp;
    sink_(record);
    if (transfer.group) {
        auto& group = groups_.at(*transfer.group);
        --group.active;
        ++group.record.fileCount;
        *group.record.size += record.size.value_or(0);
        group.record.timestamp = timestamp;
        if (state != "DONE") {
            group.record.state = state;
            group.record.cause = cause;
        }
        group.until = now + copyWindow;
    }
}

void Core::finishClosed(Transfer transfer) {
    const bool partial = transfer.record.sourceSize && transfer.record.size &&
                         *transfer.record.size < *transfer.record.sourceSize;
    const auto timestamp = transfer.record.timestamp;
    const auto closedAt = *transfer.closedAt;
    finish(std::move(transfer), partial ? "INCOMPLETE" : "DONE", {}, timestamp, closedAt);
}

void Core::advance(Seconds now) {
    for (auto write = homeWrites_.begin(); write != homeWrites_.end();) {
        if (now - write->second.now > copyWindow) write = homeWrites_.erase(write);
        else ++write;
    }
    for (auto entry = reads_.begin(); entry != reads_.end();) {
        auto& read = entry->second;
        if (read.reportAt && now >= *read.reportAt) {
            emitRead(read.record);
            read.reportAt.reset();
        }
        if (now >= read.until) entry = reads_.erase(entry);
        else ++entry;
    }
    for (auto entry = transfers_.begin(); entry != transfers_.end();) {
        auto& current = entry->second;
        const auto timestamp = current.record.timestamp;
        if (current.closedAt && now - *current.closedAt >= renameWindow) {
            finishClosed(std::move(current));
        } else if (!current.closedAt && now - current.lastActivity >= staleWindow) {
            finish(std::move(current), "UNKNOWN", "STALE", timestamp, now);
        } else { ++entry; continue; }
        entry = transfers_.erase(entry);
    }
    for (auto entry = moves_.begin(); entry != moves_.end();) {
        if (now - entry->second.now < renameWindow) { ++entry; continue; }
        const auto& event = entry->second;
        sink_(observed(event, event.process, "ON_USB", "MOVE_FROM"));
        entry = moves_.erase(entry);
    }
    for (auto entry = groups_.begin(); entry != groups_.end();) {
        if (entry->second.active || now < entry->second.until) { ++entry; continue; }
        if (entry->second.record.fileCount > 1) sink_(entry->second.record);
        entry = groups_.erase(entry);
    }
}

std::vector<LiveItem> Core::sampleLive(Seconds now, const std::string& time, const Destination& destination) {
    std::vector<LiveItem> items;
    for (const auto& [key, transfer] : transfers_) {
        (void) key;
        if (items.size() == maxLive) break;
        auto copy = transfer.record;
        copy.timestamp = transfer.startedAt;
        items.push_back({std::move(copy), transfer.record.timestamp});
    }

    for (auto entry = openReads_.begin(); entry != openReads_.end();) {
        auto current = entry++;
        auto& open = current->second;
        auto& record = open.live.record;
        if (now - open.openedAt <= 1) continue;
        if (gone_(record.actor.pid, *record.actor.start)) {
            openReads_.erase(current);
            continue;
        }
        const auto earlier = current != openReads_.begin() && std::prev(current)->first.first == current->first.first;
        const auto later = entry != openReads_.end() && entry->first.first == current->first.first;
        const auto target = earlier || later ? std::nullopt : destination(record.actor);
        if (!target || nameOf(target->path) != record.fileName || hiddenDirectory(target->path)) {
            if (++open.misses >= maxDestinationMisses) openReads_.erase(current);
            continue;
        }
        open.misses = 0;
        if (record.transferId.empty()) record.transferId = id_();
        const bool sameDestination = record.homePath == target->path;
        if (!sameDestination) {
            open.grew = false;
        } else if (record.size && target->size > *record.size) {
            open.grew = true;
        }
        if (!sameDestination || record.size != target->size) {
            record.homePath = target->path;
            record.size = target->size;
            open.live.updatedAt = time;
        }
        if (items.size() < maxLive) items.push_back(open.live);
    }
    return items;
}

bool Core::tracksRead(const ProcessKey& process) const {
    const auto open = openReads_.lower_bound({process, {}});
    return open != openReads_.end() && open->first.first == process;
}

bool Core::watchesHome(Seconds now) const {
    if (!transfers_.empty() || !openReads_.empty()) return true;
    return !recent_.empty() && now - processes_.at(recent_.front()).lastUsb <= 2 * copyWindow;
}

bool Core::matchesHomePid(int pid, Seconds now) const {
    const auto open = openReads_.lower_bound({{pid, false, 0}, {}});
    if (open != openReads_.end() && std::get<0>(open->first.first) == pid) return true;
    for (const auto& key : recent_) {
        const auto& entry = processes_.at(key);
        if (now - entry.lastUsb > copyWindow) break;
        if (std::get<0>(key) == pid) return true;
    }
    return false;
}

std::optional<Process> Core::cachedProcess(int pid, std::uint64_t start) const {
    const auto found = processes_.find({pid, true, start});
    return found == processes_.end() ? std::nullopt : std::optional<Process>(found->second.actor);
}

std::optional<Process> Core::homeProcess(int pid, std::uint64_t start, Seconds now) const {
    const ProcessKey process{pid, true, start};
    const auto found = processes_.find(process);
    if (found == processes_.end() || (now - found->second.lastUsb > copyWindow && !tracksRead(process)) ||
        found->second.actor.uid.value_or(0) < 1000 || found->second.actor.username.empty()) return {};
    return found->second.actor;
}

std::optional<Process> Core::exitedProcess(int pid, Seconds now) const {
    if (pid <= 0) return {};
    const auto newest = std::find_if(recent_.begin(), recent_.end(), [pid](const ProcessKey& key) {
        return std::get<0>(key) == pid && std::get<1>(key);
    });
    if (newest == recent_.end()) return {};
    const auto start = std::get<2>(*newest);
    auto actor = homeProcess(pid, start, now);
    if (!actor || !gone_(pid, start)) return {};
    return actor;
}

void Core::markVolumeAmbiguous(const std::string& volume) {
    for (auto& [key, read] : reads_) if (key.second.first == volume) read.record.device.ambiguous = true;
    for (auto& [key, open] : openReads_) if (key.second.first == volume) open.live.record.device.ambiguous = true;
    for (auto& [key, transfer] : transfers_) if (key.second.first == volume) transfer.record.device.ambiguous = true;
    for (auto& [key, group] : groups_) if (std::get<1>(key) == volume) group.record.device.ambiguous = true;
}

void Core::closeVolume(const std::optional<std::string>& volume, const std::string& state, const std::string& cause,
                       const std::string& timestamp, Seconds now) {
    for (auto entry = transfers_.begin(); entry != transfers_.end();) {
        if (volume && entry->first.second.first != *volume) { ++entry; continue; }
        if (entry->second.closedAt) finishClosed(std::move(entry->second));
        else finish(std::move(entry->second), state, cause, timestamp, now);
        entry = transfers_.erase(entry);
    }
}

void Core::removeVolume(const std::string& volume, Seconds now, const std::string& timestamp) {
    closeVolume(volume, "INTERRUPTED", "UNKNOWN", timestamp, now);
    for (auto open = openReads_.begin(); open != openReads_.end();) {
        if (open->first.second.first != volume) {
            ++open;
            continue;
        }
        const auto& live = open->second.live.record;
        if (!live.transferId.empty() && open->second.grew) {
            auto record = live;
            record.type = "OP";
            record.evidence = "INFERRED";
            Event groupEvent{};
            groupEvent.volume = volume;
            groupEvent.now = now;
            auto group = assignGroup(open->first.first, groupEvent, record);
            finish({std::move(record), now, {}, group}, "INTERRUPTED", "UNKNOWN", timestamp, now);
        }
        open = openReads_.erase(open);
    }
}

void Core::overflow(bool home, Seconds now, const std::string& timestamp) {
    Record gap{};
    gap.type = "GAP";
    gap.operation = home ? "home" : "usb";
    gap.cause = "OVERFLOW";
    gap.timestamp = timestamp;
    sink_(gap);
    for (const auto& read : reads_) if (read.second.reportAt) emitRead(read.second.record);
    reads_.clear();
    homeWrites_.clear();
    openReads_.clear();
    if (!home) {
        closeVolume({}, "UNKNOWN", "OVERFLOW", timestamp, now);
        moves_.clear();
    }
}

void Core::disable(Seconds now, const std::string& timestamp) {
    closeVolume({}, "UNKNOWN", "DISABLED", timestamp, now);
    reads_.clear();
    openReads_.clear();
    homeWrites_.clear();
    moves_.clear();
    groups_.clear();
    processes_.clear();
    recent_.clear();
    cachedHandles_ = 0;
}

} // namespace monitor
