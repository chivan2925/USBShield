#include "kernel-evidence.hpp"
#include "revoke-protocol.hpp"

#include <cstdlib>
#include <fstream>
#include <iostream>
#include <sstream>
#include <sys/socket.h>

namespace {
using namespace usbshield;

void expect(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}

template<class Function>
void expectRefusal(Function operation) {
    try { operation(); }
    catch (const std::runtime_error&) { return; }
    throw std::runtime_error("Expected kernel evidence to be rejected");
}

struct Fixture {
    fs::path root;
    fs::path port;
    fs::path device;

    Fixture() {
        // A private tree with sysfs-shaped files. No access to the machine's /sys.
        char name[] = "/tmp/usbshield-revoke-test.XXXXXX";
        auto* path = mkdtemp(name);
        if (path == nullptr) throw std::runtime_error("Cannot create test fixture");
        root = fs::canonical(path);
        port = root / "bus/usb/devices/1-1";
        device = root / "devices/usb1/1-1";
        fs::create_directories(port.parent_path());
        fs::create_directories(root / "class/block");
        fs::create_directories(device);
        fs::create_directory_symlink(device, port);
        attributes(device);
    }

    ~Fixture() {
        std::error_code ignored;
        fs::remove_all(root, ignored);
    }

    static void attributes(const fs::path& device) {
        std::ofstream(device / "idVendor") << "1234\n";
        std::ofstream(device / "idProduct") << "abcd\n";
        std::ofstream(device / "devnum") << "7\n";
        std::ofstream(device / "authorized") << "0\n";
    }
};
} // namespace

int main() {
    std::istringstream request("REVOKE1 ValidHash+=\n");
    const auto revoke = readRequest(request);
    expect(!revoke.allow && revoke.hash == "ValidHash+=", "Helper must accept one framed Revoke HASH");
    std::istringstream allow_request("ALLOW1 ValidHash+=\n");
    const auto allow = readRequest(allow_request);
    expect(allow.allow && allow.hash == "ValidHash+=", "Helper must accept one framed Allow HASH");
    for (const auto& invalid : {"REVOKE1 0951:1666\n", "REVOKE1 ../usb\nextra", "REVOKE1 A\nREVOKE1 B\n",
                                "REVOKE1 A", "REVOKE1 A B\n", "ALLOW A\n", "ALLOW1 0951:1666\n",
                                "ALLOW1 A\nREVOKE1 B\n", "ALLOW1 A B\n"}) {
        expectRefusal([&] { std::istringstream input(invalid); readRequest(input); });
    }
    expectRefusal([] { std::istringstream input("REVOKE1 " + std::string(256, 'A') + "\n"); readRequest(input); });

    int sockets[2];
    expect(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sockets) == 0, "Cannot create socket fixture");
    Fd request_socket(sockets[0]);
    {
        Fd caller(sockets[1]);
        expect(shutdown(caller.get(), SHUT_WR) == 0, "Cannot half-close caller");
        expect(requestConnected(request_socket.get()), "Half-close still waits for the result");
    }
    expect(!requestConnected(request_socket.get()), "Disconnected caller must cancel a pending block");

    Fixture fixture;
    KernelDevice observed(fixture.root, "1-1", "1234", "abcd");
    expect(observed.verifiesBlock(), "Unauthorized device with no block nodes must verify");
    std::ofstream(fixture.device / "authorized") << "1\n";
    expect(!observed.verifiesBlock(), "Cannot verify an authorized device");
    expect(!observed.verifiesAllow(), "Authorization without visible storage must not confirm Allow");
    std::ofstream(fixture.device / "authorized") << "0\n";

    const auto disk = fixture.device / "1-1:1.0/host/block/sdx";
    fs::create_directories(disk);
    const auto block = fixture.root / "class/block/sdx";
    fs::create_directory_symlink(disk, block);
    expect(!observed.verifiesBlock(), "A surviving block device must prevent confirmation");
    expect(!observed.verifiesAllow(), "A block node by itself must not confirm Allow");
    std::ofstream(fixture.device / "authorized") << "1\n";
    expect(observed.verifiesAllow(), "Authorized device with its own storage must confirm Allow");
    fs::remove(block);
    const auto other = fixture.root / "devices/usb1/1-2/host/block/sdx";
    fs::create_directories(other);
    fs::create_directory_symlink(other, block);
    expect(!observed.verifiesAllow(), "Storage from a different USB must not confirm Allow");

    expectRefusal([&] { KernelDevice invalid(fixture.root, "../1-1", "1234", "abcd"); });
    expectRefusal([&] { KernelDevice mismatch(fixture.root, "1-1", "9999", "abcd"); });
    fs::rename(fixture.device, fixture.device.string() + "-removed");
    fs::create_directories(fixture.device);
    Fixture::attributes(fixture.device); // Same port, VID/PID and devnum after reuse.
    KernelDevice replacement(fixture.root, "1-1", "1234", "abcd");
    expect(!observed.sameAttachment(replacement), "Replacement must have a different attachment identity");
    expectRefusal([&] { observed.assertCurrent(); });
    expectRefusal([&] { observed.verifiesAllow(); });
    std::cout << "PASS request framing, kernel evidence, surviving block node and same-port replacement\n";
}
