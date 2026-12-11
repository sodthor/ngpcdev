# Generic local pointer registers

Controlled by `-Dngpc.pointerRegions`, which defaults to **true** (disable with
`BACKEND_JAVA_FLAGS=-Dngpc.pointerRegions=false`).

This pass runs after byte-home packing and accepts unfenced bank-zero generated
functions with balanced, nonescaping frames. It starts from a private dword
pointer reload and ranks ordinary registers as follows:

1. A register unused in the interval whose current contents are proven dead on
   every successor, including the ABI exit. No local save is needed.
2. A register carrying live contents outside the interval but unused inside it.
   Borrow it with a local full-width push/pop when at least five later reloads
   can become cheaper register copies.

An unused register name is not automatically disposable: caller state may still
require preservation. The existing physical-lane CFG deadness proof decides
whether a save can be omitted. Among qualifying candidates in each priority
tier, prefer the greatest number of reloads replaced. Dead-register candidates
need at least two later reloads. These are conservative profitability thresholds,
not a complete instruction-encoding cost model.

Every label, branch, call, stack adjustment, overlapping cell access, candidate
register alias access, unknown effect or multiply/divide ends the interval.
Explicit bank aliases and implicit wide effects are handled conservatively.
Save follows the original seed reload; restore follows the last cached reload,
before its consumer. Nested intervals are supported because all stack references
inside a borrowed interval are rebased by four bytes. This allows XBC to cache
the source base inside the existing XDE destination-base cache in `enemiesMove`.

Original seed loads and pointer definitions remain. A partially cached cell is
**not** deleted. Existing unread-store cleanup removes only proven unused cells;
a depth-aware private-frame compactor then packs surviving byte ranges while
preserving their alignment modulo four. It distinguishes frame cells, nested
save/argument cells and incoming arguments. Frame escapes, saved-cell accesses,
external entries, ambiguous stack depths, opaque callees and live changed stack
arithmetic flags reject compaction. Allocator-owned fenced frames are excluded.

## Validation

Evidence: `/tmp/generic-pointer-regions-l_a4n6my`.

* Focused suite: **2,321 checks / 1,536 assembled executions**, including live
  XBC borrowing, dead-register no-save allocation, nested argument rebasing,
  frame-hole compaction, alias/ABI/frame hazards and region barriers. Complete
  caller registers, SR, live stack, tile bytes and device width/value/order match.
* Generic suite and **2,835 compiler executions** pass with pointer regions,
  byte packing and available-pointer-reload elimination enabled together.
* Matched candidates start from identical preserved production assembly and
  receive identical optimizer invocations except this option; ROMs are assembled
  directly to prevent Make from regenerating candidates with identical flags.
* Enemy compaction passes **352 independent ten-byte record oracle cases** with
  full non-stack RAM and randomized caller-state differential checks:
  **5,182,720 -> 5,115,520 modeled cycles (-1.30%)**.
* Non-compacting five-enemy movement is unchanged at **14,213 modeled cycles**.
  Load stages, renderer equivalence, full-frame probes using the actual VBL
  handler, backward-scroll tile oracles and startup/ISR checks pass.
* Candidate `enemiesMove` contains nested local XDE/XBC save pairs and its
  private frame shrinks **40 -> 32 bytes**. This includes reclaiming previously
  unused holes; it does not prove the entire source/destination pointer slot is
  eliminated.
* Directly assembled no-inline gameplay also passes startup/ISR, palettes,
  3,519 border states, shooting, 960 trajectories, 64 backward-scroll cases
  and 1,024 sprite API calls with all three optimization options enabled.

These simulator gates do not establish hardware FPS or exhaustive gameplay
correctness. The full-frame wait is a modeled NOP probe, not polling code.

```sh
javac AsmOptimizerPointerRegionsTest.java
java AsmOptimizerPointerRegionsTest --assemble
```

## Derived temporary lifetime folding

The pass now also recognizes `LD P,base; INC n,P; LD private-cell,P`, followed
by a reset of P and a sole reload of that derived value. When the base register
is unchanged throughout the gap, reconstruct `base+n` at the reload instead.
Remove the earlier three definition/spill instructions. The final P value is
unchanged; INC remains flag-neutral, every original indirect read/write stays
in order and no extra borrowed register or push/pop is needed.

The cell must be overwritten before every subsequent read, or become dead at
frame release. This proof uses CFG successors and normalized stack depths,
including existing nested saves. Unknown effects, base alias writes, partial
overwrites, extra reads, calls and alternate entries reject the transformation.
Matching uses an immutable instruction snapshot so independent source and
destination rewrites do not invalidate each other's analysis.

Evidence: `/tmp/generic-pointer-regions-1b8zae62`.

* Derived-temporary suite: **1,548 checks / 1,024 assembled executions**, including
  sixteen successive source/destination lifetimes, nested saves, full caller
  registers/SR/live stack and ordered device write equivalence. The existing
  region suite also passes 1,536 assembled executions.
* Generic suite and **2,835 compiler executions** pass with all three options.
* Matched ROM compaction: **5,115,520 -> 4,282,240 modeled cycles (-16.29%)** over
  the compaction subset of 352 independent record-oracle differential cases.
  Non-compacting five-enemy movement remains **14,213 cycles**.
* Renderer, full-frame VBL probes, backward-scroll differential and startup/ISR
  gates pass, as do directly assembled no-inline palette/border/shooting/
  trajectory/backward/sprite API gameplay gates.
* The repeatedly defined copy temporaries formerly displayed as `(xsp+30)` and
  `(xsp+36)` no longer spill/reload in the copy region. The private frame remains
  **32 bytes**: those physical cells still serve other lifetimes elsewhere.
  No claim of whole-cell elimination or further frame shrink is made.

```sh
javac AsmOptimizerDerivedTemporaryTest.java
java AsmOptimizerDerivedTemporaryTest --assemble
```