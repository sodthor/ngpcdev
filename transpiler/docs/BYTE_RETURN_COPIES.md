# Direct byte return copies

`foldByteReturnCopies` runs after late frame/register cleanup. It changes
`LD temp,source; LD destination,temp` to `LD destination,source` only when
the changed temporary byte is dead locally or at every direct caller.
It then removes a preceding byte `XOR R,R` only when both its result byte
and arithmetic flags are proven dead. No implicit byte-return/scratch ABI
is assumed. Address-taking, missing callers, recursive proofs, live scratch
lanes, flag reads and opaque effects block the relevant deletion.

PDROMS3 `_printHC` now ends with `LD L,B` instead of:

```asm
xor w,w
ld a,b
ld l,a
```

The returned L byte and all other live lanes remain unchanged. The W/A
scratch changes and XOR status are justified by the complete direct caller
set. The two removed instructions are not justified merely by the C return
type. The direct copy stays before BC is restored by the epilogue.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmPatterns.java AsmOptimizerByteReturnTest.java
java AsmOptimizerByteReturnTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The focused test passes 1,570 checks including 1,536 assembled executions
over three register-role permutations and random initial flags/all register
banks. Full caller-live registers/status and memory compare equal, with
smaller encodings and fewer modeled cycles. Negative tests cover live
intermediate/zero lanes, live status, unknown calls, alternate copy entry,
address-taking and missing caller proofs.

Baselines: `/tmp/ngpc-byte-return-baseline/`; logs:
`/tmp/byte-return-*.log`. Game C and compiler flags are unchanged. Hardware
timing is unverified.

Final validation passes: generic suites, 2,709 assembled compiler executions,
PDROMS3 workspace and isolated O3 gameplay, PDROMS4 startup/ISR, MODE7
specialization/group/interrupt and MIX preopt/optimized gameplay.
The real-ROM printHC comparison passes 576 executions with identical returned
sprite counts/saved lanes/live RAM. Mean modeled cycles: 10,393.7 -> 10,365.7
(28 cycles saved per call). PDROMS3 ROM shrinks 6 bytes, PDROMS4 14 bytes,
MIX 28 bytes; MODE7 remains byte-identical. Same-state sprite renderer stays
at 93,390.9 modeled cycles. SAMPLE_2/bomberman runtime checks were not run.

## Merged return values and single-load leaves

`coalesceCopiesWithReachingLoads` rewrites a register copy `LD D,S` into its
reaching definitions: every `LD S,x` that reaches the copy becomes `LD D,x`
(deleted if it turns into `LD D,D`), and the copy is removed. It applies only
when each definition reaches the copy through straight-line code and
unconditional jumps that neither read nor write D or S. Every label on those
paths must be referenced only by in-function jumps, and S must be dead after
the copy. A phi result built in a saved register and copied into the return
register (`ld e,0 / ld e,a ... ld l,e; pop de; ret`) is then built directly in
L. The save becomes unused, and `foldJumpToBareRet` turns the merge jumps into
`ret`s.

`eliminateDeadZeroExtensions[post-tier2]` runs once `selectTier2Instructions`
has turned flag-setting `AND r16,0FFh` into flag-neutral `EXTZ`. Unlike the
AND, the EXTZ can be dropped before a byte `RET`. That lets
`foldDeadLoadRegisterCopy` reduce `ld a,(sym); extz wa; ld l,a; ret` to
`ld l,(sym); ret`.

`inlineSingleLoadLeaves` replaces every direct `call/calr F` of a leaf whose
whole body is `LD R,src ; RET`, where src is an immediate or absolute address
(no register or stack operand), with the load. The load does not touch flags
or the stack, so the only difference is the dropped return-address push. F is
deleted when nothing else in the module or its includes references it.

The callee summaries now accept early plain `RET`s in functions without a
save/restore epilogue. Every instruction, including PUSH/POP, then counts as a
touch. Without this, the early-return shapes made callers lose
"preserves register" proofs.

XENON results:

- `_boss_active` is gone. Its call sites read `ld a,(_g_boss); or a,a`.
- `_boss_eye_hit` no longer saves DE.
- 110 fewer instructions, 9 fewer calls and 46 fewer PUSH/POP.
- The ROM is 254 bytes smaller.
- `XenonSync` (4000 iterations, default pad script) is identical to the cc900
  ROM.

Tests are in `AsmOptimizerByteReturnTest`.
## Zero-test and commutative folds

- `foldMemoryIncDecZeroTest`: `ld T,(m); dec N,T; ld (m),T; or T,T; jr Z` becomes `decb N,(m); jr Z`. This requires T to be dead and only Z/NZ to be read on both paths.
- `foldCompareAllOnesToInc`: `cp r,0FFh; jr Z` becomes `inc 1,r; jr Z`, one byte shorter. It applies when r is a dead byte register and only Z/NZ is read. This is cheaper than dedicating a register to 0FFh.
- `foldCommutativeStackOperands` now also commutes `add`/`adc`, and it runs again late as `[late]`.

## Repeated tests, duplicate tails, constant stores

- `eliminateRedundantZeroTests` runs a forward must-dataflow over each function. It tracks which `or R,R` / `and R,R` / `cp R,0` result the flags hold, plus register copies. Only flag-preserving loads, stores, pushes and jumps keep facts. A test whose result is already in the flags is removed, along with its feeding `ld R,S` once R is dead (`_fps_apply`). Local labels are function-scoped, so their references are counted per function.
- `mergeDuplicateReturnTails` deletes a jump-only block that ends in `ret` when it equals the tail of another return path. Its jumps are retargeted to that tail (`_mapobj_wilt`).
- `regroupConstantStores` re-emits a straight run of constant stores through one `(xR+K)` base, grouped by value. Equal adjacent bytes at even offsets become word stores, singletons use `ldb`/`ldw`, and the group matching the final register value goes last. The rewrite is applied only when smaller, and never when the base register is loaded from a constant address (possible device registers) (`_metaenemy_spawn`).
- `coalesceCopiesWithReachingLoads` also accepts index and Q-bank sources (`ix`, `qbc`…), so phi homes such as `ld ix,0 / ld ix,wa / .L: ld wa,ix` collapse into the return register and the save disappears (`_spawn_gap_frames`).
- Analysis treats tab-separated inline-asm lines (`ldb\t(020h), 088h`) as parsed instructions for liveness, flag and frame proofs only; inline asm itself is never rewritten. This lets `foldCompareRegisterCopies` produce `cp xbc,xix` / `cp xbc,0ab5h` (`SL_LoadGroup`, `_SL_SoundInit`).
- `foldDeadRegisterCopyIntoUses` also substitutes a dead 32-bit copy used as an indirect base: `ld xwa,xde / ld bc,(xwa)` -> `ld bc,(xde)`.
- `selectFlagDeadMasks` narrows `and rr,0xHHff` to `and r_high,0xHH` when flags are dead (one byte shorter, same timing). `mul`/`muls` are flag-neutral for flag scans.
- Frame passes accept a release merged with call-argument cleanup (`add xsp,frame+args`) and whitelisted stack-free opaque ops (`decb 1,(mem)`, `ldirw`, inline asm). `compactPrivateLeafFrames` keeps mod-4 alignment (`_enemiesMove`: 32 -> 8).
- Callee summaries skip `equ` lines after the last function, so `_C9H_mul32` gets a summary and copies saved across it become provably dead.
- `promoteFrameSlotsToSavedRegisters` moves a plain word/long frame slot (only `ld reg,(xsp+n)` / `ld (xsp+n),reg` of exactly that width) into an already-saved register the body never touches and every callee preserves. A frame that is exactly one 4-byte slot becomes `push r`/`pop r` of a free register instead (`_SeedRandom`, `_GetRandom`).
- `foldRegisterHomeArithmetic` (late) does two rewrites the code generator never selects:
  - `ld T,S / op T',x / ld S,T` -> `op S',x` when T is dead afterwards. `T'` is T or one of its sub-registers, mapped to the same part of S. `x` is an immediate or a register disjoint from both. Flags are identical, since the operation and width are unchanged.
  - `ld X,Y / add X,K` -> `lda X,(Y+K)` (8 bytes -> 3 or 4) when the flags are dead. LDA yields a 24-bit effective address, so this needs proof that the sum is an address: either the add carries the `; gep` marker (`Ir2Tlcs900.emitPointerOffset` tags every constant GEP offset, so the value is a C pointer), or every use of X is a memory base until X is overwritten or dead. Plain integer sums keep `add` (`_GetRandom`'s `+12345`).

## Interrupt handler frames

`promoteFrameSlotsToSavedRegisters`, `compactPrivateLeafFrames` and `eliminateDeadPrivateStackStores` accept
`reti` as well as `ret` as the final instruction (`isFrameReturn`). Under `reti`, the flags left by an
`add xsp,N` frame release are dead because SR is restored. Two related changes:
- A slot whose reads are register-ALU operands (`add wa,(xsp+0)`) can be promoted; the read becomes `add wa,hl`.
- A call that continues into `L: jr L` (e.g. `calr _SysShutdown`) with no pending arguments does not need
  to preserve the promoted register or keep its stack arguments.
- Fence detection: the previous function's `experimental-register-function-end` marker just above a label
  no longer protects the next function. Only a begin marker before the label, or any marker inside the body,
  does.

MODE7 `_myVBLInterrupt` no longer needs its 4-byte frame. `RomFunctionDiff -Dreti=true -Dzero=6f85 ... myVBLInterrupt`
passes 500/500 seeds, and the handler runs 11.7% faster. `-Dreti=true` pushes an interrupt frame (PC, then
SR, with IFF=7), and `-Dzero=a,b` clears the listed bytes after the random fill.

## Callee stack-argument proof

A dead private stack store can only be removed across a call if the callee provably touches only its own
stack and its actual arguments (`callsUseOnlyStackArguments`). The proof now also accepts:
- `jp 0ffffh` (the lowering of LLVM `unreachable`; 0FFFFh is never executable on the NGPC) as a path end,
  in the callee depth walk, in `saveRemovalStackDepths` and in the dead-store CFG.
- Escaped-frame callees whose frame release also pops the last call's arguments (`add xsp,frame+args`).
- `ldir/lddr (xix+),(xiy+)`, which accesses memory only through its pointer registers, like the
  `(xde+),(xhl+)` form.

Effect: XENON -434 B (`_sfx` -> `_sfx_orig_play` chain now proven), MIX -344 B, BOMBERMAN -57 B.
Remaining dead stores are calls into hand-written assembly (no frame header, conditional `ret z`, BIOS
wrappers such as `_FlashSaveRun`, `_hc_showEmu`, `_mp_play_*`), which stay conservatively opaque.