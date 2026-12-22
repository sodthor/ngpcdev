# GG corpus instruction selection

`foldCorpusIndexedLoads` and `foldCorpusRegisterSwaps` run in the generic
optimizer and the cc900 default pipeline. LLVM/transpiler output benefits through
its existing post-processing stage; no new assembler encoding is required.

## Indexed loads

```
lda xiz,(xhl+w)       -> ld xiz,(xhl+w)
ld  xiz,(xiz)

add xiz,0x6000       -> ld xiz,(xiz+24576)
ld  xiz,(xiz)
```

The second fold requires all arithmetic flags to be dead. The first retains
the original addressing semantics, including signed byte/word indices. Numeric
displacements must fit signed 16 bits. Only adjacent instructions and complete
32-bit overwrites of the address temporary are accepted. SP, banked registers,
symbolic displacements, partial loads, and label crossings are excluded.

## Word-register swaps

```
ld wa,de
ld de,hl             -> ex de,hl
ld hl,wa
ld wa,0                 ld wa,0
```

Only distinct ordinary word registers WA/BC/DE/HL and an immediately following
numeric overwrite of the scratch register are accepted. All comments survive.
Memory exchanges are not generated: their read/write ordering and aliasing need
a separate proof.

## Deliberately not changed

`push f` saves the flags byte; `push sr` also saves control state. They are not
interchangeable without control-state analysis. Unsigned byte indices cannot be
substituted for signed hardware indices without a range proof. Existing GG
`code.asm` files still do not match the cc900 adapter's function discovery rules;
these passes do not enable wholesale optimization of that foreign layout.

Regression coverage: `AsmOptimizerCorpusIndexedTest`, plus the existing
`AsmOptimizerCc900Test` and `AsmOptimizerAddressTest`.

## Control-flow cleanup

`foldSafeTailCalls` folds adjacent `call target` / `ret` (allowing only
comments/blanks between them) to absolute `jp target`. The cc900 adapter emits
this as `j target`. A target must be a uniquely defined, straight-line leaf
callee with only known instructions, no stack/status access, no banked
registers, and no nested calls. Unknown external helpers are not assumed safe.
The return must not have a label, and its comments are retained. Absolute jumps
avoid making an unproved relative-displacement claim.

`removeDeadInstructions` removes known instructions following an unconditional
`ret`, `jp`, `jr`, or `jrl` until a label or unknown/data/directive barrier.
Conditional returns and jumps remain fall-through instructions. Every remaining
label is conservatively retained as an entry, because external/computed uses
may be invisible. The existing earlier unreferenced-label cleanup can expose
additional removable runs. Comments and data are preserved.

Both passes are enabled in generic and cc900 defaults. This does not change
the cc900 adapter's foreign-function discovery restrictions. Tests:
`AsmOptimizerControlFlowTest` (including cc900 bridge emission).

## Logical narrowing: ordering regression and fix

`narrowHighByteLogicalImmediate` supports both byte halves of ordinary word
registers: OR/XOR require a zero neutral byte; AND requires an FF neutral byte.
All flags must be dead. It runs last, after zero-extension, copy and register
value cleanup. Running it early hid canonical `and wa,0FFh` from tier-2 EXTZ
selection and prevented removal of redundant zero extensions. Isolated pass
runs confirmed the other four new passes did not change these LLVM fixtures.

Matched-input LLVM builds and simulator benchmarks (December 2026):

| Test | Baseline cycles | Early narrowing | Final-stage narrowing |
|---|---:|---:|---:|
| PDROMS3 renderer, mean over 36 states | 23,306.8 | 25,092.3 (+7.66%) | 23,207.5 (-0.43%) |
| Xenon active cycles/frame, 600 matched gameplay frames | 98,429.5 | 98,934.2 (+0.51%) | 98,417.5 (-0.01%) |

Fixed LLVM ROM sizes: PDROMS3 1,423,192 -> 1,423,153 bytes; Xenon
380,772 -> 380,743 bytes. Output checks pass (sprite/color memory for PDROMS3;
VRAM/pixels/DMA for Xenon). Instruction counts are unchanged after the fix.
The Xenon real-time pass was disabled; these are matched-work simulator results,
not hardware timing. Regression test: `AsmOptimizerHighByteLogicalTest` checks
that canonical zero-extension selection runs before narrowing.
