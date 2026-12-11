# Optimization-pass genericity audit

Date: 2026-11-09

## Scope and conclusion

Reviewed the dispatch in `AsmOptimizer.runPasses`, the translation-time passes
in `Ir2Tlcs900`, and the structural cleanup/profitability logic in
`LoopRegisterAllocator`. No active optimizer selects a MODE7 function, variable,
asset, label, or module by name. Some historical passes *did* depend on its exact
coordinate/color sequence; these are now absent from production dispatch.

Generic here means reusable on supported LLVM IR and transpiler-generated
TLCS-900/H assembly, not on every language, ISA, arbitrary inline assembly, or
calling convention. Unsupported patterns must remain unchanged. ISA register
widths/aliases, bank addressing, calling conventions and allocator ownership
metadata are necessary constraints, not game-specific dependencies.

## Active standalone passes

| Family / passes | Matching and remaining constraints |
| --- | --- |
| `selectHighWordCopies` | Late disjoint ordinary dword copy plus logical shift-16 -> direct Q-word load. Requires dead omitted upper word and dead flags; register-bank ABI, no alternate entry, no memory routing or independent Q allocation. Legacy Q operands remain dataflow barriers. |
| `selectFlagDeadByteExtensions` | Late ordinary word AND R,255 -> EXTZ R after redundant-mask cleanup. Same byte normalization and untouched upper dword; complete outgoing flag kill required. No dword/byte/SP/banked selection or memory effects. |
| `eliminateKnownRegisterAssignments` | Straight-line physical-byte constants from LD/XOR/AND/EXTZ; remove flag-neutral immediate LD only for already-equal or dead written lanes, narrow ordinary word constants when the other byte already matches, and remove invariant AND with dead flags. Partial writes preserve sibling facts; no memory caching, cross-call/branch facts, or game-specific constants. |
| `eliminateDeadInternalSaves` | Bounded register-only internal PUSH/POP pair followed by an independent full LD/LDA overwrite. Retains arithmetic and flags; no stack/memory operations, calls, labels or branches inside the window. Full physical-lane coverage, ordinary registers and bank-zero ABI required; does not remove saves protecting live GEP bases. |
| `foldIndexByteExtraction` | Generic IX/IY/IZ byte-lane reads replace ordinary word copy plus shift-8/mask-255 when temporary high byte and outgoing flags are dead. Bank-zero ABI; no memory reordering. Index bytes participate in liveness/alias models but are not direct memory operands. Plain word-to-byte copies remain unchanged because their extended byte encoding is larger. |
| `foldHighByteWordOr` | Ordinary high/low word lanes: full-word stack load plus high-byte stack OR replaces high-byte load/low clear/full-word OR. Retains all word bits and memory widths; direct stack reads only, bank-zero ABI and dead outgoing flags required. No fixed registers, game constants or MMIO access reordering. |
| `promotePrivateLeafPointerFrame` | Copy-free exclusive four-byte leaf pointer promotion to an unused callee-saved register; directly retargets immediate-base/add definition and final indirect store. Equal stack footprint preserves arguments. Requires dead changed pointer bytes/flags, whole-function alias-safe register availability and private nonescaping frame; rejects calls/labels, allocator fences and overlapping accesses. |
| `compactPrivateLeafFrames` | Late fixed-point recomputation of ordinary nonescaping leaf frames from accessed byte ranges. Preserves overlap and mod-4 alignment; relocates incoming arguments by the shrink and removes empty frames. Balanced CFG, matched saves/frame release, no nested stack/call effects, and dead allocation/return flags at all direct callers required. Allocator-owned fenced frames use their separate compaction. |
| `foldPrivateDerivedPointers`, `forwardPrivatePointerSpills` | Generic pointer/register roles, private exclusive four-byte frame cells, untouched register gaps and byte-level aliases. Derived INC offsets fold into store addressing with dead pointer/flags proofs; spill forwarding is flag-neutral. Calls, labels, stack changes, escapes and partial/overlapping cell accesses block transformation. Cleanup reruns whole-function unread private-store elimination. |
| `scheduleIndependentAddressComputations` | Schedules an unscaled index use before a destructive shift/immediate-add address calculation, removing its save/reload. Ordinary disjoint dword register roles, arbitrary numeric bases and supported shift counts; no game names or MMIO addresses. Requires bank-zero ABI, two nonoverlapping private fixed-frame stores, no escaping frame address, dead accumulator/temporary bytes and dead outgoing flags. Runs before early canonicalization and again in register/save cleanup. |
| `removeUnreferencedLabels`, `peepholeEliminate`, `invertCondJumpPair`, `layoutPhiCopyBranches` | Label references, branch conditions and copy-block structure; generated local-label syntax, not game label names. |
| `eliminateRedundantRegReload`, `eliminateRedundantRegLoads` | Shared generic register/constant/address-load tracking; invalidates aliases, count-first writes, SCC, unknown operations and bank/status changes. Does **not** cache memory reads, including MMIO. |
| `foldImmLoadThroughAcc`, `foldStackLoadMovePairs`, `foldDirectLoadCopies` | Shared equal-width load/copy pattern with temporary liveness and addressing checks. Ordinary byte/word/dword registers; bank destinations only for separately admitted immediate encodings. |
| `foldComputedRegisterCopies`, `eliminateRegisterRoundtrip` | Register-role matching, compatible widths, operand dependencies and live-out checks. Immediate inverse copies now support ordinary byte/word/dword registers rather than requiring XWA. Absolute-bank counter copies retain their explicit encoding/ABI guards. |
| `foldReloadIntoAluMemOperand`, `foldAluRegisterRoundtrip`, `foldAluReloadRoundtrip`, `foldSpillReloadAdd`, `foldImmediateAluStore` | Shared patterns in `AsmPatterns.java`, binding temporary/result registers rather than XWA/XHL. Word/dword memory-ALU forms only; operand order, live temporaries and stack displacements checked. Spill reassociation only for commutative operations and nonoverlapping slots; the spill is preserved. Immediate-store folding requires **both** changed registers dead and an SP-relative store, preventing changed effective addresses. |
| `foldAddSubToIncDec`, `mergeConsecutiveShifts`, `foldShiftedWordSubtract` | Instruction algebra and target encodings. INC/DEC substitution requires all affected flags dead. The shifted-word pass now binds any ordinary dword register and any encodable signed high-word increment/decrement, not just XWA and `0fffd0000h`. The 16-bit shift is a word-width identity. |
| `eliminateDeadWaZeroBeforeExtz`, `eliminateRedundantXorWW`, `eliminateByteMasksBeforeExtz`, `simplifyByteMaskChains`, `removeRedundantExtz`, `fuseZeroExtendedByteLoads` | Generic byte/word alias patterns; low-byte extension works for WA/BC/DE/HL and repeated byte clears for all eight ordinary byte registers. Mask-chain cleanup permits low-byte-only operations before a later normalization, but stops at high-byte/word reads or flag consumers. It preserves the final mask's flags and drops the following redundant word extension. Removing a word clear requires an actual low-byte overwrite followed by the corresponding word extension; `EXTZ XWA` alone does not clear W. Byte-load fusion rejects effective addresses depending on the cleared register. |
| `simplifyZeroCompareBranches`, `removeRedundantOrAfterAnd`, `foldRestoredSingleBitTests` | Zero tests, mask/width facts and branch structure. Zero-compare matching admits ordinary registers. Existing cross-width OR cleanup retains explicit accumulator facts. New nondestructive bit testing binds the register, one-bit mask, save and two restores, requires a private diamond and dead successor flags, and preserves the save. No tile load, bit 2, transparency constant or pixel math is required. |
| `eliminateUnreadPrivateStores`, `eliminateOverwrittenSpills` | Private-frame bounds, overlapping byte ranges, whole-function reads or CFG overwrites. Address escape, ambiguous SP motion, unresolved branches and unknown effects block optimization. An unread remainder of a basic block is **not** sufficient to remove a spill. |
| `forwardPhiAccumulators`, `rescheduleAccumulatorCoordinates` | Incoming-edge copies, private slots, scratch liveness and repeated load/add/home triplets. The number of predecessors and triplets is now variable, rather than exactly three edges and two coordinate updates. XWA/XHL remain the legacy backend's accumulator/scratch convention; no coordinates, bounds or color values are matched. |
| `foldSavedByteAddress` | Binds saved word, index and address registers with alias/dependency gates; numeric base, low-byte mask and WA byte-value convention remain. No longer restricted to IX/IY/IZ saves, XBC/XDE indices or XHL addresses. |
| `removeUnusedFrame`, `removeUnusedIndexSaves` | Generated function/prologue/epilogue structure and SP/register usage. Frame annotations establish compiler ownership. The one admitted SWI service is NGPC INTLVSET's explicit bank-3 ABI; unknown syscalls/callees remain barriers. |
| `promoteAllocatedFrameSlots`, `compactAllocatedFrames` | Experimental-function ownership fences, private nonescaping frames, context stack depths, bank/register lanes, initialization and liveness. Not suitable for arbitrary handwritten functions without that metadata. |

The names of compatibility entry points such as `foldXhlLoadAddRoundtrip` are
retained for existing callers/tests; their production implementations delegate
to the generic role-based patterns. Historical private `legacy*` bodies are not
fallbacks and are not dispatched.

## Historical windows deliberately not dispatched

- `foldTrackAddressComputation` and `scheduleAddressOffsets`: fixed
  `SRL 8 / SLA 1 / AND 03fe00h`, XWA/XHL/XBC and track-byte-load windows.
- `foldColorSaveToXhl` and `foldColorAndBitTestToRegBit`: tile/color load and
  transparency/flip branch sequences; replaced where provable by the generic
  save/test/restore bit pattern.
- `hoistBoundsCheckBeforeAccShift`: fixed shift-2 and `020000h` bounds diamond.
- `forwardShiftedAccumulators`: an exact 41-instruction pixel sequence and a
  predetermined bank register, not general register allocation.
- `foldIncrCounterPhiRoundtrip`: changing comparison K to K+1 without a general
  wraparound/range proof is not sound for arbitrary counters.
- `eliminateDeadSlotStore` and `eliminateDeadPhiOutputStores`: local/exact-offset
  read scans did not establish whole-function, overlapping-slot or escape safety;
  replaced in dispatch by private-frame unread-store analysis.

Existing direct regression tests for historical windows are retained for
comparison. Passing those tests does not re-enable those passes.

## Translation-time and loop-allocation review

### Register-copy availability and dead stores

`eliminateAvailableRegisterCopies` removes an inverse register copy when the
original source is still available across intervening unrelated instructions.
`eliminateDeadRegisterCopies` follows local CFG successors and removes register
copies only when every written byte is overwritten before a read on every path.
It handles loops, partial overwrites, address uses, and byte/word/wide aliases of
ordinary and explicitly numbered GP registers. Calls, unknown instructions,
unsupported aliases and status/bank changes are conservative barriers; RET is
not assumed to make a register dead. Known callees can be crossed only when a
recursive whole-module scan proves they neither read nor write the pending
register bytes, change banks, trap, call unknown code, or escape stack addresses.
Callee-save restores can kill pending bytes.

`cleanupRegisterValuesAndSaves` repeats availability, dead-copy and save cleanup
to a fixed point. `removeUnusedRegisterSaves` removes mirrored push/pop pairs
once their physical bytes are unused, or narrows a wide save to a word when only
its low word is used. It proves balanced stack depth along local CFG successors,
adjusts incoming-argument offsets for the removed save bytes (including accesses
under nested pushes), and retains local-frame offsets. Escaping stack addresses,
save-area accesses, unknown effects and inconsistent depths block relocation.
Changed stack-adjustment flags must be dead; framed functions also require
dead return flags at every visible call site and no address-taking of the function.

`foldOperandRegisterShuffles` also participates in this fixed point. The generic
`LD T,R; LD R,S; OP T,R; LD R,T` sequence becomes `OP R,S` if T is dead after the
copy-back. A saved wide result around a zero-extended word operand load is routed
directly to the consumer's word register if the save and the consumer's upper
word are dead. Memory access width, address inputs, symbol spelling and ALU flags
are preserved. The MUL/DIV model includes implicit wide destination accesses but
uses the actual source-operand width: `MUL XWA,HL` does not read XHL's upper word.
This enables two instructions (`ADD XWA,XDE; LD HL,(symbol)`) in place of the
nine-copy/extension window without depending on those particular registers or symbol.

The same pass routes `LD s16,M; EXTZ S; LD (stack),S; LD D,S` directly
through D when all bytes of S's produced value are dead after the copy. This
retains the word memory read, extension, wide stack store and flags, removing
only the register transfer. Full-width/partial source reads on any successor
block the fold. Ordinary source/destination register roles and memory symbol
spelling are preserved; neither XWA/XHL nor a specific stack offset is assumed.

`foldCounterCopyBackedges` recognizes a scratch copy, register INC/DEC, immediate
compare, exit branch, counter copy-back and unconditional loop jump. It updates
the counter directly and inverts the branch to form a conditional backedge only
when the old counter value is dead on exit and the scratch result is dead on
both successors. This is a speculative exit-side write, so a live exit counter
or scratch value blocks the fold. INC/DEC and comparison widths/counts are
unchanged, hence the flags and wraparound behavior are unchanged. The backedge's
JR/JRL form is retained to preserve displacement range; no short-jump guess is
made. Register choices, loop labels and bounds are not fixed by the pattern.

`eliminateDeadZeroExtensions` removes EXTZ when only the low half is used and
the cleared high half is dead on every successor. EXTZ is flag-neutral, so no
flag rewrite is required. The lane model treats a later EXTZ as an overwrite of
the high half without reading it; full-width copies, addresses and implicit
wide dividends remain reads. This covers ordinary and explicit-bank registers,
word-to-wide and byte-to-word extensions, not only XHL/HL. At RET, this pass can
prove dead return lanes at every direct caller instead of assuming a void or
word-return ABI; missing callers, address-taking and recursive return proofs
block that reasoning. Known callees can also kill pending input lanes before
reading them, provided bank stability and stack balance are established.
Nested call-kill proofs are disabled to bound recursion conservatively.

Constant AND masks also kill input byte lanes whose mask byte is zero: neither
the result nor the AND flags depend on those lanes. Thus EXTZ word followed by
AND word with any mask 0..255 needs no extension; the analogous wide-register
case uses masks 0..65535. The AND remains unchanged. The CFG proof may cross
intervening instructions only when they do not observe the cleared lanes, and
requires every path to kill them before a read. Partial nonzero mask bytes are
conservatively treated as reads of the entire input byte.

`eliminateRepeatedRegisterMasks` keeps the first constant AND and removes
identical repeated ANDs across LD/LDA/NOP instructions only when no destination
write aliases the masked register. These intervening instructions preserve
flags, so the repeated mask's result and flags equal those already present.
Reads/copies of the masked value are allowed. Partial writes, flag writers,
unsupported bank/status accesses and control-flow boundaries stop the proof.
Immediate spelling may differ (255 and 0ffh); register roles are not fixed.

`eliminateDeadRegisterMasks` removes constant ANDs when all byte lanes they
can change are dead and their flags are overwritten before observation. FF
mask bytes preserve the corresponding input lanes, so live low-byte copies
do not keep `AND WA,0FFh` when W is dead. A reset of A alone does not kill W;
full-width reads, addresses, live flags and unsupported effects block removal.
The proof is byte-conservative for nonzero/non-FF partial mask bytes and uses
the existing CFG register and flag analyses without assuming a void-return ABI.

`foldMaskedByteComparisons` narrows comparisons of an AND-normalized 0..255
value against a 0..255 immediate to the corresponding addressable low byte.
The successor proof allows only equivalent zero/carry-based conditions until
a complete flag overwrite; signed, overflow, status reads, opaque calls,
unproven returns and cycles block it. The wide mask is removed separately only
if its high-byte writes are dead. A logical AND/OR/XOR result followed by CP
zero can reuse the logical Z flag when all later old-flag consumers use only
Z/NZ (including SCC), on every successor. Intervening flag-neutral transfers
must not overwrite the compared value. Narrow normalized logical results can
also supply that Z flag without a byte comparison.

`eliminateDeadRegisterZeroes` drops XOR R,R only when its whole written value
and flags are dead. The lane model recognizes self XOR as a kill, not a read
of the old value; this also proves earlier high-byte masks dead when a later
XOR W,W overwrites W. All these transformations participate in fixed-point
cleanup so comparison narrowing can expose dead masks and then redundant CPs.

`narrowRegisterCopiesWithDeadUpperHalves` narrows a register-to-register copy
to an addressable low word/byte when its destination's upper lanes are dead
on every successor. Direct-caller return-lane proofs are allowed, without
assuming a void-return ABI. Full-width reads and unproven callers block the
fold. Fixed-point narrowing can expose an earlier wide save as dead when its
low word was overwritten before all subsequent word-only reads. In particular,
`LD RDE2,...` overwrites only half of XDE2; a wide save is not removed on that
fact alone. Ordinary/index and explicit-bank registers use the same lane proof.

Generated non-interrupt void functions now carry entry metadata:
`; function-abi: return=void clobbers=xwa,xhl`. Together with the bank-zero
module marker, this declares only ordinary WA/HL caller-clobbered lanes dead
at an unconditional RET. Callee-saved registers, explicit nonzero banks and
return flags remain live unless separately proven dead. In-function reads
still block deletion. Unannotated/nonvoid/interrupt assembly keeps conservative
return analysis. This removes `_Sleep`'s formerly retained upper-half EXTZ
without guessing its return type from instruction text or inspecting callers.

Translation-time WA residency invalidation is now destination- and bank-aware.
`LD XHL,XWA2` and other source-only WA reads preserve the resident SSA value;
ordinary WA writes and explicit bank-zero aliases invalidate it. ALU destinations
are the first operand, while shifts/INC/DEC/SCC use their destination operand.
Calls, bank/status changes and unknown effects remain conservative barriers.
This fixes the Bomberman `-O1` register-only comparison failure in `explode`.

Known raw-assembly callees do not implement the generated C callee-save
convention. `emitCall` now preserves ordinary XBC/XDE/XIX/XIY/XIZ and the
compiler's bank-1/bank-2 callee-saved registers around such direct calls. Saves
precede argument pushes, caller frame-relative loads account for their bytes,
and only argument bytes are discarded before reverse-order restores. Raw
callee XSP+N entry offsets and WA/HL return values remain unchanged. The guard
is deliberately conservative; ordinary C calls do not receive it. Raw-assembly
functions are excluded from the generated void scratch-ABI annotation.

This fixes MIX's `-O1` selection-label corruption: `mp_load` clobbered XDE while
the menu's sprite index was live in E, causing the cursor to replace L/E sprites.
`sim.tests.GemsStringRenderTest` checks the actual ROM after the first animation
frame, not only immediately after text drawing. It also covers GEMS text,
padding, glyph ROM data, font uploads and palettes. GEMS unsupported characters
now explicitly map to tile zero; unsigned 255+1 must not index tile 256.

`foldDeadStackRoundtrips` routes `LD (XSP+k),S; ...; LD D,(XSP+k)`
directly to `LD D,S` at the store when D is untouched in between and the slot
is completely overwritten before any further read. The proof is straight-line
and byte-range-aware: partial/overlapping slot accesses, opaque memory, calls,
labels and SP changes block it. Escaping frame addresses anywhere in the
function also block the fold. Adjacent non-overlapping stack slots are allowed;
operation widths and flags are preserved. This is register-role/slot generic,
not tied to XWA, XHL or a particular frame offset.

`foldRegisterCopyToStackStores` folds `LD T,S; LD (XSP+k),T` into a
direct store from S when both registers have matching lane widths and the
copied T value is dead on every CFG successor. Wider alias reads and any
live exit path block the fold. The direct store preserves memory width,
stack address and flags. The direct memory source must be an encodable ordinary
register; explicit-bank sources retain their ordinary-register bridge because
the memory-store form does not encode extended register IDs. No accumulator or
particular frame slot is assumed.

`foldCommutativeStackOperands` replaces `LD T,R; LD R,(XSP+k); OP R,T`
with `OP R,(XSP+k)` for AND/OR/XOR when T's saved value is dead after the
operation. Matching register lane widths preserve the memory read width and
commutativity preserves the exact result and logical flags. Non-stack
addresses are conservatively excluded because removing the save could change
an address input. Noncommutative operations and live temporary aliases block
the fold. The memory-ALU destination must be an encodable ordinary register;
the removed temporary may use an explicit bank. Memory operands cannot encode
the extended register IDs available to register-to-register operations.

Both passes require `; register-bank-abi: current=0`, now emitted by the backend.
This states the existing generated-code bank-zero ABI explicitly rather than
assuming that ordinary registers cannot overlap an arbitrary absolute bank in
unmarked assembly. Functions with bank/status changes are excluded. Register
roles, widths and byte overlap—not game symbols or fixed temporary choices—drive
the patterns. `AsmOptimizerRegisterLivenessTest` covers positive and negative CFG,
alias, partial-write, opaque-call and implicit-dividend cases.

LLVM DCE, SSA/alloca/phi handling, interval allocation, narrowing and integer
idiom folding match types, values, uses and CFG structure, not game symbols.
Accumulator-specific byte/boolean cleanup and XHL pointer displacement folding
remain backend-form patterns; they are restricted in applicability, not tied to
MODE7. As with other compiler optimizations, this audit is not a formal proof of
every supported input or interrupt interleaving.

Translation-time reload/ALU folding, push-immediate folding and upper-word-zero
tracking now share standalone implementations. Global-load elimination no longer
assumes `inttoptr` stores cannot alias linker globals: every non-direct-global
store invalidates availability, including complete inline pointer expressions.
Calls and atomic/fence operations also invalidate availability; volatile loads
are not eliminated.

The loop allocator uses SSA definitions, successor edges, live ranges, pressure
and a structural profitability score. Its threshold of 150 was calibrated using
existing applications, including MODE7, but contains no symbol-name selection.
It is a heuristic, **not** a guarantee of faster output for every function.
Explicit runtime-helper ABIs and the fixed bank-0 allocator convention remain
necessary. Invariant-global hoisting and the historical ISR-narrowing helper are
not part of the reviewed production dispatch.

## Validation and tradeoffs

- `AsmOptimizerGenericTest --suite`: 23,516 generic checks and all 14 existing
  optimizer/allocator suites passed. Includes 16/32-bit register permutations,
  seven ALU operations, independent randomized value/carry execution, live-out
  barriers, mask/byte/address permutations, variable PHI prefixes, overlapping
  stack reads, MMIO preservation and integer-pointer alias checks.
- Final rebuilt-source `Ir2Tlcs900CorrectnessTest` run: 2,651 assembled executions
  passed (`correctness-verified.log`; fixtures under
  `/tmp/ngpc-correctness-17457290983060742697` in WSL).
- Classes/logs are isolated under
  `C:\Users\I051314\AppData\Local\Temp\opencode\ngpc-generic-review-20261109`.
  Normal game assembly, ROMs and existing `.class` files were not replaced.
- The MODE7, Bomberman, SAMPLE_2 and MIX LLVM makefiles now depend on
  `AsmPatterns.java` and explicitly compile it with the standalone optimizer.
  Dry-run make checks confirmed the compile command in all four projects.

Disabling specialized windows and declining unproved cases can increase code
size/cycles, particularly for MODE7. No new ROM-size/timing benchmark or hardware
playthrough was performed. Rebuild the backend before regenerating project ROMs.

To rerun from `src/transpiler`, using a separate classes directory:

```sh
javac -d /path/to/classes *.java sim/*.java sim/tests/*.java
java -cp /path/to/classes AsmOptimizerGenericTest --suite
java -cp /path/to/classes Ir2Tlcs900CorrectnessTest
```

### SAMPLE mask-chain follow-up

The original `SAMPLE_2/SAMPLE.asm:88-93` normalization sequence now reduces to:

```asm
and a, 1
xor a, 1
and wa, 0ffh
```

The first two word masks are superseded without intervening high-byte reads;
the final mask is retained to preserve the exact word-wide flags and clears W,
making `EXTZ WA` unnecessary. The same pattern applies to BC/C, DE/E and HL/L.
Both standalone and translation-time cleanup use the shared implementation.

`AsmOptimizerMaskChainTest` passes 262,212 checks, including all 65,536 word
inputs for each register pair, preservation of upper dword lanes and final
logical flag producers, plus negative alias/flag/control-flow cases. It is
included in `AsmOptimizerGenericTest --suite`. The new mask pass removes five
instructions across a scratch optimized copy of the existing SAMPLE assembly;
normal generated files were left unchanged. Follow-up logs/classes and that copy
are under `C:\Users\I051314\AppData\Local\Temp\opencode\ngpc-mask-review-20261109`.
The follow-up `Ir2Tlcs900CorrectnessTest` also passed all 2,651 assembled
executions (`correctness.log` in that directory).
