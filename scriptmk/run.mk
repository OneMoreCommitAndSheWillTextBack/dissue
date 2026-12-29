RUN_MK_DIR := $(dir $(abspath $(lastword $(MAKEFILE_LIST))))
DISSUE_HOME ?= $(abspath $(RUN_MK_DIR)/..)

include $(RUN_MK_DIR)/build.mk
include $(PRJ)/resource/difftest/difftest.mk

DIFFTEST_REF ?= nemu
ifeq ($(filter none off 0,$(DIFFTEST_REF)),)
  ifneq ($(strip $(DIFFTEST_REF)),)
    DIFFTEST_ARGS ?= --difftest-ref $(DIFFTEST_REF)
  endif
endif

BATCH ?= 1
ifneq ($(filter 1 yes true,$(BATCH)),)
  BATCH_ARGS ?= --batch
endif

WAVE_PATH ?= $(DISSUE_HOME)/run/wave.vcd
KONATA_PATH ?= $(DISSUE_HOME)/run/konata.log

IMAGE_ARGS = $(if $(strip $(IMAGE)),--image $(abspath $(IMAGE)),)
WAVE_ARGS = $(if $(filter 1 yes true,$(WAVE)),--wave --wave-path $(WAVE_PATH),)
KONATA_ARGS = $(if $(filter 1 yes true,$(KONATA)),--konata-path $(KONATA_PATH),)

TRACE_ARGS += --wave-path $(WAVE_PATH) --konata-path $(KONATA_PATH)
DEFAULT_ARGS += $(BATCH_ARGS) $(TRACE_ARGS) $(DIFFTEST_ARGS)

ARGS ?= $(BATCH_ARGS) $(DIFFTEST_ARGS) $(IMAGE_ARGS) $(WAVE_ARGS) $(KONATA_ARGS) $(EXTRA_ARGS)

run: verilator-exec difftest
	$(VERILATOR_EXEC) $(ARGS)

sim: $(WAVE_PATH)
	gtkwave $(WAVE_PATH)

.PHONY: run sim
