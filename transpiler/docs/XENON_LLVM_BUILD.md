# XENON LLVM build

`make -f makefile.llvm` in `../xenon` builds `XENON.ngp` (clang-22, `-O1`,
no backend flags by default). The cc900 sources, `makefile` and
`XENON_CC900.ngp/.map` are untouched: every change to the sources sits behind
`#ifdef CLANG`.

```sh
make -C ../xenon -f makefile.llvm                 # clang-22 -O1
make -C ../xenon -f makefile.llvm CC=clang-18     # also supported
make -C ../xenon -f makefile.llvm OPT=-O3
```

| Build | ROM bytes | Cycles for 900 game-loop iterations |
| --- | ---: | ---: |
| cc900 | 350,246 | 152.3 M |
| clang-22 `-O1` | 345,747 | 205.1 M |
| clang-22 `-O2` | 369,326 | 194.0 M |
| clang-22 `-O3` | 401,932 | 189.2 M |
| clang-18 `-O1` | 364,164 | not measured |

`-O1` stays the default because it is the smallest. The LLVM build is slower
than cc900 per iteration (about 35 % at `-O1`), mostly argument passing for
small helpers such as `SetSpriteEx`. The deepest stack use is 0x6C00-0x6A44
(444 bytes) against 633 bytes of headroom.

## Source changes under `CLANG`

* `ngpc.h`: `__interrupt` is empty (the backend recognises ISRs by the word
  `interrupt` in the name, so `DummyFunction` and `my_vblank_isr` are renamed
  `..._interrupt`), `__ASM` becomes `__asm`, and every hardware register macro
  uses `volatile` 8/16-bit types.
* `library.c`: hexadecimal constants, a C `Multiply32bit`, `SysPlayWave` and
  the flash equates are excluded or rewritten.
* `sounds.h`: the weak-symbol guard is not used.
* `xenon.c`: `dmaprog.asm` becomes the inline functions `dma_prog_ch0_u16` and
  `dma_prog_ch1_u16` using `ldc`.
* The assembler runs with `-U` because `boss_sin` (function) and `BOSS_SIN`
  (table) collide case-insensitively.

## Backend and simulator defects found by the port

Backend (all generic):

* `select ptr` with one use was treated as register-only and then not found in WA.
* `fastcc`, `ccc` and `coldcc` were not stripped from call lines, so the call
  became `; TODO`. An unsupported instruction now throws instead of emitting `; TODO`.
* A multiplication by a large constant that is not a shift sum called
  `_C9H_mullu` with dword arguments; it now saves XHL and uses `_C9H_mul32`.
* `llvm.bitreverse.i8` and constant `llvm.fshl/fshr` with equal operands are lowered.
* `muls xwa,hl` replaces `_C9H_mul32` for values proven in 0..0x7FFF.
* Arrays of structs lost their `zeroinitializer` elements (the title logo table
  had 69 of 80 entries).
* clang-22 `range(...)`, `initializes(...)` parameter attributes were not
  stripped, which shifted every following argument's stack slot.
* The width a bank-register value was read with followed the emission order of
  the blocks, not control flow. A register shared by an i1 and an i16 chain
  member could be read as a byte or as a dword. Reads now use the width recorded
  when the value was written (`bankWriteBits`).
* `(xhl+wa)` indexed GEP lowering (`finishGepIndexed` and global `i16` GEP)
  now checks `bound * stride <= 0x7FFF` (signed 16-bit index) instead of
  `0xFFFF`, matching hardware and the fixed simulator.
* `computeBounds` `lshr` on unbounded 32-bit values now shifts `0xFFFFFFFF`
  instead of `0x10000`, so `operandFitsSigned16` cannot falsely accept
  `lshr i32 %x, 2`.
* `shortenLocalCalls` ran inside protected (fenced) functions, which
  `Ir2Tlcs900CorrectnessTest` forbids.

Simulator (`sim/Cpu.java`):

* `(R32 + r8)` and `(R32 + r16)` decoded the index register wrongly (E0 is A,
  E1 W, E2 QA, E3 QW; word codes E0 WA, E2 QWA) and zero-extended it; both are
  signed. `CpuIndexAddressingTest` covers it.
* `LDC`, byte-size `MUL/MULS/DIV/DIVS` register-pair mapping, and sign-extension
  of negative immediate operands in `MULS reg, #imm`.
* `Ir2Tlcs900XenonFixesTest` exercises all of these fixes end-to-end.

## Building without `-fno-inline`

The default is `OPT=-O1 INLINE=-fno-inline`. Dropping `-fno-inline` (`make INLINE=`)
exposed three things:

* `Ir2Tlcs900` appeared to hang. `sinkSingleUseComparisons` swapped three
  single-use comparisons feeding one `select`/`br` back and forth forever
  (now: each comparison moves at most once). It also rescanned the whole
  function per comparison, which is quadratic for the 30,000-line inlined
  `main`; use counts are now computed once.
* An inlined `main` is larger than 32 KB, so some `jrl` jumps no longer reach.
  `Tlcs900Assembler --update-asm` now widens such a `jrl` to `jp` (and rewrites
  the `.asm`), then continues with the short-jump pass.
* The build then works, but the ROM cannot run: at `-O3` the inlined `main`
  has a 692-byte frame, and Xenon's data leaves under 450 bytes of stack below
  0x6C00, so the stack overwrites the sound state (return address clobbered by
  `BgmVoice_ApplyInstrument`). `-O1` with inlining fits (min SP 0x695E, identical
  output, 371,657 B, no faster), `-O3 -fno-inline` fits too (401,902 B). The
  default stays `-O1 -fno-inline`, the smallest.

PDROMS4 builds without `-fno-inline` once `clearMem()` (fixed label `_clear_loop_`)
and `copyMem()` (raw asm clobbering `xde`/`bc`, which corrupted upper `xde` when
inlined into `_gameMenu`) are `NOINLINE`; the "jump distance too big" errors were
`djnz` resolving to the first of several duplicated labels. In Xenon,
`dma_prog_ch0_u16`/`dma_prog_ch1_u16` are also marked `noinline` (they read
`(xsp+4/8/12)`), and `Ir2Tlcs900` now rejects inline asm referencing `xsp` inside
a non-raw-asm (framed) function instead of silently miscompiling it.

## Comparing against the cc900 ROM

`sim/tests/XenonSync` runs both ROMs in the simulator and compares them once per
game-loop iteration (the N-th call of `Sounds_Update`), because the LLVM build
needs more cycles per iteration and a wall-clock frame comparison is meaningless.
A VBlank is injected only while the program polls `VBCounter`.

```sh
java -cp ../transpiler -Dxs.safety=100000 sim.tests.XenonSync \
  XENON_CC900.ngp XENON_CC900.map XENON.ngp XENON.map 4000 AAAAARRRRFFFFLLLLFFFFUUUUFFFFDDDDFFFF
```

The script string gives the pad, one character per eight iterations (A tap,
F hold A, L/R/U/D direction). The result line reports iterations with identical
VRAM and sprite RAM, identical rendered frames, and the lowest stack pointer.
Optional switches: `-Dxs.log=_Fn:argwords` (compare call arguments),
`-Dxs.watchLo/Hi/From/To` (log writes with a stack scan), `-Dxs.rdLo/rdHi`
(log reads), `-Dxs.trace0/trace1` (register trace), `-Dxs.dumpAt=N` (dump RAM),
`-Dxs.pixshot=file.png` (side-by-side picture at the first rendered difference).

Result: three different pad scripts, 4000 iterations each, are bit-identical
(video RAM, sprite RAM and rendered picture) for clang-22 and clang-18.
