# Independent address-computation scheduling

`AsmPatterns.scheduleIndependentAddressComputations` consumes an unchanged
index before a destructive address computation, avoiding a temporary register:

```asm
; Before                         ; After
ld T, R                          ld D, BASE_B
sla K, R                         add D, R
add R, BASE_A                    ld (xsp+B), D
ld (xsp+A), R                    sla K, R
ld R, T                          add R, BASE_A
ld D, BASE_B                     ld (xsp+A), R
add D, R
ld (xsp+B), D
```

The matcher binds register roles, numeric bases, shift counts and stack offsets,
not function names or project constants. Its initial bounded window supports
ordinary 32-bit registers and immediate shifts/additions. Unsupported instruction
chains remain unchanged; this is not an unrestricted instruction scheduler.

Safety requires disjoint register aliases, two disjoint four-byte stores inside
a proven private fixed frame, no frame-address escape, bank-zero compiler ABI,
and dead changed accumulator/temporary bytes and outgoing flags. Labels, memory
arithmetic, calls and status/bank operations cannot occur in the window. Register
liveness is checked through the existing function-local byte-level CFG analysis.
The reordered stores never target arbitrary memory or hardware registers.

Comments remain attached to retained operations; comments on deleted copies are
preserved separately. Early dispatch precedes transformations that could obscure
the window; register/save cleanup also runs it to a fixed point. Existing
save-removal analysis, not this scheduler, handles newly unused callee saves and
incoming-argument offset relocation.

Regression commands (working directory `/home/i51314/ngpc/src/transpiler`):

```sh
javac AsmOptimizer.java AsmPatterns.java AsmOptimizerAddressSchedulingTest.java
java AsmOptimizerAddressSchedulingTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Tests cover all 210 disjoint register-role permutations, live-out registers and
flags, window barriers, register aliases, missing ABI, stack overlap/bounds,
frame escapes, comments and pipeline dispatch. Assembled comparisons include GP
and index-register roles, 32-bit arithmetic overflow inputs and initial flag
variations, comparing all register banks, index registers, SR/SP and stack bytes.

## Project result

The portable-C PDROMS3 sprite helper uses the reordered address calculations;
unused XBC save/restore removal relocates arguments by four bytes while retaining
the 18-byte local frame. Sprite API checks measure 32 -> 28 instructions and
839 -> 765 modeled cycles per call (8.82% reduction). The 36-state same-input,
same-O1 renderer comparison preserves all sprite/color memory and measures
111,690.3 -> 109,178.7 cycles (2.25% reduction). Border geometry (3,519 states),
trajectory (960 checks), shooting, palettes and startup/ISR checks pass at O1 and
isolated O3/no-inline. Game C and compilation flags are unchanged by this pass.

The full compiler correctness suite passes all 2,709 assembled executions.
Scheduling regressions pass 2,325 checks including 162 assembled executions;
the generic suite also passes (23,781 top-level checks plus delegated suites).

MIX and MODE7 workspace ROMs are byte-identical to the pre-change snapshots.
MODE7 motion verification (37 calls), group differential (224 cameras) and
live-save interrupt checks pass; specialization remains active. Cycle figures
are simulator-model measurements, not hardware gameplay timing.

Baseline artifacts: `/tmp/ngpc-address-schedule-baseline/`.
Logs: `/tmp/address-scheduling-tests-final.log`,
`/tmp/address-scheduling-generic-final.log`, `/tmp/address-scheduling-bench.log`,
`/tmp/address-scheduling-pdroms3.log`, `/tmp/address-scheduling-pdroms3-o3.log`,
`/tmp/address-scheduling-mode7.log`, `/tmp/address-scheduling-mode7-bounds.log`,
`/tmp/address-scheduling-mix.log`, `/tmp/address-scheduling-compiler.log`.