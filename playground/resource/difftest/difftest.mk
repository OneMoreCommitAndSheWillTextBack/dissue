DIFFTEST_RESOURCE_DIR := $(dir $(abspath $(lastword $(MAKEFILE_LIST))))
DISSUE_HOME ?= $(abspath $(DIFFTEST_RESOURCE_DIR)/../../..)
NEMU_HOME ?= $(abspath $(DISSUE_HOME)/../nemu)

DIFFTEST_NEMU_SO ?= $(NEMU_HOME)/build/riscv32-nemu-interpreter-so
DIFFTEST_SPIKE_SO ?= $(NEMU_HOME)/tools/spike-diff/build/riscv32-spike-so
DIFFTEST_NEMU_LINK := $(DIFFTEST_RESOURCE_DIR)nemu/ref.so
DIFFTEST_SPIKE_LINK := $(DIFFTEST_RESOURCE_DIR)spike/ref.so

DIFFTEST_REF ?= nemu

ifeq ($(filter none off 0,$(DIFFTEST_REF)),)
  ifeq ($(DIFFTEST_REF),nemu)
    DIFFTEST_TARGETS := $(DIFFTEST_NEMU_LINK)
  else ifeq ($(DIFFTEST_REF),spike)
    DIFFTEST_TARGETS := $(DIFFTEST_SPIKE_LINK)
  else ifneq ($(strip $(DIFFTEST_REF)),)
    DIFFTEST_CUSTOM_SO := $(DIFFTEST_REF)
    DIFFTEST_TARGETS := check-custom-difftest
  endif
endif

difftest: $(DIFFTEST_TARGETS)

difftest-all: $(DIFFTEST_NEMU_LINK) $(DIFFTEST_SPIKE_LINK)

check-custom-difftest:
	@if [ ! -f "$(DIFFTEST_CUSTOM_SO)" ]; then \
		echo "[Error] DIFFTEST_REF=$(DIFFTEST_CUSTOM_SO) does not exist"; \
		exit 1; \
	fi

$(DIFFTEST_NEMU_LINK): $(DIFFTEST_NEMU_SO)
	@mkdir -p $(dir $@)
	@ln -sfn $(abspath $<) $@
	@echo "linked $@ -> $(abspath $<)"

$(DIFFTEST_SPIKE_LINK): $(DIFFTEST_SPIKE_SO)
	@mkdir -p $(dir $@)
	@ln -sfn $(abspath $<) $@
	@echo "linked $@ -> $(abspath $<)"

.PHONY: difftest difftest-all check-custom-difftest
