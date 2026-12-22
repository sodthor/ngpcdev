# Reverse indexed LDA trial

`expandCc900IndexedLda` is registered as an **opt-in cc900 pass**, not a default pass.
It replaces `lda Xdest,Xbase+Rindex` with `ld Xdest,Xbase; add Xdest,Xindex`
(omitting the copy when destination equals base).

The index must be proven equal to the sign-extended word index in the low 24 bits.
The high byte may differ because the result is consumed only as a memory address.
Destination/index overlap is rejected. Arithmetic flags
must be dead, and the destination must be used only as a memory address before it
is overwritten or dead, making LDA's 24-bit truncation unobservable.

`AsmOptimizerIndexRanges` performs must-known-bit analysis over each function's CFG.
It tracks individual byte lanes through register copies, immediate loads, partial
register writes, sign/zero extensions, AND/OR/XOR and shifts. Branch joins intersect
proofs; loops iterate to a fixed point. Externally referenced labels are unknown
entries. Calls, bank switches, unknown instructions and auto-update memory accesses
invalidate facts. Unresolved computed edges or exhausted analysis budgets reject
the function. A separate relational fact records explicit full-register EXTS.

The isolated test includes signed-word boundary
values, with identical final state. The two-instruction replacement saves one byte
and six simulator clocks. These are modeled timings, not hardware measurements.

Scanning current optimized assembly finds **zero qualifying occurrences** in PDROMS3
(`main.cc900opt.asm`) and Xenon (`xenon`, `library`, and `sounds.cc900opt.asm`).
Consequently there is no demonstrated ROM-size or gameplay gain for these projects.
The stronger analysis still finds zero safe replacements in those same inputs.
Word-index arithmetic does not by itself define the full register's upper lanes;
using the full register in ADD without a proof would change the effective address.
The pass remains opt-in because there is no demonstrated benefit in those inputs.

Regression test: `AsmOptimizerCc900IndexedLdaTest` passes **2,816 assembled executions**,
plus CFG-only loop and rejection fixtures. The cc900 bridge/pass tests, the zero-compare
suite (1,024 executions), auto-update suite (792 checks), and two build-option tests pass.
All seven LLVM makefiles track the new analysis source. Existing ROMs are unchanged.
