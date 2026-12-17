CXX ?= clang++
CXXFLAGS ?= -O2 -std=c++17 -Wall -Wextra -pthread

all: zh_lane

zh_lane: zh_lane.cpp
	$(CXX) $(CXXFLAGS) -o $@ $<

test: zh_lane
	python3 tests/test_lane.py

clean:
	rm -f zh_lane

.PHONY: all test clean
