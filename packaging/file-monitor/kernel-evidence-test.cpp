#include "kernel-evidence.hpp"
#include "file-descriptor.hpp"

#include <cerrno>
#include <cstdlib>
#include <fcntl.h>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

using namespace monitor;
namespace fs = std::filesystem;

namespace {
struct Root {
    fs::path path;
    explicit Root(const fs::path& base = "/tmp") {
        auto pattern = (base / "usbshield-kernel-evidence.XXXXXX").string();
        const auto result = mkdtemp(pattern.data());
        if (!result) throw std::runtime_error("mkdtemp");
        path = result;
    }
    ~Root() { fs::remove_all(path); }
};

void check(bool condition, const char* info) {
    if (!condition) throw std::runtime_error(info);
}

void detectsOnlyAGoneProcessGeneration() {
    const auto caller = getpid();
    const auto start = processStart(caller);
    check(start.has_value() && !processGone(caller, *start), "the caller's current generation is still present");
    check(processGone(caller, *start ^ 1), "a different starttime verifies the previous generation is gone");
    check(!processGone(0, 1) && !processGone(-1, 1), "invalid PIDs cannot prove exit");

    int channel[2];
    check(pipe(channel) == 0, "create child synchronization pipe");
    Fd reader(channel[0]), release(channel[1]);
    const auto child = fork();
    check(child >= 0, "spawn child for the process generation check");
    if (child == 0) {
        release.reset();
        char byte;
        ssize_t length;
        do {
            length = read(reader.get(), &byte, sizeof(byte));
        } while (length < 0 && errno == EINTR);
        _exit(length == 0 ? 0 : 1);
    }

    reader.reset();
    const auto childStart = processStart(child);
    release.reset();
    siginfo_t info{};
    int observed;
    do {
        observed = waitid(P_PID, child, &info, WEXITED | WNOWAIT);
    } while (observed < 0 && errno == EINTR);
    const bool zombiePresent = observed == 0 && info.si_pid == child && info.si_code == CLD_EXITED &&
                               childStart && !processGone(child, *childStart);
    int status;
    pid_t reaped;
    do {
        reaped = waitpid(child, &status, 0);
    } while (reaped < 0 && errno == EINTR);
    check(reaped == child && WIFEXITED(status) && WEXITSTATUS(status) == 0, "reap the fixture child after observing exit");
    check(zombiePresent, "an exited child still has its generation in procfs until reaped");
    check(processGone(child, *childStart), "after reap the child's generation is gone");
}

void findsUniqueFilesInHome() {
    const auto process = inspectProcess(getpid());
    const auto home = fs::path("/home") / process.username;
    if (!inUserArea(process, (home / "fixture").string()) || access(home.c_str(), W_OK) != 0) {
        std::cout << "SKIP source and destination home fixture: no writable unprivileged home\n";
        return;
    }
    Root root(home);
    const auto input = root.path / ".input";
    const auto output = root.path / "output";
    std::ofstream(input) << "input";
    Fd readFd(open(input.c_str(), O_RDONLY | O_CLOEXEC));
    Fd writeFd(open(output.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0600));
    check(readFd && writeFd, "open fixture source and destination");
    writeFully(writeFd.get(), "abcd", 4);
    const auto found = findDestination(process);
    check(found && found->path == output && found->size == 4, "only the writable home file is the destination");
    {
        Fd another(open((root.path / "other").c_str(), O_CREAT | O_RDWR | O_CLOEXEC, 0600));
        check(another && !findDestination(process), "two writable home files are ambiguous");
    }

    const auto cache = root.path / ".local/share";
    fs::create_directories(cache);
    std::ofstream(cache / "input") << "cache";
    Fd cacheReader(open((cache / "input").c_str(), O_RDONLY | O_CLOEXEC));
    Fd cacheWriter(open((cache / "output").c_str(), O_CREAT | O_RDWR | O_CLOEXEC, 0600));
    check(cacheReader && cacheWriter, "open background files under a hidden directory");
    const auto source = findSource(process);
    const auto destination = findDestination(process);
    check(source && source->path == input && source->size == 5 &&
          destination && destination->path == output && destination->size == 4,
          "hidden-directory descriptors must not make the visible source or destination ambiguous");
}
void checksTemporaryFilesAgainstTheHomeFilesystem() {
    const auto process = inspectProcess(getpid());
    if (process.uid.value_or(0) < 1000 || process.username.empty()) {
        std::cout << "SKIP temporary destination fixture: no unprivileged user\n";
        return;
    }
    struct stat home{};
    check(stat("/home", &home) == 0, "stat home filesystem");
    for (const auto* parent : {"/tmp", "/var/tmp"}) {
        Root root(parent);
        const auto output = root.path / "output";
        Fd writer(open(output.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0600));
        check(static_cast<bool>(writer), "open temporary destination fixture");
        struct stat temporary{};
        check(fstat(writer.get(), &temporary) == 0, "stat temporary destination");
        const auto found = findDestination(process);
        if (temporary.st_dev == home.st_dev) {
            check(found && found->path == output, "within the home filesystem, infer the temporary destination");
        } else {
            check(!found, "ignore a temporary destination on another filesystem");
        }
        std::cout << "PASS temporary destination " << parent
                  << (temporary.st_dev == home.st_dev ? " same filesystem\n" : " different filesystem\n");
    }
}
}

int main() {
    findsUniqueFilesInHome();
    checksTemporaryFilesAgainstTheHomeFilesystem();
    auto mounts = parseMounts(
        "43 29 8:33 / /media/user/my\\040usb rw,nosuid shared:2 - ntfs3 /dev/sdc1 rw\n"
        "44 29 0:68 / /media/user/old\\011usb rw - fuseblk /dev/sdc1 rw,new\n"
        "45 29 8:1 / / rw - ext4 /dev/sda1 rw\n"
        "garbage\n");
    check(mounts.size() == 3 && mounts[0].path == "/media/user/my usb" && mounts[0].majorMinor == "8:33" &&
          mounts[1].path == "/media/user/old\tusb", "mountinfo fields and escapes");
    Root root;
    const auto usb = root.path / "devices/usb2/2-3.2";
    const auto iface = usb / "2-3.2:1.0";
    const auto partition = iface / "target2/block/sdc/sdc1";
    fs::create_directories(partition);
    fs::create_directories(root.path / "dev/block");
    fs::create_directories(root.path / "class/block");
    std::ofstream(usb / "idVendor") << "1234\n";
    std::ofstream(usb / "idProduct") << "5678\n";
    std::ofstream(usb / "serial") << "fixture-ab\n";
    std::ofstream(iface / "bInterfaceClass") << "08\n";
    fs::create_directory_symlink(partition, root.path / "dev/block/8:33");
    fs::create_directory_symlink(partition, root.path / "class/block/sdc1");
    const auto device = usbDevice(mounts[0], root.path);
    check(device && device->port == "2-3.2" && device->vidPid == "1234:5678" && device->serial == "fixture-ab",
          "NTFS3 block device traced to USB mass storage parent");
    check(usbDevice(mounts[1], root.path).has_value(), "FUSE mount with USB block source is recognized");
    check(!usbDevice(mounts[2], root.path), "non-USB block source ignored");
    std::ofstream(iface / "bInterfaceClass", std::ios::trunc) << "03\n";
    check(!usbDevice(mounts[0], root.path), "USB interface must be mass storage");
    const auto process = inspectProcess(getpid());
    check(process.start.has_value() && process.uid == getuid() && !process.program.empty() && !process.exe.empty(),
          "process snapshot uses real starttime and caller identity");
    detectsOnlyAGoneProcessGeneration();
    int usbFd, homeFd;
    {
        BatchMounts batch;
        const auto openRoot = [&] { return Fd(open(root.path.c_str(), O_PATH | O_DIRECTORY | O_CLOEXEC)); };
        usbFd = batch.usb(7, openRoot).get();
        homeFd = batch.home(openRoot).get();
        check(usbFd >= 0 && homeFd >= 0 && usbFd != homeFd &&
              batch.usb(7, openRoot).get() == usbFd && fcntl(usbFd, F_GETFD) >= 0,
              "batch owns and reuses the short-lived descriptors");
    }
    check(fcntl(usbFd, F_GETFD) < 0 && errno == EBADF &&
          fcntl(homeFd, F_GETFD) < 0 && errno == EBADF, "batch leaves zero open mount descriptors");
    std::cout << "kernel evidence tests passed\n";
}
