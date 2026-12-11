# Late reassignment from alternate banks to ordinary registers

`allocateFreeOrdinaryRegisters` runs after final save cleanup and before Q
allocation. It reuses the same strict leaf-function/frame validation as the
Q allocator, but preferentially homes banked values in free BC/DE/IX/IY/IZ
physical lanes. It changes definitions, uses and mirrored saves directly;
there is no runtime copy of the old bank contents.

Candidates include every WA/BC/DE/HL family in banks 1 and 2, at 8, 16 or
32 bits. Word and dword homes may use any of the five ordinary registers.
Byte homes use C/E; index byte accesses have no demonstrated compact-encoding
benefit and are deliberately not selected in this increment. Existing high
byte aliases of banked homes map to B/D when the GP family is selected.
WA/HL remain emitter scratch/return registers and are not new ordinary homes.

Physical-byte checks include upper Q words and multiply/divide's implicit
wide operands. A destination must be unused by the entire body and disjoint
from existing saves. Definition-before-read is checked per byte over the CFG,
so partial definitions cannot expose old register contents. Supported uses
are register/immediate LD, ordinary ALU-source operands, and INC/DEC; byte/
word aliases are renamed when the destination has matching legal compact
forms. Unsupported address, two-R, byte/index combinations, calls, traps,
nested stack contexts and unknown operations remain barriers.

Save widths and total stack footprint are unchanged. Incoming arguments,
locals, and flag-producing SP adjustments therefore retain their offsets
and values. Subsequent Q allocation can combine newly available low-word
saves with another banked word home. Generic analyses still treat Q as a
barrier; only this pass accepts verified Q register-copy forms locally.

## PDROMS3 example

`_loadCommon` now uses XBC instead of XBC1. It also reassigns RDE1 to IY.
Q allocation subsequently puts RHL1 in QIX and RBC2 in QIY, combining saves
into XIX and XIY. It is not restricted to matching source/destination names.

Direct same-input ROM comparisons pass for 128 random initial register states
(256 executions): all saved banks, indices/SP and live RAM compare equal
with caller scratch/status normalized. `_loadCommon` mean modeled cycles:
43,207 -> 43,083 (124 cycles saved versus the preceding Q-only baseline).

## Validation

From `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmOptimizerQAllocation.java AsmOptimizerOrdinaryAllocationTest.java
java AsmOptimizerOrdinaryAllocationTest --assemble
java AsmOptimizerQAllocationTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The ordinary-register test assembles and executes 8/16/32-bit source homes
with every supported destination, checking all physical register banks,
index/SP/status and live memory plus smaller encoding/fewer modeled cycles.
The simulator was missing ordinary-byte register-prefix PUSH/POP (04/05);
these legal assembler-emitted forms are now decoded using the existing
sized stack/register operations and exercised by differential tests.
Expanded ALU tests also exposed an ordinary SBC-register decode conflict:
the quick-LD range incorrectly included B0..B7. Quick LD is A8..AF (0..7),
while B0..B7 are SBC register operands. The quick-LD guards in ordinary,
index and register-file decoding now use the correct range. This simulator
correction is separate from the backend's register reassignment; all runtime
validation is rerun using the corrected decoder.

The new test passes 6,943 checks / 6,144 assembled executions covering every
allowed ALU family, immediate loads, byte PUSH/POP, partial/whole-family
aliases, Q conflicts and definition-before-read barriers. Calls and nested
stack contexts are still excluded from this first ordinary-reassignment pass.

Baselines: `/tmp/ngpc-ordinary-allocation-baseline/`; logs:
`/tmp/ordinary-allocation-*.log`. Compiler flags and game C are unchanged.
Hardware timing is not established.

Final validation with the corrected simulator passes: ordinary 6,144 and Q
7,168 assembled differential executions, generic suites, 2,709 assembled
compiler executions, PDROMS3 workspace and isolated O3 gameplay, PDROMS4
startup/ISR, MODE7 specialization/group/interrupt and MIX preopt/optimized
gameplay. PDROMS3 same-state renderer remains 93,434.1 modeled cycles.
ROM savings versus the previous Q-only output: PDROMS3 26 bytes, PDROMS4
34 bytes, MIX 6 bytes; MODE7 remains byte-identical. SAMPLE_2/bomberman
runtime validation was not included in this increment.