# R&D addressing audit (2026-12-22)

Initial read-only review of `../RnD`, the Java tools, and the current PDROMS3,
XENON and MODE7 assembly, followed by the guarded implementation described below.
Production ROM sources and images were not changed.

## Implementation

`AsmPatterns.foldAutoUpdateMemory` runs last in `AsmOptimizer.runPasses`.
It selects matching byte/word/long LD accesses and arithmetic/compare source
operands, plus byte/word immediate stores. Dword INC/DEC must exactly match the
memory width. Up to eight source lines may separate the access and update,
provided the full pointer and every alias are untouched and there are no
control-flow, stack, bank-switch, directive or opaque-operation barriers.
Comments survive; protected functions, XSP, banked bases, nonzero displacement,
data/pointer aliases and different strides are rejected. No ADD/SUB flags are
discarded by this pass. `-Dngpc.autoUpdateMemory=false` disables selection.

`AutoUpdateEffects` records memory width/direction, pre/post timing, stride,
explicit register reads/writes and the implicit full-width pointer read/write.
Redundant-register-load elimination uses these effects to invalidate pointer
facts AND copies sourced from the pointer without discarding unrelated facts.
Other legacy dataflow consumers retain their conservative barriers.

The Java simulator now preserves all 32 bits of auto-updated registers, masking
only the effective memory address to 24 bits. This agrees with the local C++
reference at `../../ngpcraft-mcp/vendor/emulator/cpp/src/mem_family.cpp:219-252`.

Validation so far:

* `AsmOptimizerAutoUpdateTest --assemble`: 14,528 differential executions;
  full register/status and observed RAM equality, smaller encodings and lower
  modeled cycle counts for the ordinary RAM cases. Includes all seven bases,
  all three widths, pre/post, loads/stores, ALU flags, two-stream gaps, high
  pointer bytes, all four current register banks and carry/borrow boundaries.
  Hardware timing is not claimed.
* Generic optimizer suite passes (23,781 top-level checks plus component suites).
* Java assembler suite passes (117 checks).
* Backend correctness suite passes (2,989 assembled executions).
* Direct scan of current optimized assembly: PDROMS3 0, XENON 1, MODE7 0 new
  auto-update instructions. The mismatched PDROMS3 word-store/four-byte-stride
  loops remain unchanged. This is not a claim of a broad gameplay speedup.
* XENON assembles in isolation with its normal case-sensitive symbol setting:
  377,919 -> 377,918 bytes. No production files are rewritten.
* Expanded `AsmOptimizerAutoUpdateTest --roms` checks all seven current ROM
  assembly files using each project's normal case-sensitivity setting:

  | Project | New auto-update instructions | Assembled bytes before -> after |
  | --- | ---: | --- |
  | Bomberman | 2 | 1,929,472 -> 1,929,470 |
  | MIX | 2 | 868,321 -> 868,319 |
  | SAMPLE_2 | 0 | unchanged (no selection) |
  | PDROMS4 | 2 | 1,716,358 -> 1,716,356 |

  These are isolated before/after applications of the new pass to the current
  assembly, not comparisons against historical rebuilt production images.
* `JavaRomValidation six`: all six isolated builds/checks pass; production
  files unchanged. PDROMS3, MODE7 and SAMPLE_2 rebuild byte-identically to
  production. Bomberman, MIX and PDROMS4 do not; no byte-identity claim is made
  for those builds. MODE7 passes graphics, ISR preservation and all 91 motion
  verifications. Artifacts:
  `/mnt/c/Users/I051314/AppData/Local/Temp/opencode/ngpc-java-six-5913413961520164665`.

Tests:

```sh
javac AsmOptimizerAutoUpdateTest.java AsmOptimizerGenericTest.java
java AsmOptimizerAutoUpdateTest --assemble --roms
java AsmOptimizerGenericTest
```

Still deferred: explicitly sized auto-update syntax such as `(xhl+:4)`, LLVM
SSA/PHI streaming-pointer mutation, and conversion of additional legacy
dataflow passes. They need separate encoding/alias/liveness validation.

## Main finding

Ordinary auto-updating memory addressing is a useful missing selection pass,
not a missing instruction encoding. `Tlcs900Assembler.parseMemInner` already
accepts `(xR+)` and `(-xR)` for ordinary 32-bit base registers. In contrast,
`AsmPatterns.dataflowInstruction` explicitly rejects auto-update operands.
Many optimizations consequently stop at these instructions rather than model
the pointer write. Do not simply remove that rejection: existing passes often
infer all register writes from the explicit destination.

R&D examples:

* `labs/8-cpu-memory/code-overlays/src/kernels.asm:14-17`: word load through
  `(xix+)`, computation, word store through `(xiy+)`.
* `labs/4-voxel/voxel-textured/src/vox.asm:52`: `cp b,(xiz+)`.
* `games/nadir/seq_vol/src/ombre.asm:18,24`: `ld wa,(xix+)` and
  `sub a,(xix+)`.
* `games/nadir/seq_vol/src/rogne.asm:28`: long store `ld (xix+),xiy`.
* Numerous upload routines use `ldirw (xix+),(xiy+)`; block-copy selection is
  already present in `Ir2Tlcs900`, so this is not a new general optimization.

## Recommended additions, in order

1. **Shared auto-update effects.** Describe base-register reads AND writes,
   memory read/write width, update amount, and pre/post timing separately.
   Include full-register aliases and source dependencies. CP still writes the
   pointer even though it does not write its explicit data operand. Retain
   conservative barriers in passes not converted to this model.
2. **Late adjacent post-increment selection.** Initially handle plain loads
   and stores followed by `inc K,xR`, with the same base and K equal to the
   data width (1, 2, or 4). Preserve memory access count/order and flags; reject
   data operands aliasing the pointer, stack-pointer updates, protected code,
   alternate entries and unsupported forms. Run late to avoid disrupting
   existing selection and exact MODE7 specialization fixtures.
3. **Pre-decrement selection.** Handle `dec K,xR; ld ..., (xR)` and stores
   under equivalent guards. The hand-emitted backward memmove loop in
   `Ir2Tlcs900.java:6525-6532` is a concrete place to investigate. Keep its
   zero-length and overlap behavior unchanged.
4. **Separated update / streaming-loop selection.** Move an update into its
   last eligible memory access only when intervening instructions and every
   successor cannot observe the old base or removed flags. For LLVM pointer
   PHIs, retain old SSA values when still live; mutation of a physical home is
   not automatically equivalent to creating the next SSA pointer. This is
   likely more valuable than adjacent matching because current ROMs frequently
   copy a banked/home pointer into XHL and advance the home, not XHL.
5. **Arithmetic/compare memory operands.** Extend to `cp`, `sub`, etc. only
   after effects and flag-sensitive tests are established. R&D demonstrates
   practical uses beyond LD.

## Concrete current-ROM candidates and non-candidates

* `../xenon/XENON.asm:25732-25733`: `ld (xhl+0),wa; inc 2,xhl`
  is a natural candidate for `ld (xhl+),wa` (subject to boundary/effects tests).
* `../pdroms3/PDROMS3.asm:487-488`, `6353-6354`, `7177-7178`:
  word store followed by `inc 4,xhl`. Plain `(xhl+)` advances by TWO, not FOUR,
  so these are NOT plain-postincrement candidates. An independently sized
  update form would require assembler support and reference validation;
  alternatively evaluate a remaining increment using an actual cost gate.
* `../mode7/MODE7.asm:2533-2534`: a word store followed by `inc 2,xsp`
  advances a different register and frees the frame; do not fold it.
* `../RnD/labs/3-rendering/mode7-60fps/src/m7.asm:18-21` reads two longs
  from XIZ then advances it by eight. Consecutive postincrement reads are a
  useful model, but converting a displaced-address sequence requires checking
  all intermediate base uses and preserving flags from the removed ADD.

## Validation prerequisites

The original `sim/Cpu.java:245-259` decoded pre-decrement/post-increment but masked
the updated pointer to 24 bits (fixed above). Validate register-update behavior
against the reference CPU before using this simulator as the sole differential oracle:
memory addresses are 24-bit, whereas ordinary INC acts on a 32-bit register.
Exercise carry/borrow, high register bytes, pointer/data aliasing, all flags,
byte/word/long widths, CP/SUB, and both branch successors.

`Tlcs900Assembler.java:470-476` accepts plain pre/post forms, not an explicit
`(xR+:4)` stride spelling. Do not emit that syntax without adding and testing
its parser and encoding first.

Measure encoded bytes and reference/model cycles per rewrite, then run focused
assembled differential tests and existing generic/ROM validation. Test MODE7
specialization acceptance explicitly. R&D's unrolling, Q-register lane access,
DMA and RAM overlays should not be copied blindly: some overlap existing
backend selection, and DMA/overlays require program-level hardware ownership
and layout changes rather than a local assembly peephole.
