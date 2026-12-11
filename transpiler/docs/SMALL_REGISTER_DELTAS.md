# Small register increments/decrements

`foldAddSubToIncDec` recognizes ADD/SUB immediate deltas modulo the destination
width. Ordinary byte/word/dword registers and XSP are supported; index byte,
banked, status and memory destinations remain unsupported. Literals outside
the destination-width signed/unsigned representable range are rejected.

One INC/DEC encodes a magnitude of 1..8 (the zero count field means eight).
For example, `add wa,0ffffh`, `add wa,-1` and `sub wa,1` become `dec 1,wa`;
`sub wa,0ffffh` becomes `inc 1,wa`. Hexadecimal and decimal positive/negative
constants are recognized. No chains are synthesized for larger deltas.

Word/dword INC/DEC preserve flags; byte forms preserve carry but update other
arithmetic flags. Neither negative-immediate ADD nor SUB can universally be
replaced while flags remain live. The existing conservative affected-flags
proof requires a complete overwrite before a flag consumer and rejects labels,
opaque operations, calls and branches. Comments survive. A final pass catches
small deltas exposed by late cleanup, in addition to the early dispatch.

Assembler probe `/tmp/ngpc-small-delta-probe/probe.lst`:

```text
add wa,0ffffh : D8 C8 FF FF   (4 bytes)
dec 1,wa      : D8 69         (2 bytes)
dec 8,wa      : D8 68         (2 bytes)
add wa,8      : D8 C8 08 00   (4 bytes)
inc 8,wa      : D8 60         (2 bytes)
add a,1       : C9 C8 01      (3 bytes)
inc 1,a       : C9 61         (2 bytes)
```

The CPU model has 6 versus 4 register-execution cycles for immediate ADD/SUB
versus INC/DEC, plus instruction-fetch savings. Hardware timing is not verified.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmOptimizerSmallDeltaTest.java
java AsmOptimizerSmallDeltaTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The new test passes 8,894 checks including 4,096 assembled differential
executions. It covers all supported register roles, ADD/SUB, magnitudes 1..8,
signed/hex forms, unsupported operands, live flags and barriers. Assembled
byte/word/index/dword variants exercise all 256 initial low flag bytes and
compare complete registers/status/live memory after flag kills, encoding size
and modeled cycles. Generic tests pass.

Baseline: `/tmp/ngpc-small-delta-baseline/`; logs: `/tmp/small-delta-*.log`.
No C source or compiler optimization flags changed.

The expanded early placement was rejected because it disturbed downstream
selection. Early dispatch retains the original decimal 1..8 forms; expanded
signed/hex selection runs at the end. The late pass changes eight word SUB-3
instructions and one dword ADD-1 in the exact MODE7 fixture. These nine changes
were reviewed and the expected fixture updated, without relaxing the exact
matching gate. All five specialization guard tests pass. An initial fixture
mismatch disabled specialization and slowed the renderer; that output is not
the final accepted configuration.

Final compiler/generic suites pass, including all 2,709 assembled compiler
executions. PDROMS3 O1/O3 and PDROMS4 startup/sprite checks pass. The final
36-identical-state PDROMS3 renderer preserves sprite/color memory and improves
93,663.0 to 93,434.1 mean modeled cycles (0.24%). SetSprite remains unchanged.
Restored MODE7 specialization passes 38 motion calls, all 224-camera group
comparisons and interrupt checks. Its ten-call benchmark mean is 2,495,685
versus the preceding 2,517,710, but motion timing changes frame/interrupt phase
and call counts; no universal cross-camera or full-gameplay speedup is claimed.
Final MIX preopt/optimized gameplay differential validation passes too.