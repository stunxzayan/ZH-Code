CXX ?= clang++
CXXFLAGS ?= -O2 -std=c++17 -Wall -Wextra -pthread

all: zh_lane

zh_lane: zh_lane.cpp
	$(CXX) $(CXXFLAGS) -o $@ $<

test: zh_lane
	python3 tests/test_lane.py

fuzz: zh_lane
	ZH_LANE_FUZZ_ITERS=2000 python3 tests/test_lane.py LaneTests.test_request_parser_fuzz_keeps_lane_alive

clean:
	rm -f zh_lane

.PHONY: all test fuzz clean
