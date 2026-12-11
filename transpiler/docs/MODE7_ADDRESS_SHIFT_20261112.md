# MODE7 track-address shift experiment — 2026-11-12

## Result: do not enable

Replacing `SRL 8; SLA 9` with `AND immediate; SLA 1` preserved rendering but
increased modeled `_update` cycles. The rewrite is retained under
`experimentalFoldLogicalRightLeftShifts` for regression coverage, but is NOT
registered in the production optimizer pipeline. The MODE7 C source, production
assembly, ROM and map were not edited.

## Exact generic transformation

For a register of width W and left > right, replace:

```
srl right, reg
sla left, reg
```

with:

```
and reg, mask
sla (left-right), reg
```

where `mask = (widthMask >>> (left-right)) & (-1 << right)`.
An immediately following ordinary ALU operation must overwrite the changed flags.
Only adjacent instructions, ordinary registers and valid immediate counts qualify.

For MODE7's dword `SRL 8; SLA 9`, the generic exact mask is `0x7fffff00`, not
`0x1ff00`. The smaller mask would require a separate proven range constraint.
The generic identity needs no camera bounds or game-specific assumptions.

## A/B results (10 calls, identical benchmark configuration)

| | Baseline | Experimental |
| --- | ---: | ---: |
| Mean cycles/call | 2,829,483 | 2,927,907 |
| Mean instructions/call | 153,932 | 153,963 |
| ROM bytes | 319,087 | 319,111 |

The experimental build is about **3.48% slower** and 24 bytes larger. The
instruction-count difference includes additional injected interrupts as execution
takes longer. All eight unrolled row-address sites were transformed. The immediate
mask encoding/timing outweighs the shorter shifts; fewer shift bits is not by itself
a performance proof. These are simulator results, not physical-hardware timings.

## Validation

- Extended shift/mask tests: 526,586 checks and 4,096 assembled executions.
- Full generic optimizer suite passes.
- Experimental MODE7 graphics and ISR tests pass; 960-frame motion verification
  passes all 33 update calls (the slower rendering changes camera scheduling).
- Full correctness suite is run with the experimental pass enabled.
- Final disabled-pass build is separately rebuilt, assembled and benchmarked to
  confirm the baseline is restored.

Experimental artifacts: `/tmp/ngpc-address-shift-20261112`.
Final disabled-pass artifacts: `/tmp/ngpc-address-shift-final-20261112`.