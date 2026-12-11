# MODE7 pre-encoded color lookup experiment — 2026-11-12

## Result: retain the original renderer

Both tested lookup variants preserve rendering, but increase modeled cycles.
No production C, assembly, ROM, map or backend code was changed for this experiment.
Only this report is added to the source tree; experimental files live in scratch.

## Source experiment

Replace the color-dependent branch in PIXEL with:

```c
acc |= trackColorEncoded[color];
```

The 256-entry const u32 table stores the exact original contribution for every
possible byte: `(c & 4) ? ((u32)(c - 3) << 16) : c`. A full-byte table avoids
out-of-range accesses or silently masking unexpected data. The existing 262,144
track bytes were scanned: they contain only colors 1 through 6. A smaller table
would save storage but would not remove the runtime lookup cost.

The original track data and pointer, bounds checks, coordinate updates and tile
packing remain unchanged. Clang-22 -O1 and automatic allocation were used, with
the rejected shift simplification still disabled.

## Indexed-load experiment

The source build generates eight instances of:

```asm
sla 2, xwa
lda xix, _trackColorEncoded
add xix, xwa
ld xwa, xix
ld xwa, (xwa)
```

A second scratch-only assembly variant replaces the last three instructions with
`ld xwa, (xix+wa)` (xde is the table-base register at the first site). The color
is zero-extended and scaled by four, so the word index covers all 256 entries.
This specialized edit is not a generic backend pass: intermediate register
liveness and flags would need separate proofs before generalizing it.

## A/B benchmark

Ten calls per build, identical Mode7UpdateBench configuration:

| Variant | Mean cycles/call | Mean instructions/call | Slowdown |
| --- | ---: | ---: | ---: |
| Original | 2,829,483 | 153,932 | — |
| Source lookup | 3,279,586 | 174,861 | 15.91% |
| Indexed lookup | 3,135,514 | 159,784 | 10.82% |

The source lookup ROM is 320,104 bytes versus 319,087 baseline (+1,017).
The extra table
load and address/zero-extension work outweigh the avoided branch and color
conversion in this workload. Host wall-clock execution time is not used as a
performance metric. Simulator cycle results require hardware confirmation.

## Validation and artifacts

- Both variants assembled and converted successfully.
- Graphics/reference-tile comparisons and ISR preservation pass.
- 960-frame motion/reference-render verification passes: 29/29 calls for the
  source lookup and 30/30 for indexed lookup, versus 34/34 baseline. Fewer calls
  reflect slower rendering and changed input/interrupt scheduling.
- Preopt and optimized source-lookup builds were both checked. In the indexed
  experiment, the preopt build remains the source-lookup control.
- No generic optimizer changes were introduced, so unrelated project builds and
  the full translator correctness suite were not rerun for this source experiment.

Source experiment and driver:
`/tmp/ngpc-color-lookup-20261112`, `/tmp/ngpc_color_lookup.py`.

Indexed experiment and driver:
`/tmp/ngpc-color-lookup-indexed-20261112`, `/tmp/ngpc_color_lookup_indexed.py`.

Baseline: `/tmp/ngpc-address-shift-final-20261112/src/mode7/optimized`.