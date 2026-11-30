CXXFLAGS ?= -O2 -g
CHECK_FLAGS = -std=c++17 -Wall -Wextra -Werror
IPC_LIBS = -Wl,--export-dynamic-symbol=qb_ipcc_connect -lusbguard -lqb
OUT ?= ../../target/usbshield-revoke-helper

.PHONY: all test
all: $(OUT)/usbshield-revoke-helper

$(OUT)/usbshield-revoke-helper: revoke-helper.cpp daemon-connection.cpp daemon-connection.hpp kernel-evidence.hpp revoke-protocol.hpp
	mkdir -p "$(OUT)"
	$(CXX) $(CPPFLAGS) $(CXXFLAGS) $(CHECK_FLAGS) $(LDFLAGS) revoke-helper.cpp daemon-connection.cpp -o "$@" $(IPC_LIBS)

$(OUT)/revoke-helper-test: revoke-helper-test.cpp kernel-evidence.hpp revoke-protocol.hpp
	mkdir -p "$(OUT)"
	$(CXX) $(CPPFLAGS) $(CXXFLAGS) $(CHECK_FLAGS) revoke-helper-test.cpp -o "$@"

$(OUT)/daemon-connection-test: daemon-connection-test.cpp daemon-connection.cpp daemon-connection.hpp kernel-evidence.hpp revoke-protocol.hpp
	mkdir -p "$(OUT)"
	$(CXX) $(CPPFLAGS) $(CXXFLAGS) $(CHECK_FLAGS) $(LDFLAGS) daemon-connection-test.cpp daemon-connection.cpp -o "$@" $(IPC_LIBS)

test: $(OUT)/revoke-helper-test $(OUT)/daemon-connection-test
	"$(OUT)/revoke-helper-test"
	"$(OUT)/daemon-connection-test"
