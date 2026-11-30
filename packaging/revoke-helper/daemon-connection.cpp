#include "daemon-connection.hpp"
#include "kernel-evidence.hpp"
#include "revoke-protocol.hpp"

#include <qb/qbipcc.h>

#include <cstdint>
#include <cstring>
#include <fstream>
#include <sstream>
#include <sys/socket.h>

namespace {
pid_t expected_pid = 0;
uint64_t expected_start = 0;
bool called_connector = false;
bool authenticated = false;

uint64_t processStart(pid_t pid) {
    std::ifstream file("/proc/" + std::to_string(pid) + "/stat");
    std::string line;
    if (!std::getline(file, line)) return 0;
    auto after_name = line.rfind(") ");
    if (after_name == std::string::npos) return 0;
    std::istringstream fields(line.substr(after_name + 2));
    std::string ignored;
    for (int field = 3; field < 22; ++field) if (!(fields >> ignored)) return 0;
    uint64_t start = 0;
    return fields >> start ? start : 0;
}

bool acceptsPeer(int socket) {
    struct ucred peer {};
    socklen_t size = sizeof(peer);
    return getsockopt(socket, SOL_SOCKET, SO_PEERCRED, &peer, &size) == 0 && size == sizeof(peer)
        && peer.uid == 0 && peer.pid == expected_pid && processStart(peer.pid) == expected_start;
}
} // namespace

namespace usbshield {
void prepareDaemonConnection() {
    Fd file(open("/run/usbshield-revoke-daemon", O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC));
    struct stat metadata {};
    if (fstat(file.get(), &metadata) != 0 || !S_ISREG(metadata.st_mode) || metadata.st_uid != 0
            || (metadata.st_mode & 022) != 0) throw std::runtime_error("Invalid daemon attestation file");
    char buffer[96];
    auto size = read(file.get(), buffer, sizeof(buffer));
    if (size <= 0 || size >= static_cast<ssize_t>(sizeof(buffer))) throw std::runtime_error("Missing daemon attestation");
    std::istringstream value(std::string(buffer, static_cast<std::size_t>(size)));
    std::string extra;
    if (!(value >> expected_pid >> expected_start) || (value >> extra) || expected_pid <= 1 || expected_start == 0
            || processStart(expected_pid) != expected_start) throw std::runtime_error("Invalid daemon attestation");
}

bool authenticatedDaemonConnection() { return authenticated; }
bool calledAuthenticatedConnector() { return called_connector; }
} // namespace usbshield

// The pinned Noble libusbguard imports qb_ipcc_connect dynamically. Split the
// libqb 2.0.8 handshake so no peer-controlled reply is consumed before SO_PEERCRED.
extern "C" qb_ipcc_connection_t* qb_ipcc_connect(const char* name, size_t max_size) {
    called_connector = true;
    if (expected_pid == 0 || name == nullptr || std::strcmp(name, "usbguard") != 0) {
        errno = EPERM;
        return nullptr;
    }
    int socket = -1;
    auto* connection = qb_ipcc_connect_async(name, max_size, &socket);
    if (connection == nullptr) return nullptr;

    // On rejection exit the one-shot helper. The kernel closes the setup fd,
    // without calling libqb cleanup on a half-initialized connection object.
    try {
        if (!acceptsPeer(socket) || !usbshield::requestConnected(STDIN_FILENO)) _exit(1);
        struct pollfd readiness {socket, POLLIN, 0};
        if (poll(&readiness, 1, 1500) <= 0 || readiness.revents != POLLIN || !acceptsPeer(socket)
                || !usbshield::requestConnected(STDIN_FILENO)) _exit(1);
    } catch (...) {
        _exit(1);
    }
    if (qb_ipcc_connect_continue(connection) != 0) return nullptr;
    authenticated = true;
    return connection;
}
