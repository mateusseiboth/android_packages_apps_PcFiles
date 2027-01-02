# Host build of pc-sharesd (a compile check and host trials without mounts). The device build uses Android.bp.
#   make          build the host binary: build/pc-sharesd --socket PATH --media DIR --trust-self
CC ?= cc
CFLAGS ?= -O1 -g -Wall -Wextra -Werror -std=gnu11
BUILD := build
SRCS := $(wildcard src/*.c)

all: $(BUILD)/pc-sharesd

$(BUILD):
	mkdir -p $@

$(BUILD)/pc-sharesd: $(SRCS) $(wildcard src/*.h) | $(BUILD)
	$(CC) $(CFLAGS) -o $@ $(SRCS)

clean:
	rm -rf $(BUILD)

.PHONY: all clean
