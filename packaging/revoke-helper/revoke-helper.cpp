#include "kernel-evidence.hpp"
#include "daemon-connection.hpp"
#include "revoke-protocol.hpp"

#include <usbguard/IPCClient.hpp>

#include <cstdint>
#include <iostream>
#include <map>
#include <pwd.h>
#include <set>
#include <sys/socket.h>

namespace {
using usbguard::Rule;
using usbshield::KernelDevice;
const std::filesystem::path sysfs = "/sys";

bool agentPeer() {
    const auto* user = getpwnam("usbshield");
    struct ucred credentials {};
    socklen_t size = sizeof(credentials);
    return user != nullptr && user->pw_uid != 0
        && getsockopt(STDIN_FILENO, SOL_SOCKET, SO_PEERCRED, &credentials, &size) == 0
        && size == sizeof(credentials) && credentials.uid == user->pw_uid;
}

struct Target {
    KernelDevice kernel;
    Rule::Target decision;
};

struct Observation {
    std::map<uint32_t, Target> targets;
    bool empty_kernel_inventory;
};

Observation observe(usbguard::IPCClient& daemon, const std::string& hash) {
    std::map<uint32_t, Target> targets;
    std::set<std::string> daemon_ports;
    std::set<uint32_t> device_ids;
    for (const auto& rule : daemon.listDevices("match")) {
        auto id = rule.getRuleID();
        if (id == 0 || id >= 0xffff0000U || !device_ids.insert(id).second || rule.getHash().empty()) {
            throw std::runtime_error("Incomplete USBGuard device inventory");
        }
        const auto& port = rule.getViaPort();
        if (usbshield::usbPort(port) && !daemon_ports.insert(port).second) {
            throw std::runtime_error("USBGuard lists two devices at one port");
        }
        if (rule.getHash() != hash) continue;

        const auto& interfaces = rule.attributeWithInterface().values();
        if (interfaces.empty()) throw std::runtime_error("Matching HASH lacks USB interface evidence");
        bool storage = false;
        bool hub = false;
        for (const auto& type : interfaces) {
            const auto text = type.typeString();
            if (text.size() != 8 || text[0] == '*' || text[1] == '*') {
                throw std::runtime_error("Incomplete USBGuard interface classification");
            }
            if (text.compare(0, 3, "08:") == 0) storage = true;
            if (text.compare(0, 3, "09:") == 0) hub = true;
        }
        if (!storage) continue;
        if (hub) throw std::runtime_error("USB storage device also exposes a hub");

        const auto& usb_id = rule.getDeviceID();
        targets.emplace(id, Target{KernelDevice(sysfs, port, usb_id.getVendorID(), usb_id.getProductID()),
                                   rule.getTarget()});
    }

    std::set<std::string> kernel_ports;
    for (const auto& entry : std::filesystem::directory_iterator(sysfs / "bus/usb/devices")) {
        const auto name = entry.path().filename().string();
        if (usbshield::usbPort(name)) kernel_ports.insert(name);
    }
    if (!daemon.isConnected() || daemon_ports != kernel_ports) {
        throw std::runtime_error("USBGuard inventory differs from the kernel");
    }
    return {std::move(targets), kernel_ports.empty()};
}

void blockAndVerify(const std::string& hash) {
    std::size_t matched = 0;
    std::size_t verified = 0;
    try {
        if (!usbshield::requestConnected(STDIN_FILENO)) return;
        usbshield::prepareDaemonConnection();
        usbguard::IPCClient daemon(true);
        if (!usbshield::authenticatedDaemonConnection()) throw std::runtime_error("Unauthenticated daemon connection");
        const auto before = observe(daemon, hash);
        matched = before.targets.size();
        if (before.targets.empty()) {
            // Matching port lists do not prove the daemon has already seen a new
            // attachment at a reused port. Only an empty kernel inventory proves absence.
            std::cout << (before.empty_kernel_inventory ? "REVOKE1 NOT_PRESENT 0 0 -\n"
                          : "REVOKE1 FAILED 0 0 INCOMPLETE_VERIFICATION\n");
            return;
        }
        // The Noble uevent daemon assigns device IDs for its lifetime and writes via
        // the device object's pinned sysfs directory. Never reconnect or replay an ID.
        for (const auto& [id, target] : before.targets) {
            target.kernel.assertCurrent();
            if (!usbshield::requestConnected(STDIN_FILENO)) return;
            daemon.applyDevicePolicy(id, Rule::Target::Block, false);
        }
        const auto after = observe(daemon, hash);
        for (const auto& [id, target] : after.targets) {
            auto earlier = before.targets.find(id);
            if (earlier == before.targets.end() || !earlier->second.kernel.sameAttachment(target.kernel)) ++matched;
            else if (target.decision == Rule::Target::Block && target.kernel.verifiesBlock()) ++verified;
        }
        if (!daemon.isConnected()) throw std::runtime_error("USBGuard disconnected before verification finished");
    } catch (...) {
        // USBGuard exceptions can contain hardware properties. Keep them within the helper.
        std::cout << "REVOKE1 FAILED " << matched << " 0 BACKEND_UNAVAILABLE\n";
        return;
    }
    if (matched == verified) std::cout << "REVOKE1 CONFIRMED " << matched << ' ' << verified << " -\n";
    else std::cout << "REVOKE1 FAILED " << matched << ' ' << verified << " INCOMPLETE_VERIFICATION\n";
}
} // namespace

int main() {
    if (!agentPeer()) return 1;
    try {
        blockAndVerify(usbshield::readRequest(std::cin));
        return 0;
    } catch (...) {
        return 1;
    }
}
