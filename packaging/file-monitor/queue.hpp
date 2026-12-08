#pragma once

#include "core.hpp"

#include <filesystem>
#include <set>
#include <string_view>

namespace monitor {

constexpr std::size_t maxLine = 16 * 1024;
struct Limits {
    std::size_t bytes = 64 * 1024 * 1024;
    std::size_t records = 20'000;
};

struct Cursor {
    std::uint64_t segment;
    std::size_t offset;
};

std::string uuid();
std::string encodeRecord(const Record& record, const std::string& eventId);
std::string encodeLiveItems(const std::vector<LiveItem>& items);
std::string segmentName(std::uint64_t number);
std::optional<std::string> readAgentText(const std::filesystem::path& path, unsigned uid);
std::optional<Cursor> parseCursor(std::string_view text);
std::optional<bool> parseFlag(std::string_view text);
void saveFlag(const std::filesystem::path& path, bool enabled);

class Queue {
public:
    Queue(std::filesystem::path root, Limits limits, const std::string& timestamp);
    bool append(const Record& record);
    void prune(Cursor cursor);

private:
    struct Segment {
        std::size_t bytes = 0;
        std::size_t lines = 0;
    };
    struct Start {
        std::uint64_t segment;
        std::string details;
    };

    std::uint64_t createSegment();
    void writeLine(const std::string& line);
    void remember(const std::string& line, std::uint64_t id);
    void recover(const std::string& timestamp);
    bool fits(std::size_t bytes, std::size_t records) const;

    const std::filesystem::path root_;
    const Limits limits_;
    std::map<std::uint64_t, Segment> segments_;
    std::map<std::string, Start> pending_;
    std::size_t totalBytes_ = 0;
    std::size_t totalLines_ = 0;
    std::uint64_t active_ = 0;
    bool full_ = false;
};

} // namespace monitor
