# Simulator timing model

`sim/Cpu`, `sim/Memory` and `sim/BusModel` reproduce the instruction timing of the ngpcraft C++ core
(`ngpcraft-emu/sources/cpp`, the "silicon" model: `ngpc_set_timing_silicon`, `bus_sim`). That core is calibrated
against 30+ measurements taken on a real console (mean error 0.12% on the 26-case corpus). Before 2026-12-17 the
simulator used a flat additive model (3 clocks per fetched cartridge byte, 4 per data access, 10 per display
write, hand-entered states); it reported about 65% more active cycles per Xenon frame than the C++ core and could not
see code-size or alignment effects correctly.

## Model

One 16-bit/8-bit bus serves prefetch and data. Every bus cycle is 4 clocks.

| Piece | Behaviour | Where |
|---|---|---|
| Execution | Toshiba states x 2 clocks, from `InsnCost` (sub-opcode row + addressing-mode adder of list (10)); C7/D7/E7 prefix +1 state; reg shifts `3 + n/4` | `InsnCost`, `InsnCostTables` |
| Instruction fetch | RAM/BIOS: 16-bit, aligned word = 1 bus cycle; cartridge: 8-bit, 1 byte per bus cycle. Queue: 3 bytes (cartridge code), 6 bytes (RAM/BIOS code) | `BusModel` |
| Duration | `max(fetch stall + execution, bus time)`; the bus prefetches in the time left | `BusModel.settle` |
| Data access | One bus cycle per 16-bit word and direction (aligned word 1, odd word 2, long 2, odd long 3); cartridge and SFR bytes one cycle each. Reads inside the instruction's own 8 bytes count as fetch | `BusModel.note` |
| Taken branch | Bus keeps prefetching sequentially for 4 clocks, then redirects (`jp`/`call #16/#24` always redirect) | `BusModel.settle` |
| K2GE throttle | +4 clocks per access: writes to 0x8200-0xBFFF and reads of 0x9000-0xBFFF during the active picture; not in VBlank, not inside block copies | `Memory` |
| Block copy | `LDIR/LDDR` 14 clocks per iteration (+2 on the last, +2 per byte read from the cartridge), queue left empty afterwards | `Cpu.settleInstruction` |
| MUL/DIV reg-reg | Toshiba list: MUL 11/14, MULS 9/12, DIV 15/23, DIVS 18/26 states (byte/word) | `gen_cost.py` |
| Interrupt | Harness calls `cpu.interruptEntry()` after it sets the PC: 18 states acceptance + 25 states of BIOS dispatch stub (`push`, `push`, `ret`), queue refilled at the handler for 12 clocks; `reti` returns the interrupted code's queue | `Cpu`, `NgpcTiming` |

Not modelled: HALT idling, micro-DMA, the BIOS itself (`swi` is handled by the harness, 19 states), Z80, and
hardware registers that change by themselves (RAS.V, timers). A polling loop on such a register therefore runs
a different number of iterations than on the console.

## Validation

Everything below was run on 2026-12-17 against the C++ core built on Linux (`cmake -S ngpcraft-emu/sources/cpp
-B /tmp/ngpccore/build`; point `NGPC_CORE` at the resulting `ngpc_core.so`).

* `sim.InsnCostCheck` (`sim/tests`): `InsnCost` against 18,746 encodings swept through the C++ core
  (`timing_oracle/sweep.py`, `export_cases.py`). The register-register MUL/DIV and shift rows follow formulas
  and are excluded.
* `timing_oracle/lockstep.sh rom tag frames count`: snapshots the C++ core (CPU, RAM, VRAM, raster phase) in the
  middle of a running game, replays it in the Java `Cpu`, and compares cycles instruction by instruction.
  `lockall.sh` runs it over the cc900 and LLVM builds of Xenon, PDROMS3, PDROMS4, MODE7, Bomberman, MIX,
  SAMPLE_2 and PocketRace, 4-7 snapshots of 6,000-8,000 instructions each: **cycle-exact** (0 mismatches over
  more than 700,000 instructions). The only differences are loops that poll a hardware register
  (`ld A,(0x8009)` RAS.V), where the instruction stream itself diverges.
* `sim.TimingModelTest`: bus-cycle examples (aligned/odd word, direction change, K2GE throttle, 8-bit cartridge).

## Regenerating the tables

`InsnCostTables.java` is generated: `sweep.py single reg mem` runs every encoding through the C++ core with
default (state-count) timing, `gen_cost.py` checks that the memory rows decompose into base + addressing-mode
adder (0 inconsistencies) and writes `/tmp/InsnCostTables.java`.

## Effect on earlier figures

The simulator now reports about 105,000 active cycles per Xenon frame (cc900) instead of about 173,000; relative
differences between builds are smaller for pure instruction savings (Xenon cc900 optimizer: -2.44% instead of
-3.34%; LLVM build: -6.59% active cycles, VBlank ISR -54.7%) and code-size savings now count (cartridge fetch is
4 clocks per byte). Treat figures quoted in older reports as measured with the previous model.
