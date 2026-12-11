# Mutualized terminal allocator contexts

`AsmOptimizer.mergeTerminalLoopContext()` runs during module emission before
allocator context markers are removed. A fenced void function's straight-line
prefix and closed terminal allocator region can share callee saves and a frame
when the suffix contains only its mirrored outer epilogue. Existing register
values needed after a region, calls, stack-address escape, unknown instructions,
additional region entries, save-cell accesses and observable stack-adjustment
flags prevent the merge.

Duplicate word/dword saves are combined into one full-register save, preserving
all caller lanes. Void ABI scratch XWA/XHL does not need an outer save. Region
scratch and enclosing slots initially occupy disjoint areas in one frame;
parameter references include save-width changes, while enclosing local offsets
do not. The ordinary protected-frame compactor subsequently removes dead cells.
Shift instructions are recognized by stack-flag analysis as overwriting C/Z/S/V;
H/N are not presumed overwritten, and explicit status accesses still block.

This is not a general nested-context flattening rule: a nontrivial suffix or
nonvoid function retains the old path. Fallback:
`-Dngpc.mergeLoopContext=false`.

Focused test commands from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java AsmOptimizer.java AsmOptimizerLoopContextTest.java AsmOptimizerGenericTest.java sim/tests/Pdroms3FillLineTest.java
java AsmOptimizerLoopContextTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The focused suite passes 1,248 checks and 2,048 assembled differential executions,
covering primary/index/bank alias save widening, shared slot and argument
offsets, full randomized caller state, unknown/call/stack barriers, post-region
uses, live flags and nonvoid negative cases. The compiler argument-context shape
assertion now accepts an allocated loop with a mutualized frame; its runtime
memory oracle is unchanged. Focused loop compiler validation passes 248 assembled
executions. The generic suite includes the new shape test.

`Pdroms3FillLineTest` checks actual ROMs across 96 row/destination/register-seed
cases, with an independent two-plane tile/palette oracle, complete tile RAM,
caller register lanes, status and live stack. The initial comparison passes,
31,348.0 -> 31,090.0 mean modeled cycles; final O3 measurements are recorded in
`/tmp/mutual-loop-final-fillline.log` after final serial rebuilds.

Pre-change workspace ROM/map/assembly and source copies are preserved in
`/tmp/mutual-loop-baseline`; validation evidence uses `/tmp/mutual-loop-*.log`.
No game C or production makefile/flag edits. Serial validation exercises O1
project gates, then restores PDROMS3 O3 for the final comparison. Hardware timing
and SAMPLE_2/bomberman runtime are not included.

## Final result

Current workspace O3 `_fillLine` has one eight-register save/restore set and
one **8-byte** frame. Previously the outer frame was 28 bytes plus a 4-byte
allocator frame, with overlapping outer word saves and inner dword saves.
The final frame contains only the two input pointers; temporary input staging
was subsequently promoted by existing passes. There are no allocator-local
push/pops or stack adjustments left in this function. Narrow outer DE/IX/IZ/BC1
saves became full-width because the region writes their upper halves.

For an apples-to-apples final O3 comparison, a separately built candidate with
`ngpc.mergeLoopContext=false` uses the same final compiler, IR and flags.
Across 96 actual fillLine states it takes 31,329.0 mean modeled cycles versus
31,068.0 for shared context: **261 cycles / 0.83% saved per call**.
The 36-state renderer comparison is unchanged (71,210.3 cycles); fillLine is
not called by this renderer benchmark. Do not attribute the earlier saved-ROM
O1/O3 renderer difference to context sharing.

Final compiler suite passes 2,709 assembled executions; generic suites, focused
2,048 executions, PDROMS3 workspace/isolated O1 and final O3, PDROMS4 startup/ISR,
MIX preopt/optimized gameplay and MODE7 specialization/group/interrupt gates pass.
The actual fillLine oracle checks both planes, full tile RAM and caller state.
PDROMS3 workspace is restored to O3. Logs:
`/tmp/mutual-loop-sameflags-fillline.log`,
`/tmp/mutual-loop-sameflags-renderer.log`, `/tmp/mutual-loop-verified.log`.