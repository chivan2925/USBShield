#include "fanotify-records.hpp"
#include "queue.hpp"

#include <cstdlib>
#include <iostream>
#include <linux/fanotify.h>
#include <sys/types.h>

using namespace monitor;

namespace {
template<class T>
void append(std::string& out, const T& value) {
    out.append(reinterpret_cast<const char*>(&value), sizeof(value));
}

std::string handle(int kind, const std::string& fid, const std::string& name = {}) {
    std::string bytes;
    const auto size = 20 + fid.size() + (name.empty() ? 0 : name.size() + 1);
    const auto length = static_cast<std::uint16_t>((size + 3) & ~std::size_t{3});
    append(bytes, fanotify_event_info_header{static_cast<__u8>(kind), 0, length});
    append(bytes, __kernel_fsid_t{{45, 78}});
    append(bytes, static_cast<unsigned>(fid.size()));
    append(bytes, 1);
    bytes += fid;
    if (!name.empty()) bytes += name + '\0';
    bytes.resize(length, '\0');
    return bytes;
}

std::string event(std::uint64_t mask, const std::string& payload) {
    std::string bytes;
    append(bytes, fanotify_event_metadata{
        static_cast<__u32>(sizeof(fanotify_event_metadata) + payload.size()),
        FANOTIFY_METADATA_VERSION, 0, sizeof(fanotify_event_metadata), mask, FAN_NOFD, 123});
    return bytes + payload;
}

void require(bool condition) {
    if (!condition) std::exit(1);
}
} // namespace

int main() {
    std::string other;
    append(other, fanotify_event_info_header{127, 0, 8});
    append(other, 0);
    const std::string close = event(FAN_CLOSE_WRITE, handle(FAN_EVENT_INFO_TYPE_DFID_NAME, "par1", "x.tmp")
                                    + other + handle(FAN_EVENT_INFO_TYPE_FID, "file"));
    const std::string move = event(FAN_MOVED_TO, handle(FAN_EVENT_INFO_TYPE_FID, "file")
                                   + handle(FAN_EVENT_INFO_TYPE_DFID_NAME, "par1", "x"));
    const std::string rename = event(FAN_RENAME, handle(FAN_EVENT_INFO_TYPE_OLD_DFID_NAME, "par1", "x")
                                     + handle(FAN_EVENT_INFO_TYPE_NEW_DFID_NAME, "par2", "y")
                                     + handle(FAN_EVENT_INFO_TYPE_FID, "file"));
    const auto normal = parseNotices(close + move + rename + event(FAN_Q_OVERFLOW, {}));
    const auto& notices = normal.notices;
    require(normal.malformed == 0 && notices.size() == 4);
    require(notices[0].name && notices[0].name->name == "x.tmp");
    require(notices[0].file && notices[1].file && notices[0].file->bytes == notices[1].file->bytes);
    require(notices[2].oldName && notices[2].oldName->name == "x");
    require(notices[2].newName && notices[2].newName->directory.bytes == "par2");
    require(notices[3].mask == FAN_Q_OVERFLOW);
    const auto partial = parseNotices(move + close.substr(0, close.size() - 1));
    require(partial.malformed == 1 && partial.notices.size() == 1 && partial.notices.front().mask == FAN_MOVED_TO);
    std::string zeroLength;
    append(zeroLength, fanotify_event_info_header{127, 0, 0});
    const auto invalid = parseNotices(event(FAN_OPEN, zeroLength));
    require(invalid.malformed == 1 && invalid.notices.empty());

    unsigned failures = 0;
    const auto mixed = parseNotices(close + event(FAN_OPEN, zeroLength) + move);
    if (mixed.malformed != 1 || mixed.notices.size() != 2 ||
        mixed.notices[0].mask != FAN_CLOSE_WRITE || mixed.notices[1].mask != FAN_MOVED_TO) {
        std::cerr << "discard only the malformed notice between two valid notices\n";
        ++failures;
    }
    std::string name;
    for (int i = 0; i < 100; ++i) name += "\u4e2d";
    const auto longNotice = parseNotices(event(FAN_CLOSE_WRITE, handle(FAN_EVENT_INFO_TYPE_DFID_NAME, "par1", name)));
    if (longNotice.malformed != 0 || longNotice.notices.size() != 1 ||
        !longNotice.notices.front().name || longNotice.notices.front().name->name != name) {
        std::cerr << "accept a 300-byte UTF-8 name and let the encoder truncate it\n";
        ++failures;
    } else {
        Record record{};
        record.fileName = longNotice.notices.front().name->name;
        const auto json = encodeRecord(record, "fixture");
        require(json.find("\"fileName\":\"" + name.substr(0, 255) + "\"") != std::string::npos);
        require(json.find("\"truncated\":true") != std::string::npos);
    }

    const auto fid = handle(FAN_EVENT_INFO_TYPE_FID, "long-file");
    const auto named = handle(FAN_EVENT_INFO_TYPE_DFID_NAME, "parent", "reported-name") + fid;
    const auto fallback = [&](std::uint64_t mask, const std::string& info) {
        const auto batch = parseNotices(event(mask, info));
        require(batch.malformed == 0 && batch.notices.size() == 1);
        return canResolveUnnamedPath(batch.notices.front());
    };
    require(fallback(FAN_OPEN, fid));
    require(fallback(FAN_OPEN_EXEC, fid));
    require(fallback(FAN_MODIFY, fid));
    require(fallback(FAN_CLOSE_WRITE, fid));
    require(fallback(FAN_CLOSE_NOWRITE, fid));
    require(fallback(FAN_CREATE | FAN_ONDIR, fid));
    require(fallback(FAN_MOVED_TO, fid));
    require(!fallback(FAN_DELETE, fid));
    require(!fallback(FAN_MOVED_FROM, fid));
    require(!fallback(FAN_RENAME, fid));
    require(!fallback(FAN_OPEN | FAN_MOVED_FROM, fid));
    require(!fallback(FAN_OPEN, {}));
    require(!fallback(FAN_OPEN, named));

    if (failures) return 1;
    std::cout << "fanotify record tests passed\n";
}
