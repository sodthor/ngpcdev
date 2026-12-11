# Known register-byte values

`eliminateKnownRegisterAssignments` tracks constants by physical byte lane in
straight-line generated code. Immediate/register LDs, XOR R,R, constant AND
and EXTZ establish facts. Partial writes invalidate only their written lanes;
byte loads therefore preserve the known sibling high byte. Memory reads are
never cached. Labels, branches, calls, opaque/status/bank effects, auto-update
addresses and multiply/divide instructions discard facts conservatively.

Flag-neutral immediate LDs can be removed. Every written lane must either
already equal its assigned constant or be proven dead before observation.
This permits eliminating `ld wa,0` before a new A load when W is already zero,
without pretending that A itself was zero. A retained AND supplies its exact
original flags as well as a known-zero high byte. Pushes preserve register
facts; pops invalidate their destinations.

The pass also narrows ordinary WA/BC/DE/HL immediate assignments to the low
or high byte when the other byte is already equal to the requested value.
This preserves the complete word, even when the word remains live. Full
word-immediate encodings use three bytes versus two for byte immediates;
quick constants 0..7 already use two-byte encodings. Index/banked byte
assignments are not selected by this rule.

Constant AND is removed when all non-FF mask lanes are known to remain
unchanged and outgoing flags are dead. Unknown or nonzero discarded bits,
live flags, and control-flow/bank barriers prevent this rewrite. For example:

```asm
ld xwa, 0
ld (xsp+10), xwa
ld wa, 18
and wa, 255
ld iz, wa
```

becomes `ld xwa,0; ld (xsp+10),xwa; ld a,18; ld iz,wa` when the AND's flags
are unobserved. The initial zero and store remain; all word bits are identical.
Increment baseline: `/tmp/ngpc-known-narrow-baseline/`; logs:
`/tmp/known-narrow-*.log`. Assembled tests cover all four word pairs, low/high
byte selection, retained live flags and full-register/status/live-memory state.

For PDROMS3's sprite argument setup the first three WA clears disappear.
The clear following a full tile-word load remains because that load may set W.
The initial `and wa,255` remains useful as the single zero-extension establishing
W=0; no callee incoming-flag assumption is needed to remove the later LDs.

Validation commands in `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmPatterns.java AsmOptimizer.java AsmOptimizerKnownValueTest.java
java AsmOptimizerKnownValueTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The assembled fixture compares registers/status/live memory and copies all
pushed argument words back into observed memory. Tests include nonzero repeated
constants, partial/wide invalidation, labels, calls and status barriers.
Workspace O1 and isolated O3/no-inline PDROMS3 suites pass. The 36-state
same-input renderer preserves all sprite/color memory and changes mean modeled
cycles from 96,128.1 to 94,620.9 (1.57% reduction). SetSprite itself remains
18 instructions / 482 modeled cycles. No C or optimization flags changed.

Baseline: `/tmp/ngpc-known-baseline/`; logs: `/tmp/known-*.log`.
Hardware timing and full natural gameplay speed are not inferred from this
same-state renderer measurement.

All 2,709 assembled compiler executions and generic tests pass. PDROMS4
startup/ISR and 1,024 sprite calls pass. MODE7's guarded specialization remains
enabled; motion verification passes 37 calls, and group/interrupt differential
passes 224 cameras. Its motion-script total changes from 94,804,940 to
94,804,740 modeled cycles; individual timings can shift with interrupt phase,
so this is not a universal per-camera no-regression claim.
MIX preopt/optimized gameplay differential validation also passes.

For the narrowing/invariant-mask increment, all 2,709 compiler executions,
the generic suite, assembled low/high-byte and live-flag comparisons,
PDROMS3 workspace O1/isolated O3 suites, PDROMS4 startup/sprite checks and
MODE7 motion verification pass. The requested showSprites initialization now
uses `ld a,18` and has no following mask. Its 36-state renderer comparison
changes 94,620.9 to 94,521.3 mean modeled cycles (0.11% reduction).
MODE7 group/interrupt checks and MIX preopt/optimized gameplay differential
also pass for this increment. No specialization fixture or C source changed.