#pragma once

#include "core.hpp"

#include <filesystem>
#include <string_view>

namespace monitor {

struct Mount {
    std::uint64_t id;
    std::string majorMinor;
    std::string root;
    std::string path;
    std::string filesystem;
    std::string source;
};

std::vector<Mount> parseMounts(std::string_view text);
std::optional<Device> usbDevice(const Mount& mount, const std::filesystem::path& sys);
std::string readLink(const std::filesystem::path& path);
std::optional<std::uint64_t> processStart(int pid);
bool processGone(int pid, std::uint64_t start);
Process inspectProcess(int pid);
std::optional<Source> findSource(const Process& process);
std::optional<Source> findDestination(const Process& process);

} // namespace monitor
