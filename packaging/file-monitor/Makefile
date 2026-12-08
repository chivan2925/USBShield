CXXFLAGS ?= -O2 -g
CHECK_FLAGS = -std=c++17 -Wall -Wextra -Werror
OUT ?= ../../target/usbshield-file-monitor

.PHONY: all test
all: $(OUT)/usbshield-file-monitor

$(OUT)/usbshield-file-monitor: file-monitor.cpp fanotify-records.cpp core.cpp queue.cpp json-record.cpp kernel-evidence.cpp core.hpp file-descriptor.hpp fanotify-records.hpp kernel-evidence.hpp queue.hpp
	mkdir -p "$(OUT)"
	$(CXX) $(CPPFLAGS) $(CXXFLAGS) $(CHECK_FLAGS) $(LDFLAGS) file-monitor.cpp fanotify-records.cpp core.cpp queue.cpp json-record.cpp kernel-evidence.cpp -o "$@"

test: $(OUT)/core-test $(OUT)/fanotify-records-test $(OUT)/queue-test $(OUT)/kernel-evidence-test
	"$(OUT)/core-test"
	"$(OUT)/fanotify-records-test"
	"$(OUT)/queue-test"
	python3 json-record-test.py "$(OUT)/queue-test"
	"$(OUT)/kernel-evidence-test"

$(OUT)/core-test: core-test.cpp core.cpp core.hpp
	mkdir -p "$(OUT)"
	$(CXX) $(CPPFLAGS) $(CXXFLAGS) $(CHECK_FLAGS) $(LDFLAGS) core-test.cpp core.cpp -o "$@"

$(OUT)/fanotify-records-test: fanotify-records-test.cpp fanotify-records.cpp json-record.cpp fanotify-records.hpp queue.hpp core.hpp
	mkdir -p "$(OUT)"
	$(CXX) $(CPPFLAGS) $(CXXFLAGS) $(CHECK_FLAGS) $(LDFLAGS) fanotify-records-test.cpp fanotify-records.cpp json-record.cpp -o "$@"

$(OUT)/queue-test: queue-test.cpp queue.cpp json-record.cpp queue.hpp core.hpp file-descriptor.hpp
	mkdir -p "$(OUT)"
	$(CXX) $(CPPFLAGS) $(CXXFLAGS) $(CHECK_FLAGS) $(LDFLAGS) queue-test.cpp queue.cpp json-record.cpp -o "$@"

$(OUT)/kernel-evidence-test: kernel-evidence-test.cpp kernel-evidence.cpp kernel-evidence.hpp core.cpp core.hpp file-descriptor.hpp
	mkdir -p "$(OUT)"
	$(CXX) $(CPPFLAGS) $(CXXFLAGS) $(CHECK_FLAGS) $(LDFLAGS) kernel-evidence-test.cpp kernel-evidence.cpp core.cpp -o "$@"
