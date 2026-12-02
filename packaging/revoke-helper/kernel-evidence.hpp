#pragma once

#include <cerrno>
#include <filesystem>
#include <stdexcept>
#include <string>
#include <utility>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace usbshield {
namespace fs = std::filesystem;

class Fd {
    int fd_;
public:
    explicit Fd(int fd) : fd_(fd) {
        if (fd < 0) throw std::runtime_error("Cannot open kernel evidence");
    }
    Fd(Fd&& other) noexcept : fd_(std::exchange(other.fd_, -1)) {}
    Fd(const Fd&) = delete;
    ~Fd() { if (fd_ >= 0) close(fd_); }
    int get() const { return fd_; }
};

inline bool usbPort(const std::string& port) {
    bool digit = false;
    bool hyphen = false;
    if (port.empty() || port.size() > 64) return false;
    for (char ch : port) {
        if (ch >= '0' && ch <= '9') digit = true;
        else if (digit && (ch == '-' ? !hyphen : ch == '.' && hyphen)) {
            if (ch == '-') hyphen = true;
            digit = false;
        } else return false;
    }
    return digit && hyphen;
}

class KernelDevice {
    fs::path root_;
    fs::path port_path_;
    Fd directory_;
    fs::path device_path_;
    struct stat identity_ {};
    std::string device_number_;

    static fs::path devicePort(const fs::path& root, const std::string& port) {
        if (!usbPort(port)) throw std::runtime_error("Invalid USB device port");
        return root / "bus/usb/devices" / port;
    }

    std::string attribute(const char* name) const {
        Fd file(openat(directory_.get(), name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC));
        char buffer[32];
        ssize_t size;
        do { size = read(file.get(), buffer, sizeof(buffer)); } while (size < 0 && errno == EINTR);
        if (size < 2 || size >= static_cast<ssize_t>(sizeof(buffer)) || buffer[size - 1] != '\n') {
            throw std::runtime_error("Invalid USB kernel attribute");
        }
        return std::string(buffer, static_cast<std::size_t>(size - 1));
    }

    static bool beneath(const fs::path& parent, const fs::path& child) {
        auto part = child.begin();
        for (const auto& expected : parent) {
            if (part == child.end() || *part != expected) return false;
            ++part;
        }
        return part != child.end();
    }

public:
    KernelDevice(const fs::path& sysfs, const std::string& port, const std::string& vendor,
                 const std::string& product)
        : root_(sysfs), port_path_(devicePort(sysfs, port)),
          directory_(open(port_path_.c_str(), O_PATH | O_DIRECTORY | O_CLOEXEC)),
          device_path_(fs::canonical("/proc/self/fd/" + std::to_string(directory_.get()))) {
        if (!beneath(root_ / "devices", device_path_) || fstat(directory_.get(), &identity_) != 0
                || attribute("idVendor") != vendor || attribute("idProduct") != product) {
            throw std::runtime_error("USBGuard identity has no matching kernel device");
        }
        device_number_ = attribute("devnum");
        assertCurrent();
    }

    void assertCurrent() const {
        struct stat current {};
        if (stat(port_path_.c_str(), &current) != 0 || current.st_dev != identity_.st_dev
                || current.st_ino != identity_.st_ino || attribute("devnum") != device_number_) {
            throw std::runtime_error("USB attachment changed");
        }
    }

    bool sameAttachment(const KernelDevice& other) const {
        return port_path_ == other.port_path_ && identity_.st_dev == other.identity_.st_dev
                && identity_.st_ino == other.identity_.st_ino && device_number_ == other.device_number_;
    }

    bool verifiesBlock() const {
        assertCurrent();
        if (attribute("authorized") != "0") return false;
        for (const auto& node : fs::directory_iterator(root_ / "class/block")) {
            if (beneath(device_path_, fs::canonical(node.path()))) return false;
        }
        assertCurrent();
        return attribute("authorized") == "0";
    }

    bool verifiesAllow() const {
        assertCurrent();
        if (attribute("authorized") != "1") return false;
        for (const auto& node : fs::directory_iterator(root_ / "class/block")) {
            if (beneath(device_path_, fs::canonical(node.path()))) {
                assertCurrent();
                return attribute("authorized") == "1";
            }
        }
        return false;
    }
};
} // namespace usbshield
