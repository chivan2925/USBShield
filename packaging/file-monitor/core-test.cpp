#include "core.hpp"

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
    unsigned nextId = 0;
    Core core{[this](const Record& record) { output.push_back(record); return true; },
              [this] { return std::to_string(++nextId); }};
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
    home.path = "/tmp/other";
    test.core.handle(home);
    test.core.advance(29);
    check(test.output.back().direction == "READ", "outside home records only READ");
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
    Test test;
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
    for (auto test : {execAndRead, incoming, transfers, directoryOperations, ambiguityAndHomeOrder,
                      aReapedWriterAndRenamerDoNotSplitRecords, observedCloseSurvivesLossDuringTheRenameWindow,
                      anExecHandleStaysSuppressibleWhileItsProcessIsCached,
                      anUnknownCloseDoesNotCompleteAnotherProcessGeneration, handleBudgetRetiresWholeProcessEntries,
                      aUniqueClosedWriterGetsTheFinalName, equallyRankedRenameCandidatesRemainUnmatched,
                      repeatedReadsStillAllowSeparateHomeCopies}) {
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
