# Late upper-word allocation and paired saves

`allocateFreeQWords` runs after the final unused-save pass. It reassigns
eligible whole-function bank-1/2 16-bit homes to unused upper halves of
ordinary/index registers: QWA/QBC/QDE/QHL/QIX/QIY/QIZ. It considers every
RWA/RBC/RDE/RHL home in banks 1 and 2, not a specific register pairing.

No runtime move copies the old bank contents. The original value must be
defined on every path before any read. Its definitions and uses are renamed
to Q directly; the banked word remains unchanged throughout execution.

This increment implements the profitable equal-stack-footprint case:

```asm
push bc             ; preserve low half
push rhl2           ; old word home
ld rhl2, wa
add wa, rhl2
pop rhl2
pop bc
```

becomes:

```asm
push xbc            ; preserve low and upper halves together
ld qbc, wa
add wa, qbc
pop xbc
```

The save footprint is still four bytes; frame and argument offsets and
flag-producing SP adjustments are unchanged. For GP pairs the save/restore
code shrinks from eight bytes to two, and modeled cycles from 96 to 46.
Q accesses themselves are not cheaper than banked word accesses. The win
comes from combining saves/restores. Without an existing low-word save, a
standalone Q save is not cheaper, so this pass deliberately does not apply.

## Safety scope

- Mirrored prologue/epilogue and optional fixed ADD/DEC/INC frame required.
- Leaf functions only: calls, traps, bank/status changes, unknown operations
  and nested stack contexts block reassignment.
- Every upper physical lane must be untouched throughout the body, including
  implicit multiply/divide wide destinations. Full-width ordinary writes or
  Q aliases block use of that upper half.
- A banked candidate may have only legal word register/immediate LD,
  ordinary-word ALU-source, and word INC/DEC uses. Byte aliases, address uses,
  memory-to-Q forms, two-R operand forms and unsupported destinations block it.
- CFG definition-before-read is mandatory. External local-label entry,
  saved-slot/return-address access and overlapping frame accesses block it.
- Multiple disjoint Q homes can be selected in one function. Generic Q
  analyses remain barriers; the isolated alias map does not enable unrelated
  optimizer rules or change initial LLVM register allocation.

## Validation

From `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmOptimizerQAllocation.java AsmOptimizerQAllocationTest.java
java AsmOptimizerQAllocationTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

8,016 checks include 7,168 assembled executions over all seven Q destinations
and eight banked source homes. All allowed instruction families are assembled
and executed. Comparisons include every register bank, index/SP/status and
live memory, exact six-byte encoding savings and 50 modeled cycles for the
tested GP/index paired-save forms. Negative tests cover byte aliases, full
register conflicts, calls/status, incoming old-bank contents and definition
bypass. Case-insensitive renaming, unchanged frame offsets and multiple Q
homes are also tested.

Applying only the pass to saved project assembly finds one combined pair in
PDROMS3 `_loadCommon`, four across PDROMS4 `_level3D`, `_matrix3D` and
`_rotateLeft`, and one in MIX `_dynamate_print`. MODE7 has no eligible match.
Baselines: `/tmp/ngpc-q-allocation-baseline/`; logs `/tmp/q-allocation-*.log`.
Compiler flags and game C are unchanged. Hardware timing is unverified.

PDROMS3 `_loadCommon` reassigns RDE1 to QIX, combining PUSH IX and PUSH RDE1
into PUSH XIX (and the matching POP). Direct same-input ROM comparisons pass
for 128 randomized initial register states (256 executions), all saved lanes,
indices/SP and live RAM with caller scratch/status normalized. Mean modeled
cycles: 43,257 -> 43,207 (50 cycles saved per call). Workspace and isolated O3
gameplay/sprite suites pass; SetSprite remains 18 instructions / 482 cycles.
All 2,709 assembled compiler executions pass. MODE7 motion/group/interrupt
checks pass with the specialization intact.
PDROMS4 startup/ISR and MIX preopt/optimized gameplay checks pass. Same-state
PDROMS3 renderer is unchanged at 93,434.1 modeled cycles. ROM savings against
saved inputs: PDROMS3 6 bytes, PDROMS4 24 bytes, MIX 6 bytes; MODE7 ROM is
byte-identical. SAMPLE_2/bomberman build dependencies were updated, but those
projects were not included in this increment's runtime validation.