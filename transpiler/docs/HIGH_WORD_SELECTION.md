# Direct high-word copy selection

The allocator already emits QWA/QBC/QDE/QHL aliases. The generic dataflow
model deliberately treats these register-file-direct names as barriers; this
increment does not relax that model or allocate independent Q-word homes.

`selectHighWordCopies` runs after generic cleanup and selects:

```asm
ld xwa, xbc
srl 16, xwa
```

as `ld wa,qbc` when the omitted upper-word zeroing is dead before observation
and outgoing shift flags are dead. The full source stays unchanged. Sources
are ordinary XWA/XBC/XDE/XHL; temporaries may also be XIX/XIY/XIZ. Same-register
copies are rejected. Labels between matched instructions, unsupported shifts,
live upper words, status/bank effects and unknown control flow block selection.
No memory accesses are introduced, moved or removed. Retained comments survive.

Assembler probe `/tmp/ngpc-qword-probe/probe.lst` confirms Q-word transfers
to ordinary word registers, including `ld wa,qbc` = D7 E6 88 (three bytes).
Tests compare all register banks/index registers/status/live memory and require
smaller encoding and fewer modeled cycles. Hardware timing is not verified.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmPatterns.java AsmOptimizer.java AsmOptimizerHighWordTest.java
java AsmOptimizerHighWordTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The new test passes 12,672 checks including 12,288 differential executions,
covering all 24 disjoint source/temporary pairs and all 256 initial flag-byte
values with randomized registers. Generic tests pass. Independent byte-home
allocation and direct high-word memory stores remain separate work.

Baselines: `/tmp/ngpc-high-word-baseline/`; logs: `/tmp/high-word-*.log`.
No game source or optimization flags changed.

All 2,709 compiler executions pass. PDROMS3 sprite API, 3,519 border cases,
shooting and 960 trajectory checks pass; its 36-state renderer is unchanged
at 93,434.1 mean modeled cycles. The new shape does not occur in this game.
Workspace and isolated O3 enemy-colour tests fail with `missing enemy types [0]`;
the saved pre-change ROM reproduces the same failure. Thus this pre-existing
validation failure is not attributed to the new high-word rule, and overall
PDROMS3 validation is not reported as a clean pass. A raw Multiply32bit helper
also differs on rebuilding the existing workspace; it was not edited here.

PDROMS4 startup/sprite checks and MODE7 motion/group/interrupt validation pass;
those workspace ROMs are byte-identical. MIX preopt/optimized differential
passes. Rebuilt MIX differs from the saved workspace output in unrelated
existing cleanup; no Q-copy match appears in its final assembly. Therefore
this increment claims assembled-fixture improvements only, not a measured
gameplay speedup on the current projects.