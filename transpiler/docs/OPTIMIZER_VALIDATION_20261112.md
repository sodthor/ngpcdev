# Four-project optimizer validation — 2026-11-12

> **Follow-up fixes applied and validated:** the original failures below describe
> the pre-fix snapshot. The full correctness suite now passes with all assertions
> enabled: **2,655 assembled executions**, including new escaped-alloca and
> outgoing-argument regressions. Generic suites pass (register-liveness coverage
> increased to 3,131 checks). No structural assertions were bypassed.
>
> Fixed save-cleanup boundaries at allocation fences/END and preserved the ABI
> marker in isolated fixtures. Fixed translation-time spill forwarding across
> stack/call/alias barriers: GEMS's row argument was incorrectly replaced with its
> tile argument after a push. Fixed promotion of escaped allocas in both initial
> allocation and bank coalescing: Dynamate's cursor locals were held in registers
> without coherent addressable memory. Dead-store cleanup now preserves stores
> at call/stack-address barriers. The Dynamate engine fixture also advances its
> existing animation clock and restores it in `finally`.
>
> Added `/home/i51314/ngpc/src/transpiler/validate_mix.py` and MIX's
> `validate-optimizer` make target. They build a scratch `-O1 -fno-inline` fixture
> so direct-call symbols survive, without changing production OPT. Both preopt
> and optimized fixtures now pass **all** Vexed/Dynamate/GEMS gameplay tests,
> including 538 Vexed boards, 30 Dynamate boards, 129 gauge values, 64 level-up
> cases and 143 natural successful GEMS moves. Validated the actual make target;
> artifacts: `/tmp/ngpc-mix-validation-oyehz98o`.
>
> Rebuilt all four default pipelines in scratch copies with the fixes. Both
> variants assembled and converted successfully; MODE7 graphics/ISR/motion,
> SAMPLE_2 animation/movement and Bomberman 30-million-instruction checks passed.
> Default MIX rendering passed; its broad direct-call tests still require the
> dedicated fixture because production inlining is intentionally unchanged.
> Final optimized default ROM sizes: MODE7 319,087; SAMPLE_2 9,794;
> MIX 899,590; Bomberman 1,937,031 bytes. Small size increases reflect conservative
> correctness guards. Follow-up logs: `/tmp/ngpc-fixes-20261112`.
>
> To rerun: `make -C /home/i51314/ngpc/src/mix -f makefile.llvm validate-optimizer`.
> Existing production ROMs/maps/classes were not overwritten; rebuild normally
> to use the fixes. Hardware/timing limitations below still apply.

## Scope and method

Validated the source-built Java backend and the standalone `AsmOptimizer.runPasses`
pipeline for `/home/i51314/ngpc/src/mode7`, `/home/i51314/ngpc/src/SAMPLE_2`,
`/home/i51314/ngpc/src/mix`, and `/home/i51314/ngpc/src/bomberman`.

All four current `makefile.llvm` files default to **clang-22, -O1** and invoke
`Ir2Tlcs900 --auto-register-allocation`, followed by `AsmOptimizer -v`.
The README's older default-level table is not accurate for these makefiles.

Compiled all backend, test, and simulator Java sources into an independent class
directory using JDK 25. Recompiled every makefile-listed C input in scratch copies
with its project's compiler options. Generated matching assembly/data files,
saved the pre-standalone-optimizer assembly, and assembled both variants with
AS/P2BIN through Wine. Used the case-sensitive `-U` option for MIX and Bomberman,
as their existing build scripts do. Applied the existing warning-driven jump
shortening until stable to both variants. Every final assembly reported zero
errors, and every ROM conversion succeeded.

The preopt baseline already contains translation-time optimization: it is not
unoptimized C or assembly. Size differences below measure the additional
standalone optimizer plus each variant's final jump shortening.

Scratch artifacts and logs: `/tmp/ngpc-validation-20261112`.
Validation driver: `/tmp/ngpc_validate_20261112.py`.
Project source, makefiles, generated assembly, ROMs, maps, and existing backend
class files were not replaced. This report is the only repository addition.

## Default-pipeline results

| Project | Assembly lines before → after standalone optimizer | ROM bytes before → after | Bytes saved |
| --- | ---: | ---: | ---: |
| MODE7 | 1,803 → 1,725 | 319,355 → 319,081 | 274 |
| SAMPLE_2 | 1,866 → 1,588 | 10,721 → 9,794 | 927 |
| MIX | 31,970 → 30,131 | 905,799 → 899,461 | 6,338 |
| Bomberman | 20,511 → 19,226 | 1,941,109 → 1,936,972 | 4,137 |

Per-phase line-change statistics are preserved in
`/tmp/ngpc-validation-20261112/{mode7,SAMPLE_2,mix,bomberman}-optimize.log`.
The production verbose mode only reports phases whose line count changes;
same-length rewrites and phases that do not match are not individually reported.
Line-count growth is not necessarily a regression: MODE7's allocated-frame-slot
promotion adds six lines while replacing stack traffic with bank registers.

### MODE7: passed, both variants

- Startup/first-frame graphics (`Mode7GraphicsTest`).
- ISR general/index register preservation (`IsrRegisterPreservationTest`).
- Complete default 960-frame racing script (`Mode7MotionBench --verify`).
  Preopt: **33 verified update calls, 0 failures**. Optimized: **34, 0 failures**.
- Simulator mean cycles/update: 2,850,968 before vs 2,836,723 after (~0.50% lower).
  The script is VBlank-driven, so the variants execute different update counts;
  final camera positions are not a strict lockstep differential oracle.

### SAMPLE_2: passed, both variants

- Sprite animation: 12 iterations, two animation states and multiple sprite tiles.
- Initial graphics/palettes and all 420 initial map entries.
- Four-direction movement golden outcomes and completed-frame level tiles.

### Bomberman: passed, both variants

- `BombermanDrive`: 30,000,000 instructions per variant with VBlank interrupts.
- Both reached single-player `game()` and `moveChar()`; neither entered duel mode,
  halted, left ROM, or tripped the stuck-loop assertion.
- Final tile and palette signatures matched. Map signatures differed; because
  execution is instruction-budgeted and timings change, this is not a lockstep
  game-state equivalence test.
- This uses the LLVM-oriented driver, not `BombermanCc900Test`, whose direct-call
  argument ABI is for the cc900 ROM.

### MIX: partial validation, both variants

- `GemsStringRenderTest`: **112 rendering executions passed per variant**, including
  the menu-font source comparison and first-animation-frame checks.
- `GemsLevelUpTest --gauge-only`: **129 gauge values passed per variant**.
- Full `VexedTest` cannot start: `_vexed_check` is absent from both default ROM maps.
- Full `GemsLevelUpTest` passes its gauge section, then cannot call the absent
  `_gems_hideBoard`. Clang's default inlining removes these standalone entry points.
  These are coverage blockers, not demonstrated standalone-optimizer regressions.

An additional **nondefault `-O1 -fno-inline` MIX build** retained those functions
and assembled both variants successfully. Its broader checks still did not pass:

- Vexed's first push/gravity/removal and Dynamate selection passed, including
  **1,024 move-then-select cases per variant**; then `_dynamate_getMove` timed out.
- Gauge rendering failed identically before and after standalone optimization:
  gauge 0, row 17, actual `1845`, expected `1A46`.

These failures already occur in the preopt baseline. Translation-time/backend,
simulator, and harness assumptions remain possible causes; no root-cause claim
is made here. The nondefault build is not evidence that the default gauge fails.

## Shared regression suites

`AsmOptimizerGenericTest --suite` passed using freshly compiled source:

- Generic patterns: **23,781 checks**.
- Register liveness: **3,116 checks**.
- Mask chains: **262,212 checks**.
- All invoked address, bank, byte, color/bit, computed-copy, dead-spill,
  direct-load, follow-up, PHI, saved-byte, unused-index, zero-extension and
  loop-allocation optimization suites passed.

Eleven unmodified focused assembled correctness modes passed: pointer-select,
direct-loads, ALU folds, GEP scratch, spill-add, volatile, follow-ups, counter,
branches, select-byte and store-select. Together they executed **1,803 assembled
fixtures** (coverage overlaps the full suite; do not add them as unique cases).

Simulator multiplication, register shifts/division, video memory and sound memory
regressions passed. Timing-model regression was rerun using its actual package
name, `sim.TimingModelTest` (its file lives under `sim/tests`).

## Important failure: unmodified full correctness suite is NOT green

`Ir2Tlcs900CorrectnessTest` failed before its bulk assembly/execution stage:

```text
loop_offset_8_neg: protected optimization not fence-local
```

Artifacts: `/tmp/ngpc-correctness-5537559680926068163`.

The isolation helper omits the module's `; register-bank-abi: current=0` marker.
A scratch-only copy of the test preserving that marker advanced further, but
still failed at `loop_diamond`. Artifacts:
`/tmp/ngpc-correctness-12706310927129410955`.

A diagnostic diff showed the context-optimized body retained the XIX/XIY/XIZ
push/pop pairs while the isolated optimized body removed them. Thus preserving
the ABI marker alone does not restore the claimed fence-locality contract.
Production source and test assertions were not modified.

To separate the structural contract failure from executable semantics, a second
scratch-only test copy bypassed **only** assertions whose message contains
`protected optimization not fence-local`. All other assertions, assembly, and
execution checks remained enabled. That diagnostic run passed **2,651 assembled
executions**. Its log is
`/tmp/ngpc-validation-20261112/correctness-semantic-only.log`; the modified test
source is under `/tmp/ngpc-validation-20261112/semantic-test-classes`.

This is a qualified semantic-validation result, **not a passing unmodified full
test suite**. The fence-locality failure and MIX coverage gaps prevent an
unqualified all-green conclusion.

## Limits and follow-up

No optimizer production changes were made, no other Clang optimization levels
were certified, and no physical hardware playthrough was performed. Simulator
cycle counts are comparative estimates. Audio timing, serial-link play,
interrupt timing and unexercised game paths need further hardware/runtime checks.

Recommended next work: repair the isolation/context contract test and investigate
the context-sensitive save cleanup; make MIX gameplay tests robust to inlining;
then diagnose the preopt failures in the nondefault no-inline MIX build without
attributing them prematurely to the standalone optimizer.