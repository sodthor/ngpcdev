# Available private-stack reloads

The generic `eliminateAvailableStackReloads[final]` pass removes repeated loads
from an unchanged private frame cell into unchanged register lanes. Enabled by
default; diagnostic control: `-Dngpc.availableStackReloads=false`.

Example:

```asm
ld a, (xsp+12)
ld (xsp+8), a
ld a, (xsp+12) ; removed
ld (xhl+0), a
```

Only unfenced bank-zero generated functions with balanced, nonescaping frames
qualify. Cell bounds use normalized CFG stack depths, including existing nested
saves. Availability never crosses labels, branches, calls, stack adjustments,
unknown instructions, multiply/divide, status/bank changes or overlapping cell
writes. Register invalidation uses physical byte lanes, including explicit
bank aliases and second-operand shift/SCC destinations. A sibling-byte write
does not invalidate the other byte.

Disjoint private-stack stores preserve availability. Unknown indirect/global
writes stop it conservatively. Loads from incoming arguments, arbitrary pointers,
globals and MMIO are never candidates. All intervening memory reads remain.
The pass runs last so late allocation/address transformations cannot reintroduce
this redundancy afterward.

## Validation

Evidence: `/tmp/stack-availability-i6ey8gd1` and
`/tmp/stack-availability-production.log`.

* Focused tests: **2,386 checks**, including **1,536 assembled executions** across
  byte, word and dword ordinary destinations. Caller registers/SR/live stack,
  output RAM and device write order/width/value match; optimized cycles improve.
  Negative tests cover aliases, overlap, escapes, SP changes, labels, calls,
  shifts/SCC, status/bank changes and MMIO controls.
* Generic suite and **2,835 compiler executions** pass with the current combined
  pointer-region, byte-packing and available-pointer-reload options.
* Matching production-input ROMs receive the same optimizer invocation except
  the new pass. It removes 15 reloads in the enabled isolated candidate. Renderer,
  compaction, load stages, full-frame VBL probes, backward-scroll differential
  and startup/ISR checks pass. At five enemies / 12 shots per bank, modeled
  projectile movement is **118,424 -> 117,003 (-1.20%)** and rendering is
  **96,534 -> 96,186 (-0.36%)**; enemy movement remains 14,213 cycles.
* Directly assembled no-inline palette/border/shooting/trajectory/backward/
  sprite API gameplay gates pass.
* Production rebuilt through `makefile.llvm` using the user's existing option
  settings; assembly has zero errors/warnings and startup/ISR plus all 64
  backward-scroll oracle cases pass. The reported duplicate in the bonus path
  is absent in the rebuilt assembly.

These are simulator results, not hardware FPS measurements. Remaining duplicate
incoming-argument loads are intentionally outside this private-cell proof.

```sh
javac AsmOptimizerAvailableStackReloadTest.java
java AsmOptimizerAvailableStackReloadTest --assemble
```