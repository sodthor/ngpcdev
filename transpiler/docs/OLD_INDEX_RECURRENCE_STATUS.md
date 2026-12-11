# Old-index recurrence: validated opt-in

`AsmPatterns.foldOldIndexCopyBackedges` is included in register/save cleanup,
but defaults **off**. Enable experimentally with
`-Dngpc.oldIndexBackedges=true`. Validation below measures the opt-in candidate;
the workspace production ROM and default admission have not been changed.

It recognizes a bounded wide-register copy/update/old-index compare/edge-copy
sequence. It moves CP before flag-neutral 32-bit INC/DEC, writes the updated
counter, and inverts the backedge. Comparing the original index rather than
adjusting its bound preserves the final iteration and wrapping arithmetic.
It checks disjoint register-byte identities and dead counter/scratch/temp exit
values. Labels in the window, calls, unsupported shapes, and live values reject
matching. The original long backedge remains long until assembler shortening.

Added `AsmOptimizerOldIndexTest`: positive/negative shape tests and assembled
start values around the bound and unsigned wrap, with full live state and
device-write width/value/order comparisons. Its tracing Memory records logical
byte/word/dword writes without double-counting nested implementation accesses.
`AsmOptimizerPointerLifetimeTest` now also assembles its reused-cell fixtures
against device addresses and compares those traces, expecting two word writes.

## Validation retry completed

The runner `/tmp/run-recurrence-tests.py` now completes successfully. Executable
feedback found a case-preservation defect: parsed `.Lloop` became `.lloop` in
the emitted branch target. The rewrite now retains the original target spelling.

* Old-index regression: 3,105 checks / 2,048 assembled executions, including
  bound-adjacent and wrap inputs, register/status/memory and MMIO trace equality.
* Pointer lifetime regression with explicit MMIO traces: 11,733 checks /
  10,752 assembled executions (including the original 9,216 RAM executions).
* Generic suite passes. Full compiler suite passes 2,835 executions with the
  recurrence disabled, and another 2,835 with it explicitly enabled.
* Separate O3/no-inline gameplay fixture passes startup/ISR, palette, 3,519
  border states, shooting, 960 trajectory checks and 1,024 sprite API calls.

Evidence: `/tmp/recurrence-{old-index,pointer-mmio,generic,compiler}.log`,
`/tmp/recurrence-compiler-enabled.log`, `/tmp/recurrence-gameplay-enabled.log`.

## Identical-input ROM benchmark

Artifacts: `/tmp/recurrence-rom-ab-i43dl9c5`. Both variants start from exactly
the same preserved preoptimizer assembly/data and LLVM O3/inlining flags
(`-O3 -DSET_SPRITE_INLINE`, trusted BIOS). Only the recurrence admission differs.
Direct assembly and warning-driven shortening avoid Make regenerating candidates.
Input SHA256 is recorded in `summary.txt`; both startup checks pass.

| Mean renderer metric | Disabled | Enabled |
| --- | ---: | ---: |
| Modeled cycles | 57,808.9 | 56,418.5 |
| Instructions | 2,675.4 | 2,589.8 |
| Stack read bytes | 727.8 | 727.8 |
| Stack write bytes | 643.1 | 643.1 |
| Fetch bytes | 7,479.3 | 7,243.7 |

All 36 states match all 1,280 sprite/color bytes, and profile accounting passes.
This is 2.41% fewer modeled cycles and 3.20% fewer instructions. ROM size is
1,430,902 -> 1,430,891 bytes (11 bytes saved after branch shortening).
Compared with the preserved correct CC900 O3 **without SetSprite inlining**,
63,338.7 -> 56,418.5 cycles is a 10.93% reduction, with output equivalence.
This is neither hardware timing nor whole-game FPS.

Outstanding approved-plan work:

* Annotate current exact-pair dynamic profiles and rank hot candidate sequences.
* Add true pre-spill packed-byte IR selection; existing assembly cleanup is not
  a substitute for this task.

Use the preserved output-correct CC900 O3 non-inline baseline, not the discarded
inline experiment or the current output-mismatching rebuild. Hardware timing
and cross-project runtime remain unverified.