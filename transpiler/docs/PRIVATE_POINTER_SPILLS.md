# Private pointer forwarding and displacement folding

Derived-pointer folding now also admits proven individual lifetimes in reused
private cells; see `DERIVED_POINTER_LIFETIMES.md` for the additional safety
conditions and same-IR A/B validation. The exclusive-cell restrictions below
describe the original admission path and still apply to pointer spill forwarding.

Two generic passes in `AsmPatterns` participate in the register/save cleanup
fixed point:

* `foldPrivateDerivedPointers`: `LD P,(base slot); INC K,P; LD (derived
  slot),P; LD P,(base slot); ...; LD P,(derived slot); LD (P),V` becomes
  `LD P,(base slot); ...; LD (P+K),V`. Stores through the unchanged base
  can remain between the reset and the derived use.
* `forwardPrivatePointerSpills`: `LD (slot),S; ...; LD P,(slot)` becomes
  `LD P,S; ...` when P is untouched/unobserved in the intervening gap and
  the cell has no other accesses.

Both require bank-zero compiler ABI, ordinary disjoint dword register roles,
fixed private four-byte frame cells, no escaped frame addresses, and exclusive
full-width slot accesses. Any partial or overlapping slot access blocks removal.
Labels, calls, stack-depth changes and unknown/status effects stop local scans.
Byte-level register aliases include bank-zero aliases and implicit MUL/DIV
effects. Derived-pointer folding additionally requires dead pointer live-out
bytes and dead increment flags. Its initial supported displacement is INC 1..8;
unsupported chains remain unchanged. Memory access width/order is preserved;
only private spill traffic and arithmetic disappear, never device writes.

`eliminateUnreadPrivateStores` runs again in cleanup, removing newly unread
private spills using its existing whole-function overlap/escape analysis.
Comments on removed instructions survive as standalone comments.

Regression (working directory `/home/i51314/ngpc/src/transpiler`):

```sh
javac AsmPatterns.java AsmOptimizer.java AsmOptimizerPointerSpillTest.java
java AsmOptimizerPointerSpillTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Assembled fixtures compare all register banks, index registers, SP/SR, live stack
bytes and actual target memory. Eliminated private spill cells are dead frame
contents, not observable outputs; fixtures clear those cells equally after the
optimized region before comparing state. The tests include three register roles,
initial flags and seeded register values, plus overlap, alias, escape, CFG,
live-out and carry-consumer negative cases.

Baseline snapshots: `/tmp/ngpc-pointer-spill-baseline/`.
Validation logs: `/tmp/pointer-spill-*.log`.

## Measured project results

PDROMS3 portable-C SetSprite now keeps its sprite pointer in XHL and writes
the second word through `(xhl+2)`. The derived-pointer stack slot and the base
pointer spill are gone. Late unread-store cleanup also removes the unused word
spill and exposes its redundant high-byte clear for existing lane cleanup.
The local frame remains 18 bytes; shrinking legacy frames is a separate task.

Sprite API checks at O1 and isolated O3/no-inline measure 28 -> 21 instructions
and 765 -> 572 modeled cycles per call (25.23% reduction). The 36-state same-O1
renderer comparison preserves all sprite/color memory and measures
109,178.7 -> 101,099.6 cycles (7.40% reduction). All 3,519 border states, 960
trajectory checks, shooting, palettes and startup/ISR checks pass at both levels.
PDROMS4 startup and 1,024 sprite API checks also pass with 21/572 results.

MIX workspace ROM remains byte-identical. MODE7 workspace ROM is four bytes
smaller, with motion verification passing all 37 calls; specialization, the
224-camera group differential and live-save interrupt checks pass. Game C and
compilation flags are unchanged. These are simulator measurements, not physical
hardware gameplay timing.

Pointer regressions pass 149 checks including 90 assembled executions. The
full compiler correctness suite passes all 2,709 assembled executions. The
generic suite and the prior address-scheduling assembled suite also pass. MIX
pre-optimizer/optimized gameplay differential validation passes. Logs for the
final guarded implementation include `/tmp/pointer-spill-compiler-verified.log`,
`/tmp/pointer-spill-tests-final.log`, `/tmp/pointer-spill-generic-final.log`,
`/tmp/pointer-spill-pdroms3-final.log`, `/tmp/pointer-spill-pdroms3-o3-final.log`,
`/tmp/pointer-spill-bench.log`, `/tmp/pointer-spill-mode7-bounds.log` and
`/tmp/pointer-spill-mix-validation.log`.