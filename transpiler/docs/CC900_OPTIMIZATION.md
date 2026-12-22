# Optimizing cc900 output with AsmOptimizer

`AsmOptimizer --dialect cc900` runs the generic optimizer passes on the assembly that Toshiba's
`cc900` produced, before `asm900` builds the `.rel`:

```
cc900 -S  ->  AsmOptimizer --dialect cc900  ->  asm900  ->  tulink / tuconv / s242ngp
```

The optimizer was written for `Ir2Tlcs900` output (asl syntax, LLVM register/ABI conventions).
`AsmOptimizerCc900` translates cc900 code into that dialect, runs the selected passes, and
translates back. Anything it cannot model is passed through untouched.

## Usage

```
java -cp <classes> AsmOptimizer --dialect cc900 [--passes a,b|none] [-v] in.asm [out.asm] [--pre-opt-output pre.asm]
```

- No `--passes`: `AsmOptimizerCc900.DEFAULT_PASSES` — thirty-five passes. The earlier thirty-one below
  are joined by `foldAutoUpdateMemory`, `threadCc900FlagEdges`, `reuseCc900IndexedAddresses` and
  `strengthReduceCc900IndexedLoops`; see [CC900_IMPLEMENTATION.md](CC900_IMPLEMENTATION.md) for current validation.
  The original 7 (`eliminateRedundantRegReload`, `foldPushImmediate`, `foldDirectLoadCopies`,
  `foldComputedRegisterCopies`, `foldByteLoadsToHighLanes`, `mergeConsecutiveImmediateOps`,
  `foldAddSubToIncDec[cfg]`), 13 bank-0 dataflow/peephole passes (`narrowDeadUpperImmediateLoads`,
  `forwardAvailableStackStores[late]`, `foldDeadLoadRegisterCopy[pre-q]`, `eliminateDeadPrivateStackStores[late]`,
  `forwardOrdinaryBankCopySources[late]`, `eliminateAvailableRegisterCopies[late]`, `foldDeadRegisterCopyIntoUses`,
  `foldJumpToBareRet`, `foldMemoryAluRmw`, `selectTier2Instructions`, `eliminateKnownZeroExtensions`,
  `foldPushRegistersAndStack`, `foldPushMemory`), plus `promoteCc900StackSlots` (`AsmOptimizerCc900StackAlloc`),
  which promotes hot non-escaped local frame slots and read-only incoming stack arguments into callee-saved
  bank-1/bank-2 registers (`XWA1..XHL2` / `RWA1..RHL2` / `QWA1..QHL2` / `RA1..QH2`, pushed at entry and popped
  before every `ret`) or already-saved bank-0 `QIZ`. A December 2026 sweep (each pipeline pass added alone to the
  defaults, XENON + PDROMS3) added ten more that change cc900 code: `cleanupRegisterValuesAndSaves`,
  `selectFlagDeadMasks`, `foldCommutativeAluIntoReg`, `foldLoadIntoImmediateCompare`,
  `narrowDeadHighByteStackLoads`, `eliminateDeadZeroExtensions[late]`, `forwardAvailablePointerCopy[late]`,
  `foldIndirectAluOperand`, `eliminateKnownRegisterAssignments[late]`, `eliminateRedundantZeroTests`
  (XENON −136 B, PDROMS3 −64 B; XenonSync cc900 vs cc900-opt identical over 4000 frames, 415.2M → 404.9M
  cycles; `Cc900RomDiff` PASS). `promoteShortByteTempToW` changes code but not for the better (`add A,A` →
  `ld W,A ; add A,W`) and stays out. The other LLVM-pattern passes (frame-slot promotion, register-home
  arithmetic/`lda`, constant-store regrouping, return-tail merging, memory dec/zero-test, …) find no site in cc900
  output.
- `--passes none`: translate and re-emit only. The result assembles to the same code as the input.
- Unknown passes, and passes in `REJECTED_PASSES`, are refused. The tool exits with code 2 and writes nothing
  when any internal check fails (lost or reordered verbatim block, undefined jump target, unknown symbol).
- Line endings are preserved. `asm900` rejects LF-only files ("Illegal source file format").

All eight cc900 projects (`pdroms3`, `xenon`, `bomberman`, `mix`, `mode7`, `monex`, `pdroms4`, `SAMPLE_2`)
provide a `makefile.cc900` that runs the whole flow on Linux, calling the Windows tools in `T900/BIN`
through wine:

```
cd src/pdroms3
make -f makefile.cc900                     # builds PDROMS3_CC900_OPT.ngp
make -f makefile.cc900 CC900_PASSES=none   # translate and re-emit only
make -f makefile.cc900 -j4 VERBOSE=1       # parallel build, per-pass optimizer statistics
make -f makefile.cc900 clean
```

- The ROM is `<NAME>_OPT.ngp` in the project directory next to the plain `<NAME>.ngp`; no subfolder is
  created. Objects are `<name>.opt.rel`, so they never collide with the `.rel` files of the plain makefile.
  Intermediates are kept for inspection: `<name>.cc900.asm` (compiler output) and `<name>.cc900opt.asm`.
- `CC900_PASSES=none` reproduces the vendor ROM byte for byte (e.g. PDROMS3 SHA-256 `3FFCB7E0…6ED57`);
  all eight projects were checked this way. Changing `CC900_PASSES` re-runs only the optimizer, the
  assembler and the link; changing a `.c` file recompiles only that file.
- The optimizer classes are compiled into `$(CLASSES)` (default `/tmp/ngpc-cc900-classes`), so the
  checked-in `.class` files in `transpiler/` stay untouched. Other overrides: `T900`, `WINE`, `JAVA`, `JAVAC`.
- Generated `.mh`/`.h` data files must already exist (the plain makefile's `Bin2C`/`CodeSprites` rules are
  not repeated here).

`asm900` must be given the flags the cc900 driver uses, including `-GN <module>`, which changes the object
(2,223 bytes differ without it): `asm900 -Nb2 -I . -XE -GN name -zc -O1 -o name.rel -$ name.asm`.

## What is translated

Only compiler-generated functions (tab-indented, lower-case mnemonics) made of these forms:
`ld lda ldb ldw push pushw pop add addw sub subw and or xor cp cpb cpw inc incb incw dec decb decw extz exts
sla sll sra srl bit mul muls div scc cal j ret`, with the modelled registers (`xwa`…`xsp`, their 16/8-bit
parts, `ixh/ixl`…), and local labels `Ln`.

A second step additionally accepts q-lane registers (`qa`, `qizh`, …) and extra non-branch compiler forms
(`ldirw ldiw ldib set res neg cpl divs addb subb andb andw orb orw xorb xorw sraw`), and runs
`FOREIGN_SAFE_PASSES` (the current defaults). Because `checkSupported()` guarantees every translated
function is free of banked registers and bank switches, `AsmOptimizerCc900` injects `BANK_ZERO_ABI` together
with `PARTIAL_MODULE_MARKER` (`; cc900-partial-module`, which disables closed-world caller proofs across
separate `.c` translation units). Every pass treats unmodelled ops, Q-lane registers (including `qixh..qizl`),
conditional calls (`callc`), register-argument runtime helpers (`callh`, e.g. `C9H_mulls`/`C9H_divls`),
conditional returns (`retc`), and sized auto-increment modes (`(XHL+:2)`) conservatively as barriers.

`promoteCc900StackSlots` (`AsmOptimizerCc900StackAlloc.java`) promotes hot 8/16/32-bit private frame locals
(below any `lda reg, XSP+N` escaped local address, with per-byte CFG defined-before-read proof) and read-only
incoming stack arguments (with entry scratch-register deadness proof) into callee-saved bank-1/bank-2 registers
(`XWA1..XHL2`, packing up to 4 byte lanes / 2 words / 1 reused 32-bit slot per `push XxxN`/`pop XxxN`) or
zero-cost already-saved `QIZ`. Because Toshiba cc900, `C900ML.LIB`, `system.lib`, NGPC BIOS (bank 3), and
cc900 ISRs never touch banks 1 or 2, entry `push` / exit `pop` preserves bank-1/2 registers across all calls,
recursion, and interrupts without touching any bank-0 register. Entry pushes are placed before `lda XSP, XSP-N`
so local frame displacements (including `lda`) never change, while non-promoted incoming arguments shift by the
pushed byte count.

Verified across all eight cc900 projects (`pdroms3`, `xenon`, `mix`, `pdroms4`, `bomberman`, `mode7`, `monex`,
`SAMPLE_2`): `--passes none` reproduces the vendor `cc900 -c` ROM bit-for-bit on all eight; the twenty-one
default passes shrink all eight (`xenon` −1,324 B, `mix` −674 B, `pdroms3` −228 B, `bomberman` −200 B,
`mode7` −66 B, `pdroms4` −66 B, `SAMPLE_2` −29 B, `monex` −27 B — −2,614 B total) with zero VRAM/pixel/DMA
diffs in `XenonBench` (600 matched frames, **−2.44% active cycles / −3.43% p95 / 30fps budget 88.3% → 90.3%**)
and passing `RomFunctionDiff` checks (`mix/InitNGPC` −32.29%, `bomberman/SetSprite` −8.94%,
`bomberman/setMainSprite` −8.71%, `pdroms4/SetSprite` −6.94%, `pdroms3/showSprites` −6.41%,
`mix/PutTile` −6.25%, `bomberman/SetSpritePosition` −5.94%, `pdroms3/enemiesMove` −4.66%, `mix/GetTile` −4.08%,
`SAMPLE_2/setTile` −3.96%, `mix/vexed_push` −3.72%, `mix/vexed_gravity` −2.91%, `pdroms3/playerMove` −2.86%,
`pdroms3/showScore` −2.30%, `SAMPLE_2/fillColumn` −1.50%, `pdroms3/shootsMove` −1.41%, `mode7/update` −0.97%,
`pdroms4/updateGfxLayer` −0.32%, `bomberman/showBoard` −0.27%). Cycle figures come from the simulator's bus model
(`docs/SIMULATOR_TIMING.md`), which replaced the earlier flat additive model on 2026-12-17, so they are not comparable
with figures quoted before that date.

Kept verbatim, byte for byte and in order: data and other sections, directives, inline-assembly functions
(space-indented or upper-case instructions), interrupt handlers (`reti`), `jp`/`jr`/`djnz`/`nop`/`swi`/`ldf`,
banked registers, computed or conditional non-local jumps. Unconditional direct `j _callee` tails
are now modeled as terminal `jp` and re-emitted as `j`; unresolved targets keep analyses conservative.
Verbatim runs appear to the optimizer as one
`;@cc900-block N` comment each.

| cc900 | optimizer dialect | back |
|---|---|---|
| `cal x` | `call x` | |
| `j cc,Ln` / `j Ln` | `jr cc,.Lbb_ln` / `jr .Lbb_ln` | `j` |
| `eq` / `ne` | `z` / `nz` (same encoding) | `z` / `nz` |
| `ret cc` | `retc cc` (opaque: it falls through) | `ret cc` |
| `sll` | `sla ; sll` (opcodes differ, results equal) | `sll` if the marker survives |
| `0x1f` | `31` | decimal |
| `_Foo`, `S1` | lower-case reversible aliases (`asm900` symbols are case sensitive) | original |

## Passes

For the latest cc900-specific address, CFG, tail-jump and RMW additions, see
[CC900_IMPLEMENTATION.md](CC900_IMPLEMENTATION.md). Historical counts and measurements below
refer to earlier optimizer revisions.

Run individually on all translatable functions of PDROMS3, the only passes that change anything are:

| Pass | Effect | Status |
|---|---|---|
| `foldByteLoadsToHighLanes` | `ld A,x ; extz WA ; sll 8,WA` → `ld W,x ; ld A,0` (13 sites, `_showSprites`, `_showScore`) | default; exact; flags must be dead |
| `foldStackLoadMovePairs`, `foldDirectLoadCopies`, `foldImmLoadThroughAcc` | `ld WA,(xsp+8) ; ld IX,WA` → `ld IX,(xsp+8)` (1 site) | reviewed, not default |
| `peepholeEliminate`, `removeUnreferencedLabels` | cosmetic label removal | not default |
| `shortenLocalCalls` | `cal` → `calr` | **rejected**: its ±32 KB proof counts only visible lines, so verbatim functions between call and callee are invisible to it |

cc900 already applies the optimizer's peepholes itself. Everything else in the pipeline (phi layout, bank
homes, pointer regions, frame promotion, …) targets LLVM-backend patterns and does nothing here.

## Validation

- Identity (`--passes none`): all 8 PDROMS3 objects assemble to the same code as cc900's, including the
  functions translated in the second step; the linked ROM is bit-identical.
- Default passes: ROM 1,496,153 → 1,496,115 bytes.
- `sim.tests.Cc900RomDiff base.ngp base.map opt.ngp opt.map [seeds]`: random game state, `showSprites` and
  `showScore`, identical RAM, sprite/video memory, registers and return value over 1000 seeds each.
  Cycles: `showSprites` −0.43 %, `showScore` −0.97 %. The harness catches 57 of 64 single-bit mutations of
  `_showSprites` (the remainder sit in operands those seeds never execute).
- `AsmOptimizerCc900Test`: identity spelling, the fold, the fold next to q lanes, blocking cases (q-lane
  source, live flags), verbatim ordering, rejected passes, idempotence.
- `AsmOptimizerCc900Test --dump in.asm base opt`: writes the translated input and the optimized output so
  `diff base opt` shows only what the passes changed.

## Instruction forms

Surveying 30 cc900 files against 8 LLVM-built files shows nearly the same mnemonics; the differences are in
operand forms. Each was measured in the simulator against what the backend emits (bytes / cycles; figures in this
table come from the earlier flat model, 3 clocks per ROM byte, and are indicative only):

| cc900 form | LLVM sequence | Saves | Status |
|---|---|---|---|
| `pushw (mem)` | `ld wa,(mem) ; push wa` | 1 byte, 15 cycles | **`foldPushMemory`** (16-bit, register dead, not SP-relative) |
| `set/res n,(mem)` | `ld a,(mem) ; or/and a,mask ; ld (mem),a` | 7 bytes, 49 cycles | **`foldSingleBitMemory`** (also hardware registers, flags dead) |
| `djnz r,L` | `sub r,1 ; jr nz,L` | 2-3 bytes, 15 cycles per iteration | **`foldCountedLoops`**, no site found (below) |
| `ret cc` | `jr cc,L` to a bare `ret` | 23 cycles taken, **12 worse** when not taken | not implemented: needs profile data |
| memory ALU `add (xsp+4),xbc`, `incb`, `addw` | load, op, store | 5 bytes, about 40 cycles | already `foldMemoryAluRmw`; the remaining triples keep the temporary live |
| `muls/mul/div` with immediate | shift/add, helper call | up to 22 cycles | already `emitMulImmBinop` / `emitDiv` |
| `lda xwa,xde+hl` | `ld xwa,xde ; add xwa,xhl` | none: 5 B / 31 cy vs 4 B / 28 cy | no gain (only keeps flags) |
| `(xhl)` vs `(xhl+0)`, `sll` vs `sla` | | none: identical encoding / timing | |
| `pushw` twice for a 32-bit value | `ld xwa,(m) ; push xwa` | none: 80 vs 66 cycles | no gain |

Measured on the rebuilt projects: `foldPushMemory` 167 sites in Xenon (234 -> 401 `pushw (mem)`), 2 in
PDROMS3; `foldSingleBitMemory` one site per project (`_InitNGPC`, `res 3,(06f83h)`).

### Why `djnz` found nothing

The only `sub r,1 ; jr nz` loops in generated code are the two software helpers `_C9H_mul16` and
`_C9H_divlu` (fixed text in `Ir2Tlcs900`). The pass rejects them because a helper has no flag ABI, so flags
are live at its `ret`. Emitting `djnz` in the helper source instead made `_C9H_divlu` 10 % faster, but about
fifty control-flow walkers in the optimizer recognise only `jr|jrl|jp`; each treats an unknown branch as an
opaque instruction, so every caller of the helper lost precision (MODE7 `_update` gained six save/restore
pairs and the ROM grew 23 bytes). The helper change was reverted. `djnz` is understood by the callee
summaries, `registerCopyDead` and `saveRemovalStackDepths`; teaching the rest is the prerequisite for
emitting it in helpers.

### Validating an optimizer change on real builds

`sim.tests.RomFunctionDiff oldRom oldMap newRom newMap fn[:argc],... [seeds]` runs each function in both
builds with identical random RAM, I/O, registers and stack arguments and compares RAM, video memory, I/O
registers and registers (`-Dabi=old.asm` limits the XWA/XHL comparison to what the declared return type
allows). Treated as non-differences: aligned dwords that are ROM addresses in both builds (the layout
moved), and registers the new build restores but the old one declares clobbered (whole-program save removal).
A function that fuzzed table indices run past the end of a ROM table reads layout-dependent bytes: control
it by comparing the old build against itself with four `nop`s in front of the code. Xenon `draw_sprites` and
`spr_draw_s2` fail that control identically.

Build both toolchains from the same `.ll` with the project makefile's commands: `Ir2Tlcs900 ... ;
AsmOptimizer ... ; Tlcs900Assembler [-U] -i ../asm --update-asm NAME.asm`. Xenon, MIX and Bomberman need `-U`.
PDROMS4 does not assemble with the unmodified toolchain (duplicate `_clear_loop_`, jump range) and is not
covered.
