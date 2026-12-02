#pragma once

#include <istream>
#include <cerrno>
#include <poll.h>
#include <stdexcept>
#include <string>
#include <string_view>
#include <utility>

namespace usbshield {
inline bool requestConnected(int socket) {
    struct pollfd status {socket, POLLIN, 0};
    int result;
    do { result = poll(&status, 1, 0); } while (result < 0 && errno == EINTR);
    // POLLIN on a half-closed request is expected. A full close also raises HUP.
    return result >= 0 && (status.revents & (POLLHUP | POLLERR | POLLNVAL)) == 0;
}

inline bool isHash(std::string_view value) {
    constexpr std::string_view allowed = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=_:.-";
    constexpr std::string_view alphanumeric = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    constexpr std::string_view hex = "0123456789abcdefABCDEF";
    return !value.empty() && value.size() <= 255 && value.find_first_not_of(allowed) == value.npos
        && value.find_first_of(alphanumeric) != value.npos
        && !(value.size() == 9 && value[4] == ':' && value.substr(0, 4).find_first_not_of(hex) == value.npos
            && value.substr(5).find_first_not_of(hex) == value.npos);
}

struct Request {
    bool allow;
    std::string hash;
};

inline Request readRequest(std::istream& input) {
    constexpr std::string_view revoke = "REVOKE1 ";
    constexpr std::string_view allow = "ALLOW1 ";
    std::string line;
    char ch;
    while (line.size() <= revoke.size() + 255 && input.get(ch)) {
        if (ch == '\n') {
            if (input.get(ch) || !input.eof()) break;
            bool is_allow = line.compare(0, allow.size(), allow) == 0;
            if (!is_allow && line.compare(0, revoke.size(), revoke) != 0) break;
            auto hash = line.substr(is_allow ? allow.size() : revoke.size());
            if (isHash(hash)) return {is_allow, std::move(hash)};
            break;
        }
        line.push_back(ch);
    }
    throw std::runtime_error("Invalid helper request");
}
} // namespace usbshield
