# Flag-dead byte normalization selection

`selectFlagDeadByteExtensions` is the final standalone optimizer selection
pass, after known-value and dead-mask cleanup. It selects `extz R16` for
`and R16,255` when all outgoing flags are dead. Supported ordinary word
registers: WA/BC/DE/HL/IX/IY/IZ. It does not select EXTZ XWA for AND XWA,255:
dword EXTZ retains a word, not a byte. Banked registers, SP, byte registers,
memory masks and other constants remain unchanged.

Both word operations retain bits 0..7, clear bits 8..15, and preserve the
upper dword. EXTZ preserves status; AND sets logical flags. The existing local
flag proof therefore must reach a complete overwrite before a flag consumer.
Calls, unknown effects, status reads, unresolved branches and cycles without
a kill reject selection. Comments are preserved. No memory access is moved,
removed or widened. Late ordering retains opportunities to delete the mask
entirely before choosing the cheaper normalization instruction.

Assembler probe `/tmp/ngpc-extz-probe/probe.lst`:

```text
and wa,0ffh : D8 CC FF 00  (4 bytes)
extz wa    : D8 12        (2 bytes)
```

The simulator charges AND/EXTZ register execution 6/4 cycles plus instruction
fetch costs; assembled differential runs measure 10 fewer modeled cycles for
EXTZ on each supported word register. These are model measurements, not a
hardware timing verification.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmPatterns.java AsmOptimizer.java AsmOptimizerByteExtensionTest.java
java AsmOptimizerByteExtensionTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The new test passes 3,787 checks including 3,584 assembled executions. All
initial low flag-byte values are exercised with randomized GP banks and index
registers; tests compare complete register/status/live-memory state after a
flag kill, plus encoding size and modeled cycles. Negative cases include live
carry/conditions/status, calls, unsupported widths and masks. Generic tests pass.

Baselines: `/tmp/ngpc-extz-baseline/`; logs: `/tmp/extz-*.log`.
No C source or compiler optimization flags changed.

PDROMS3 workspace O1 and isolated O3/no-inline startup/ISR, palette, 3,519
border states, shooting, 960 trajectory checks and 1,024 sprite calls pass.
SetSprite itself stays 18 instructions / 482 modeled cycles. On 36 identical
renderer states all sprite/color memory agrees; mean modeled cycles change
from 94,521.3 to 93,663.0 (0.91% reduction). No hardware/full-gameplay speed
guarantee is inferred from this renderer measurement.

All 2,709 compiler executions pass. PDROMS4 startup/ISR and sprite API checks
pass. MODE7 specialization, 37 motion calls, 224-camera differential and
interrupt checks pass. Its natural motion script has a small modeled increase
(94,804,730 to 94,805,910 total cycles, about 0.0012%), despite cheaper local
instructions; instruction layout/interrupt phase affects that measurement.
No universal cross-project/per-camera speedup is claimed.
MIX preopt/optimized gameplay differential validation passes as well.