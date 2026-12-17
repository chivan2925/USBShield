#pragma once

#include <cstdint>
#include <functional>
#include <list>
#include <map>
#include <optional>
#include <string>
#include <tuple>
#include <vector>

namespace monitor {

using Seconds = std::int64_t;
using Bytes = std::uint64_t;

struct Device {
    std::string port;
    std::string vidPid;
    std::string serial;
    bool ambiguous = false;
};

struct Process {
    int pid = 0;
    std::optional<std::uint64_t> start;
    std::optional<unsigned> uid;
    std::string username;
    std::string program;
    std::string exe;
};

struct Record {
    std::string type;
    std::string operation;
    std::string direction;
    std::string evidence;
    std::string state;
    std::string cause;
    std::string transferId;
    std::string usbPath;
    std::string previousUsbPath;
    std::string homePath;
    std::string fileName;
    std::optional<Bytes> size;
    std::optional<Bytes> sourceSize;
    Process actor;
    std::string groupId;
    unsigned fileCount = 0;
    std::string timestamp;
    Device device;
};

struct LiveItem {
    Record record;
    std::string updatedAt;
};

enum class Kind { open, execute, modify, closeRead, closeWrite, create, remove, movedFrom, movedTo, homeClose };

struct Source {
    std::string path;
    Bytes size;
};

struct Event {
    Kind kind = Kind::open;
    Seconds now = 0;
    std::string timestamp;
    std::string volume;
    std::string handle;
    std::string path;
    std::optional<Bytes> size;
    std::optional<Source> source;
    Process process;
    Device device;
    bool directory = false;
};

std::optional<std::uint64_t> parseStartTime(const std::string& stat);
bool enabledFlag(std::optional<bool> current, std::optional<bool> saved);
bool inUserArea(const Process& process, const std::string& path);
bool hiddenDirectory(const std::string& path);

class Core {
public:
    using Sink = std::function<bool(const Record&)>;
    using Id = std::function<std::string()>;
    using Gone = std::function<bool(int pid, std::uint64_t start)>;

    using Destination = std::function<std::optional<Source>(const Process&)>;

    Core(Sink sink, Id id, Gone gone);
    void handle(const Event& event);
    void advance(Seconds now);
    std::vector<LiveItem> sampleLive(Seconds now, const std::string& timestamp, const Destination& destination);
    bool watchesHome(Seconds now) const;
    bool matchesHomePid(int pid, Seconds now) const;
    std::optional<Process> homeProcess(int pid, std::uint64_t start, Seconds now) const;
    std::optional<Process> cachedProcess(int pid, std::uint64_t start) const;
    std::optional<Process> exitedProcess(int pid, Seconds now) const;
    void markVolumeAmbiguous(const std::string& volume);
    void removeVolume(const std::string& volume, Seconds now, const std::string& timestamp);
    void overflow(bool home, Seconds now, const std::string& timestamp);
    void disable(Seconds now, const std::string& timestamp);

private:
    using ProcessKey = std::tuple<int, bool, std::uint64_t>;
    using FileKey = std::pair<std::string, std::string>;
    using ActivityKey = std::pair<ProcessKey, FileKey>;
    using GroupKey = std::tuple<ProcessKey, std::string, std::string, std::string, std::string>;
    struct ProcessEntry {
        Process actor;
        std::map<FileKey, Seconds> executions;
        std::map<FileKey, Seconds> reads;
        Seconds lastUsb;
        std::list<ProcessKey>::iterator recency;
    };
    struct Read {
        Record record;
        Seconds until;
        std::optional<Seconds> reportAt;
    };
    struct Transfer {
        Record record;
        Seconds lastActivity;
        std::optional<Seconds> closedAt;
        std::optional<GroupKey> group;
        std::string startedAt{};
    };
    struct OpenRead {
        LiveItem live;
        Seconds openedAt;
        unsigned misses = 0;
        bool grew = false;
    };
    struct Group {
        Record record;
        Seconds until;
        unsigned active;
    };

    ProcessKey processKey(const Process& process, Seconds now);
    bool mergeUnknownClose(const FileKey& file, const Event& event);
    static void applyWrite(Transfer& transfer, const Event& event);
    void evictLeastRecentProcess();
    bool continuesExecution(const Event& event, const FileKey& file, const ProcessEntry* process) const;
    ProcessEntry* latestProcess(int pid);
    bool tracksRead(const ProcessKey& process) const;
    void emitRead(Record record);
    void observeRead(const ActivityKey& key, Record record, Seconds now);
    void observeWrite(const ActivityKey& key, const Event& event, const Process& actor);
    void observeHome(const ActivityKey& key, const Event& event, const Process& actor);
    void directoryEvent(const ActivityKey& key, const Event& event);
    void finish(Transfer transfer, const std::string& state, const std::string& cause,
                const std::string& timestamp, Seconds now);
    void finishClosed(Transfer transfer);
    void closeVolume(const std::optional<std::string>& volume, const std::string& state, const std::string& cause,
                     const std::string& timestamp, Seconds now);
    std::optional<GroupKey> assignGroup(const ProcessKey& process, const Event& event, Record& record);

    Sink sink_;
    Id id_;
    Gone gone_;
    std::uint64_t unknown_ = 0;
    std::size_t cachedHandles_ = 0;
    std::map<ProcessKey, ProcessEntry> processes_;
    std::list<ProcessKey> recent_;
    std::map<ActivityKey, Read> reads_;
    std::map<ActivityKey, OpenRead> openReads_;
    std::map<ActivityKey, Event> homeWrites_;
    std::map<ActivityKey, Transfer> transfers_;
    std::map<FileKey, Event> moves_;
    std::map<GroupKey, Group> groups_;
};

} // namespace monitor
