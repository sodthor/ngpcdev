# Unread private frames across verified calls

The late `eliminateCallPrivateStores` pass removes entirely unread private
frames, including stores in loops and functions that push arguments and
call verified leaf helpers. Existing fixed-frame dead-store analysis rejected
calls and banked prologue saves, leaving PDROMS3 `_printHC` untouched.

The pass normalizes every stack access by CFG-proven nested stack depth.
All accesses to the outer frame must be pure LD stores; even a single
overlapping read prevents frame deletion. Incoming argument offsets are
reduced by the deleted frame size, while outgoing argument references keep
their offsets. Saved bytes and the return address must not be accessed.
SP escapes, extra label entries, inconsistent depths, unknown instructions,
status/bank changes and opaque callees block the transformation.

Calls are allowed only when the complete leaf body has balanced stack usage,
no stack-address escape, and accesses only its own saved/local storage and
the arguments actually pushed at the call site. Callee SP arithmetic needs
a dead-flag proof too: shifting the caller's SP changes callee ADD flags.
The pass removes the frame only when allocation/release/inner ADD status
is killed before a read. This is not a general assumption that calls are
side-effect-free, nor permission to eliminate MMIO/global stores.

After frame deletion, existing register-copy and unused-save cleanup runs
again. The untouched-lane leaf summary now accepts stack ALU reads such as
`or w,(xsp+18)`; physical alias/status/stack checks remain in place.
Consequently `_printHC` loses its unread `(xsp+0)` store, four-byte frame,
dead `ld rbc2,wa`, and RBC2 save/restore. Live RE2 remains preserved.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmPatterns.java AsmOptimizerCallFrameTest.java
java AsmOptimizerCallFrameTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The focused test passes 537 checks, including 768 assembled before/frame-
deleted/frame-and-save-cleaned executions. It compares all register banks,
indices/SP/status, live memory, code size and modeled cycles. Negative tests
cover local/overlapping reads, frame escape, unknown calls, callees exceeding
their argument range, external entry and caller/callee live SP flags.
Baseline ROMs are in `/tmp/ngpc-call-frame-baseline/`; final-revision logs
are `/tmp/call-frame-case-*.log`. Rewriting preserves original symbol case:
MIX contains distinct `_DATA` and `_data` symbols, so lowercasing instruction
text during stack relocation is incorrect and is explicitly regression-tested.
`Pdroms3PrintHCTest` compares baseline/rebuilt text rendering, returned sprite
count, saved registers and live RAM over empty/space/dot/letter/mixed strings.
Game C and compiler flags are unchanged.
Hardware timing remains unverified.

Final case-preserving revision validation passes: 537 focused checks / 768
assembled executions, generic suites, 2,709 assembled compiler executions,
PDROMS3 workspace and isolated O3 gameplay, PDROMS4 startup/ISR, MODE7
specialization/group/interrupt and MIX preopt/optimized gameplay. The earlier
MIX failure from lowercasing `_DATA` is fixed and the complete suite rerun.

`Pdroms3PrintHCTest`: 576 same-input ROM executions pass; mean modeled cycles
10,849.9 -> 10,393.7 (4.2% faster across the tested strings). `_printHC` has
neither the `(xsp+0)` store nor RBC2 definition/save/restore nor outer frame.
Incoming arguments are rebased by the deleted frame and save bytes.
Same-state sprite renderer: 93,434.1 -> 93,390.9 modeled cycles (0.05%).
ROM reductions against the saved inputs: PDROMS3 85 bytes, PDROMS4 35 bytes,
MIX 28 bytes; MODE7 is byte-identical. SAMPLE_2 and bomberman runtime checks
were not included in this increment.