#include "core.hpp"
#include "fanotify-records.hpp"
#include "file-descriptor.hpp"
#include "kernel-evidence.hpp"
#include "queue.hpp"

#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <csignal>
#include <cstring>
#include <ctime>
#include <fcntl.h>
#include <iostream>
#include <new>
#include <poll.h>
#include <pwd.h>
#include <stdexcept>
#include <sys/fanotify.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/statfs.h>

namespace {
using namespace monitor;
namespace fs = std::filesystem;
using Fsid = std::array<int, 2>;

constexpr auto root = "/var/lib/usbshield-file-monitor";
constexpr auto runtime = "/run/usbshield-file-monitor";
constexpr std::uint64_t dirMask = FAN_CREATE | FAN_DELETE | FAN_MOVED_FROM | FAN_MOVED_TO | FAN_ONDIR;
constexpr std::uint64_t fileMask = FAN_OPEN | FAN_OPEN_EXEC | FAN_MODIFY | FAN_CLOSE_WRITE | FAN_CLOSE_NOWRITE;
constexpr std::uint64_t homeMask = FAN_CLOSE_WRITE;
volatile std::sig_atomic_t stopping = 0;

void stop(int) { stopping = 1; }

Seconds seconds() {
    return std::chrono::duration_cast<std::chrono::seconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

std::string timestamp() {
    const auto now = std::time(nullptr);
    std::tm utc{};
    gmtime_r(&now, &utc);
    char result[32]{};
    if (!std::strftime(result, sizeof(result), "%Y-%m-%dT%H:%M:%SZ", &utc)) throw std::runtime_error("time");
    return result;
}

void validateDirectory(const fs::path& path, gid_t group, mode_t mode) {
    struct stat info{};
    if (lstat(path.c_str(), &info) || !S_ISDIR(info.st_mode) || info.st_uid != 0 || info.st_gid != group ||
        (info.st_mode & 07777) != mode) throw std::runtime_error("state-permissions");
}

unsigned validateTree() {
    const auto agent = getpwnam("usbshield");
    if (!agent) throw std::runtime_error("service-user");
    const auto uid = agent->pw_uid;
    const auto gid = agent->pw_gid;
    validateDirectory(root, gid, 0750);
    validateDirectory(fs::path(root) / "queue", gid, 0750);
    validateDirectory(fs::path(root) / "agent", gid, 0770);
    validateDirectory(fs::path(root) / "state", 0, 0700);
    return uid;
}

Fd group(unsigned flags) {
    return Fd(fanotify_init(FAN_CLASS_NOTIF | FAN_CLOEXEC | FAN_NONBLOCK | flags, O_RDONLY | O_CLOEXEC));
}

std::vector<Mount> readMounts(int fd) {
    if (lseek(fd, 0, SEEK_SET) == -1) throw std::runtime_error("mountinfo-seek");
    std::array<char, 16384> bytes{};
    std::string text;
    for (;;) {
        const auto readBytes = read(fd, bytes.data(), bytes.size());
        if (readBytes < 0 && errno == EINTR) continue;
        if (readBytes < 0) throw std::runtime_error("mountinfo-read");
        if (!readBytes) return parseMounts(text);
        text.append(bytes.data(), static_cast<std::size_t>(readBytes));
        if (text.size() > 1024 * 1024) throw std::runtime_error("mountinfo-size");
    }
}

Fd openMount(const Mount& mount) {
    Fd fd(open(mount.path.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    struct statx info{};
    if (!fd || statx(fd.get(), "", AT_EMPTY_PATH, STATX_MNT_ID, &info) ||
        !(info.stx_mask & STATX_MNT_ID) || info.stx_mnt_id != mount.id) return Fd();
    return fd;
}

struct Watched {
    Mount mount;
    Device device;
    Fsid fsid;
};

// USB failures are ordered by how far the notice reached in dispatch.
Fd openHomeFilesystem() {
    struct stat rootInfo{}, homeInfo{};
    const bool sharesRoot = stat("/", &rootInfo) == 0 && stat("/home", &homeInfo) == 0
                            && rootInfo.st_dev == homeInfo.st_dev;
    return Fd(open(sharesRoot ? "/" : "/home", O_RDONLY | O_DIRECTORY | O_CLOEXEC));
}

enum class DispatchResult { fsidMismatch, openMountFailed, missingName, pathFailed, mountPrefixMismatch, outsideHome, matched };

struct Diagnostics {
    std::uint64_t noticesFiles = 0;
    std::uint64_t noticesDirs = 0;
    std::uint64_t noticesHome = 0;
    std::uint64_t mountsMarked = 0;
    std::uint64_t droppedNoFid = 0;
    std::uint64_t droppedFsidMismatch = 0;
    std::uint64_t droppedOpenMount = 0;
    std::uint64_t droppedNoName = 0;
    std::uint64_t droppedPath = 0;
    std::uint64_t droppedMountPrefix = 0;
    std::uint64_t noticesToCore = 0;
    int firstOpenByHandleErrno = 0;
};

std::string key(const Fsid& fsid) {
    return std::to_string(fsid[0]) + ":" + std::to_string(fsid[1]);
}

std::optional<Bytes> fileSize(int fd) {
    struct stat info{};
    if (fstat(fd, &info) || !S_ISREG(info.st_mode) || info.st_size < 0) return {};
    return static_cast<Bytes>(info.st_size);
}

Fd openHandle(int fd, const Handle& value, int& firstError) {
    if (value.bytes.size() > MAX_HANDLE_SZ) return Fd();
    alignas(file_handle) std::array<unsigned char, sizeof(file_handle) + MAX_HANDLE_SZ> storage{};
    auto* handle = new (storage.data()) file_handle{};
    handle->handle_bytes = static_cast<unsigned>(value.bytes.size());
    handle->handle_type = value.type;
    std::memcpy(handle->f_handle, value.bytes.data(), value.bytes.size());
    const auto opened = open_by_handle_at(fd, handle, O_PATH | O_CLOEXEC);
    if (opened < 0 && firstError == 0) firstError = errno;
    return Fd(opened);
}

std::optional<std::string> pathFromHandle(int mount, const Handle& handle, int& firstError) {
    const auto opened = openHandle(mount, handle, firstError);
    if (!opened) return {};
    auto path = readLink(fs::path("/proc/self/fd") / std::to_string(opened.get()));
    if (path.empty() || path.front() != '/' || (path.size() >= 10 && path.substr(path.size() - 10) == " (deleted)")) return {};
    return path;
}

std::optional<std::string> pathFor(int mount, const NamedHandle& named, int& firstError) {
    if (named.name.empty() || named.name == "." || named.name == ".." || named.name.find('/') != std::string::npos) return {};
    auto path = pathFromHandle(mount, named.directory, firstError);
    if (!path) return {};
    if (path->back() != '/') *path += '/';
    *path += named.name;
    return path;
}

std::string handleKey(const Handle& handle) {
    return std::to_string(handle.type) + ':' + handle.bytes;
}

class Monitor {
public:
    Monitor() : uid_(validateTree()), lock_(open((fs::path(root) / "queue").c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC)),
                queue_(checkedQueue(), {}, timestamp()),
                core_([this](const Record& record) { return queue_.append(record); }, uuid, processGone),
                mountInfo_(open("/proc/self/mountinfo", O_RDONLY | O_CLOEXEC)) {
        if (!mountInfo_) throw std::runtime_error("mountinfo-open");
    }

    void run() {
        while (!stopping) {
            const auto now = seconds();
            const auto time = timestamp();
            flags(now, time);
            if (enabled_) {
                if (lastRefresh_ != now) refreshMounts(now, time);
                if (core_.watchesHome(now)) markHome();
                else closeHome();
            }
            std::array<pollfd, 4> polls{{
                {mountInfo_.get(), POLLPRI, 0}, {files_.get(), POLLIN, 0},
                {dirs_.get(), POLLIN, 0}, {home_.get(), POLLIN, 0}
            }};
            if (poll(polls.data(), polls.size(), 200) < 0 && errno != EINTR) throw std::runtime_error("poll");
            const auto observed = seconds();
            const auto wall = timestamp();
            if (polls[0].revents && enabled_) refreshMounts(observed, wall);
            if (polls[1].revents & POLLIN) {
                batch(files_.get(), false, observed, wall, diagnostics_.noticesFiles);
                if (core_.watchesHome(observed)) markHome();
            }
            if (polls[2].revents & POLLIN) batch(dirs_.get(), false, observed, wall, diagnostics_.noticesDirs);
            if (polls[3].revents & POLLIN) batch(home_.get(), true, observed, wall, diagnostics_.noticesHome);
            core_.advance(observed);
            if (lastLiveTick_ != observed) publishLive(observed, wall);
        }
        std::cerr << "file-monitor stopped: home_events=" << homeEvents_ << " home_mark_errors=" << homeFailures_
                  << " live_errors=" << liveErrors_
                  << " bad_agent_fields=" << invalid_ << " malformed_notices=" << malformedNotices_
                  << " notices_files=" << diagnostics_.noticesFiles << " notices_dirs=" << diagnostics_.noticesDirs
                  << " notices_home=" << diagnostics_.noticesHome << " mounts_marked=" << diagnostics_.mountsMarked
                  << " dropped_no_fid=" << diagnostics_.droppedNoFid << " dropped_fsid_mismatch=" << diagnostics_.droppedFsidMismatch
                  << " dropped_open_mount=" << diagnostics_.droppedOpenMount << " dropped_no_name=" << diagnostics_.droppedNoName
                  << " dropped_path=" << diagnostics_.droppedPath << " dropped_mount_prefix=" << diagnostics_.droppedMountPrefix
                  << " notices_to_core=" << diagnostics_.noticesToCore
                  << " first_open_by_handle_at_errno=" << diagnostics_.firstOpenByHandleErrno << '\n';
    }

private:
    void publishLive(Seconds now, const std::string& time) {
        lastLiveTick_ = now;
        const auto items = encodeLiveItems(enabled_ ? core_.sampleLive(now, time, findDestination) : std::vector<LiveItem>{});
        if (items == lastLiveItems_) return;
        const Fd directory(open(runtime, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC));
        if (!directory) {
            ++liveErrors_;
            return;
        }
        const auto stamp = std::chrono::duration_cast<std::chrono::microseconds>(
            std::chrono::system_clock::now().time_since_epoch()).count();
        const auto generation = std::max(lastGeneration_ + 1, stamp);
        const auto payload = "{\"schema\":1,\"generation\":" + std::to_string(generation) + ",\"items\":" + items + "}\n";
        const auto temporary = "live." + uuid() + ".tmp";
        const Fd output(openat(directory.get(), temporary.c_str(),
                              O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0640));
        if (!output) {
            ++liveErrors_;
            return;
        }
        try {
            writeFully(output.get(), payload.data(), payload.size());
            if (renameat(directory.get(), temporary.c_str(), directory.get(), "live.json") != 0)
                throw std::runtime_error("rename live snapshot");
            lastGeneration_ = generation;
            lastLiveItems_ = items;
        } catch (const std::exception&) {
            unlinkat(directory.get(), temporary.c_str(), 0);
            ++liveErrors_;
        }
    }

    fs::path checkedQueue() const {
        if (!lock_ || flock(lock_.get(), LOCK_EX | LOCK_NB)) throw std::runtime_error("queue-lock");
        return fs::path(root) / "queue";
    }

    void flags(Seconds now, const std::string& time) {
        if (lastFlags_ == now) return;
        lastFlags_ = now;
        const auto base = fs::path(root);
        const auto enabledFile = base / "agent/enabled";
        const auto cursorFile = base / "agent/cursor";
        const auto savedFile = base / "state/enabled";
        const auto enabled = readAgentText(enabledFile, uid_);
        const auto decision = enabled ? parseFlag(*enabled) : std::nullopt;
        if (!decision && present(enabledFile)) ++invalid_;
        const auto last = readAgentText(savedFile, 0);
        const auto saved = last ? parseFlag(*last) : std::nullopt;
        const auto cursor = readAgentText(cursorFile, uid_);
        if (const auto parsed = cursor ? parseCursor(*cursor) : std::nullopt) queue_.prune(*parsed);
        else if (present(cursorFile)) ++invalid_;
        const bool next = enabledFlag(decision, saved);
        if (decision && decision != saved) saveFlag(savedFile, *decision);
        if (enabled_ && !next) {
            core_.disable(now, time);
            dirs_.reset();
            files_.reset();
            closeHome();
            usb_.clear();
            unsupported_.clear();
        }
        if (!enabled_ && next) {
            dirs_ = group(FAN_REPORT_DFID_NAME_TARGET);
            files_ = group(FAN_REPORT_DFID_NAME | FAN_REPORT_FID);
            if (!dirs_ || !files_) throw std::runtime_error("fanotify-init");
        }
        enabled_ = next;
    }

    static bool present(const fs::path& path) {
        struct stat info{};
        return lstat(path.c_str(), &info) == 0;
    }

    void unsupported(const Mount& mount, const Device& device, const char* operation, const std::string& time) {
        if (!unsupported_.insert(mount.id).second) return;
        Record record{};
        record.type = "UNSUPPORTED";
        record.operation = operation;
        record.device = device;
        record.timestamp = time;
        queue_.append(record);
    }

    bool markUsb(const Mount& mount, int fd) {
        constexpr auto add = FAN_MARK_ADD | FAN_MARK_FILESYSTEM;
        if (fanotify_mark(dirs_.get(), add, dirMask, fd, ".") != 0) return false;
        if (fanotify_mark(files_.get(), add, fileMask, fd, ".") == 0) return true;

        // The first mark belongs to the superblock, so don't remove it if
        // another mount of the same device is already being watched.
        const bool shared = std::any_of(usb_.begin(), usb_.end(), [&](const auto& entry) {
            return entry.second.mount.majorMinor == mount.majorMinor;
        });
        if (!shared) fanotify_mark(dirs_.get(), FAN_MARK_REMOVE | FAN_MARK_FILESYSTEM, dirMask, fd, ".");
        return false;
    }

    void refreshMounts(Seconds now, const std::string& time) {
        lastRefresh_ = now;
        auto mounts = readMounts(mountInfo_.get());
        std::set<std::uint64_t> presentMounts;
        for (const auto& mount : mounts) {
            const auto device = usbDevice(mount, "/sys");
            if (!device) continue;
            presentMounts.insert(mount.id);
            if (unsupported_.count(mount.id)) continue;
            if (mount.filesystem != "ntfs3") {
                unsupported(mount, *device, "UNSUPPORTED_FILESYSTEM", time);
                continue;
            }
            if (usb_.find(mount.id) != usb_.end()) continue;
            auto fd = openMount(mount);
            struct statfs info{};
            if (!fd || fstatfs(fd.get(), &info)) continue;
            if (!markUsb(mount, fd.get())) {
                unsupported(mount, *device, "UNSUPPORTED_FANOTIFY_MARK", time);
                continue;
            }
            ++diagnostics_.mountsMarked;
            const Fsid id{info.f_fsid.__val[0], info.f_fsid.__val[1]};
            if (std::any_of(usb_.begin(), usb_.end(), [&](const auto& entry) { return entry.second.fsid == id; }))
                core_.markVolumeAmbiguous(key(id));
            usb_.emplace(mount.id, Watched{mount, *device, id});
        }
        for (auto item = usb_.begin(); item != usb_.end();) {
            if (presentMounts.count(item->first)) { ++item; continue; }
            core_.removeVolume(key(item->second.fsid), now, time);
            item = usb_.erase(item);
        }
        for (auto mark = unsupported_.begin(); mark != unsupported_.end();) {
            if (presentMounts.count(*mark)) ++mark;
            else mark = unsupported_.erase(mark);
        }
    }

    void markHome() {
        if (home_) return;
        auto monitor = group(FAN_REPORT_DFID_NAME | FAN_REPORT_FID);
        if (!monitor || fanotify_mark(monitor.get(), FAN_MARK_ADD | FAN_MARK_FILESYSTEM, homeMask, AT_FDCWD, "/home") != 0) {
            ++homeFailures_;
            return;
        }
        home_ = std::move(monitor);
    }

    void closeHome() {
        if (!home_) return;
        home_.reset();
        std::cerr << "file-monitor home_mark_removed home_events=" << homeEvents_ << '\n';
    }

    void countDrop(DispatchResult result) {
        switch (result) {
        case DispatchResult::fsidMismatch: ++diagnostics_.droppedFsidMismatch; break;
        case DispatchResult::openMountFailed: ++diagnostics_.droppedOpenMount; break;
        case DispatchResult::missingName: ++diagnostics_.droppedNoName; break;
        case DispatchResult::pathFailed: ++diagnostics_.droppedPath; break;
        case DispatchResult::mountPrefixMismatch: ++diagnostics_.droppedMountPrefix; break;
        case DispatchResult::outsideHome:
        case DispatchResult::matched: break;
        }
    }

    void batch(int fd, bool home, Seconds now, const std::string& time, std::uint64_t& received) {
        std::array<char, 65536> bytes{};
        const auto length = read(fd, bytes.data(), bytes.size());
        if (length < 0 && (errno == EAGAIN || errno == EINTR)) return;
        if (length <= 0) throw std::runtime_error("fanotify-read");
        const auto events = parseNotices(std::string_view(bytes.data(), static_cast<std::size_t>(length)));
        received += events.notices.size();
        malformedNotices_ += events.malformed;
        BatchMounts mounts;
        for (const auto& notice : events.notices) {
            if (notice.mask & FAN_Q_OVERFLOW) {
                core_.overflow(home, now, time);
                std::cerr << "file-monitor overflow scope=" << (home ? "home" : "usb") << '\n';
                continue;
            }
            if (notice.pid == getpid()) continue;
            if (!notice.file) {
                ++diagnostics_.droppedNoFid;
                continue;
            }
            if (home) {
                ++homeEvents_;
                if (!core_.matchesHomePid(notice.pid, now)) continue;
                const auto start = processStart(notice.pid);
                const auto actor = start ? core_.homeProcess(notice.pid, *start, now) : core_.exitedProcess(notice.pid, now);
                if (!actor) continue;
                if (!notice.name) {
                    ++diagnostics_.droppedNoName;
                    continue;
                }
                const auto& rootFd = mounts.home(openHomeFilesystem);
                if (rootFd) countDrop(process(notice, &*notice.name, rootFd.get(), nullptr, now, time, &*actor));
                continue;
            }
            const auto fsid = notice.file->fsid;
            auto result = DispatchResult::fsidMismatch;
            for (auto& [id, volume] : usb_) {
                if (volume.fsid != fsid) continue;
                const auto& mount = mounts.usb(id, [&] { return openMount(volume.mount); });
                if (!mount) {
                    result = std::max(result, DispatchResult::openMountFailed);
                    continue;
                }
                const auto& named = notice.newName ? notice.newName : notice.name;
                if (!named && !canResolveUnnamedPath(notice)) {
                    result = std::max(result, DispatchResult::missingName);
                    continue;
                }
                result = std::max(result, process(notice, named ? &*named : nullptr, mount.get(), &volume, now, time, nullptr));
                if (result == DispatchResult::matched) break;
            }
            countDrop(result);
        }
    }

    DispatchResult process(const Notice& notice, const NamedHandle* named, int mount, const Watched* volume,
                           Seconds now, const std::string& time, const Process* homeActor) {
        const bool home = homeActor != nullptr;
        auto& firstError = diagnostics_.firstOpenByHandleErrno;
        auto path = named ? pathFor(mount, *named, firstError) : pathFromHandle(mount, *notice.file, firstError);
        if (!path) return DispatchResult::pathFailed;
        Event event{};
        event.now = now;
        event.timestamp = time;
        event.handle = handleKey(*notice.file);
        event.volume = key(notice.file->fsid);
        event.directory = notice.mask & FAN_ONDIR;
        if (home) {
            event.process = *homeActor;
            if (!inUserArea(event.process, *path)) return DispatchResult::outsideHome;
        } else {
            const auto prefix = volume->mount.path + "/";
            if (path->compare(0, prefix.size(), prefix) != 0) return DispatchResult::mountPrefixMismatch;
            path->erase(0, prefix.size());
            const auto start = processStart(notice.pid);
            auto cached = start ? core_.cachedProcess(notice.pid, *start) : std::nullopt;
            if (!start && (notice.mask & FAN_CLOSE_NOWRITE) && !(notice.mask & (FAN_CLOSE_WRITE | FAN_MODIFY))) {
                cached = core_.exitedProcess(notice.pid, now);
            }
            event.process = cached ? *cached : inspectProcess(notice.pid);
            event.device = volume->device;
            event.device.ambiguous = std::count_if(usb_.begin(), usb_.end(), [&](const auto& value) {
                return value.second.fsid == volume->fsid;
            }) > 1;
        }
        event.path = std::move(*path);
        if (home || notice.mask & (FAN_OPEN | FAN_CLOSE_NOWRITE | FAN_CLOSE_WRITE | FAN_MODIFY)) {
            const auto file = openHandle(mount, *notice.file, diagnostics_.firstOpenByHandleErrno);
            if (file) event.size = fileSize(file.get());
        }
        if (!home && notice.mask & FAN_MODIFY) event.source = findSource(event.process);
        const std::pair<std::uint64_t, Kind> actions[]{
            {FAN_OPEN_EXEC, Kind::execute}, {FAN_OPEN, Kind::open}, {FAN_MODIFY, Kind::modify},
            {FAN_CLOSE_NOWRITE, Kind::closeRead}, {FAN_CLOSE_WRITE, home ? Kind::homeClose : Kind::closeWrite},
            {FAN_CREATE, Kind::create}, {FAN_DELETE, Kind::remove}, {FAN_MOVED_FROM, Kind::movedFrom},
            {FAN_MOVED_TO | FAN_RENAME, Kind::movedTo}
        };
        bool forwarded = false;
        for (const auto& [mask, kind] : actions) {
            if (notice.mask & mask) {
                event.kind = kind;
                core_.handle(event);
                forwarded = true;
            }
        }
        if (forwarded) ++diagnostics_.noticesToCore;
        return DispatchResult::matched;
    }

    unsigned uid_;
    Fd lock_;
    Queue queue_;
    Core core_;
    Fd mountInfo_;
    Fd dirs_, files_, home_;
    std::map<std::uint64_t, Watched> usb_;
    std::set<std::uint64_t> unsupported_;
    Seconds lastFlags_ = -1;
    Seconds lastLiveTick_ = -1;
    std::int64_t lastGeneration_ = 0;
    std::string lastLiveItems_;
    unsigned liveErrors_ = 0;
    Seconds lastRefresh_ = -1;
    bool enabled_ = false;
    unsigned invalid_ = 0;
    unsigned homeEvents_ = 0;
    unsigned homeFailures_ = 0;
    std::size_t malformedNotices_ = 0;
    Diagnostics diagnostics_;
};
} // namespace

int main() {
    std::signal(SIGINT, stop);
    std::signal(SIGTERM, stop);
    try {
        Monitor().run();
    } catch (const std::exception&) {
        std::cerr << "file-monitor stopped by an initialization or I/O error: errno=" << errno << '\n';
        return 1;
    }
}
