#include "core.hpp"

#include <algorithm>
#include <cstdlib>
#include <iostream>
#include <stdexcept>
#include <vector>

using namespace monitor;

namespace {

void check(bool condition, const char* description) {
    if (!condition) throw std::runtime_error(description);
}

struct Test {
    std::vector<Record> output;
    std::vector<std::pair<int, std::uint64_t>> goneCalls;
    unsigned nextId = 0;
    Core core;

    explicit Test(Core::Gone gone = [](int, std::uint64_t) { return false; })
        : core([this](const Record& record) { output.push_back(record); return true; },
               [this] { return std::to_string(++nextId); },
               [this, gone = std::move(gone)](int pid, std::uint64_t start) {
                   goneCalls.emplace_back(pid, start);
                   return gone(pid, start);
               }) {}

    Event event(Kind kind, Seconds now, std::string path = "foo", std::string handle = "fid") {
        Event result{};
        result.kind = kind;
        result.now = now;
        result.timestamp = "2026-12-07T00:00:00Z";
        result.volume = "volume";
        result.handle = std::move(handle);
        result.path = std::move(path);
        result.process = {42, 1, 1000, "tester", "cp", "/usr/bin/cp"};
        return result;
    }
};

Event closeWithoutStart(Event write, Seconds now) {
    write.kind = Kind::closeWrite;
    write.now = now;
    write.process.start.reset();
    write.source.reset();
    write.size = 128;
    return write;
}

Event knownWriter(Test& test) {
    auto write = test.event(Kind::modify, 1, "copy", "same-file");
    write.source = Source{"/home/tester/known-source", 128};
    return write;
}

void execAndRead() {
    Test test;
    test.core.handle(test.event(Kind::execute, 0));
    test.core.handle(test.event(Kind::open, 0));
    test.core.handle(test.event(Kind::open, 1));
    test.core.handle(test.event(Kind::closeRead, 65));
    auto reaped = test.event(Kind::closeRead, 66);
    reaped.process.start.reset();
    test.core.handle(reaped);
    test.core.advance(72);
    check(test.output.size() == 1 && test.output[0].direction == "EXEC", "shebang and late close are one EXEC");

    auto next = test.event(Kind::execute, 75);
    next.process.start = 2;
    next.process.username = "next";
    test.core.handle(next);
    check(test.output.size() == 2 && test.output[1].actor.username == "next", "reused PID gets a new EXEC");
    auto gone = test.event(Kind::execute, 76);
    gone.process.start.reset();
    test.core.handle(gone);
    test.core.handle(gone);
    check(test.output.size() == 4 && test.output[2].actor.username.empty() && test.output[3].actor.program.empty(),
          "reaped EXECs are distinct and carry no cached identity");

    auto newest = test.event(Kind::execute, 77, "other", "other");
    newest.process.start = 3;
    test.core.handle(newest);
    auto noMatch = test.event(Kind::closeRead, 78);
    noMatch.process.start.reset();
    test.core.handle(noMatch);
    test.core.advance(84);
    check(test.output.size() == 6 && test.output.back().direction == "READ",
          "reaped close cannot reuse an older EXEC when newest PID entry differs");

    auto interpreted = test.event(Kind::closeRead, 90, "script", "script");
    test.core.handle(interpreted);
    test.core.advance(96);
    test.core.handle(interpreted);
    test.core.advance(100);
    check(test.output.size() == 7 && test.output.back().direction == "READ", "script read is coalesced");
}

void recoversOnlyTheRecentExitedReaderForACopy() {
    bool gone = false;
    Test test([&](int, std::uint64_t) { return gone; });
    auto open = test.event(Kind::open, 1, "reaped-copy", "usb-fid");
    open.size = 64;
    test.core.handle(open);
    check(!test.core.exitedProcess(42, 2), "a live cached process is not an exited reader");
    gone = true;
    auto actor = test.core.exitedProcess(42, 2);
    check(actor && actor->start == open.process.start && actor->username == "tester",
          "an exited reader retains the verified process generation");

    auto home = test.event(Kind::homeClose, 2, "/home/tester/reaped-copy", "home-fid");
    home.process = *actor;
    home.size = 64;
    test.core.handle(home);
    open.kind = Kind::closeRead;
    open.now = 2;
    open.process = *test.core.exitedProcess(42, 2);
    test.core.handle(open);
    test.core.advance(12);
    check(test.output.size() == 1 && test.output.front().operation == "COPY" &&
          test.output.front().direction == "USB_TO_HOST", "exited close events produce exactly one incoming copy");
    check(!test.core.exitedProcess(42, 8), "no stale attribution after copy window without a tracked read");

    auto system = test.event(Kind::open, 12, "fixture", "system-fid");
    system.process = {54, 1, 999, "fixture", "cp", "/usr/bin/cp"};
    test.core.handle(system);
    check(!test.core.exitedProcess(54, 13), "system users cannot recover exited readers");

    open.kind = Kind::open;
    open.now = 13;
    open.process.start = 2;
    test.core.handle(open);
    auto unknown = open;
    unknown.now = 14;
    unknown.process.start.reset();
    test.core.handle(unknown);
    const auto tracked = test.core.exitedProcess(42, 20);
    check(tracked && tracked->start == 2, "a tracked read uses the newest known generation beyond the copy window");
}

void incoming() {
    Test test;
    auto read = test.event(Kind::closeRead, 1, "photo.png");
    read.size = 64;
    test.core.handle(read);
    check(test.core.watchesHome(2) && test.core.matchesHomePid(42, 2), "only recent USB PID needs home resolution");
    check(!test.core.matchesHomePid(54, 2), "other PID ignored before path resolution");
    check(test.core.homeProcess(42, 1, 2).has_value() && !test.core.homeProcess(42, 6, 2) &&
          !test.core.homeProcess(42, 1, 7), "before resolving home, require current identity and recent USB activity");
    auto root = test.event(Kind::open, 2);
    root.process = {54, 1, 0, "root", "cp", "/usr/bin/cp"};
    test.core.handle(root);
    check(!test.core.homeProcess(54, 1, 2), "a system user cannot trigger home path resolution");
    auto home = test.event(Kind::homeClose, 2, "/home/tester/.cache/thumbnails/thumb.png");
    home.size = 64;
    test.core.handle(home);
    home.path = "/home/tester/.local/share/recently-used.xbel";
    test.core.handle(home);
    home.path = "/home/tester/photo (copy).png";
    home.process.start = 6;
    test.core.handle(home);
    check(test.output.empty(), "hidden directories and reused PIDs cannot be inferred");
    home.process.start = 1;
    test.core.handle(home);
    check(test.output.size() == 1 && test.output.back().direction == "USB_TO_HOST"
          && test.output.back().evidence == "INFERRED", "size match permits renamed destination");
    check(!test.core.watchesHome(13), "inactive home mark expires");

    auto different = test.event(Kind::closeRead, 22, "other", "other");
    test.core.handle(different);
    home.now = 23;
    home.path = "/etc/other";
    test.core.handle(home);
    test.core.advance(29);
    check(test.output.back().direction == "READ", "outside home records only READ");
}


void infersCopiesInTheAllowedUserAreas() {
    for (const auto* path : {"/tmp/x", "/var/tmp/x", "/tmp/.cache/x", "/var/tmp/.x/y", "/etc/x"}) {
        Test test;
        auto read = test.event(Kind::closeRead, 1, "x", "usb-fid");
        read.size = 64;
        test.core.handle(read);
        auto write = test.event(Kind::homeClose, 2, path, "host-fid");
        write.size = 64;
        test.core.handle(write);
        test.core.advance(7);
        const bool allowed = write.path == "/tmp/x" || write.path == "/var/tmp/x";
        check(test.output.size() == 1, "one operation after a source read");
        check(test.output.front().direction == (allowed ? "USB_TO_HOST" : "READ"),
              path);
        if (allowed) check(test.output.front().homePath == path, "COPY keeps the absolute host path");
    }
    Test test;
    auto write = test.event(Kind::modify, 1, "fixture", "usb-fid");
    write.size = 32;
    write.source = Source{"/var/tmp/fixture", 64};
    test.core.handle(write);
    check(test.output.size() == 1 && test.output.front().direction == "HOST_TO_USB" &&
          test.output.front().homePath == "/var/tmp/fixture" && test.output.front().sourceSize == 64,
          "HOST_TO_USB infers a source under var tmp");
}

void liveCopiesKeepTheirIdentityUntilCompletion() {
    Test test;
    auto outgoing = knownWriter(test);
    outgoing.size = 64;
    test.core.handle(outgoing);
    const auto destination = [](const Process&) -> std::optional<Source> {
        return Source{"/home/tester/from-usb", 64};
    };
    auto open = test.event(Kind::open, 2, "from-usb", "incoming");
    open.size = 128;
    test.core.handle(open);
    const auto live = test.core.sampleLive(10, "2026-12-07T00:00:10Z", destination);
    check(live.size() == 2, "live copies sampled in both directions");
    check(live[0].record.direction == "HOST_TO_USB" && live[0].record.size == 64 &&
          live[0].record.sourceSize == 128 && live[0].record.transferId == test.output[0].transferId,
          "outgoing progress reuses the durable START identity");
    check(live[1].record.direction == "USB_TO_HOST" && live[1].record.size == 64 &&
          live[1].record.sourceSize == 128 && test.core.watchesHome(10) && test.core.matchesHomePid(42, 10),
          "incoming progress keeps home observation after the normal pairing window");
    const auto incomingId = live[1].record.transferId;
    auto home = test.event(Kind::homeClose, 11, "/home/tester/from-usb", "home-destination");
    home.size = 128;
    test.core.handle(home);
    open.kind = Kind::closeRead;
    open.now = 11;
    test.core.handle(open);
    check(test.output.back().direction == "USB_TO_HOST" && test.output.back().transferId == incomingId,
          "the USB_TO_HOST OP carries the same live identity");
}

void nonCopyOpNeverCarriesALiveIdentity() {
    Test test;
    auto open = test.event(Kind::open, 1, "read", "read-file");
    open.size = 128;
    test.core.handle(open);
    const auto destination = [](const Process&) -> std::optional<Source> {
        return Source{"/home/tester/read", 64};
    };
    check(test.core.sampleLive(4, "2026-12-07T00:00:04Z", destination).size() == 1,
          "fixture records a live identity before an unmatched read");
    open.kind = Kind::closeRead;
    open.now = 5;
    test.core.handle(open);
    test.core.advance(11);
    check(test.output.size() == 1 && test.output[0].operation == "READ" && test.output[0].transferId.empty(),
          "standalone READ discards the inferred live identity");
    open = test.event(Kind::open, 12, "written", "written-file");
    open.size = 128;
    test.core.handle(open);
    open.now = 13;
    open.kind = Kind::closeWrite;
    test.core.handle(open);
    const auto afterClose = test.core.sampleLive(15, "2026-12-07T00:00:15Z", [](const Process&) {
        return Source{"/home/tester/written", 64};
    });
    check(std::none_of(afterClose.begin(), afterClose.end(), [](const auto& item) {
        return item.record.direction == "USB_TO_HOST";
    }), "closeWrite removes the tentative incoming item");
}

void rejectsUsbToHostLiveDestination(const std::string& path, const char* description) {
    Test test;
    auto open = test.event(Kind::open, 1, "video.mp4");
    open.size = 128;
    test.core.handle(open);
    const auto live = test.core.sampleLive(4, open.timestamp, [&](const Process&) { return Source{path, 64}; });
    test.core.removeVolume(open.volume, 5, open.timestamp);
    check(live.empty() && test.output.empty(), description);
}

void aLiveDestinationWithAnotherNameIsIgnored() {
    rejectsUsbToHostLiveDestination("/home/tester/Demo/diag.log", "a different destination name is not a live copy");
}

void aLiveDestinationInAHiddenDirectoryIsIgnored() {
    rejectsUsbToHostLiveDestination("/home/tester/.cache/x/video.mp4", "a hidden destination is not a live copy");
}

void anUnchangedExistingDestinationLeavesNoInterruption() {
    Test test;
    auto open = test.event(Kind::open, 1, "video.mp4");
    open.size = 128;
    test.core.handle(open);
    const auto destination = [](const Process&) { return Source{"/home/tester/Demo/video.mp4", 64}; };
    const auto first = test.core.sampleLive(4, open.timestamp, destination);
    const auto second = test.core.sampleLive(6, open.timestamp, destination);
    check(first.size() == 1 && second.size() == 1 && !first.front().record.transferId.empty() &&
          first.front().record.transferId == second.front().record.transferId,
          "an unchanged destination can still appear in live progress");
    test.core.removeVolume(open.volume, 7, open.timestamp);
    check(test.output.empty(), "an unchanged existing destination leaves no interruption record");
}

void growthOnThePreviousPathDoesNotInterruptANewDestination() {
    Test test;
    const auto open = test.event(Kind::open, 1, "video.mp4");
    test.core.handle(open);
    Source destination{"/home/tester/Demo/video.mp4", 16};
    const auto find = [&](const Process&) { return destination; };
    test.core.sampleLive(4, open.timestamp, find);
    destination.size = 32;
    test.core.sampleLive(6, open.timestamp, find);
    destination = {"/home/tester/Other/video.mp4", 96};
    const auto switched = test.core.sampleLive(8, open.timestamp, find);
    check(switched.size() == 1 && switched.front().record.homePath == destination.path,
          "live progress can move to a new destination with the same file name");
    test.core.removeVolume(open.volume, 9, open.timestamp);
    check(test.output.empty(), "growth on the previous path does not count for a new destination");
}

void aUsbToHostLiveCopyIsInterruptedWhenTheVolumeGoes() {
    Test test;
    auto open = test.event(Kind::open, 1, "video.mp4");
    open.size = 128;
    test.core.handle(open);
    Bytes size = 32;
    const auto destination = [&](const Process&) { return Source{"/home/tester/Demo/video.mp4", size}; };
    const auto live = test.core.sampleLive(4, open.timestamp, destination);
    check(live.size() == 1 && !live.front().record.transferId.empty(), "the incoming copy has a live identity");
    size = 64;
    test.core.sampleLive(6, open.timestamp, destination);
    test.core.sampleLive(8, open.timestamp, destination);
    test.core.removeVolume(open.volume, 9, open.timestamp);
    check(test.output.size() == 1, "removing the volume emits one incoming copy record");
    const auto& record = test.output.front();
    check(record.type == "OP" && record.operation == "COPY" && record.direction == "USB_TO_HOST" &&
          record.evidence == "INFERRED" && record.state == "INTERRUPTED" && record.cause == "UNKNOWN" &&
          record.transferId == live.front().record.transferId && record.homePath == "/home/tester/Demo/video.mp4" &&
          record.sourceSize == 128 && record.size == 64, "the interruption preserves incoming copy identity and progress");
}

void aUsbToHostFolderSummaryIsInterruptedWhenTheVolumeGoes() {
    Test test;
    Seconds now = 1;
    for (const std::string name : {"first", "second"}) {
        auto read = test.event(Kind::open, now++, "folder/" + name, name);
        read.size = 128;
        test.core.handle(read);
        read.kind = Kind::closeRead;
        read.now = now++;
        test.core.handle(read);
        auto home = test.event(Kind::homeClose, now++, "/home/tester/Demo/folder/" + name, "home-" + name);
        home.size = 128;
        test.core.handle(home);
    }
    check(test.output.size() == 2 && test.output[0].state == "DONE" && test.output[1].state == "DONE" &&
          !test.output[0].groupId.empty() && test.output[0].groupId == test.output[1].groupId,
          "two completed incoming files belong to the same folder group");
    auto open = test.event(Kind::open, now, "folder/third", "third");
    open.size = 128;
    test.core.handle(open);
    Bytes size = 32;
    const auto destination = [&](const Process&) { return Source{"/home/tester/Demo/folder/third", size}; };
    const auto live = test.core.sampleLive(now + 2, open.timestamp, destination);
    check(live.size() == 1 && !live.front().record.transferId.empty(), "the third file of the folder is still copying");
    size = 64;
    test.core.sampleLive(now + 3, open.timestamp, destination);
    test.core.removeVolume(open.volume, now + 3, open.timestamp);
    test.core.advance(now + 9);
    const auto& summary = test.output.back();
    check(test.output.size() == 4 && summary.operation == "COPY_DIRECTORY" && summary.direction == "USB_TO_HOST" &&
          summary.state == "INTERRUPTED" && summary.cause == "UNKNOWN" && summary.fileCount == 3 &&
          summary.groupId == test.output[0].groupId, "the incoming folder counts the interrupted file and retains its cause");
}

void anOpenUsbFileWithoutLiveIdentityLeavesNoRecordOnRemoval() {
    Test test;
    const auto open = test.event(Kind::open, 1);
    test.core.handle(open);
    test.core.removeVolume(open.volume, 2, open.timestamp);
    check(test.output.empty(), "an unsampled USB read leaves no interruption record");
}

void transfers() {
    Test test;
    auto write = test.event(Kind::modify, 1, "folder/x.tmp");
    write.source = Source{"/home/tester/folder/x", 64};
    test.core.handle(write);
    check(test.output.size() == 1 && test.output[0].type == "START" && test.output[0].direction == "HOST_TO_USB",
          "writes start a transfer with inferred source");
    auto close = test.event(Kind::closeWrite, 2, "folder/x.tmp");
    close.size = 31;
    test.core.handle(close);
    auto rename = test.event(Kind::movedTo, 3, "folder/x");
    rename.process.pid = 43;
    test.core.handle(rename);
    test.core.advance(5);
    check(test.output.size() == 2 && test.output.back().type == "FINISH"
          && test.output.back().fileName == "x" && test.output.back().state == "INCOMPLETE"
          && test.output.back().transferId == test.output.front().transferId, "rename joins the finish and preserves source");

    test.core.handle(test.event(Kind::modify, 6, "busy", "busy"));
    test.core.removeVolume("volume", 7, write.timestamp);
    check(test.output.back().state == "INTERRUPTED" && test.output.back().cause == "UNKNOWN", "removal interrupts active copies");
    test.core.handle(test.event(Kind::modify, 8));
    test.core.overflow(false, 9, write.timestamp);
    check(test.output[test.output.size() - 2].type == "GAP" && test.output.back().cause == "OVERFLOW", "USB overflow closes active copies");
    test.core.handle(test.event(Kind::modify, 10));
    test.core.overflow(true, 11, write.timestamp);
    check(test.output.back().operation == "home" && test.output.back().type == "GAP", "home overflow only affects inference");
    test.core.disable(12, write.timestamp);
    check(test.output.back().cause == "DISABLED", "disabled closes active transfer");
}

void recordsPreviousPathForRename() {
    Test test;
    test.core.handle(test.event(Kind::movedFrom, 1, "folder/abc.txt"));
    test.core.handle(test.event(Kind::movedTo, 2, "folder/abc-moi.txt"));
    check(test.output.size() == 1 && test.output.back().operation == "RENAME" &&
          test.output.back().usbPath == "folder/abc-moi.txt" && test.output.back().previousUsbPath == "folder/abc.txt",
          "RENAME keeps the previous USB path");
}

void recordsPreviousPathForMove() {
    Test test;
    test.core.handle(test.event(Kind::movedFrom, 1, "folder/abc.txt"));
    test.core.handle(test.event(Kind::movedTo, 2, "other/abc.txt"));
    check(test.output.size() == 1 && test.output.back().operation == "MOVE" &&
          test.output.back().usbPath == "other/abc.txt" && test.output.back().previousUsbPath == "folder/abc.txt",
          "MOVE keeps the previous USB path");
}

void suppressesStandaloneReadOfGoutputstreamFile() {
    Test test;
    test.core.handle(test.event(Kind::closeRead, 1, "folder/.goutputstream-ABC"));
    test.core.advance(7);
    check(test.output.empty(), "standalone READ of a .goutputstream file is suppressed");
}

void suppressesStandaloneReadByNautilus() {
    Test test;
    auto read = test.event(Kind::closeRead, 1, "video.mp4");
    read.process = {42, 1, 1000, "tester", "nautilus", "/usr/bin/nautilus"};
    test.core.handle(read);
    test.core.advance(7);
    check(test.output.empty(), "standalone READ by nautilus is suppressed");
}

void keepsCopiesByNautilus() {
    const Process nautilus{42, 1, 1000, "tester", "nautilus", "/usr/bin/nautilus"};
    for (bool homeClosesFirst : {false, true}) {
        Test test;
        auto read = test.event(Kind::open, 1, "video.mp4", "usb-file");
        read.process = nautilus;
        read.size = 64;
        test.core.handle(read);

        read.kind = Kind::closeRead;
        read.now = homeClosesFirst ? 3 : 2;
        auto home = test.event(Kind::homeClose, homeClosesFirst ? 2 : 3, "/home/tester/video.mp4", "home-file");
        home.process = nautilus;
        home.size = 64;
        test.core.handle(homeClosesFirst ? home : read);
        test.core.handle(homeClosesFirst ? read : home);
        test.core.advance(9);
        check(test.output.size() == 1 && test.output.front().operation == "COPY" &&
              test.output.front().direction == "USB_TO_HOST" && test.output.front().state == "DONE" &&
              test.output.front().homePath == home.path, "nautilus produces a completed USB_TO_HOST copy");
    }

    Test test;
    auto write = test.event(Kind::modify, 1, "video.mp4");
    write.process = nautilus;
    write.source = Source{"/home/tester/video.mp4", 64};
    write.size = 32;
    test.core.handle(write);
    write.kind = Kind::closeWrite;
    write.now = 2;
    write.size = 64;
    test.core.handle(write);
    test.core.advance(8);
    check(test.output.size() == 2 && test.output.front().type == "START" &&
          test.output.back().operation == "COPY" && test.output.back().direction == "HOST_TO_USB" &&
          test.output.back().state == "DONE" && test.output.back().homePath == write.source->path,
          "nautilus produces a completed HOST_TO_USB copy");
}

void keepsStandaloneReadOfOrdinaryFile() {
    Test test;
    auto read = test.event(Kind::closeRead, 1, "tai-lieu.txt");
    read.process = {42, 1, 1000, "tester", "gnome-text-edit", "/usr/bin/gnome-text-editor"};
    test.core.handle(read);
    test.core.advance(7);
    check(test.output.size() == 1 && test.output.back().operation == "READ" &&
          test.output.back().usbPath == "tai-lieu.txt", "ordinary file still produces a READ");
}

void directoryOperations() {
    Test test;
    auto create = test.event(Kind::create, 1, "folder");
    create.directory = true;
    test.core.handle(create);
    test.core.advance(4);
    check(test.output.size() == 1 && test.output.back().direction == "ON_USB", "directory create is a USB operation");
    for (const auto& name : {"one", "nested/two"}) {
        auto write = test.event(Kind::modify, 5, std::string("folder/") + name, name);
        write.source = Source{std::string("/home/tester/folder/") + name, 16};
        auto close = write;
        close.kind = Kind::closeWrite;
        close.now = 6;
        close.size = 16;
        test.core.handle(write);
        test.core.handle(close);
    }
    test.core.advance(20);
    check(test.output.back().fileCount == 2 && test.output.back().size == 32
          && !test.output.back().groupId.empty(), "folder summary and file details share a group");
}

void aReapedWriterAndRenamerDoNotSplitRecords() {
    Test test;
    auto modify = test.event(Kind::modify, 1, "x.tmp");
    modify.process.start.reset();
    test.core.handle(modify);
    auto close = modify;
    close.kind = Kind::closeWrite;
    close.now = 2;
    close.size = 32;
    test.core.handle(close);
    auto rename = test.event(Kind::movedTo, 3, "x");
    rename.process = {43, {}, {}, {}, {}, {}};
    test.core.handle(rename);
    test.core.advance(6);
    auto from = rename;
    from.kind = Kind::movedFrom;
    from.now = 10;
    test.core.handle(from);
    rename.path = "y";
    rename.now = 10;
    test.core.handle(rename);
    test.core.advance(38);
    check(test.output.size() == 3 && test.output[0].type == "START" && test.output[1].type == "FINISH" &&
          test.output[1].fileName == "x" && test.output[1].state == "DONE" &&
          test.output[2].operation == "RENAME" && test.output[2].fileName == "y",
          "reaped writer yields one transfer and reaped rename yields one operation");
}

void observedCloseSurvivesLossDuringTheRenameWindow() {
    for (const int mode : {0, 1, 2}) {
        Test test;
        auto closed = test.event(Kind::closeWrite, 1, "finished", "first");
        closed.size = 128;
        test.core.handle(closed);
        test.core.handle(test.event(Kind::modify, 1, "pending", "second"));
        if (mode == 0) test.core.removeVolume(closed.volume, 2, closed.timestamp);
        else if (mode == 1) test.core.disable(2, closed.timestamp);
        else test.core.overflow(false, 2, closed.timestamp);
        bool foundClosed = false;
        bool foundPending = false;
        for (const auto& record : test.output) {
            if (record.type != "FINISH") continue;
            if (record.fileName == "finished") foundClosed = record.state == "DONE";
            if (record.fileName == "pending") foundPending = record.state == (mode == 0 ? "INTERRUPTED" : "UNKNOWN");
        }
        check(foundClosed && foundPending, "known close remains complete when other active writes are interrupted");
    }
}

void anExecHandleStaysSuppressibleWhileItsProcessIsCached() {
    Test test;
    for (unsigned i = 0; i < 130; ++i) {
        auto name = std::to_string(i);
        test.core.handle(test.event(Kind::execute, 1, name, name));
    }
    test.core.handle(test.event(Kind::closeRead, 62, "0", "0"));
    test.core.advance(80);
    check(test.output.size() == 130, "many EXECs under one PID never turn an old close into READ");
}

void anUnknownCloseDoesNotCompleteAnotherProcessGeneration() {
    Test test([](int, std::uint64_t) { return true; });
    auto writer = test.event(Kind::modify, 1, "copy", "same-file");
    writer.source = Source{"/home/tester/known-source", 128};
    test.core.handle(writer);
    auto reused = writer;
    reused.kind = Kind::open;
    reused.now = 2;
    reused.process.start = 2;
    reused.process.username = "other";
    test.core.handle(reused);
    auto close = reused;
    close.kind = Kind::closeWrite;
    close.now = 3;
    close.process.start.reset();
    close.source.reset();
    close.size = 128;
    test.core.handle(close);
    test.core.advance(6);
    check(test.output.size() == 3 && test.output[2].type == "FINISH" &&
          test.output[2].transferId != test.output[0].transferId && test.output[2].actor.username.empty() &&
          test.output[2].actor.program.empty() && test.output[2].homePath.empty(),
          "a close without starttime must have an independent unknown transfer");
    test.core.advance(35);
    check(test.output.back().transferId == test.output[0].transferId && test.output.back().cause == "STALE",
          "only a verified close may complete the known writer");
    check(test.goneCalls.empty(), "a newer known generation must prevent probing the previous writer");
}

void aCloseAfterTheWriterExitedCompletesItsTransfer() {
    Test test([](int, std::uint64_t) { return true; });
    const auto writer = knownWriter(test);
    auto close = closeWithoutStart(writer, 2);
    close.timestamp = "2026-12-07T00:00:02Z";
    close.device.ambiguous = true;
    test.core.handle(writer);
    test.core.handle(close);
    check(test.goneCalls == decltype(test.goneCalls){{42, 1}}, "probe the known writer's exact generation once");
    test.core.advance(6);
    check(test.output.size() == 2 && test.output.front().type == "START" && test.output.back().type == "FINISH" &&
          test.output.back().state == "DONE" && test.output.front().transferId == test.output.back().transferId,
          "aCloseAfterTheWriterExitedCompletesItsTransfer: expected one START and its DONE FINISH");
    const auto& finish = test.output.back();
    check(finish.actor.username == "tester" && finish.actor.program == "cp" && finish.homePath == writer.source->path &&
          finish.sourceSize == 128 && finish.size == 128 && finish.timestamp == close.timestamp && finish.device.ambiguous,
          "a merged close must keep source and writer identity and apply the close metadata");
    test.core.advance(40);
    check(test.output.size() == 2 && !test.core.watchesHome(40), "the completed writer cannot become stale later");
}

void aCloseIsNotMergedUnlessTheWriterIsVerifiedGone() {
    Test test([](int, std::uint64_t) { return false; });
    const auto writer = knownWriter(test);
    test.core.handle(writer);
    test.core.handle(closeWithoutStart(writer, 2));
    check(test.goneCalls.size() == 1, "an otherwise eligible close must check whether the writer is gone");
    test.core.advance(6);
    check(test.output.size() == 3 && test.output.back().type == "FINISH" && test.output.back().state == "DONE" &&
          test.output.back().transferId != test.output.front().transferId && test.output.back().actor.username.empty() &&
          test.output.back().homePath.empty(), "without proof of exit the unknown close finishes its own transfer");
    test.core.advance(40);
    check(test.output.size() == 4 && test.output.back().cause == "STALE" &&
          test.output.back().transferId == test.output.front().transferId, "the unverified original writer stays open");
}

void aCloseIsNotMergedIntoAnAlreadyClosedTransfer() {
    Test test([](int, std::uint64_t) { return true; });
    const auto writer = knownWriter(test);
    auto identifiedClose = writer;
    identifiedClose.kind = Kind::closeWrite;
    identifiedClose.now = 2;
    identifiedClose.size = 128;
    test.core.handle(writer);
    test.core.handle(identifiedClose);
    test.core.handle(closeWithoutStart(writer, 3));
    test.core.advance(6);
    check(test.output.size() == 4 && test.goneCalls.empty(), "a pending rename window does not make a transfer open");
    const auto& knownId = test.output.front().transferId;
    check(std::any_of(test.output.begin(), test.output.end(), [&](const Record& record) {
        return record.type == "FINISH" && record.transferId == knownId && record.actor.username == "tester" && record.state == "DONE";
    }), "the original close keeps its known writer");
}

void aCloseIsNotMergedWhenTheWriterLeftTheCache() {
    Test test([](int, std::uint64_t) { return true; });
    const auto writer = knownWriter(test);
    test.core.handle(writer);
    for (int offset = 0; offset < 4096; ++offset) {
        auto open = test.event(Kind::open, 2);
        open.process.pid = 100 + offset;
        test.core.handle(open);
    }
    check(!test.core.cachedProcess(42, 1), "the process-entry limit evicts the writer while its transfer stays open");
    test.core.handle(closeWithoutStart(writer, 3));
    test.core.advance(40);
    check(test.goneCalls.empty() && test.output.size() == 4 && test.output[2].state == "DONE" &&
          test.output[2].actor.username.empty() && test.output.back().cause == "STALE", "an evicted writer never receives the close");
}

void aGroupedCopyFinishesDoneWhenClosesLoseIdentity() {
    Test test([](int, std::uint64_t) { return true; });
    Seconds now = 1;
    for (const std::string name : {"x", "y"}) {
        auto writer = test.event(Kind::modify, now++, "folder/" + name, name);
        writer.source = Source{"/home/tester/folder/" + name, 128};
        test.core.handle(writer);
        test.core.handle(closeWithoutStart(writer, now++));
    }
    test.core.advance(40);
    check(test.output.size() == 5 && test.output.back().operation == "COPY_DIRECTORY" &&
          test.output.back().fileCount == 2 && !test.output.back().groupId.empty(),
          "aGroupedCopyFinishesDoneWhenClosesLoseIdentity: expected two transfers and one summary");
    const auto& summary = test.output.back();
    check(summary.state == "DONE", "a folder of merged DONE transfers is DONE");
    for (const std::string name : {"x", "y"}) {
        check(std::count_if(test.output.begin(), test.output.end(), [&](const Record& record) {
            return record.type == "FINISH" && record.fileName == name && record.state == "DONE" &&
                   record.actor.username == "tester" && record.homePath == "/home/tester/folder/" + name &&
                   record.groupId == summary.groupId;
        }) == 1, "each grouped file finishes once with the original writer and source");
    }
    check(std::none_of(test.output.begin(), test.output.end(), [](const Record& record) { return record.cause == "STALE"; }),
          "a merged grouped writer never becomes stale");
}

Event folderWriter(Test& test, Seconds now, const std::string& name) {
    auto write = test.event(Kind::modify, now, "folder/" + name, name);
    write.source = Source{"/home/tester/folder/" + name, 128};
    return write;
}

void closeKnownWriter(Test& test, Event write, Seconds now, Bytes size) {
    write.kind = Kind::closeWrite;
    write.now = now;
    write.size = size;
    test.core.handle(write);
}

void aHostToUsbFolderSummaryFinishesDone() {
    Test test;
    const auto first = folderWriter(test, 1, "first");
    const auto second = folderWriter(test, 3, "second");
    test.core.handle(first);
    closeKnownWriter(test, first, 2, 128);
    test.core.handle(second);
    closeKnownWriter(test, second, 4, 128);
    test.core.advance(12);
    check(test.output.size() == 5 && test.output.back().operation == "COPY_DIRECTORY", "emit details and one folder summary");
    const auto& summary = test.output.back();
    check(summary.type == "OP" && summary.state == "DONE" && summary.cause.empty() && summary.transferId.empty() &&
          summary.fileCount == 2 && !summary.groupId.empty() &&
          std::all_of(test.output.begin(), test.output.end(), [&](const Record& record) { return record.groupId == summary.groupId; }),
          "aHostToUsbFolderSummaryFinishesDone: expected a DONE summary without a file transfer ID");
}

void aHostToUsbFolderSummaryIsInterruptedWhenTheVolumeGoes() {
    Test test;
    const auto first = folderWriter(test, 1, "first");
    const auto second = folderWriter(test, 3, "second");
    test.core.handle(first);
    closeKnownWriter(test, first, 2, 128);
    test.core.handle(second);
    test.core.removeVolume(second.volume, 4, second.timestamp);
    test.core.advance(10);
    const auto& summary = test.output.back();
    check(test.output.size() == 5 && summary.operation == "COPY_DIRECTORY" && summary.direction == "HOST_TO_USB" &&
          summary.state == "INTERRUPTED" && summary.cause == "UNKNOWN" && summary.fileCount == 2,
          "the outgoing folder still records the interrupted file");
}

void aFolderSummaryKeepsTheCauseOfAnEarlierFailure() {
    Test test;
    const auto first = folderWriter(test, 1, "first");
    const auto second = folderWriter(test, 3, "second");
    test.core.handle(first);
    closeKnownWriter(test, first, 2, 64);
    test.core.handle(second);
    closeKnownWriter(test, second, 4, 128);
    test.core.advance(4);
    check(test.output.back().type == "FINISH" && test.output.back().state == "INCOMPLETE", "the first close is incomplete");
    test.core.advance(6);
    check(test.output.back().type == "FINISH" && test.output.back().state == "DONE", "the later close is complete");
    test.core.advance(12);
    const auto& summary = test.output.back();
    check(summary.operation == "COPY_DIRECTORY" && summary.state == "INCOMPLETE" && summary.cause.empty(),
          "a later DONE does not replace the group's INCOMPLETE state");
}

void aFolderSummaryKeepsTheStaleCauseAfterALaterDone() {
    Test test;
    const auto first = folderWriter(test, 1, "first");
    auto second = folderWriter(test, 2, "second");
    test.core.handle(first);
    test.core.handle(second);
    second.now = 25;
    test.core.handle(second);
    test.core.advance(31);
    check(test.output.back().type == "FINISH" && test.output.back().state == "UNKNOWN" &&
          test.output.back().cause == "STALE", "the first writer becomes stale while the second stays active");
    closeKnownWriter(test, second, 32, 128);
    test.core.advance(34);
    check(test.output.back().type == "FINISH" && test.output.back().state == "DONE", "the second writer finishes later");
    test.core.advance(38);
    const auto& summary = test.output.back();
    check(summary.operation == "COPY_DIRECTORY" && summary.fileCount == 2 &&
          summary.state == "UNKNOWN" && summary.cause == "STALE",
          "aFolderSummaryKeepsTheStaleCauseAfterALaterDone: the later DONE must not clear the STALE cause");
}

void aCloseFromAnotherPidIsNotMerged() {
    Test test([](int, std::uint64_t) { return true; });
    const auto writer = knownWriter(test);
    auto close = closeWithoutStart(writer, 2);
    close.process.pid = 43;
    test.core.handle(writer);
    test.core.handle(close);
    test.core.advance(6);
    test.core.advance(40);
    check(test.goneCalls.empty() && test.output.size() == 4 && test.output[2].state == "DONE" &&
          test.output[2].actor.pid == 43 && test.output.back().cause == "STALE", "a different PID cannot borrow the writer's transfer");
}

void aCloseIsNotMergedWithTwoOpenTransfersOfTheSameFile() {
    Test test([](int, std::uint64_t) { return true; });
    const auto writer = knownWriter(test);
    auto other = writer;
    other.process.pid = 44;
    test.core.handle(writer);
    test.core.handle(other);
    test.core.handle(closeWithoutStart(writer, 2));
    test.core.advance(6);
    check(test.goneCalls.empty() && test.output.size() == 4 && test.output.back().state == "DONE" &&
          test.output.back().actor.username.empty(), "two open writers on the same file prevent a merge");
    test.core.advance(40);
    check(test.output.size() == 6 && test.output[4].cause == "STALE" && test.output[5].cause == "STALE",
          "an ambiguous close leaves both known writers open");
}

void handleBudgetRetiresWholeProcessEntries() {
    Test test;
    auto older = test.event(Kind::execute, 0, "original", "original");
    older.process.pid = 43;
    test.core.handle(older);
    for (unsigned i = 0; i < 16'384; ++i) {
        auto name = std::to_string(i);
        test.core.handle(test.event(Kind::execute, 1, name, name));
    }
    check(!test.core.cachedProcess(43, 1) && test.core.cachedProcess(42, 1),
          "handle budget retires the least recent whole process entry");
    test.core.handle(test.event(Kind::closeRead, 62, "0", "0"));
    test.core.advance(80);
    check(test.output.size() == 16'385, "handles of the retained process remain suppressible");
}

void aUniqueClosedWriterGetsTheFinalName() {
    Test test;
    auto writer = test.event(Kind::modify, 1, "x.tmp");
    writer.source = Source{"/home/tester/known-source", 128};
    test.core.handle(writer);
    auto close = writer;
    close.kind = Kind::closeWrite;
    close.now = 2;
    close.process.start.reset();
    close.source.reset();
    close.size = 128;
    test.core.handle(close);
    auto move = test.event(Kind::movedTo, 3, "x");
    move.process = {43, {}, {}, {}, {}, {}};
    test.core.handle(move);
    test.core.advance(6);
    check(test.output.size() == 3 && test.output.back().type == "FINISH" &&
          test.output.back().fileName == "x" && test.output.back().usbPath == "x" &&
          test.output.back().state == "DONE" && test.output.back().transferId == test.output[1].transferId &&
          test.output.back().actor.username.empty() && test.output.back().homePath.empty(),
          "MOVED_TO must give the sole closed transfer its final name without a separate move");
    test.core.advance(35);
    check(test.output.size() == 4 && test.output.back().transferId == test.output.front().transferId &&
          test.output.back().fileName == "x.tmp" && test.output.back().cause == "STALE" &&
          test.output.back().actor.username == "tester" && test.output.back().homePath == writer.source->path,
          "the old writer retains its own identity, path and state");
}

void aMergedClosedWriterGetsTheFinalName() {
    Test test([](int, std::uint64_t) { return true; });
    auto writer = knownWriter(test);
    writer.path = ".goutputstream-ABC";
    test.core.handle(writer);
    test.core.handle(closeWithoutStart(writer, 2));
    auto move = test.event(Kind::movedTo, 3, "x", writer.handle);
    move.process = {43, {}, {}, {}, {}, {}};
    test.core.handle(move);
    test.core.advance(6);
    check(test.output.size() == 2 && test.output.back().type == "FINISH" && test.output.back().state == "DONE" &&
          test.output.back().transferId == test.output.front().transferId && test.output.back().fileName == "x" &&
          test.output.back().actor.username == "tester" && test.output.back().homePath == writer.source->path,
          "aMergedClosedWriterGetsTheFinalName: the one DONE transfer keeps its writer and takes the final name");
    test.core.advance(35);
    check(test.output.size() == 2, "a renamed merged writer cannot become stale later");
}

void equallyRankedRenameCandidatesRemainUnmatched() {
    for (const auto kind : {Kind::modify, Kind::closeWrite}) {
        Test test;
        auto first = test.event(kind, 1, "x.tmp");
        auto second = first;
        second.process.pid = 43;
        test.core.handle(first);
        test.core.handle(second);
        test.core.handle(test.event(Kind::movedTo, 2, "x"));
        check(test.output.size() == 3 && test.output.back().operation == "MOVE_TO",
              "a tied rename falls back to a separate move");
        test.core.advance(35);
        check(test.output.size() == 5 && test.output[3].fileName == "x.tmp" &&
              test.output[4].fileName == "x.tmp", "a tied rename must not change either transfer");
    }
}

void ambiguityAndHomeOrder() {
    Test test;
    auto directoryRead = test.event(Kind::closeRead, 1, "directory");
    directoryRead.directory = true;
    test.core.handle(directoryRead);
    test.core.advance(7);
    check(test.output.empty(), "opening a directory does not record READ");

    auto read = test.event(Kind::open, 8, "photo.png");
    read.size = 128;
    test.core.handle(read);
    auto home = test.event(Kind::homeClose, 9, "/home/tester/photo.png");
    home.size = 128;
    test.core.handle(home);
    read.kind = Kind::closeRead;
    read.now = 10;
    read.device.ambiguous = true;
    test.core.handle(read);
    check(test.output.size() == 1 && test.output.back().direction == "USB_TO_HOST" && test.output.back().device.ambiguous,
          "correlate home close drained before the USB close and preserve fsid ambiguity");
    auto pending = test.event(Kind::modify, 11, "pending", "pending");
    test.core.handle(pending);
    test.core.markVolumeAmbiguous(pending.volume);
    test.core.removeVolume(pending.volume, 12, pending.timestamp);
    check(test.output.back().device.ambiguous, "new duplicate fsid invalidates identity of pending activity");
}

void repeatedReadsStillAllowSeparateHomeCopies() {
    Test test;
    auto read = test.event(Kind::closeRead, 1, "photo.png");
    read.size = 64;
    auto home = test.event(Kind::homeClose, 2, "/home/tester/A/photo.png", "home-a");
    home.size = 64;
    test.core.handle(read);
    test.core.handle(home);
    test.core.advance(8);

    read.now = 21;
    home.now = 22;
    home.path = "/home/tester/B/photo.png";
    home.handle = "home-b";
    test.core.handle(read);
    test.core.handle(home);
    test.core.advance(28);

    read.now = 41;
    test.core.handle(read);
    test.core.advance(48);
    check(test.output.size() == 2 && test.output[0].direction == "USB_TO_HOST" &&
          test.output[0].homePath == "/home/tester/A/photo.png" && test.output[1].direction == "USB_TO_HOST" &&
          test.output[1].homePath == "/home/tester/B/photo.png",
          "two reads twenty seconds apart can both be copied without a redundant READ");
}

} // namespace

int main() {
    check(parseStartTime("42 (a) S 1 2) S 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 123456") == 123456,
          "process starttime after last parenthesis");
    check(!enabledFlag({}, {}) && enabledFlag({}, true) && !enabledFlag(false, true), "saved enable flag and safe default");
    unsigned failures = 0;
    for (auto test : {execAndRead, incoming, recoversOnlyTheRecentExitedReaderForACopy, transfers, directoryOperations, ambiguityAndHomeOrder,
                      recordsPreviousPathForRename, recordsPreviousPathForMove,
                      suppressesStandaloneReadOfGoutputstreamFile, suppressesStandaloneReadByNautilus,
                      keepsCopiesByNautilus, keepsStandaloneReadOfOrdinaryFile,
                      aReapedWriterAndRenamerDoNotSplitRecords, observedCloseSurvivesLossDuringTheRenameWindow,
                      anExecHandleStaysSuppressibleWhileItsProcessIsCached,
                      anUnknownCloseDoesNotCompleteAnotherProcessGeneration, handleBudgetRetiresWholeProcessEntries,
                      aCloseAfterTheWriterExitedCompletesItsTransfer, aCloseIsNotMergedUnlessTheWriterIsVerifiedGone,
                      aCloseIsNotMergedIntoAnAlreadyClosedTransfer, aCloseIsNotMergedWhenTheWriterLeftTheCache,
                      aGroupedCopyFinishesDoneWhenClosesLoseIdentity, aCloseFromAnotherPidIsNotMerged,
                      aCloseIsNotMergedWithTwoOpenTransfersOfTheSameFile,
                      aHostToUsbFolderSummaryFinishesDone, aFolderSummaryKeepsTheCauseOfAnEarlierFailure,
                      aFolderSummaryKeepsTheStaleCauseAfterALaterDone,
                      aUniqueClosedWriterGetsTheFinalName, aMergedClosedWriterGetsTheFinalName, equallyRankedRenameCandidatesRemainUnmatched,
                      repeatedReadsStillAllowSeparateHomeCopies, liveCopiesKeepTheirIdentityUntilCompletion,
                      nonCopyOpNeverCarriesALiveIdentity, infersCopiesInTheAllowedUserAreas,
                      aLiveDestinationWithAnotherNameIsIgnored, aLiveDestinationInAHiddenDirectoryIsIgnored,
                      anUnchangedExistingDestinationLeavesNoInterruption, growthOnThePreviousPathDoesNotInterruptANewDestination,
                      aUsbToHostLiveCopyIsInterruptedWhenTheVolumeGoes, aUsbToHostFolderSummaryIsInterruptedWhenTheVolumeGoes,
                      anOpenUsbFileWithoutLiveIdentityLeavesNoRecordOnRemoval, aHostToUsbFolderSummaryIsInterruptedWhenTheVolumeGoes}) {
        try {
            test();
        } catch (const std::runtime_error& error) {
            std::cerr << error.what() << '\n';
            ++failures;
        }
    }
    if (failures) return 1;
    std::cout << "file-monitor core tests passed\n";
}
