#include "queue.hpp"

#include "file-descriptor.hpp"

#include <algorithm>
#include <array>
#include <charconv>
#include <fcntl.h>
#include <fstream>
#include <iomanip>
#include <limits>
#include <sstream>
#include <stdexcept>
#include <sys/stat.h>

namespace monitor {

std::string recoveryLine(const std::string& id, const std::string& time, const std::string& details);

namespace {
constexpr std::size_t segmentBytes = 256 * 1024;

void syncDirectory(const std::filesystem::path& path) {
    Fd fd(open(path.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC));
    if (!fd || fsync(fd.get()) != 0) throw std::runtime_error("sync-directory");
}

void atomicWrite(const std::filesystem::path& path, std::string_view contents, mode_t mode) {
    const auto temp = path.parent_path() / ".usbshield-new";
    if (unlink(temp.c_str()) != 0 && errno != ENOENT) throw std::runtime_error("clean-temp");
    Fd fd(open(temp.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, mode));
    if (!fd) throw std::runtime_error("open-temp");
    writeFully(fd.get(), contents.data(), contents.size());
    if (fdatasync(fd.get()) != 0 || rename(temp.c_str(), path.c_str()) != 0) throw std::runtime_error("publish-temp");
    syncDirectory(path.parent_path());
}

template<class Number>
std::optional<Number> number(std::string_view text) {
    if (text.empty()) return {};
    Number result{};
    const auto end = std::from_chars(text.data(), text.data() + text.size(), result);
    if (end.ec != std::errc{} || end.ptr != text.data() + text.size()) return {};
    return result;
}

std::optional<std::uint64_t> segmentId(const std::string& filename) {
    if (filename.size() != 26 || filename.substr(20) != ".jsonl") return {};
    auto id = number<std::uint64_t>(std::string_view(filename).substr(0, 20));
    if (id == 0) return {};
    return id;
}

std::string_view stripNewline(std::string_view text) {
    if (!text.empty() && text.back() == '\n') text.remove_suffix(1);
    return text;
}

std::optional<std::string_view> takeField(std::string_view& prefix, std::string_view label) {
    if (prefix.substr(0, label.size()) != label) return {};
    prefix.remove_prefix(label.size());
    const auto end = prefix.find('"');
    if (end == std::string_view::npos) return {};
    const auto value = prefix.substr(0, end);
    prefix.remove_prefix(end + 1);
    return value;
}

} // namespace

std::string segmentName(std::uint64_t number) {
    std::ostringstream name;
    name << std::setfill('0') << std::setw(20) << number << ".jsonl";
    return name.str();
}

std::optional<std::string> readAgentText(const std::filesystem::path& path, unsigned uid) {
    Fd fd(open(path.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC));
    struct stat attributes{};
    if (!fd || fstat(fd.get(), &attributes) || !S_ISREG(attributes.st_mode) || attributes.st_uid != uid ||
        attributes.st_size < 0 || attributes.st_size > 64) return {};
    std::array<char, 65> bytes{};
    std::size_t length = 0;
    while (length < bytes.size()) {
        const auto count = read(fd.get(), bytes.data() + length, bytes.size() - length);
        if (count < 0 && errno == EINTR) continue;
        if (count < 0) return {};
        if (!count) break;
        length += static_cast<std::size_t>(count);
    }
    if (length != static_cast<std::size_t>(attributes.st_size)) return {};
    return std::string(bytes.data(), length);
}

std::optional<Cursor> parseCursor(std::string_view text) {
    text = stripNewline(text);
    const auto separator = text.find(' ');
    if (separator == std::string_view::npos) return {};
    const auto id = number<std::uint64_t>(text.substr(0, separator));
    const auto offset = number<std::size_t>(text.substr(separator + 1));
    if (!id || !*id || !offset) return {};
    return Cursor{*id, *offset};
}

std::optional<bool> parseFlag(std::string_view text) {
    text = stripNewline(text);
    if (text == "1") return true;
    if (text == "0") return false;
    return {};
}

void saveFlag(const std::filesystem::path& path, bool enabled) {
    atomicWrite(path, enabled ? "1\n" : "0\n", 0600);
}

Queue::Queue(std::filesystem::path root, Limits limits, const std::string& timestamp)
    : root_(std::move(root)), limits_(limits) {
    for (const auto& entry : std::filesystem::directory_iterator(root_)) {
        const auto id = segmentId(entry.path().filename());
        if (!id) continue;
        if (entry.symlink_status().type() != std::filesystem::file_type::regular) throw std::runtime_error("segment-type");
        segments_.emplace(*id, Segment{});
    }
    if (segments_.empty()) createSegment();
    active_ = segments_.rbegin()->first;
    recover(timestamp);
}

std::uint64_t Queue::createSegment() {
    if (active_ == std::numeric_limits<std::uint64_t>::max()) throw std::runtime_error("segment-id");
    ++active_;
    atomicWrite(root_ / segmentName(active_), {}, 0640);
    segments_.emplace(active_, Segment{});
    return active_;
}

void Queue::remember(const std::string& line, std::uint64_t id) {
    std::string_view tail(line);
    const auto event = takeField(tail, "{\"schema\":1,\"eventId\":\"");
    const auto transfer = takeField(tail, ",\"transferId\":\"");
    const auto type = takeField(tail, ",\"type\":\"");
    const auto state = takeField(tail, ",\"state\":\"");
    const auto cause = takeField(tail, ",\"cause\":\"");
    const auto timestamp = takeField(tail, ",\"occurredAt\":\"");
    if (!event || !transfer || !type || !state || !cause || !timestamp) throw std::runtime_error("invalid-segment");
    if (*type == "START") pending_[std::string(*transfer)] = {id, std::string(tail)};
    if (*type == "FINISH") pending_.erase(std::string(*transfer));
    if (*type == "GAP" && *cause == "QUEUE_FULL") full_ = true;
    if (*type == "START" || *type == "OP" || *type == "UNSUPPORTED") full_ = false;
}

void Queue::recover(const std::string& timestamp) {
    for (auto& [id, segment] : segments_) {
        const auto path = root_ / segmentName(id);
        if (std::filesystem::file_size(path) > segmentBytes + maxLine) throw std::runtime_error("segment-size");
        std::ifstream input(path, std::ios::binary);
        if (!input) throw std::runtime_error("read-segment");
        for (std::string line; std::getline(input, line) && !input.eof();) {
            if (line.size() >= maxLine) throw std::runtime_error("line-size");
            line += '\n';
            remember(line, id);
            ++segment.lines;
            segment.bytes += line.size();
        }
        const auto length = std::filesystem::file_size(path);
        if (length != segment.bytes) {
            if (id != active_ || input.bad()) throw std::runtime_error("invalid-segment-tail");
            Fd fd(open(path.c_str(), O_WRONLY | O_NOFOLLOW | O_CLOEXEC));
            if (!fd || ftruncate(fd.get(), static_cast<off_t>(segment.bytes)) != 0 || fdatasync(fd.get()) != 0)
                throw std::runtime_error("trim-segment");
        }
        totalLines_ += segment.lines;
        totalBytes_ += segment.bytes;
    }
    while (!pending_.empty()) {
        const auto& [id, start] = *pending_.begin();
        auto line = recoveryLine(id, timestamp, start.details);
        if (line.size() > maxLine || !fits(line.size(), 1)) throw std::runtime_error("recovery-reservation");
        writeLine(line);
    }
}

bool Queue::fits(std::size_t bytes, std::size_t records) const {
    return bytes <= limits_.bytes && totalBytes_ <= limits_.bytes - bytes &&
           records <= limits_.records && totalLines_ <= limits_.records - records;
}

void Queue::writeLine(const std::string& line) {
    if (segments_.at(active_).bytes + line.size() > segmentBytes) createSegment();
    Fd fd(open((root_ / segmentName(active_)).c_str(), O_WRONLY | O_APPEND | O_NOFOLLOW | O_CLOEXEC));
    if (!fd) throw std::runtime_error("open-segment");
    writeFully(fd.get(), line.data(), line.size());
    if (fdatasync(fd.get()) != 0) throw std::runtime_error("sync-segment");
    auto& segment = segments_.at(active_);
    segment.bytes += line.size();
    ++segment.lines;
    ++totalLines_;
    totalBytes_ += line.size();
    remember(line, active_);
}

bool Queue::append(const Record& record) {
    const auto line = encodeRecord(record, uuid());
    if (record.type == "FINISH") {
        if (pending_.find(record.transferId) == pending_.end()) return false;
        if (!fits(line.size(), 1)) throw std::runtime_error("finish-reservation");
        writeLine(line);
        return true;
    }
    const auto pendingSlots = pending_.size() + (record.type == "START" ? 1U : 0U);
    const auto reserve = pendingSlots + 1;
    if (fits(line.size() + reserve * maxLine, 1 + reserve)) {
        writeLine(line);
        return true;
    }
    if (!full_ && fits((pending_.size() + 1) * maxLine, pending_.size() + 1)) {
        Record gap{};
        gap.type = "GAP";
        gap.operation = "queue";
        gap.cause = "QUEUE_FULL";
        gap.timestamp = record.timestamp;
        writeLine(encodeRecord(gap, uuid()));
    }
    return false;
}

void Queue::prune(Cursor cursor) {
    const auto acknowledged = segments_.find(cursor.segment);
    if (acknowledged == segments_.end() || cursor.offset > acknowledged->second.bytes) return;
    auto limit = cursor.segment;
    if (cursor.offset == acknowledged->second.bytes) {
        if (limit == active_ && cursor.offset != 0 && active_ != std::numeric_limits<std::uint64_t>::max()) createSegment();
        if (limit < active_) ++limit;
    }
    // Retain the prefix needed to reconstruct unmatched STARTs after a crash.
    for (const auto& start : pending_) limit = std::min(limit, start.second.segment);
    auto entry = segments_.begin();
    bool changed = false;
    while (entry != segments_.end() && entry->first < limit && entry->first < active_) {
        if (unlink((root_ / segmentName(entry->first)).c_str()) != 0) throw std::runtime_error("unlink-segment");
        totalBytes_ -= entry->second.bytes;
        totalLines_ -= entry->second.lines;
        entry = segments_.erase(entry);
        changed = true;
    }
    if (changed) {
        syncDirectory(root_);
        full_ = false;
    }
}

} // namespace monitor
