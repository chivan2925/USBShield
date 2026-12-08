#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace monitor {

struct Handle {
    std::array<int, 2> fsid;
    int type;
    std::string bytes;
};

struct NamedHandle {
    Handle directory;
    std::string name;
};

struct Notice {
    std::uint64_t mask;
    int pid;
    std::optional<Handle> file;
    std::optional<NamedHandle> name;
    std::optional<NamedHandle> oldName;
    std::optional<NamedHandle> newName;
};

struct NoticeBatch {
    std::vector<Notice> notices;
    std::size_t malformed = 0;
};

NoticeBatch parseNotices(std::string_view bytes);
bool canResolveUnnamedPath(const Notice& notice);

} // namespace monitor
