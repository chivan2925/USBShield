#include "fanotify-records.hpp"

#include <cstddef>
#include <cstring>
#include <fcntl.h>
#include <linux/fanotify.h>
#include <utility>

namespace monitor {
namespace {

constexpr std::size_t maxNoticeName = 4096;

template<class T>
T unpack(std::string_view bytes, std::size_t offset) {
    T value{};
    std::memcpy(&value, bytes.data() + offset, sizeof(value));
    return value;
}

bool addInfo(std::string_view bytes, unsigned type, Notice& notice) {
    if (type != FAN_EVENT_INFO_TYPE_FID && type != FAN_EVENT_INFO_TYPE_DFID_NAME &&
        type != FAN_EVENT_INFO_TYPE_OLD_DFID_NAME && type != FAN_EVENT_INFO_TYPE_NEW_DFID_NAME) return true;
    constexpr auto handleOffset = offsetof(fanotify_event_info_fid, handle);
    constexpr auto payloadOffset = handleOffset + offsetof(file_handle, f_handle);
    if (bytes.size() < payloadOffset) return false;
    const auto fsid = unpack<__kernel_fsid_t>(bytes, offsetof(fanotify_event_info_fid, fsid));
    const auto length = unpack<unsigned>(bytes, handleOffset + offsetof(file_handle, handle_bytes));
    if (length > MAX_HANDLE_SZ || length > bytes.size() - payloadOffset) return false;
    if (!length) return true;
    const auto handleType = unpack<int>(bytes, handleOffset + offsetof(file_handle, handle_type));
    Handle handle{{fsid.val[0], fsid.val[1]}, handleType, std::string(bytes.substr(payloadOffset, length))};
    if (type == FAN_EVENT_INFO_TYPE_FID) {
        notice.file = std::move(handle);
        return true;
    }
    const auto name = bytes.substr(payloadOffset + length);
    const auto end = name.find('\0');
    if (end == std::string_view::npos || end > maxNoticeName) return false;
    NamedHandle named{std::move(handle), std::string(name.substr(0, end))};
    if (type == FAN_EVENT_INFO_TYPE_DFID_NAME) notice.name = std::move(named);
    else if (type == FAN_EVENT_INFO_TYPE_OLD_DFID_NAME) notice.oldName = std::move(named);
    else notice.newName = std::move(named);
    return true;
}

bool readInfo(std::string_view info, Notice& notice) {
    while (!info.empty()) {
        if (info.size() < sizeof(fanotify_event_info_header)) return false;
        const auto header = unpack<fanotify_event_info_header>(info, 0);
        if (header.len < sizeof(header) || header.len > info.size() ||
            !addInfo(info.substr(0, header.len), header.info_type, notice)) return false;
        info.remove_prefix(header.len);
    }
    return true;
}

} // namespace

NoticeBatch parseNotices(std::string_view bytes) {
    NoticeBatch result;
    while (bytes.size() >= sizeof(fanotify_event_metadata)) {
        const auto meta = unpack<fanotify_event_metadata>(bytes, 0);
        // Without a complete frame, there is no reliable start for the next notice.
        if (meta.event_len < sizeof(meta) || meta.event_len > bytes.size()) break;
        const auto frame = bytes.substr(0, meta.event_len);
        bytes.remove_prefix(meta.event_len);
        if (meta.vers != FANOTIFY_METADATA_VERSION || meta.metadata_len < sizeof(meta) ||
            meta.metadata_len > frame.size()) {
            ++result.malformed;
            continue;
        }
        Notice notice{meta.mask, meta.pid, {}, {}, {}, {}};
        if (readInfo(frame.substr(meta.metadata_len), notice)) result.notices.push_back(std::move(notice));
        else ++result.malformed;
    }
    if (!bytes.empty()) ++result.malformed;
    return result;
}

bool canResolveUnnamedPath(const Notice& notice) {
    constexpr auto livePathEvents = FAN_OPEN | FAN_OPEN_EXEC | FAN_MODIFY | FAN_CLOSE_WRITE | FAN_CLOSE_NOWRITE |
                                    FAN_CREATE | FAN_MOVED_TO;
    constexpr auto oldPathEvents = FAN_DELETE | FAN_MOVED_FROM | FAN_RENAME;
    return notice.file && !notice.name && !notice.newName &&
           (notice.mask & livePathEvents) && !(notice.mask & oldPathEvents);
}

} // namespace monitor
