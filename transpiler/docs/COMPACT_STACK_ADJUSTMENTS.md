# Compact LLVM stack adjustments

`selectCompactStackAdjustments` is enabled by default in the LLVM assembly optimizer.
It runs near the end of `AsmOptimizer.runPasses`, after frame allocation, compaction and
save-removal passes have consumed their canonical `add xsp,N` forms, and before auto-update selection.

## Selection

- For amounts **1..8**, use one wide `inc`/`dec` when arithmetic flags are dead.
- For larger signed-16-bit offsets, use `lda xsp,xsp±N` only if its result is proven equivalent.
- If that proof is unavailable, amounts **9..16** can still use two wide `inc`/`dec` instructions.
- Merge adjacent flag-neutral SP adjustments when the combined form preserves their full SP value.
- Leave live-flag arithmetic, zero adjustments, unsupported literals and unproved large adjustments alone.

On normal NGPC stacks, the measured simulator costs for a ten-byte adjustment are:

| Form | Bytes | Modeled clocks |
|---|---:|---:|
| `add/sub xsp,10` | 6 | 24 |
| `lda xsp,xsp±10` | 3 | 12 |
| `inc/dec 8,xsp` followed by `inc/dec 2,xsp` | 4 | 16 |
| One `inc/dec n,xsp`, n=1..8 | 2 | 8 |

These are simulator measurements, not independently measured hardware timings.
Longer displacements use the larger LDA encoding; positive and negative d8 bounds differ.

## Why a range proof is necessary

**LDA returns a 24-bit effective address. ADD/SUB and wide INC/DEC operate on all 32 bits.**
They are not interchangeable for a nonzero high SP byte or a result crossing the 24-bit boundary.
Likewise, replacing an existing small LDA with INC/DEC requires proof that its truncation is irrelevant.

The LLVM translator now emits this standard NGPC C-call stack contract:

```asm
; stack-pointer-abi: entry=16384..28672
```

It describes RAM stack addresses at ordinary C-function entry, not arbitrary pointer values.
It is applied only to entries with a `function-abi` declaration, not arbitrary assembler labels.
The selector propagates intervals through the local CFG, pushes/pops and balanced direct C calls.
Explicit SP loads override entry information; partial SP writes, unknown stack operations and
indirect calls invalidate it. Unresolved indirect jumps invalidate the function's CFG range proof;
an SP/word-SP `djnz` counter is also treated as unknown. Unbounded stack-changing loops exhaust a bounded analysis budget and
fall back to unknown ranges. Only a proven 32-bit result in `0..0xFFFFFF` permits ADD/SUB → LDA.

Flag changes require the existing local/whole-module flag-kill proofs. An unknown return ABI or
an arithmetic-flag consumer blocks the rewrite. Flag-neutral pair merging has separate SP-range guards.

Custom startup/assembly code that violates the ordinary C-stack contract must not use that marker.
The pass is optional:

```sh
make -f makefile.llvm BACKEND_JAVA_FLAGS=-Dngpc.compactStackAdjustments=false
```

The marker survives `--strip-comments`. Rebuild the LLVM translation stage to add it to older assembly.
Unmarked assembly still receives safe small 32-bit adjustments and exact-value-proven LDA selection.
All seven LLVM makefiles track `AsmOptimizerStackAdjustments.java` as an optimizer build dependency.
cc900 defaults are unchanged.

## Isolated ROM-size validation

The pass was applied to existing LLVM-generated assembly with the same standard stack contract.
Both variants were assembled without changing project files. Every baseline image was byte-identical
to the existing project ROM, so these reductions isolate this selector:

| Project | Before | After | Saved bytes |
|---|---:|---:|---:|
| PDROMS3 | 1,422,876 | 1,422,795 | 81 |
| Xenon | 377,918 | 377,094 | 824 |
| Bomberman | 1,929,472 | 1,929,278 | 194 |
| MODE7 | 584,483 | 584,398 | 85 |
| MIX | 868,321 | 867,844 | 477 |
| SAMPLE_2 | 8,846 | 8,822 | 24 |
| PDROMS4 | 1,716,358 | 1,716,002 | 356 |
| **Total** | | | **2,041** |

`AsmOptimizerStackAdjustmentsTest --assemble` checks flag barriers, literal/width limits,
caller proofs, metadata preservation, CFG-derived ranges, high-byte SP values and wraparound.
It compares assembled register/flag state and verifies that selected encodings do not grow.
The existing cc900 bridge and auto-update fixture suites also pass.

The stack suite includes **3,328 assembled executions** plus text/CFG regressions.
The two makefile-option propagation tests also pass across all seven projects.

PDROMS3's 36 sprite-renderer fixtures retain identical output: mean modeled cycles
fall from **22,642.2 to 22,618.2 (−0.11%)**.
Xenon's **600 matched STATE_PLAY frames**, including 183 scroll updates, retain identical
VRAM, rendered pixels and DMA data. Active cycles fall from **58,298,126 to 57,981,032
(−0.54%)**; mean cycles/frame are **96,635.1**, and p95 is **212,788 (−0.34%)**.
These are bounded simulator checks, not an exhaustive campaign or hardware timing measurement.

The final suite passes **3,477 checks**. A final snapshot check confirmed that all seven
assembled ROM inputs are unchanged after qualified-jump barrier hardening; the translator's
stack-ABI emission probe also passes.

Evidence is retained under `C:\Users\I051314\AppData\Local\Temp\opencode`:
`llvm-stack-rom-probe/`, `llvm-stack-select-classes/`, and the timing/fixture scratch directories.
