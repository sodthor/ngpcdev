# Loop pointer homes, field-offset folding and branch scheduling

Generic backend changes (no C source changes, no function-specific rules) made
while comparing PDROMS3 `enemiesMove` with the CC900 build. They are always on;
there is no new `ngpc.*` property.

## 1. Loop-accessed GEP pointers may own callee-saved homes (Ir2Tlcs900)

Previously every `getelementptr` result was excluded from promotion ranking
and always lived in a stack slot; struct pointers used across a loop body were
reloaded with `ld xhl,(xsp+N)` before each field access. GEP results now take
part in the normal BC/DE/IX/IY/IZ and bank-register ranking when they are
**accessed inside a natural loop** (directly or through a folded field offset,
see 2.) **and** have a weighted access count of at least 4. Cold or
straight-line pointers keep the old stack treatment, so leaf functions such as
`SetSprite` still benefit from the late leaf-pointer passes instead of paying a
callee save/restore.

`gepStoreXHL` writes the computed address into the register home (`ld xbc,xhl`,
`ld xde1,xhl`, ...). Stores through a pointer homed in a bank register now use
the same scratch-free path as ordinary registers (address into XHL, datum into
WA). The former path allocated a lazy `store_bank_` temporary that grew the
frame after incoming-argument offsets had been emitted - a latent miscompile
that GEP promotion made reachable. A `[frame-growth]` warning is now printed if
any function's frame grows after argument offsets are fixed.

## 2. Constant field offsets fold into `(xR+d)` (Ir2Tlcs900)

`%p = getelementptr i8, ptr %base, i32 C` (0 <= C <= 127) whose every use is the
address operand of a load or store is an *address alias*. Its access weight is
credited to `%base`. When `%base` wins an exclusive 32-bit XBC/XDE/XIX/XIY/XIZ
home, `%p` is never materialized: loads and stores use `(xR+C)` directly.
Dereferences of a pointer homed in one of these registers likewise use `(xR+0)`
instead of copying the pointer to XHL. Bank-register bases are not used
(TLCS-900 cannot address through them). Exclusive ordinary homes are written
only at the base's definition or its PHI copies, so the base value is current
at every use of the alias (an SSA use dominated by the alias definition cannot
cross a redefinition of the base). If any other emitter asks for the alias
value itself, it is rematerialized as `base + C`.

## 3. Comparison scheduling and conjunctions (Ir2Tlcs900)

* `sinkSingleUseComparisons` may now move a single-use `icmp` past
  non-volatile loads and GEPs (in addition to pure arithmetic) to reach its
  same-block `select`/`br`, so the existing fused compare/select and
  compare/branch emitters apply. Volatile loads, stores and calls remain
  barriers; the load itself is never reordered.
* `emitComparisonConjunction` accepts single-use pure arithmetic between the two
  comparisons when it feeds only the second comparison (for example
  `x > a - w && x < a + w`). It is evaluated only when the first comparison
  holds.

## 4. Emission details (Ir2Tlcs900)

* Small constant block copies carry the destination in XWA (caller scratch)
  rather than round-tripping it through a frame slot, unless the source is only
  resident in WA.
* PHI parallel-copy cycles are broken through XHL (caller scratch, not read by
  PHI copy loads/stores and dead at edge copies) instead of a stack cell.

## 5. Branch on a materialized condition (AsmOptimizer)

`branchOnSetCondition`: `scc cc,r; [ld x,r]...; or r,r|and r,r|cp r,0;
jr/jrl z|nz` branches directly on `cc` (or its inverse) and drops the test when
no successor observes the flags the test would have produced. LD and SCC do not
change flags; protected functions are skipped.

## 6. Single-use symbolic addresses (AsmOptimizer)

`foldSingleUseSymbolOffsets` replaces `lda xR,_symbol; ld r,(xR+d)` (or a
store) with one absolute `ld` when all pointer-register lanes are dead after
the access. Register aliases and uses on either branch successor count as
uses. Memory width and access order are unchanged, and symbol case is retained.
Sized memory/immediate ADD/SUB operations on successor paths do not block the
register-liveness proof; their address registers still count as reads.
Protected functions are skipped.

`lda xR,_symbol; add xR,C` folds into `lda xR,_symbol+C` only when the ADD flags
are dead. The resulting pointer remains available to later instructions.
Both rules apply generically to ordinary pointer registers, not named globals
or particular games. `AsmOptimizerSymbolOffsetsTest --assemble` checks these
rewrites against assembled execution, including live-register/flag barriers.

## 7. Immediate memory stores (AsmOptimizer)

`foldImmediateMemoryStores` replaces an immediate register load followed by a
byte/word store with `ldb`/`ldw` when every lane defined by the load is dead
after the store. Thus `ld wa,040h; ld (xhl+2),a` becomes
`ldb (xhl+2),040h` only when both A and W are dead. A store of W instead of A
selects the high byte of the constant; narrower stores truncate the constant.
Address-register dependencies, uses on either successor, calls, bank changes
and protected functions prevent unsafe removal. The memory access width,
order, address spelling and flags are preserved.

`AsmOptimizerImmediateMemoryStoreTest --assemble` covers byte/word stores,
wider loads, high-byte selection, signed constants and live-lane barriers.

PDROMS3 adds 198 immediate-store folds and saves another 192 ROM bytes
(1,428,890 -> 1,428,698). Validation: 240 assembled before/after executions,
the generic optimizer suite, 3,000 enemy-movement differential cases, and the
isolated shooting/sprite/gameplay suite all pass.

## 8. Redundant known-zero XORs (AsmOptimizer)

The existing byte-lane constant tracker removes `xor r,r` when every byte of
`r` is already known zero and the XOR flags are overwritten before any use.
For example, `ld wa,0; ld hl,wa; xor w,w` needs no XOR if subsequent code
overwrites flags. An intervening write to A does not invalidate known-zero W,
but a W/WA write, unknown instruction, label or call invalidates the relevant
proof. A flag consumer (including ADC/SBC, SCC, conditional branches and status
register access) keeps the XOR.

`AsmOptimizerKnownValueTest --assemble` covers the reported sequence,
byte/word/dword registers, partial writes and live flags.
PDROMS3 saves a further 28 ROM bytes (1,428,698 -> 1,428,670); the selected
`bonusMove` sequence no longer contains the XOR. Assembled known-value tests,
the generic optimizer suite, 3,000 enemy-movement differential cases and
startup/ISR checks pass.

## 9. Equality comparison shuffles (AsmOptimizer)

`foldCompareRegisterCopies` also replaces
`ld T,R; ld R,S; cp R,T; jr Z|NZ,label` with
`ld T,S; cp R,T; jr Z|NZ,label` for disjoint, equal-width register operands.
Reversing the subtraction preserves equality but can change the other flags.
Both R and T must therefore be dead after the branch on every path, and both
successors must overwrite flags before any further flag consumer. Sources may
be explicit bank registers; no game-specific names are used. Ordered branches,
overlapping lanes and protected functions are excluded.

The register-bound-counter and assembled movement-cleanup tests cover byte,
word and dword operands, bank sources, both equality outcomes and live
register/flag barriers.
The reported `enemiesMove` sequence now uses `ld hl,rde1; cp wa,hl` and saves
two ROM bytes. Its 18 benchmark scenarios improve from 282,438 to 281,710
cycles; the 3,000-case differential is identical (cycles -0.18%). The movement
cleanup suite passes 486 assembled executions, and the generic optimizer and
startup/ISR checks pass.

### 10. Forward surviving stack-spill sources

The dead-stack-roundtrip fold can now replace a reload with a copy from its
unchanged source, rather than requiring the destination to survive the gap.
For example, `ld (xsp+6), l; ...; ld a, (xsp+6)` becomes `...; ld a, l`.
The original store is removed only after proving a complete slot overwrite
before any further overlapping read. Register aliases, control-flow changes,
calls, stack changes and escaped frame addresses remain barriers.

Non-frame memory accesses can be crossed only for a proven private,
unescaped local frame cell. Their width, value and order are preserved.
Sized immediate stores participate in the same proof, and a final invocation
handles opportunities exposed by late allocation and immediate-store folding.

PDROMS3's reported `loadHCGfx2` sequence now uses `ld a, l` without the spill.
The ROM shrinks from 1,428,668 to 1,428,596 bytes. The generic optimizer suite,
512 assembled source-forwarding executions, isolated sprite/gameplay checks,
startup/ISR checks and 3,000-case enemy differential pass; enemy cycles are
unchanged. The full standalone register-liveness suite still encounters its
pre-existing nested-argument reload assertion, also reproduced with source
forwarding disabled; the focused source checks run independently.

### 11. Rematerialize single-use byte-indexed page pointers

A straight-line leaf can discard a saved pointer when it is used only once
and equals a 256-byte-aligned immediate base plus a zero-extended incoming
byte argument. At the final store, rebuild it in a proven-dead scratch
register using `ld Xscratch, base; ld lowByte, (stack argument)`. Reuse the
existing save-removal proof to remove the unused callee save and rebase all
incoming arguments. Save cleanup is restricted to transformed functions.

The rule has no function names or device addresses. It requires a removable
mirrored register save, an unescaped stack, no body stack writes/changes,
and dead original ADD flags. Calls, branches, ambiguous bank/status effects,
additional pointer uses and live scratch lanes block the transformation.
The full-width base load avoids relying on unproven upper-register bits.
All existing device accesses keep their width, value and order.

The outlined PDROMS3 sprite routine changes from 18 to 16 instructions and
482 to 451 modeled cycles per call (-6.43%), with one code byte saved. It
needs neither XDE nor its push/pop. The implementation retains the full-width
scaled index: shifting only its low byte would wrap at indices 64 and above.
Moving the final palette write ahead of the other writes is deliberately
not part of this optimization.

Validation includes 3,072 assembled generic rematerialization executions,
512 assembled sprite-shaped pipeline executions, the generic optimizer suite,
and 4,096 actual sprite API calls covering all 256 byte-index values. The
3,000-case enemy differential is unchanged. Isolated PDROMS3 gameplay,
MIX preopt/optimized gameplay, PDROMS4's 400 line cases and four gear
comparisons pass. All six isolated project builds and their runtime checks
pass; that driver's final production-file invariant detected a concurrent
unrelated MODE7 makefile change from default O1 to O3, which was left alone.
An additional isolated Bomberman O3 build and 30-million-instruction drive
also pass, reaching both the game and movement routines.

### 12. Retarget narrowing shifts and merge separated stack releases

`ld Xtemp, Xsource; srl count, Xtemp; ld sourceWord, tempWord` can become
`srl count, Xsource`. The same rule handles SRA/SLA and word-to-byte results.
It requires disjoint equal-width registers, a legal immediate count, and
proof that every temporary lane and the source's changed upper half are
dead, including at all direct callers. Shift flags are unchanged.

The physical-lane model includes Q upper-word aliases. A long multiply reads
only its destination's low word and overwrites the full product. Call-kill
proofs can follow balanced nested helpers, rejecting recursion, excessive
depth, unknown calls, stack escapes and bank/status changes. Trailing EQU/END
assembler directives do not hide a helper's terminal return.

A flag-neutral `inc/dec count, xsp` can also sink across a short sequence of
SP-independent register operations into a later `add/sub xsp, constant`.
Memory accesses, SP uses, calls, labels and flag-consuming instructions
block the move. The merged ADD's outgoing flags must be dead locally or
at every direct caller. Both passes require the bank-zero ABI and leave
protected functions unchanged.

PDROMS3's reported epilogue now contains `srl 15, xhl; add xsp, 20`
before the remaining callee-save restore and RET. The two register copies
and the separate `inc 8, xsp` are gone. With stack merging already applied,
the direct shift reduces the actual random routine from 1,582 to 1,554
modeled cycles per call (-1.77%). An independent arithmetic oracle covers
48 seed/bound combinations, random-state updates, stack balance and
callee-saved registers. The older task baseline includes an external C
random-state declaration change, so its ROM/cycle differences are not
attributed solely to these optimizer rules. No C was edited for this work.

Validation includes the generic optimizer suite, 4,096 assembled shift/stack
executions, 1,536 existing byte-return executions, and 3,000-case enemy
differentials against both the original and intermediate ROMs. The isolated
PDROMS3 sprite/gameplay suite also passes. All six isolated project builds
and their runtime checks pass, with production options/artifacts unchanged.
MIX's preopt/optimized gameplay checks, an additional Bomberman O3
30-million-instruction drive, and PDROMS4's default-build 400 line cases
and four exact gear-RAM comparisons also pass.

### 13. Bypass dead full-register copy temporaries

`ld xwa, xhl; ld xde2, xwa` becomes `ld xde2, xhl` when every
physical byte of the temporary is proven dead after the second copy.
The generic rule also handles ordinary destinations, index-register sources,
and explicit bank sources copied to ordinary registers. It never emits a
bank-to-bank copy. All instructions remain flag-neutral.

The proof uses the existing CFG/caller liveness analysis, including partial
overwrites and Q upper-word aliases. Alternate entries between the copies,
bank/status changes, unknown calls and protected functions remain barriers.
The bank-zero ABI marker is required.

On the measured PDROMS3 build, three copies disappear and the ROM shrinks
by six bytes. No C changes or function-specific rules are involved.
Validation includes 2,048 new assembled differential executions comparing
all register banks, index registers, flags, stack and observed RAM, plus
the generic optimizer suite. All six isolated project/runtime checks,
MIX preopt/optimized gameplay, PDROMS3 sprite/gameplay, Bomberman O3's
30-million-instruction drive, and PDROMS4's 400 line cases and four exact
gear-RAM comparisons pass.

## Results

PDROMS3 production build (O3, `SET_SPRITE_INLINE`, struct padding), current
backend before/after, simulator cycles, see
[CURRENT_ENEMIES_MOVE_COMPARISON.md](CURRENT_ENEMIES_MOVE_COMPARISON.md) for the
CC900 comparison.

* `enemiesMove` 18 scenarios (1/4/8 enemies): 332,070 -> 283,903 cycles
  (-14.5%); CC900 is 289,583.
* Randomized `enemiesMove` differential (3,000 seeds, full non-stack RAM and
  callee-saved registers): identical; cycles -13.8%.
* Full-frame load diagnostic (8 enemies, 8-16 shots/bank): frame work -9.2% to
  -11.2%; `shootsMove` -14%, `enemiesMove` -20%/-26%, `showSprites` -1%/-3%,
  `playerMove` +8% (+144 cycles; allocation shift). All stage states identical.
* Renderer bench: 53,387.8 -> 51,935.8 mean cycles (-2.7%), stack traffic -42%.
* Enemy compaction oracle (352 cases): -15.0%.
* Isolated `SetSprite`: unchanged at 482 cycles / 18 instructions.

With the subsequent single-use symbolic-address pass, PDROMS3 has 45 direct
load/store folds and 10 address-add folds. Against the preceding backend:

* `enemiesMove`, 18 scenarios: 283,903 -> 283,196 cycles (-0.25%).
* Randomized differential, 3,000 cases: identical non-stack RAM and preserved
  registers; 40,138,592 -> 39,657,595 cycles (-1.20%).
* ROM size: 1,429,087 -> 1,428,890 bytes (197 bytes smaller).

## Validation

Unit: `Ir2Tlcs900CorrectnessTest` (2987 assembled executions),
`AsmOptimizerGenericTest`, `Ir2Tlcs900PromotedPointerTest` (field folding and
straight-line control), `Ir2Tlcs900ConjunctionTest --assemble` (spaced
conjunctions, 1536 executions), `AsmOptimizerBooleanBranchesTest --assemble`
(set-condition branches, 6048 executions), `Ir2Tlcs900ComparisonSchedulingTest`.

ROMs (all six rebuilt): MODE7 graphics/ISR/motion verify (defaults and the
stamped `LOOP_ADDRESS_RECURRENCES=true`), SAMPLE_2 movement/animation,
Bomberman 30M-instruction drive (game and moveChar reached), PDROMS4 and
PDROMS3 startup/ISR, MIX isolated preopt/optimized validation, PDROMS3 isolated
sprite/gameplay validation, PDROMS3 enemy compaction, codegen and load
diagnostics. Simulator cycles are model estimates, not hardware timings.

Reproduce the enemiesMove numbers (compile `sim` first, see README section 9):

```sh
java -cp "$classes" sim.tests.Pdroms3EnemiesMoveBench bench \
  ../pdroms3/PDROMS3_CC900.ngp ../pdroms3/PDROMS3_CC900.map \
  /path/to/baseline/PDROMS3.ngp /path/to/baseline/PDROMS3.map \
  ../pdroms3/PDROMS3.ngp ../pdroms3/PDROMS3.map
java -cp "$classes" sim.tests.Pdroms3EnemiesMoveBench diff \
  /path/to/baseline/PDROMS3.ngp /path/to/baseline/PDROMS3.map \
  ../pdroms3/PDROMS3.ngp ../pdroms3/PDROMS3.map 3000
```
