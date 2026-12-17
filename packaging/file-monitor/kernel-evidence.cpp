#include "kernel-evidence.hpp"
#include "file-descriptor.hpp"

#include <algorithm>
#include <array>
#include <cerrno>
#include <charconv>
#include <fcntl.h>
#include <fstream>
#include <pwd.h>
#include <sstream>
#include <sys/stat.h>
#include <unistd.h>

namespace monitor {
namespace {
namespace fs = std::filesystem;

std::string unescapeMount(std::string_view encoded) {
    std::string result;
    while (!encoded.empty()) {
        if (encoded.size() >= 4 && encoded.front() == '\\' &&
            std::all_of(encoded.begin() + 1, encoded.begin() + 4, [](char ch) { return ch >= '0' && ch <= '7'; })) {
            const auto value = (encoded[1] - '0') * 64 + (encoded[2] - '0') * 8 + (encoded[3] - '0');
            if (value == 0 || value > 255) return {};
            result.push_back(static_cast<char>(value));
            encoded.remove_prefix(4);
        } else {
            result.push_back(encoded.front());
            encoded.remove_prefix(1);
        }
    }
    return result;
}

std::string read(const fs::path& path, std::size_t maxBytes) {
    std::ifstream input(path, std::ios::binary);
    std::string result(maxBytes, '\0');
    input.read(result.data(), static_cast<std::streamsize>(maxBytes));
    result.resize(static_cast<std::size_t>(input.gcount()));
    return result;
}

std::string attribute(const fs::path& path, std::size_t maxBytes = 256) {
    auto result = read(path, maxBytes);
    if (!result.empty() && result.back() == '\n') result.pop_back();
    return result;
}

bool digits(std::string_view text) {
    return !text.empty() && std::all_of(text.begin(), text.end(), [](char c) { return c >= '0' && c <= '9'; });
}

bool validMajorMinor(std::string_view text) {
    const auto colon = text.find(':');
    return colon != std::string_view::npos && digits(text.substr(0, colon)) && digits(text.substr(colon + 1));
}

bool hex4(const std::string& value) {
    return value.size() == 4 && value.find_first_not_of("0123456789abcdefABCDEF") == std::string::npos;
}

std::optional<std::string> statusField(const std::string& text, const std::string& field) {
    std::istringstream input(text);
    for (std::string line; std::getline(input, line);) {
        if (line.compare(0, field.size(), field) != 0) continue;
        std::istringstream content(line.substr(field.size()));
        std::string first;
        if (content >> first) return first;
    }
    return {};
}

std::optional<unsigned> realUid(const fs::path& proc) {
    const auto uid = statusField(read(proc / "status", 8192), "Uid:");
    if (!uid) return {};
    unsigned result{};
    const auto end = std::from_chars(uid->data(), uid->data() + uid->size(), result);
    if (end.ec != std::errc{} || end.ptr != uid->data() + uid->size()) return {};
    return result;
}

std::optional<unsigned> accessMode(const fs::path& path) {
    const auto flags = statusField(read(path, 512), "flags:");
    if (!flags) return {};
    unsigned value{};
    const auto end = std::from_chars(flags->data(), flags->data() + flags->size(), value, 8);
    if (end.ec != std::errc{} || end.ptr != flags->data() + flags->size() || (value & O_PATH)) return {};
    return value & O_ACCMODE;
}

} // namespace

std::vector<Mount> parseMounts(std::string_view text) {
    std::vector<Mount> result;
    std::istringstream input{std::string(text)};
    for (std::string line; std::getline(input, line);) {
        std::istringstream fields(line);
        Mount mount{};
        std::string parent, flags, field;
        if (!(fields >> mount.id >> parent >> mount.majorMinor >> mount.root >> mount.path >> flags)) continue;
        while (fields >> field && field != "-") {}
        if (field != "-" || !(fields >> mount.filesystem >> mount.source) || !validMajorMinor(mount.majorMinor)) continue;
        mount.root = unescapeMount(mount.root);
        mount.path = unescapeMount(mount.path);
        mount.source = unescapeMount(mount.source);
        if (!mount.path.empty() && mount.path.front() == '/') result.push_back(std::move(mount));
    }
    return result;
}

std::optional<Device> usbDevice(const Mount& mount, const fs::path& sys) {
    if (!validMajorMinor(mount.majorMinor)) return {};
    std::error_code error;
    auto node = fs::canonical(sys / "dev/block" / mount.majorMinor, error);
    if (error && mount.filesystem == "fuseblk") {
        // FUSE superblocks have an anonymous dev_t. Resolve a block name from
        // the recorded mount source through sysfs, without opening /dev.
        const auto name = std::string_view(mount.source).substr(0, 5) == "/dev/" ? mount.source.substr(5) : "";
        if (name.empty() || name == "." || name == ".." || name.find('/') != std::string::npos) return {};
        node = fs::canonical(sys / "class/block" / name, error);
    }
    if (error) return {};
    const auto sysRoot = fs::canonical(sys, error);
    if (error) return {};
    bool storage = false;
    while (node != sysRoot && node != node.root_path()) {
        storage |= attribute(node / "bInterfaceClass", 8) == "08";
        if (storage) {
            const auto vendor = attribute(node / "idVendor", 8);
            const auto product = attribute(node / "idProduct", 8);
            if (hex4(vendor) && hex4(product))
                return Device{node.filename(), vendor + ":" + product, attribute(node / "serial"), false};
        }
        node = node.parent_path();
    }
    return {};
}

std::string readLink(const fs::path& path) {
    std::array<char, 4097> buffer{};
    const auto length = readlink(path.c_str(), buffer.data(), buffer.size());
    if (length < 0 || static_cast<std::size_t>(length) >= buffer.size()) return {};
    return std::string(buffer.data(), static_cast<std::size_t>(length));
}

Process inspectProcess(int pid) {
    Process process{};
    process.pid = pid;
    if (pid <= 0) return process;
    const auto proc = fs::path("/proc") / std::to_string(pid);
    process.start = parseStartTime(read(proc / "stat", 4096));
    if (!process.start) return process;
    process.uid = realUid(proc);
    process.program = attribute(proc / "comm", 256);
    process.exe = readLink(proc / "exe");
    if (process.uid) {
        std::array<char, 16384> buffer{};
        passwd entry{};
        passwd* found = nullptr;
        if (getpwuid_r(*process.uid, &entry, buffer.data(), buffer.size(), &found) == 0 && found)
            process.username = entry.pw_name;
    }
    if (parseStartTime(read(proc / "stat", 4096)) != process.start) return Process{pid, {}, {}, {}, {}, {}};
    return process;
}

std::optional<std::uint64_t> processStart(int pid) {
    if (pid <= 0) return {};
    return parseStartTime(read(fs::path("/proc") / std::to_string(pid) / "stat", 4096));
}

bool processGone(int pid, std::uint64_t start) {
    if (pid <= 0) return false;
    const auto path = fs::path("/proc") / std::to_string(pid) / "stat";
    int opened;
    do {
        opened = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    } while (opened < 0 && errno == EINTR);
    if (opened < 0) return errno == ENOENT || errno == ESRCH;
    const Fd fd(opened);

    std::array<char, 4096> bytes{};
    ssize_t length;
    do {
        length = ::read(fd.get(), bytes.data(), bytes.size());
    } while (length < 0 && errno == EINTR);
    if (length < 0) return errno == ESRCH;
    // A complete stat line ends with a newline. A truncated snapshot is inconclusive.
    if (length == 0 || static_cast<std::size_t>(length) >= bytes.size() || bytes[length - 1] != '\n') return false;
    const auto observed = parseStartTime(std::string(bytes.data(), static_cast<std::size_t>(length)));
    return observed && *observed != start;
}

namespace {
std::optional<Source> findHomeFile(const Process& process, bool writable) {
    if (!process.start || process.uid.value_or(0) < 1000 || process.username.empty()) return {};
    const auto proc = fs::path("/proc") / std::to_string(process.pid);
    std::error_code error;
    std::optional<Source> result;
    unsigned scanned = 0;
    for (auto fd = fs::directory_iterator(proc / "fd", error); !error && fd != fs::directory_iterator(); fd.increment(error)) {
        if (++scanned > 4096) return {};
        const auto path = readLink(fd->path());
        if (!inUserArea(process, path) || hiddenDirectory(path)) continue;
        const auto mode = accessMode(proc / "fdinfo" / fd->path().filename());
        if (writable ? mode != O_WRONLY && mode != O_RDWR : mode != O_RDONLY) continue;
        struct stat attr{};
        if (stat(fd->path().c_str(), &attr) != 0 || !S_ISREG(attr.st_mode) || attr.st_size < 0 || readLink(fd->path()) != path)
            continue;
        if (path.compare(0, 6, "/home/") != 0) {
            struct stat home{};
            if (stat("/home", &home) != 0 || attr.st_dev != home.st_dev) continue;
        }
        if (result && result->path != path) return {};
        result = Source{path, static_cast<Bytes>(attr.st_size)};
    }
    if (error || parseStartTime(read(proc / "stat", 4096)) != process.start) return {};
    return result;
}
} // namespace

std::optional<Source> findSource(const Process& process) {
    return findHomeFile(process, false);
}

std::optional<Source> findDestination(const Process& process) {
    return findHomeFile(process, true);
}

} // namespace monitor
