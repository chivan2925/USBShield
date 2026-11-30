#include "daemon-connection.hpp"

#include <usbguard/IPCClient.hpp>
#include <iostream>

int main() {
    try {
        // No attestation is loaded. The symbol imported by libusbguard must
        // hit the helper's guard and refuse before opening any daemon socket.
        usbguard::IPCClient instance(true);
        return 1;
    } catch (...) {
        if (!usbshield::calledAuthenticatedConnector() || usbshield::authenticatedDaemonConnection()) return 1;
        std::cout << "PASS pinned libusbguard takes the authenticated connector before contacting a daemon\n";
    }
}
