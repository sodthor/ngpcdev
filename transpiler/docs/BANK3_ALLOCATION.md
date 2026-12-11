# Optional bank-3 register allocation

## Flag and build

Default: **off**. Use `-Dngpc.useBank3=true` before the main class for both
`Ir2Tlcs900` and `AsmOptimizer`. The property expands the regular SSA promotion,
loop allocator and standalone allocated-frame promotion pools with BC3/DE3/HL3/
WA3. Existing banks remain first in the allocation order. Pools are initialized
when their classes load: select the property at JVM startup, not midway through
a translation.

All six LLVM makefiles forward `BACKEND_JAVA_FLAGS=-Dngpc.useBank3=true` to both
Java stages and stamp it so toggling the option regenerates output. Existing Clang, generic optimizer, BIOS and padding
selections are unchanged. Example:

```sh
make -C /home/i51314/ngpc/src/mode7 -f makefile.llvm BACKEND_JAVA_FLAGS=-Dngpc.useBank3=true
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm BACKEND_JAVA_FLAGS=-Dngpc.useBank3=true
python3 /home/i51314/ngpc/src/transpiler/validate_pdroms3_sprites.py --use-bank3
```

## ABI and safety

* Generated code still executes in current bank 0. Allocation uses explicit
  absolute-bank register operands, not `LDF 3`.
* Generated callees preserve their modified lanes with mirrored saves/restores.
  Loop-context compaction recognizes bank-3 byte/word aliases and cannot delete
  a full-register save while one of those lanes remains used.
* Nonraw interrupt handlers preserve all four full bank-3 registers around the
  entire body when enabled. Empty handlers still have no effects.
* Unknown raw calls preserve bank 3 as part of the caller's raw-call fallback.
  Known raw effects include bank-3 aliases. Even trusted BIOS wrappers retain
  bank-3 clobbers: trusting the old wrapper convention is not permission to
  overwrite new bank-3 homes.
* Mixed inline-assembly functions reserve bank 3. Raw assembly itself remains
  verbatim and is not rewritten. Existing bank-zero/BIOS wrapper contracts still
  apply; this option is not a proof about arbitrary external BIOS implementations.
* Optimizer liveness already models all four physical banks. New allocations are
  property-gated; interpreting/removing existing bank-3 saves is alias-aware even
  when the allocation option is off.

## Executed validation

ROM sweep artifacts: `/tmp/bank3-roms-tb1ehbbs`.
PDROMS3 direct-call artifacts: `/tmp/ngpc-pdroms3-sprites-piydltjx`.
Unit/compiler artifacts: `/tmp/bank3-unit-tests`.
Production ROMs/maps were not replaced. Other generic optimizations were enabled
in the five-ROM isolated sweep, with losing address-recurrence options off.
PDROMS3 retained its current makefile selections and used a no-inline O3 fixture.

* MODE7: graphics/motion, all-bank ISR sentinels, 224 identical cameras/448
  renderer executions checking 8192 tile bytes and saved registers/stack; four
  additional interrupt comparisons (16 injected VBLs). Because specialization
  fails closed with changed allocation, interrupts use an explicit test-only
  timed fallback at 10k-instruction intervals rather than nonexistent guard labels.
* SAMPLE_2: preopt and optimized animation/graphics/palette/tile checks and four
  movement-direction golden outcomes.
* Bomberman: preopt and optimized 30-million-instruction single-player runs with
  VBL interrupts, menu/game/movement checkpoints and ROM-range guards.
* MIX: preopt and optimized string rendering, Gems/Vexed/Dynamate input,
  selection, removal/gravity, 538 Vexed boards, 30 Dynamate boards, save loading
  and Gems progression/level-up tests. Direct-call symbols retained with no-inline.
* PDROMS4: startup to presentation, all ISR bank/index/SR/stack checks and timer
  paths. Full puzzle gameplay is outside this smoke test.
* PDROMS3: startup/ISR; 30 palette uploads, 3519 enemy-border states, eight
  power/speed cases, 32 scrolling shot renders, 960 trajectory/render checks,
  64 backward-scroll tile-oracle cases and 1024 sprite-emission calls.
* Generic optimizer suite and loop allocator tests pass with bank 3 enabled.
  Compiler correctness suite passes **2987 assembled executions**. Focused
  flag tests cover off/on admission, mixed-asm reservation, symmetric saves,
  standalone optimizer promotion and partial-lane loop-save retention.
* Assembled raw-call ISR fixture explicitly clobbers bank 3 and verifies all
  banks, XIZ, SR and stack survive interrupt return.

## Current-backend re-measurement

With the current backend (MODE7 group-bounds specialization removed) bank 3 is
no longer a regression in the simulator: MODE7 identical-camera cycles -0.69%
(224/224 cameras faster, per-camera -2.79% .. -0.45%), PDROMS3 `enemiesMove`
-4.82% (1000 cases, all passing), startup/ISR checks pass. ROM size grows on
all six projects. It stays off by default because the hardware guide reserves
bank 3 for the system (Hardware-Registers.md G8) and this cannot be verified in
the simulator. The table below is the historical measurement.

## MODE7 performance: historical measurement

Matched same-backend, same-IR, generic-options-on off/on results:

| Metric | Bank 3 off | Bank 3 on |
| --- | ---: | ---: |
| Motion mean update cycles | 2,534,242 | 2,847,393 |
| Ten-call mean update cycles | 2,495,489 | 2,811,213 |
| Ten-call mean instructions | 135,506 | 154,088 |
| Identical-camera aggregate cycles | 484,345,190 | 519,109,004 |
| ROM bytes | 319,941 | 319,027 |

Identical-camera aggregate cost **increases 7.177%**; individual cameras range
from -2.807% to +13.340%. Motion mean increases about 12.36%, and the ten-call
probe increases about 12.65%. Motion scripts have different camera sampling
because the slower renderer completes fewer updates in the fixed VBL window;
the identical-camera differential is the controlled comparison.

Bank 3 changes allocation enough that `mode7_group_bounds.py` rejects the
renderer as different from its validated fixture and leaves it unspecialized.
This rejection is intentional safety behavior, not an assembly error. The old
specialization was not broadened or bypassed in this change. ISR full-bank saves
also add work. The ROM shrinks 914 bytes, but speed regresses, so keep the flag
off unless evaluating another project/workload.

Simulator tests are not hardware timing, real BIOS/audio validation, multiplayer
coverage or exhaustive gameplay. Hardware confirmation is still required.