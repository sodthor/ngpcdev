# Byte-home packing and bounded pointer caching

`-Dngpc.byteHomePacking=true` enables a late generic assembly allocation pass.
**Default: true** (the Java backend default; disable with
`BACKEND_JAVA_FLAGS=-Dngpc.byteHomePacking=false`). This is independent of
`AVAILABLE_POINTER_RELOADS`, whose historical backward-scroll report is described
in AVAILABLE_POINTER_RELOADS.md.

## Opportunity and implementation

In the current production-input `enemiesMove`, two whole register families are
occupied by independent byte homes: B and E. C is unused. Packing E into C
leaves B and C independent and releases DE/XDE for other work. The transformation
is based on register use and symmetric saves, not function names, source assets,
line numbers, or hard-coded stack offsets.

The pass accepts only bank-zero, unfenced functions with a balanced private
frame and exact mirrored ordinary register saves. Both homes must be byte-only
throughout the function, including explicit bank-zero and Q aliases and implicit
multiply/divide effects. The moved value must be defined before every read on
all CFG paths. Direct callees require actual balanced symmetric saves or proof
that the relevant lanes are untouched; ABI comments alone are insufficient.
Unknown calls, status/bank changes, escapes and accesses to saved/return-address
cells reject the allocation.

Within a straight-line region, a four-byte private pointer store followed by at
least five matching reloads can initialize the released ordinary register.
The original store remains for other blocks and stack-slot lifetimes. Reloads
become register copies. Labels, calls, stack changes, overlapping stores,
unknown instructions and multiply/divide terminate the region. Cache lifetimes
cannot overlap. This does **not** eliminate the entire frame cell, retarget all
indirect addressing, or establish whole-loop pointer residency.

For the ten-byte enemy copy, the destination base formerly loaded repeatedly
from `(xsp+26)` is cached in XDE. Every original memory write remains in order.
XDE is saved immediately before initializing this cache and restored immediately
after its last register copy, before the next label/branch/call. No control-flow
entry or exit lies inside the interval. All stack references inside it are
rebased by four bytes, including private cells and incoming arguments. Outside
the interval private offsets are unchanged. The redundant function-level DE
save is removed when the stack/status proofs below succeed. Thus paths
skipping the cache pay no additional save cost.

## Historical function-wide-save results

Evidence directory: `/tmp/byte-home-validation-6rqu8p_n`.

* `AsmOptimizerBytePackingTest`: 1,560 checks, including 1,024 assembled
  executions with randomized complete caller register state, SR, live stack and
  device write width/value/order comparisons. Negative tests cover aliases,
  second-operand writes, missing definitions, opaque callees, saved-cell writes,
  frame escapes and region barriers.
* Generic suite and 2,835 compiler correctness executions pass with the option
  enabled; the previous pointer-reload pass is disabled for these builds.
* Identical preserved production LLVM inputs produce separate disabled/enabled
  ROMs, assembled directly to avoid Make regenerating candidates with identical
  options. Startup/ISR, 36 renderer states, load-stage comparisons and full-frame
  work probes using the actual VBL handler pass. Full-frame waits remain modeled
  NOP probes, not hardware FPS measurements.
* `Pdroms3EnemyCompactionTest`: 352 inline cases and 352 no-inline cases check an
  independent ten-byte record oracle, complete non-stack RAM and randomized
  caller banks/index registers/SR/stack. Inline compaction subset total cycles:
  **5,385,216 -> 5,253,504 (-2.45%)**. No-inline compaction is unchanged, because
  its different register-use shape does not qualify for this packing.
* Inline backward-scroll differential passes 64 complete-scroll-plane oracle
  cases. No-inline enabled gameplay passes palettes, 3,519 border states,
  shooting, 960 trajectories, 64 backward cases and 1,024 sprite API calls.
  The initial palette test on the inline fixture lacked the inlined-away
  `loadCommon` entry point; the no-inline fixture supplies the direct-call gate.

The ordinary seeded enemy-movement path does not execute compaction and is
**8 modeled cycles slower per call** owing to the wider XDE save/restore:
five enemies **14,515 -> 14,523**. At five enemies / 12 shots per bank, projectile
movement improves **118,972 -> 117,204 (-1.49%)**. Renderer mean remains
**54,808.4 cycles**. Not every state improves; this trade-off is why the pass
remains opt-in rather than being promoted as an unconditional production win.

Run the focused regression from the transpiler directory:

```sh
javac AsmOptimizerBytePackingTest.java
java AsmOptimizerBytePackingTest --assemble
```

Actual-ROM compaction differential (both maps must retain `enemiesMove`):

```sh
javac sim/tests/Pdroms3EnemyCompactionTest.java
java sim.tests.Pdroms3EnemyCompactionTest baseline.ngp baseline.map candidate.ngp candidate.map
```

## Branch-local save validation (before redundant pair-save removal)

Evidence: `/tmp/local-pointer-save-validation-clrlj929`.

* Focused suite: 2,332 checks / 1,536 assembled executions. A conditional fixture
  checks both cache execution and bypass: bypass cycles equal the unoptimized
  fixture, with complete caller registers/SR/live stack and device trace matching.
* Generic suite and 2,835 compiler assembled executions pass with packing enabled.
* Matching disabled/enabled candidates start from the same preserved assembly
  and receive the same additional optimizer invocation. Compaction passes 352
  cases: **5,317,632 -> 5,236,992 (-1.52%)**. All non-compacting load-stage cycles
  match, including five-enemy movement **14,251 -> 14,251**. The former eight-cycle
  function-entry overhead is gone. Renderer, full-frame VBL probes, backward-scroll
  differential and startup/ISR checks pass.
* The older preserved baseline gives compaction **5,385,216 -> 5,236,992 (-2.75%)**,
  but that comparison includes effects of another optimizer invocation and must
  not be attributed entirely to local saves or packing.
* A directly assembled no-inline candidate passes 352 compaction cases and the
  palette/border/shooting/trajectory/backward/sprite API gameplay gates. Its older
  baseline comparison likewise includes the additional optimizer invocation.

Short caches are now rejected to pay for local push/pop plus seed-copy costs.
Neither this option nor available-pointer-reload elimination is enabled by
default; simulator gates do not substitute for physical hardware testing.

## Redundant function-level pair saves (current implementation)

After moving E into C, the old `push de`/`pop de` is redundant: all remaining
XDE uses are enclosed by balanced region-local full-register saves. Remove this
pair only when the original frame is nonescaping, saved/return-address cells
are not accessed, local labels have no external entries, callees preserve the
renamed register families, and changed stack arithmetic flags are dead before
observation. Return flags must be dead at all known callers. Otherwise retain
the original pair save conservatively. Incoming argument offsets decrease by
two bytes (including arguments referenced inside nested stack contexts); the
local XDE save still adds four bytes only inside its cache region.

Evidence: `/tmp/local-pointer-save-validation-xoccp4_z`.

* Focused suite: 2,334 checks / 1,536 assembled executions, including incoming
  argument rebasing, skipped cache paths, live-return-flag and external-entry
  rejection controls. Generic suite and 2,835 compiler executions pass.
* Generated inline `enemiesMove` has **no function-level DE push/pop**, retaining
  the local XDE pair only. Matched compaction: **5,317,632 -> 5,227,264 (-1.70%)**.
  Five-enemy non-compacting movement: **14,251 -> 14,213**, saving 38 modeled
  cycles per call versus the matched disabled candidate.
* Full-frame VBL probes, renderer, backward-scroll differential, startup/ISR,
  no-inline compaction and all direct-call gameplay gates pass. Comparisons to
  older baseline ROMs also pass but include another optimizer invocation; do
  not attribute their entire timing change to this save removal.

These validation fixtures explicitly disable available-pointer-reload elimination
and select byte packing per candidate. During final verification the project
makefile had both options enabled; those externally changed settings were left
untouched. These results are modeled simulator cycles, not hardware FPS.