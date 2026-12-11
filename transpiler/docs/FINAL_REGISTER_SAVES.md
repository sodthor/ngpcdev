# Final unused callee-save cleanup

`AsmOptimizer` now ends with `removeUnusedRegisterSaves[final]`, after late
high-word and byte-extension selection. It reuses the existing physical-byte
proof rather than a text-only search for the saved register's spelling.

The existing pass now recognizes outer and nested `INC/DEC count,XSP` stack
adjustments (legal counts 1..8). Previously it recognized outer frames only
as ADD XSP,-N / ADD XSP,N; small frames selected as DEC/INC could therefore
hide unused prologue/epilogue saves. Register INC/DEC are flag-neutral, so the
new shapes do not require a dead-return-status proof. ADD-based adjustments
still require the existing flag proof.

Mirrored saves are removed only when all their physical bytes are untouched;
32-bit saves can retain only their used low word. Incoming stack arguments
are rebased by the removed bytes, local offsets are unchanged, and nested
stack depths must agree on every control-flow merge. External entry into a
local label, access to saved bytes/return address, invalid displacement,
escaping stack addresses, bank/status changes and opaque instructions/calls
block the transformation. Q operands remain conservative barriers.

Unmentioned registers are not necessarily unused: callees and interrupt
dispatch can touch them implicitly. This pass does not blindly delete ISR
saves or assume unknown calls preserve registers. Deleted PUSH writes below
SP are dead stack storage, not an observable output; arguments and live
caller memory must remain identical.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmPatterns.java AsmOptimizerFinalSaveTest.java
java AsmOptimizerFinalSaveTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The new test passes 10,555 checks, including 10,240 assembled executions
covering ordinary/index/absolute-bank saves, word/dword sizes, nested
flag-neutral frames, both conditional paths and random initial state. It
checks every register bank, index/SP/status, live memory, smaller encoding
and fewer modeled cycles. Generic suites pass. Project baselines are in
`/tmp/ngpc-final-save-baseline/`; serial build/validation logs are
`/tmp/final-save-*.log`. Compiler flags and game C are unchanged.

Applying only this save pass to the saved MIX input removes four prologue/
epilogue pairs from `_gems_hurryUp` (eight instructions); MIX workspace ROM
shrinks by 24 bytes. The pass alone makes no change to saved PDROMS3/4
assembly; whole-rebuild differences are not attributed to this pass. PDROMS3
startup/colour/border/shoot/trajectory/sprite and isolated O3 checks pass;
same-state renderer remains 93,434.1 modeled cycles. MODE7 motion validation
passes with unchanged timing. No hardware timing claim is made.
All 2,709 assembled compiler executions, PDROMS4 startup/ISR, MODE7
specialization/group/interrupt and MIX preopt/optimized gameplay checks pass.
MODE7 ROM is not byte-identical: the stricter external-label guard retains a
full XDE1 save in SL_LoadData instead of narrowing it; the motion benchmark
and specialized renderer remain validated and unchanged in timing.

## Follow-up: flag kills in direct callees

The save-removal status proof now also recognizes a known direct callee that
kills incoming arithmetic flags before any read. It follows flag-neutral
register/memory loads, valid register saves, immediate pushes and register
INC/DEC, and local unconditional branches. It may recurse through direct
calls (maximum depth 32); unknown, duplicate or recursive targets, flag
consumers, partial flag writers, status/bank operations and unresolved
branches fail closed. A flag-neutral return is deliberately not a kill.
This analysis is additive to the existing local proof and is used only for
save/frame relocation, not to relax other instruction-selection passes.

The mixed DEC-allocation / ADD-release frame in PDROMS3 `_loadCommon` was
blocked because its callers immediately call `_addEnnemies` or `_addBoss`.
The new proof can establish that those callees kill the returned status.
It removes the physically unused XDE2, XBC and XIY save/restore pairs.
RWA2 in `_showSprites` and RDE2 in `_printHC` remain necessary: their RA2
and RE2 byte lanes are used. Byte-only save narrowing is not part of this
change.

Tests include nested direct-call kills and negative carry/conditional branch/
status/unknown/recursive/ambiguous-target/partial-writer cases. The assembled
test includes 1,024 additional call-aware executions comparing full caller-
live state and saved registers, live memory, encoding and modeled cycles.
Baselines: `/tmp/ngpc-call-flags-baseline/`; final-revision validation logs:
`/tmp/call-flags-final-*.log`.

Final tests: 11,601 checks / 11,264 assembled differential executions; generic
suites and 2,709 assembled compiler executions pass. The rebuilt `_loadCommon`
has no XDE2, XBC or XIY save/restore pairs. Same-input direct ROM comparisons
pass for 128 initial states (256 executions), including all saved register
banks, indices/SP and live RAM with caller scratch/status normalized. Mean
modeled `_loadCommon` cycles: 43,407 -> 43,257 (150 cycles saved per call).
PDROMS3 workspace and isolated O3 gameplay suites, PDROMS4 startup/ISR and
MODE7 motion/group/interrupt validation pass.
MIX preopt/optimized gameplay validation also passes. Same-state PDROMS3
renderer remains 93,434.1 modeled cycles; SetSprite remains 18 instructions /
482 cycles. Against saved same-input ROMs, PDROMS3 shrinks 46 bytes and
PDROMS4 shrinks 24 bytes; MODE7 and MIX ROMs are byte-identical. These are
modeled measurements, not hardware timings.