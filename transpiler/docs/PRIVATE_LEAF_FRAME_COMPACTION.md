# Late private leaf-frame compaction

`AsmPatterns.compactPrivateLeafFrames` runs in the register/save cleanup fixed
point, after pointer forwarding, unread private-store elimination and unused
register-save cleanup. It recomputes a fixed leaf frame from the remaining
accessed byte ranges, rather than retaining its original spill layout.

Overlapping or adjacent accesses form a single relocation group. Groups pack
toward offset zero, preserving each starting address modulo four; the total
frame rounds to an even byte count. Private local accesses move with their
group. Incoming arguments move by the total frame reduction. Callee-save areas
and the return address cannot be accessed or repacked. With no live local
accesses, both frame adjustments disappear and arguments become relative to
the saved-register/return-address stack again.

Scope is deliberately conservative: a fixed nonescaping leaf frame with one
matched prologue/epilogue and balanced local CFG, no nested stack changes, calls,
unknown operations, address-taking or live changed arithmetic flags. Every
direct caller must overwrite returned flags before observing them; missing
callers and function address-taking block compaction. Allocator-owned fenced
frames retain their existing ownership-aware compaction pass. This is not an
unrestricted repacking of arbitrary hand-written assembly or outgoing call
frames. Unsupported cases remain unchanged.

Regression commands, working directory `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmPatterns.java AsmOptimizer.java AsmOptimizerFrameCompactionTest.java
java AsmOptimizerFrameCompactionTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Tests cover nonempty/empty frames, incoming arguments with and without callee
saves, overlapping accesses, holes/alignment, balanced branches, escapes,
stack/CFG/status barriers and live frame/return flags. Assembled comparisons
observe all register banks, index registers, SP/SR, caller stack and target
memory; dead private-frame contents are not observable output.

Baseline snapshots: `/tmp/ngpc-frame-baseline/`; logs: `/tmp/frame-*.log`.

## Project results

PDROMS3 SetSprite's frame shrinks from 18 to 4 bytes. Its remaining pointer cell
moves from `(xsp+4)` to `(xsp+0)`; incoming arguments move down 14 bytes (first
argument `(xsp+22)` -> `(xsp+8)`). Both frame adjustments use four bytes. The
sprite API retains 21 instructions, with modeled cost 572 -> 566 cycles.
The 36-state same-O1 renderer comparison preserves all sprite/color memory,
101,099.6 -> 100,850.6 cycles (0.25% reduction). O1 and isolated O3/no-inline
startup/ISR, palette, shooting, 3,519 border states, 960 trajectory checks and
1,024 sprite API calls pass. Game C and compiler flags remain unchanged.

New regressions pass 46 checks including 40 assembled executions. Empty-frame
fixtures verify removal of both adjustments, including argument relocation with
and without callee saves. The generic optimizer suite passes. MODE7 motion and
224-camera specialization/interrupt checks pass. Workspace MODE7 and MIX ROMs
are respectively 15 and 6 bytes smaller; model-cycle changes are not claims of
hardware gameplay speed.

MIX preopt/optimized gameplay differential validation passes. PDROMS4 startup
and 1,024 sprite API checks pass with the same 21-instruction/566-cycle helper.
The full compiler correctness suite passes all 2,709 assembled executions.
Additional logs: `/tmp/frame-tests.log`, `/tmp/frame-generic.log`,
`/tmp/frame-bench.log`, `/tmp/frame-o3.log`, `/tmp/frame-mode7-bounds.log`,
`/tmp/frame-mix-validation.log`, `/tmp/frame-pdroms4.log`.