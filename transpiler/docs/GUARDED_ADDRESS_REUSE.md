# Guarded byte-index symbolic address reuse experiment

The generated-ASM candidate is implemented in
`AsmOptimizerAddressReuse.guardedByteIndexReuse`. It is **disabled by default**
and can be exercised with `-Dngpc.guardedAddressReuse=true`.
No makefile defaults or selected options were changed.

## Correctness approach

Two structurally identical byte-load/zero-extension/two-power-scale/symbol-base
expressions are recognized. The first stores the normalized byte key and final
address in two new private frame cells. The second retains the original byte
load and compares its normalized key with the stored key:

- Equal key: load the cached address.
- Different key: execute the original computation.
- First computation bypassed: the initialized key is 256, impossible for a
  zero-extended byte, so the original computation executes.

This avoids guessing that a global-memory index remains unchanged across stores,
compaction or calls. Only equality of normalized keys permits reuse. No function
name, source symbol or scale constant is matched specially. The initial supported
register shape uses A/WA/XWA/XHL; other allocations are rejected.

The frame must be unescaped and recognized, stack depths must be known, and
frame growth uses the existing stack/return-flag proof. Incoming arguments are
rebased; old local cells are unchanged. The temporary WA save used to initialize
the invalid key is balanced and flag-neutral. Reuse requires dead scratch lanes
and flags. Protected functions, bank/status effects and alternate expression
entries reject the candidate. The cache is not updated on a miss, so repeated
misses remain correct but cannot become hits until the first expression executes.

## Measurement: reject as a default optimization

The candidate matches the duplicated curve-base computation in production-shape
enemiesMove. The isolated assembly-only build is `/tmp/guarded-production`.
Compared with the previous profitable folds:

| Eight-enemy scenario | Previous | Guarded candidate | Difference |
| --- | ---: | ---: | ---: |
| Straight movement | 20208 | 20300 | +92 |
| Curve movement | 27184 | 27700 | +516 |
| Curve, X overlaps but Y misses | 30080 | 30596 | +516 |
| Curve, all eight fire | 62120 | 62636 | +516 |
| First enemy removed | 23803 | 23895 | +92 |

These are modeled cycles. Frame initialization costs 92 cycles per call, and
key/address stores plus the hit guard outweigh the removed computation.
The curve scenario regresses 1.90%. Therefore the candidate is default-off.
The previously measured profitable output is retained.

## Validation

- Focused assembled test passes 192 executions, covering cache hit, changed-key
  miss and bypassed seed; complete machine state and device writes agree.
- Negative tests cover frame escape, live flags/scratch, bank changes, ABI absence
  and alternate entry. The generic suite includes this test and passes.
- Actual production-shape compaction differential passes 352 cases with complete
  non-stack RAM/caller-state comparison, though modeled performance regresses.
- Default-path isolated PDROMS3 rerun passes at
  `/tmp/ngpc-pdroms3-sprites-a0rjniz8`; compiler validation was still assembling
  its 2987 fixtures at the latest check in `/tmp/guarded-final`.

An opt-in complete six-ROM/gameplay run has not been performed. Production
ROM/map and C files were not changed. A profitable implementation still needs
cheaper register-resident state or a stronger path/memory proof eliminating the
runtime key guard; the correctness experiment alone is not a speed improvement.