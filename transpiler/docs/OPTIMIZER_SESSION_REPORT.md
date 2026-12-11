# TLCS-900 Optimizer Session Report

**Session dates:** November 9–10, 2026  
**Scope:** reusable optimizer improvements, SAMPLE_2 assembly cleanup, and MODE7 encoding validation.

## 1. Executive summary

The optimizer was extended to eliminate redundant register transfers, stack roundtrips, normalization masks, zero extensions, comparisons, and unused register saves using generic register-role patterns and control-flow liveness proofs.

The improvements are not tied to SAMPLE function names, particular register assignments, frame offsets, or map symbols. They participate in repeated cleanup until the generated assembly stabilizes.

Most examples were investigated in `src/SAMPLE_2/SAMPLE.asm`. A subsequent MODE7 build exposed an instruction-encoding mistake in the new direct stack-store fold: explicit-bank registers cannot be used directly in that memory-store form. The optimizer was corrected, regression coverage was added, and `src/mode7/MODE7.asm` was repaired and successfully assembled.

Final validation completed:

- Generic optimizer suite: **23,781 checks**.
- Register-liveness structural suite: **3,116 checks** after the MIX/GEMS follow-up.
- Mask-chain suite: **262,212 checks**.
- Other suites invoked by `AsmOptimizerGenericTest --suite`: passed.
- Focused assembled simulator validation: **640 executions** after the MIX/GEMS follow-up, plus **112 targeted MIX rendering executions**.
- Corrected MODE7 assembly: **0 assembler errors**; remaining warnings indicate possible short jumps.

These results are focused validation, not a completed full-program correctness certification. The newest full translator correctness runs timed out.

## 2. Objectives and constraints

The user requested improvements that apply throughout generated code, rather than one-off rewrites of individual SAMPLE blocks.

The main objectives were:

1. Avoid register-to-register shuffles around simple operations.
2. Keep temporary values in registers instead of spilling and immediately reloading them.
3. Remove unused register stores and their push/pop pairs.
4. Avoid wide operations when only a byte or word is observed.
5. Remove masks, extensions, and comparisons whose results or flags are redundant.
6. Investigate historical SAMPLE_2/MIX ROM growth.

Safety requirements included register aliases, partial writes, flags, loop exits, memory access widths, stack balance, argument offsets, register banks, and actual instruction encodings.

## 3. Analysis and pipeline changes

### Shared generic patterns

Reusable analysis and transformations were concentrated in `src/transpiler/AsmPatterns.java`.

The standalone optimizer, translation-time cleanup, and loop-allocation-related pipeline were audited. Generic patterns were used in place of specialized or insufficiently guarded historical transformations.

Four LLVM makefiles were updated during the session so the shared pattern implementation is compiled and included in relevant dependencies.

### Register-bank ABI marker

Generated assembly now contains:

```asm
; register-bank-abi: current=0
```

Bank-aware transformations require this marker rather than assuming ordinary and explicit-bank registers refer to disjoint physical registers in arbitrary input assembly.

### Byte-level liveness

The analysis tracks physical register byte lanes across control-flow successors. This distinguishes, for example:

- `a` from `w`, `wa`, and `xwa`;
- `rde2` from the upper half of `xde2`;
- a word multiply source from an implicit wider dividend or destination.

Later EXTZ operations, constant AND masks, and self-XOR zeroing are modeled as kills of the lanes they overwrite without observing their old values.

Unsupported effects, bank/status changes, opaque calls, unproven return uses, and unsafe aliases remain conservative barriers.

### Iterative cleanup

`cleanupRegisterValuesAndSaves` repeatedly applies operand folding, stack cleanup, copy availability, mask/extension cleanup, comparison simplification, copy narrowing, dead-copy removal, and save cleanup until stable.

This matters because one improvement often enables another. For example, narrowing a later copy can make an earlier wide save dead; removing that save can make its push/pop pair unnecessary.

## 4. Implemented optimizations

### 4.1 Generic ALU, spill, and address-pattern cleanup

Earlier work generalized ALU/spill folds, inverse register copies, normalization patterns, address-register roles, and PHI layouts.

Alias handling, memory-read preservation, cache invalidation, flag checks, and liveness guards were strengthened. Memory and MMIO reads are not removed merely because a register result appears redundant.

### 4.2 Register operand shuffles

For a dead temporary:

```asm
ld T, R
ld R, S
OP T, R
ld R, T
```

can become:

```asm
OP R, S
```

The SAMPLE address-calculation example was reduced to:

```asm
add xwa, xde
ld hl, (_map_w)
mul xwa, hl
```

The multiplier reads `hl`, not the upper half of `xhl`. Eliminating the intermediate `xbc2` value also freed its save/restore pair.

Implementation: `foldOperandRegisterShuffles`.

### 4.3 Counter copy-back and conditional backedges

The outer SAMPLE loop changed from a scratch-register increment, exit test, copy-back, and unconditional jump to:

```asm
inc 1, bc
cp bc, 015h
jrl C, .Lbb_initLevel_18
```

This requires the old counter value to be dead on exit and the scratch result to be dead on both successors. The original backedge JR/JRL form is retained; shortening is left to assembler-guided processing.

Implementation: `foldCounterCopyBackedges`.

### 4.4 Dead zero extensions

EXTZ is removed when its cleared upper lanes are not observed before being overwritten on every relevant path.

This handles ordinary and explicit-bank registers, byte-to-word extensions, and word-to-wide extensions. Narrow compares and multiply sources do not keep unrelated upper lanes live.

In the reviewed SAMPLE snapshot, **10 of 11 `extz xhl` instructions** were removed, along with extensions on other registers. `_Sleep`'s remaining extension was initially conservatively retained because the return/caller proof did not establish that its upper lanes were dead. The void-ABI follow-up described in section 13 subsequently resolved this case.

Known-callee proofs were extended to recognize callees that leave lanes untouched or overwrite them before reading them. Return-lane proofs require all visible direct callers to kill the affected lanes; missing callers, address-taking, and recursive proofs block the optimization.

Implementation: `eliminateDeadZeroExtensions` and supporting liveness/callee analysis.

### 4.5 EXTZ followed by a clearing mask

```asm
extz wa
and wa, 0ffh
```

becomes:

```asm
and wa, 0ffh
```

The rule applies to masks 0–255 for word registers and equivalent masks 0–65535 for wide registers. The AND and its flags remain unchanged.

The analysis also recognizes individual mask bytes that are zero, rather than relying only on the literal `0ffh` pattern.

### 4.6 Repeated register masks

```asm
and wa, 0ffh
ld rde1, wa
and wa, 0ffh
```

becomes:

```asm
and wa, 0ffh
ld rde1, wa
```

The fold crosses only supported flag-neutral transfers with no write to the masked register or its aliases. Equivalent immediate spellings are recognized.

Implementation: `eliminateRepeatedRegisterMasks`.

### 4.7 Dead masks with a live low byte

`and wa, 0ffh` leaves `a` unchanged. It can be removed when `w` and the AND flags are dead, even if `a` is copied or stored afterward.

A reset of `a` alone is insufficient: a later word/wide read could still observe `w`.

The controlled SAMPLE comparison for this update removed **24 `and wa, 0ffh` instructions**.

Implementation: `eliminateDeadRegisterMasks`.

### 4.8 Byte comparisons and logical zero tests

The reviewed byte-load comparison became:

```asm
ld a, (xhl+0)
cp a, 1
jr NZ, .Lbb_doMove_163
```

The previous word mask was unnecessary once the comparison used the low byte and its upper-lane write was proven dead.

A second sequence reduced to:

```asm
ld a, rl2
and a, 7
scc Z, a
```

Its `xor w, w`, word normalization mask, and zero comparison were removed. AND already produces the required Z flag.

Comparison narrowing allows only equivalent zero/carry-based flag uses until a complete overwrite. Logical-result zero-test elimination requires only Z/NZ-based observations. Signed/overflow uses, status reads, opaque effects, and unproven returns block the transformations.

Implementations: `foldMaskedByteComparisons`, `eliminateDeadRegisterZeroes`, and successor flag proofs.

### 4.9 Stack spill/reload roundtrips

The SAMPLE map-pointer sequence:

```asm
ld (xsp+42), xwa
; independent instructions
ld xhl, (xsp+42)
```

was changed to keep the value in `xhl` directly.

This requires the destination to be untouched before the reload and the stack slot to be completely overwritten before any further read. The proof is straight-line and byte-range-aware. Overlapping accesses, escaping frame addresses, opaque memory, calls, labels, and stack-pointer changes are barriers.

Implementation: `foldDeadStackRoundtrips`.

### 4.10 Load/extension/store routed to the final consumer

```asm
ld wa, (_map_w)
extz xwa
ld (xsp+64), xwa
ld xhl, xwa
```

became:

```asm
ld hl, (_map_w)
extz xhl
ld (xsp+64), xhl
```

The stack store remains necessary. The redundant transfer is removed after proving the temporary source value dead.

The removed transfer represents **4 estimated cycles under the simulator's timing model**; hardware timing was not measured.

Implementation: `foldOperandRegisterShuffles`.

### 4.11 Direct register-to-stack stores

```asm
ld a, b
ld (xsp+8), a
```

becomes:

```asm
ld (xsp+8), b
```

The fold requires matching widths and dead copied destination lanes on every successor. Seven direct stores from `b` were present in SAMPLE after this update.

**Final encoding constraint:** the direct memory source must be an ordinary, encodable register. Explicit-bank sources retain the bridge through an ordinary register.

Implementation: `foldRegisterCopyToStackStores`.

### 4.12 Commutative stack operands

```asm
ld l, a
ld a, (xsp+34)
and a, l
```

can become:

```asm
and a, (xsp+34)
```

The rule supports AND/OR/XOR, preserves memory width and logical flags, and requires the saved temporary dead afterward. Non-stack addresses and noncommutative operations are excluded.

The user had already applied this particular replacement in SAMPLE and commented out the other two instructions. Those edits were preserved.

**Final encoding constraint:** the memory-ALU destination must be an ordinary register; an explicit-bank temporary may be removed, but must not become an illegal memory operand.

Implementation: `foldCommutativeStackOperands`.

### 4.13 Copy narrowing after partial register overwrites

The user identified:

```asm
ld xde2, xwa
; ...
ld rde2, wa
```

The word overwrite alone does not kill the saved upper half of `xde2`. A later wide copy was narrowed after proving its destination's upper lanes dead:

```asm
ld xwa, xde2
```

became:

```asm
ld wa, rde2
```

This exposed the earlier wide save as dead, allowing its removal. Low-word and low-byte narrowing use the same lane proofs, including conservative direct-caller return analysis.

Implementation: `narrowRegisterCopiesWithDeadUpperHalves`.

### 4.14 Register saves and stack offsets

Unused mirrored push/pop pairs were removed. Wide saves could be narrowed when only their low word remained live.

In `_initLevel`, cleanup removed dead stores involving `xbc1`, `xde2`, `ix`, `iz`, and `xiy`, narrowed the `xbc1` save to `rbc1`, and later removed the `xbc2` save pair.

Incoming argument offsets were rebased as saved bytes disappeared: the reviewed offset progressed from `xsp+48` to `xsp+34`, then `xsp+30`. Frame-local offsets were preserved.

Implementation: `removeUnusedRegisterSaves` and supporting stack-depth proofs.

## 5. MODE7 encoding regression and correction

The direct stack-store fold initially permitted explicit-bank source registers. This produced the illegal instruction at the reported MODE7 line 305:

```asm
ld (xsp+0), xwa2
```

The legal bridge is:

```asm
ld xwa, xwa2
ld (xsp+0), xwa
```

This was an optimizer bug introduced during the session. Matching register widths and proving liveness were insufficient; the target instruction also needed an encoding-legality check.

Corrections:

- Restricted direct memory-store sources to ordinary-register encodings.
- Applied the equivalent restriction to commutative memory-ALU destinations.
- Added structural regressions for byte, word, and wide explicit-bank sources.
- Added assembled simulator validation of the required bank-to-ordinary bridge.
- Regenerated MODE7 from `MODE7.preopt.asm` into temporary storage and assembled it successfully.
- Restored the single offending bridge in the current `MODE7.asm`, preserving its other content and jump choices.
- Assembled that corrected current file successfully as well.

No MODE7 ROM or map was overwritten by these validation assemblies. Remaining warnings were short-jump opportunities, not illegal instructions.

## 6. Validation history and limitations

### Structural tests

Regressions cover multiple register roles, ordinary and explicit banks, width variants, live aliases, partial overwrites, branch successors, stack overlap, escaping addresses, flag consumers, caller uses, and unsupported effects.

Final suite results are listed in the executive summary. Counts reported earlier in the conversation refer to earlier versions of the growing test suite.

### Assembled simulator tests

Focused validation assembles original and optimized fixtures and runs both across seeded register states. It checks register state, stack balance, expected output, and return flags.

The bank-store validation run comprised **576 executions**. The later void-ABI follow-up increased this to **608 executions**. These are per-run counts, not totals across all session runs.

### Full correctness suite

An older audit/mask version passed **2,651 assembled executions** in `Ir2Tlcs900CorrectnessTest`.

Later full-suite attempts did not complete:

- A Windows invocation encountered missing `clang-22`.
- WSL retries timed out at 120,000 ms and 600,000 ms.

Consequently, the newest transformations have focused execution and structural coverage, but not a completed newest-version full correctness run.

## 7. Size and performance observations

Controlled, isolated before/after assembly comparisons recorded the following whole-update ROM reductions:

| Update | Reduction |
| --- | ---: |
| Register-save cleanup | 28 bytes |
| Operand-shuffle/load routing | 50 bytes |
| Counter/backedge cleanup | 8 bytes |
| Initial dead-extension cleanup | 30 bytes |

These measurements used temporary assembly/ROM outputs and matching data/includes within each comparison. They were taken before normal jump shortening and may include other active cleanup passes in the same update.

They are **not** per-pattern guarantees and should not be summed into a claimed current project ROM improvement. Generated inputs changed between user rebuilds, and later updates did not all receive controlled ROM-size measurements.

Exact hardware timing was not measured. Removing transfers and branches reduces instruction work, but simulator cycle estimates are not hardware benchmarks.

## 8. Historical SAMPLE_2/MIX ROM growth

The original ROM-growth attribution remains unresolved. No matching pre-change assembly, map, ROM, and identical input/build-settings baseline was identified.

Historical observed project ROM sizes were:

- SAMPLE_2: 10,269 bytes.
- MIX: 947,613 bytes.

These are historical observations, not freshly rebuilt final results. `MIX_preopt.asm` was available, but already contained translation-time cleanup and did not establish the missing older baseline.

The local reductions demonstrated during this session do not explain the original old-versus-new comparison.

## 9. Historical passes kept disabled

The following specialized or insufficiently guarded production passes remain disabled:

1. `foldTrackAddressComputation`
2. `scheduleAddressOffsets`
3. `foldColorSaveToXhl`
4. `foldColorAndBitTestToRegBit`
5. `hoistBoundsCheckBeforeAccShift`
6. `forwardShiftedAccumulators`
7. `foldIncrCounterPhiRoundtrip`
8. `eliminateDeadSlotStore`
9. `eliminateDeadPhiOutputStores`

Generic alternatives were introduced where their safety could be established. The loop allocator was reviewed but not modified for these optimizations.

## 10. Relevant files

Paths below are relative to the project root:

| File | Role |
| --- | --- |
| `src/transpiler/AsmPatterns.java` | Shared patterns, register lanes, CFG/callee proofs, cleanup |
| `src/transpiler/AsmOptimizer.java` | Production dispatch, historical passes, flag utilities |
| `src/transpiler/Ir2Tlcs900.java` | Translation cleanup and bank-zero ABI marker |
| `src/transpiler/AsmOptimizerRegisterLivenessTest.java` | Structural and assembled execution regressions |
| `src/transpiler/AsmOptimizerGenericTest.java` | Generic tests and suite runner |
| `src/transpiler/AsmOptimizerMaskChainTest.java` | Exhaustive mixed-width mask-chain coverage |
| `src/transpiler/Ir2Tlcs900CorrectnessTest.java` | Full translator execution suite |
| `src/transpiler/docs/OPTIMIZER_GENERICITY.md` | Audit inventory and proof/encoding constraints |
| `src/transpiler/LoopRegisterAllocator.java` | Reviewed allocator; not modified for these changes |
| `src/SAMPLE_2/SAMPLE.asm` | Reviewed and repeatedly optimized generated SAMPLE code |
| `src/mode7/MODE7.asm` | Corrected explicit-bank memory-store bridge |
| `src/mode7/MODE7.preopt.asm` | Input used to validate corrected MODE7 optimization |

Temporary classes, logs, assembly fixtures, and isolated size comparisons were stored under:

```text
C:\Users\I051314\AppData\Local\Temp\opencode\ngpc-zero-mask-review
```

Changes were made directly. No commits or pushes were performed, and no Git repository was available in the working directory.

## 11. Reproduction commands

Run from `src/transpiler`, substituting a suitable temporary classes directory:

```text
javac -d <classes> *.java sim/*.java sim/tests/*.java
java -cp <classes> AsmOptimizerGenericTest --suite
java -Djava.io.tmpdir=<approved-temp> -cp <classes> AsmOptimizerRegisterLivenessTest --execution
```

For MODE7, optimize the pre-optimization assembly to a separate temporary output, copy the matching `MODE7.inc`, and assemble with the project AS toolchain and required include files. Keep project ROM/map outputs separate unless explicitly rebuilding the project.

## 12. Follow-up work

1. Complete the newest full translator correctness suite with a suitable toolchain and runtime allowance.
2. Obtain matching old/new inputs, assembly, maps, ROMs, and build settings to attribute historical SAMPLE_2/MIX growth.
3. Rebuild project ROMs and perform normal assembler-guided jump shortening when requested.
4. `_Sleep`'s extension: **resolved** through the void-ABI metadata follow-up below.
5. Continue pairing liveness/flag proofs with instruction-encoding checks; the MODE7 regression demonstrated why both are necessary.

## 13. Follow-up: explicit void-return ABI metadata

The translator already knows the LLVM return type, but the assembly optimizer
previously lost that information. Generated non-interrupt void functions now
carry this entry annotation:

```asm
; function-abi: return=void clobbers=xwa,xhl
```

With the bank-zero module marker, this makes only ordinary WA/HL scratch lanes
dead at an unconditional return. Callee-saved registers, nonzero explicit banks,
interrupt state, and return flags are not declared dead. In-function reads still
block removal; unannotated and nonvoid assembly remains conservative.

`_Sleep`'s LLVM definition was verified to return void. Its entry was annotated,
and the optimizer removed the formerly retained `extz xhl`. Future translated
void functions receive the metadata automatically rather than depending on
function-name special cases or caller discovery.

Regressions cover emission, nonvoid/interrupt exclusions, preserved registers,
explicit banks, live wide reads, metadata placement, and flag preservation.
The follow-up suites passed, including **608 focused assembled executions**.

## 14. Follow-up: Bomberman `-O1` translator failure

Translation of Bomberman's existing `clang-22 -O1` LLVM inputs reproduced:

```text
register-only value %45 is not resident in WA while translating explode
```

The WA cache-invalidation helper mistook source mentions, including the separate
banked register XWA2, for writes to ordinary XWA. Loading a comparison operand
into XHL therefore invalidated a register-only left operand that was still
physically resident in WA.

`asmWritesWA` was changed to identify the actual destination by instruction
class and compare its physical register lanes with current-bank WA. Ordinary
WA writes and explicit bank-zero aliases invalidate the cache; source-only
reads and banks 1..3 do not. Calls, bank/status changes and unknown effects
remain conservative. Regression tests cover operand direction, bank aliases,
and the actual emit/load-to-WA residency sequence.

Bomberman translation, standalone optimization and full assembly of the
temporary output completed after the fix. AS requires `-U` for the distinct
`setSprite` and `SetSprite` symbols; Bomberman's existing `build.bat` already
enables that option. Assembly under those existing settings reported zero
errors. Project assembly, ROM and map files were not overwritten by the test.

## 15. Follow-up: MIX/GEMS display regressions at `-O1`

The user changed MIX from `-O3` to `-O1` and reported two visible issues:

- The selection-screen label `PUZZLE GEMS` appeared as `PUZZ   GEMS`.
- Spaces in GEMS's in-game text displayed garbage.

### Menu label corruption

Tests immediately after drawing the label passed. Extending execution through
`mp_load` and the first menu animation frame reproduced the missing L glyph
and exposed the cause: raw assembly `mp_load` overwrites XDE without a generated
C callee-save prologue, while the menu's next sprite index is resident in E.
The subsequent animated cursor therefore overwrote text sprites.

The generic translator fix preserves complete generated-ABI callee-saved
register state around direct calls to known raw-assembly functions. Saves are
made before argument pushes; caller frame-relative argument loads are rebased;
raw callee entry offsets and WA/HL return values remain unchanged. The guard
is conservative and may add overhead around raw calls. Ordinary C calls are
unchanged, and raw functions no longer receive the normal void scratch-ABI
annotation.

### Garbage in spaces

In `gems_print`, unsupported characters were represented by unsigned byte 255,
then converted to a tile with `c+1`. C integer promotion makes that 256, not zero.
GEMS only uploads 116 tiles, so tile 256 can contain leftover menu graphics and
the palette lookup is outside the font palette-index table.

`src/mix/gems/gems.c` now explicitly maps unsupported characters to tile zero.
Valid characters retain their original glyph indices.

### Validation

Added `sim.tests.GemsStringRenderTest`, covering:

- Mixed-case letters, digits, punctuation, empty strings and padding.
- Horizontal/vertical text and multiple seeded register states.
- Score and hurry-up text.
- GEMS font and palette uploads.
- Menu font ROM data checked against `mixit.h`.
- Menu font/palette uploads and sprite glyph/palette values after the first
  animation frame.

A temporary MIX ROM was generated from the existing `-O1` LLVM inputs, with
the corrected GEMS source recompiled using the matching compiler/settings.
Translation, optimization and assembly completed. All **112 targeted rendering
executions** passed. Generic suites and **640 focused assembled executions**
also passed. Project ROM, map and generated assembly were not overwritten by
these validation builds; a normal project rebuild is required to use the fixes.
