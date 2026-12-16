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

- No `--passes`: `AsmOptimizerCc900.DEFAULT_PASSES` (currently `foldByteLoadsToHighLanes`).
- `--passes none`: translate and re-emit only. The result assembles to the same code as the input.
- Unknown passes, and passes in `REJECTED_PASSES`, are refused. The tool exits with code 2 and writes nothing
  when any internal check fails (lost or reordered verbatim block, undefined jump target, unknown symbol).
- Line endings are preserved. `asm900` rejects LF-only files ("Illegal source file format").

PDROMS3: `makecc900opt.bat` runs the whole flow into `cc900opt\` (the plain `makecc900.bat` build is
untouched). `CC900_PASSES=none makecc900opt.bat` reproduces the vendor ROM byte for byte
(SHA-256 `3FFCB7E0…6ED57`).

`asm900` must be given the flags the cc900 driver uses, including `-GN <module>`, which changes the object
(2,223 bytes differ without it): `asm900 -Nb2 -I . -XE -GN name -zc -O1 -o name.rel -$ name.asm`.

## What is translated

Only compiler-generated functions (tab-indented, lower-case mnemonics) made of these forms:
`ld lda ldb ldw push pushw pop add addw sub subw and or xor cp cpb cpw inc incb incw dec decb decw extz exts
sla sll sra srl bit mul muls div scc cal j ret`, with the modelled registers (`xwa`…`xsp`, their 16/8-bit
parts, `ixh/ixl`…), and local labels `Ln`.

A second step additionally accepts q-lane registers (`qa`, `qizh`, …) and `ldirw ldiw set res neg`, but
runs only `FOREIGN_SAFE_PASSES`: passes whose rewrite is an exact adjacent-instruction window that tracks no
other register state. The optimizer's alias model has no q byte lanes, so any pass that tracks register
contents across instructions must not see them.

Kept verbatim, byte for byte and in order: data and other sections, directives, inline-assembly functions
(space-indented or upper-case instructions), interrupt handlers (`reti`), `jp`/`jr`/`djnz`/`nop`/`swi`/`ldf`,
banked registers, indirect or non-local jumps. Verbatim runs appear to the optimizer as one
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
operand forms. Each was measured in the simulator against what the backend emits (bytes / cycles, 3 clocks
per ROM byte):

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
