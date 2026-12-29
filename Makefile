DISSUE_HOME := $(abspath $(dir $(lastword $(MAKEFILE_LIST))))
export DISSUE_HOME

BUILD_DIR ?= ./build/
PRJ ?= playground
TARGET ?= npc
PYTHON ?= python3
IPC_PROFILE_SCRIPT := $(abspath $(DISSUE_HOME)/scriptpy/ipc_profile.py)

ifdef DIFF
DIFFTEST_REF ?= $(DIFF)
endif
TEST_MAKE_ARGS = $(if $(origin DIFF),DIFF=$(DIFF),) $(if $(origin JOBS),JOBS=$(JOBS),)

test: test-riscv32i test-riscv32im test-riscv32ima
	$(PYTHON) $(IPC_PROFILE_SCRIPT)

profile-log: test

test-riscv32i: verilator-exec difftest
	$(MAKE) -C test run EXT=riscv32i $(TEST_MAKE_ARGS)

test-riscv32im: verilator-exec difftest
	$(MAKE) -C test run EXT=riscv32im $(TEST_MAKE_ARGS)

test-riscv32ima: verilator-exec difftest
	$(MAKE) -C test run EXT=riscv32ima $(TEST_MAKE_ARGS)

tb testbench: verilator-exec difftest
	$(MAKE) -C test run $(TEST_MAKE_ARGS)

tb-list testbench-list:
	$(MAKE) -C test list

tb-clean testbench-clean:
	$(MAKE) -C test clean

help:
	$(MILL) -i $(PRJ).runMain Elaborate --help

reformat:
	mill -i __.reformat

checkformat:
	mill -i __.checkFormat

bsp:
	mill -i mill.bsp.BSP/install

idea:
	mill -i mill.idea.GenIdea/idea

clean:
	-rm -rf $(BUILD_DIR)

distclean: clean tb-clean clean-syn
	-rm -rf $(DISSUE_HOME)/out $(DISSUE_HOME)/run

include scriptmk/run.mk
include scriptmk/syn.mk

verilog: $(CHISEL_DONE_STAMP)

verilog-synth: $(CHISEL_SYN_DONE_STAMP)

verilator: $(VERILATOR_DONE_STAMP)

print-filelist: verilog
	@sed '/^[[:space:]]*$$/d; s#^#$(abspath $(RTL_OUTPUT_DIR))/#' "$(RTL_FILELIST)"

print-synth-filelist: verilog-synth
	@grep -Ev '^[[:space:]]*$$' "$(SYN_RTL_FILELIST)" | grep -Ev '$(SYN_RTL_EXCLUDE)' | sed 's#^#$(abspath $(SYN_RTL_OUTPUT_DIR))/#'

.PHONY: verilog verilog-synth verilator print-filelist print-synth-filelist test profile-log test-riscv32i test-riscv32im test-riscv32ima tb testbench tb-list testbench-list tb-clean testbench-clean help reformat checkformat bsp idea clean distclean
