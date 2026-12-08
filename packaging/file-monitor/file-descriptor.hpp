#pragma once

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <map>
#include <stdexcept>
#include <unistd.h>
#include <utility>

namespace monitor {

class Fd {
public:
    explicit Fd(int fd = -1) : fd_(fd) {}
    Fd(const Fd&) = delete;
    Fd& operator=(const Fd&) = delete;
    Fd(Fd&& other) noexcept : fd_(std::exchange(other.fd_, -1)) {}
    Fd& operator=(Fd&& other) noexcept {
        if (this != &other) reset(std::exchange(other.fd_, -1));
        return *this;
    }
    ~Fd() { reset(); }
    explicit operator bool() const { return fd_ >= 0; }
    int get() const { return fd_; }
    void reset(int fd = -1) {
        if (fd_ >= 0) close(fd_);
        fd_ = fd;
    }

private:
    int fd_;
};

class BatchMounts {
public:
    template<class Open>
    const Fd& usb(std::uint64_t id, Open open) {
        auto found = usb_.find(id);
        if (found == usb_.end()) found = usb_.emplace(id, open()).first;
        return found->second;
    }

    template<class Open>
    const Fd& home(Open open) {
        if (!home_) home_ = open();
        return home_;
    }

private:
    std::map<std::uint64_t, Fd> usb_;
    Fd home_;
};

inline void writeFully(int fd, const char* bytes, std::size_t size) {
    while (size) {
        const auto written = write(fd, bytes, size);
        if (written < 0 && errno == EINTR) continue;
        if (written <= 0) throw std::runtime_error("write");
        bytes += written;
        size -= static_cast<std::size_t>(written);
    }
}

} // namespace monitor
