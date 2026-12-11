# Small nonvolatile intrinsic copies

The LLVM input already represents struct assignments as `llvm.memcpy`.
Previously normalization expanded all copies through 32 bytes into byte loads,
stores and derived pointer temporaries, losing that useful copy-level proof.
With `ngpc.smallBlockCopies=true` (default), nonvolatile constant memcpy lengths
6–32 stay as memcopy pseudo-operations and use a compact dedicated lowering:

```asm
; resolve destination and source before borrowing their possible homes
ld (xsp+destination_slot), xhl
; source now in xhl
push xde
push xbc
ld xde, (xsp+destination_slot+8)
ld bc, count
ldirb (xde+), (xhl+)
pop xbc
pop xde
```

One pinned destination scratch cell is allocated before emission. Neither
argument offsets nor frame size grow during emission. Source and destination
are evaluated before BC/DE are borrowed. Register-residency tracking is cleared
after the block. LLVM intrinsics do not expose machine flags; subsequent IR
comparisons produce their own flags. Caller-preserved registers remain saved.

Copies below six bytes remain scalar. Small volatile copies retain the scalar
expansion and its byte order. Memmove retains the existing overlap-safe path;
large/variable copies and fills keep their existing lowering. No arbitrary
scalar loads/stores, MMIO sequences or game-specific symbols are matched.
No struct sizes, field offsets or user build options were changed.

## Measured result

Evidence: `/tmp/small-block-copies-jjfos0q8`,
`/tmp/small-block-production.log`. Both A/B ROMs were translated from identical
IR with identical existing workspace options, then directly assembled with
warning-driven jump shortening (no Make regeneration during comparison).

* Generic suite passes; focused admission controls pass 92 checks.
* Compiler suite passes 2,931 assembled executions, expanded to cover memcpy,
  memset and overlapping memmove at 6, 10, 16 and 32-byte boundaries.
* Enemy compaction: 352 oracle/differential cases pass, including randomized
  caller banks/index/SR/stack and complete non-stack RAM. Total cycles for
  compaction cases: **4,349,824 → 3,533,312 (-18.77%)**.
* Interior renderer: all 36 states/1,280 output bytes match, unchanged mean
  **54,468.5 cycles**.
* Load and full-frame/VBL diagnostics match state. This is not a universal
  performance win: normal projectile movement adds 44 modeled cycles per call;
  normal enemy movement adds 16–48 cycles. At 5 enemies/12 shots per bank,
  enemy movement is 14,477 → 14,514 (+0.26%). The allocator no longer applies
  some byte-home/frame cleanup when the block instruction is present: the
  enemy frame grows from 32 to 44 bytes. This remains an optimization target.
* Freshly translated no-inline gameplay passes startup, palettes, borders,
  shooting, trajectories, backward-scroll and sprite-emission gates.
* Production rebuilt with zero assembler errors/warnings. Startup/ISR,
  backward-scroll, compaction and renderer gates pass on that actual ROM.

Disable for diagnostics with `-Dngpc.smallBlockCopies=false` on the translator.
Hardware timing and exhaustive gameplay are not established by these tests.

## Even-length word transfers

With `ngpc.wordBlockCopies=true` (default), the small nonvolatile memcpy path
uses `LDIRW` when the constant **byte** length is even. BC receives length/2,
because the counter counts words; both pointers still advance by the original
byte length. Odd lengths use LDIRB. Byte-aligned/odd addresses are supported by
TLCS-900 word accesses and covered by assembled fixtures. This selection does
not change volatile small copies, arbitrary scalar/MMIO accesses, memmove or
large/variable-copy/fill lowering. Wider accesses are selected only where the
nonvolatile memcpy intrinsic permits changing access granularity.

Diagnostic fallback: `-Dngpc.wordBlockCopies=false` on the translator.
Evidence: `/tmp/word-block-copies-smnns47z`. Focused selector tests pass 116
checks; generic tests and 2,987 assembled compiler executions pass (including
odd lengths, odd source/destination addresses and overlapping memmove controls).
Matched-ROM compaction passes all 352 full-RAM/caller-state oracle cases:
**3,533,312 → 3,398,016 cycles (-3.83%)** versus byte block copying. Renderer,
load, full-frame/VBL, backward-scroll and startup checks pass. Padding-enabled
real Make/no-inline gameplay checks additionally pass in
`/tmp/padding-switch-z4gtag1o`.

```sh
javac Ir2Tlcs900SmallBlockCopyTest.java Ir2Tlcs900CorrectnessTest.java
java Ir2Tlcs900SmallBlockCopyTest
java Ir2Tlcs900CorrectnessTest
```