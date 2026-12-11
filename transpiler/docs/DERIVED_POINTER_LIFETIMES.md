# Derived pointer forwarding in reused private cells

`AsmPatterns.foldPrivateDerivedPointers` now admits reused spill cells when a
per-definition byte-lifetime proof succeeds. The original exclusive-cell proof
remains available. Disable only the new admission with
`-Dngpc.derivedPointerLifetimes=false` (set it on both translation and standalone
optimizer Java invocations for an A/B build).

The existing bounded shape remains:

```asm
ld xhl, (xsp+BASE)
inc 2, xhl
ld (xsp+TEMP), xhl
ld xhl, (xsp+BASE)
ld (xhl), wa
; prepare next word without touching XHL
ld xhl, (xsp+TEMP)
ld (xhl), wa
```

It retains the base load and first device write, and replaces the final reload
and write with `ld (xhl+2), wa`. Increment, spill, reset and reload disappear.
Device-write widths and order are unchanged; only private frame traffic is
removed. Register roles and displacement are bound generically, not by game
symbols. Removed comments survive.

## Safety

* Compiler bank-zero ABI, nonescaping fixed frame and supported ordinary pointer.
* Base and temporary four-byte cells must not overlap, even partially.
* No overlapping temporary-cell accesses or alternate entry between spill and
  consumer. The unchanged base pointer must remain available through the gap.
* After the consumer, all four removed store bytes must be overwritten before
  any read, on every supported local successor, or die at frame release.
  Partial writes kill only their bytes. Unresolved branches, unsupported effects
  and cycles without a kill reject the proof.
* Existing pointer live-out and increment-flag proofs still apply.
* Unrelated balanced register saves are admitted only in straight-line regions
  without frame accesses or CFG edges at displaced XSP. They are barriers to the
  local lifetime traversal until the cell is killed. Calls/status/bank changes
  remain conservative barriers.

Earlier pointer tests now place overlap hazards inside the candidate lifetime:
an independent later write is not itself a reason to reject a reused cell.

## Validation and measured result

Evidence: `/tmp/pointer-lifetime-ab-3h7dxpb4` in WSL. Disabled/enabled builds
retain byte-identical `.ll` inputs, verified with SHA-256 before and after build.
Both use Clang 22 `-O3`, inlining enabled, `-DSET_SPRITE_INLINE`, trusted BIOS
wrappers and the same backend except the admission property.

Three showSprites sequences fold: 12 instructions and 30 ROM bytes removed.
ROM sizes: **1,430,947 -> 1,430,917 bytes**. This does **not** improve the measured
36-state interior renderer workload:

| Mean metric | Disabled | Enabled |
| --- | ---: | ---: |
| Modeled cycles | 57,808.9 | 57,808.9 |
| Instructions | 2,675.4 | 2,675.4 |
| Stack read bytes | 727.8 | 727.8 |
| Stack write bytes | 643.1 | 643.1 |
| Fetch bytes | 7,479.3 | 7,479.3 |

All 1,280 sprite/color bytes match in all 36 states; profile accounting passes.
CC900 remains 63,338.7 cycles: the candidate retains the prior 8.73% modeled
cycle reduction, not an additional speedup. Other renderer paths are not given
a performance claim from this measurement.

Validation passes:

* New lifetime regression: 9,429 checks / 9,216 assembled executions.
* Prior pointer regression: 149 checks / 90 assembled executions.
* Generic optimizer suite and full compiler suite: 2,835 assembled executions.
* Both inline ROM startup/ISR preservation checks.
* Separate O3/no-inline direct-call gameplay fixture: 3,519 border states,
  palette checks, shooting, 960 trajectories, and 1,024 sprite API calls.

Game C, workspace flags and production ROM were not changed. Cross-project
runtime and physical hardware timing were not validated for this increment.
Next priorities remain packed-byte expression selection and dynamically hot
pointer lifetimes rather than broadening proofs based only on static frequency.