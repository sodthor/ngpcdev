# Copy-free private leaf pointer promotion

`AsmPatterns.promotePrivateLeafPointerFrame` runs after private-frame compaction
in the cleanup fixed point. It promotes the exclusive pointer cell of a four-byte
leaf frame to an unused ordinary callee-saved register and retargets both the
defining immediate-base/add computation and its final indirect write directly.
No intermediate pointer copies are introduced.

Before:

```asm
add xsp, -4
ld P, BASE
add P, INDEX
ld (xsp+0), P
; P is overwritten, other operations execute
ld P, (xsp+0)
ld a, (xsp+ARG)
ld (P), a
add xsp, 4
ret
```

After:

```asm
push T
ld T, BASE
add T, INDEX
; other operations retain their original order
ld a, (xsp+ARG)
ld (T), a
pop T
ret
```

T is chosen from unused XDE/XBC/XIX/XIY/XIZ, preferring XDE for its compact
indirect form. All alias bytes and implicit operation effects are considered.
The four-byte push replaces the four-byte frame, so incoming offsets remain
unchanged. The register's original value is restored on return.

Initial scope is a bounded, copy-free shape: one exclusive full-width private
cell, straight-line nonescaping leaf code, matching four-byte frame adjustments,
an immediate-base/add definition and a final indirect store. The original pointer
must die after the definition and after the retargeted store. Calls, labels,
stack changes, partial/overlapping cell accesses, live changed frame/return flags,
unknown effects, absent bank ABI and allocator-owned fences reject promotion.
All direct callers must overwrite returned flags; address-taking blocks it.
The profitability gate admits only the form replacing two private memory
instructions with no extra copies, plus push/pop instead of frame adjustments.
This is not a general register allocator or arbitrary spill promotion.

Regression working directory: `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmPatterns.java AsmOptimizer.java AsmOptimizerPointerPromotionTest.java
java AsmOptimizerPointerPromotionTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Assembled fixtures check live memory, SP/SR, all register banks and index
registers for XDE, XBC and index-register selection. Dead private frame/save
contents and declared scratch values are not API output; fixtures overwrite
scratch pointer values equally before the full-state comparison.

Baseline: `/tmp/ngpc-promotion-baseline/`; logs: `/tmp/promotion-*.log`.

## Project results

PDROMS3/4 SetSprite now computes the colour pointer directly in XDE and uses
`LD (XDE+0),A` for its final write. PUSH/POP XDE replaces the four-byte local
frame, with no pointer spill, reload or XHL-to-XDE copy. Exact sprite API checks
(1,024 calls) measure 21 -> 19 instructions and 566 -> 496 modeled cycles
(12.37% reduction). The 36-state same-O1 renderer comparison preserves all
sprite/color memory, 100,850.6 -> 97,943.1 cycles (2.88% reduction).

O1 and isolated O3/no-inline gameplay checks pass: startup/ISR, palettes,
shooting, 3,519 border states, 960 trajectory checks and sprite emission. PDROMS4
startup and sprite emission also pass. MIX and MODE7 workspace ROMs remain
byte-identical; MODE7 motion, specialization/group differential and live-save
interrupt checks pass. Game C and compiler flags are unchanged.

Promotion regressions pass 37 checks including 30 assembled executions, and
the generic optimizer suite passes. The full compiler suite passes all 2,709
assembled executions. Cycle figures are simulator-model results,
not physical-hardware gameplay timings.

MIX preopt/optimized gameplay differential validation passes. Final logs include
`/tmp/promotion-tests.log`, `/tmp/promotion-generic.log`,
`/tmp/promotion-pdroms3.log`, `/tmp/promotion-o3.log`,
`/tmp/promotion-bench.log`, `/tmp/promotion-mode7-bounds.log`,
`/tmp/promotion-mix-validation.log`, `/tmp/promotion-pdroms4.log` and
`/tmp/promotion-compiler.log`.