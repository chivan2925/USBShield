#include "queue.hpp"

#include <algorithm>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>

using namespace monitor;

namespace {

constexpr auto time = "2026-12-07T00:00:00Z";

void require(bool condition, const char* description) {
    if (!condition) throw std::runtime_error(description);
}

struct Fixture {
    std::filesystem::path dir;
    Fixture() {
        char pattern[] = "/tmp/usbshield-queue-test.XXXXXX";
        const auto path = mkdtemp(pattern);
        if (!path) throw std::runtime_error("mkdtemp");
        dir = path;
    }
    ~Fixture() { std::filesystem::remove_all(dir); }
};

std::string read(const std::filesystem::path& file) {
    std::ifstream stream(file, std::ios::binary);
    return {std::istreambuf_iterator<char>(stream), {}};
}

Record record(const std::string& type = "OP") {
    Record item{};
    item.type = type;
    item.operation = "COPY";
    item.timestamp = time;
    item.state = type == "START" ? "ACTIVE" : "DONE";
    item.fileName = "sample";
    if (type == "START" || type == "FINISH") item.transferId = "transfer-1";
    return item;
}

Record jsonExample() {
    auto item = record();
    item.operation = "RENAME";
    item.previousUsbPath = "folder/abc\"\n.txt";
    item.fileName = "a\n{\"type\":\"FINISH\"}\\\xFF\xE2\x80\xA8";
    return item;
}

void jsonContract() {
    auto item = jsonExample();
    auto line = encodeRecord(item, "record-1");
    require(line.find('\n') == line.size() - 1, "one newline at end");
    require(line.find("\\u000a") != std::string::npos && line.find("\\u2028") != std::string::npos, "escaped separators");
    require(line.find("\\u0022") != std::string::npos && line.find("\\u005c") != std::string::npos, "escaped quotes and slashes");
    require(line.find("\"fileNameLossy\":true") != std::string::npos && line.find("\"fileNameB64\":") != std::string::npos,
            "invalid UTF-8 preserves original bytes");
    item.usbPath = item.homePath = item.previousUsbPath = std::string(5000, '\r');
    item.fileName = std::string(300, 'a');
    item.actor.exe = std::string(500, '\xFF');
    line = encodeRecord(item, "record-2");
    require(line.find("\"previousUsbPath\":\"") != std::string::npos, "long previous path is still encoded");
    require(line.size() <= maxLine && line.find("\"truncated\":true") != std::string::npos, "line and field limits");
}

void restartAndCursor() {
    Fixture fixture;
    {
        Queue queue(fixture.dir, {}, time);
        require(queue.append(record("START")), "start persisted");
        const auto first = fixture.dir / segmentName(1);
        queue.prune({1, std::filesystem::file_size(first)});
        require(std::filesystem::exists(first), "START held for crash recovery after cursor advances");
    }
    const auto first = fixture.dir / segmentName(1);
    const auto second = fixture.dir / segmentName(2);
    std::ofstream(second, std::ios::app | std::ios::binary) << "{\"incomplete\":";
    {
        Queue queue(fixture.dir, {}, time);
        const auto payload = read(second);
        require(payload.find("incomplete") == std::string::npos, "torn tail removed");
        require(payload.find("\"type\":\"FINISH\"") != std::string::npos && payload.find("\"cause\":\"RESTART\"") != std::string::npos,
                "restart finish persisted");
        require(payload.find("\"fileName\":\"sample\"") != std::string::npos, "recovery retains start fields");
        queue.prune({2, std::filesystem::file_size(second)});
        require(!std::filesystem::exists(first), "fully acknowledged segment gone");
    }
}

void fullQueue() {
    Fixture fixture;
    Queue queue(fixture.dir, {64 * 1024, 3}, time);
    require(queue.append(record("START")), "start admitted with finish and gap reserved");
    require(!queue.append(record()), "new op refused before spending reserve");
    require(!queue.append(record()), "second new op refused");
    require(queue.append(record("FINISH")), "reserved finish admitted");
    const auto payload = read(fixture.dir / segmentName(1));
    require(payload.find("\"type\":\"GAP\"") != std::string::npos, "gap precedes drop");
    require(payload.find("\"type\":\"FINISH\"") != std::string::npos, "finish survives full queue");
    require(std::count(payload.begin(), payload.end(), '\n') == 3, "one gap per saturation");
}

void aHomeGapDoesNotHideQueueSaturation() {
    Fixture fixture;
    Queue queue(fixture.dir, {64 * 1024, 3}, time);
    require(queue.append(record("START")), "admit START with both reserved slots");
    auto gap = record("GAP");
    gap.operation = "home";
    gap.cause = "OVERFLOW";
    queue.append(gap);
    require(queue.append(record("FINISH")), "reserved FINISH admitted even with home overflow");
    require(!queue.append(record()), "full USB operation dropped");
    const auto payload = read(fixture.dir / segmentName(1));
    require(payload.find("\"cause\":\"QUEUE_FULL\"") != std::string::npos, "global gap distinguishes queue loss");
}

void agentInputs() {
    Fixture fixture;
    const auto file = fixture.dir / "enabled";
    std::ofstream(file) << "1\n";
    require(readAgentText(file, getuid()) == "1\n", "regular owned flag accepted");
    require(!readAgentText(file, getuid() + 1), "wrong owner rejected");
    const auto alias = fixture.dir / "alias";
    std::filesystem::create_symlink(file, alias);
    require(!readAgentText(alias, getuid()), "symlink rejected");
    const auto pipe = fixture.dir / "pipe";
    require(mkfifo(pipe.c_str(), 0600) == 0 && !readAgentText(pipe, getuid()), "FIFO rejected without waiting");
    std::ofstream(file, std::ios::binary) << std::string(65, '0');
    require(!readAgentText(file, getuid()), "oversized flag rejected");
}

} // namespace

int main(int argc, char** argv) {
    if (argc == 2 && std::string_view(argv[1]) == "--json-example") {
        std::cout << encodeRecord(jsonExample(), "record-1");
        return 0;
    }
    jsonContract();
    restartAndCursor();
    fullQueue();
    aHomeGapDoesNotHideQueueSaturation();
    agentInputs();
    std::cout << "file-monitor queue tests passed\n";
}
