# Generic movement cleanup follow-up

Three late ASM transformations were added without C changes or function-name
matching: individual unread call-frame stores, register-bound counter-copy
forwarding, and immediate comparison-source forwarding. They retain frame size,
memory access order (apart from proven unread private writes), and comparison
flags. Calls require explicit stack non-observation, not register preservation.
Unknown calls, escaping frames, overlapping reads and unsupported effects reject.
Comparison sources are restricted to assembler-supported ordinary registers;
absolute-bank arithmetic operands were rejected after isolated assembly caught
that encoding restriction. The corrected six-ROM run passes.

## Production result

The first two passes match focused fixtures but do not match current enemiesMove.
No weakening of their safety proofs was used to force a match. The simpler
comparison-source fold removes one register copy per surviving/waiting enemy;
unread-store cleanup also improves the firing callee path.

| Eight-enemy scenario | Before LLVM | After LLVM | Saving |
| --- | ---: | ---: | ---: |
| Straight | 19,920 | 19,808 | 112 (0.56%) |
| Curve | 27,128 | 27,016 | 112 (0.41%) |
| X overlap/Y miss | 29,968 | 29,856 | 112 (0.37%) |
| All fire | 62,064 | 61,720 | 344 (0.55%) |
| First removed | 23,551 | 23,453 | 98 (0.42%) |
| Waiting | 16,200 | 16,088 | 112 (0.69%) |

The curve gap versus current CC900 decreases from +17.13% to +16.64%; this is
a small measured gain, not a solution to the broader allocation/address gap.

## Validation

- 18 current CC900/LLVM logical-state scenarios pass; evidence:
  /tmp/enemies-new-comparison.csv and /tmp/enemies-new-comparison/.
- 162 assembled focused executions compare every bank register, index register,
  stack pointer, status flags and observable fixture state. Includes counter
  boundaries 255, 256, 65535 and 32-bit wrap.
- Generic suite: 23,781 checks pass, plus registered new safety cases.
- Compiler correctness: 2,987 assembled executions pass; log:
  /tmp/enemies-new-compiler-fixed.log.
- Corrected isolated six-ROM run: /tmp/ngpc-six-roms-y1ayavpo/results.json;
  all six PASS, production_unchanged=true.
- All five backend-option/documentation tests pass.

Production ROMs/options remain unchanged. Remaining work: diagnose exact
call/frame and successor-liveness blockers, then pursue pointer availability
across proven disjoint stores and branch-aware derived pointers.

## Branch-aware derived-pointer retry

The next retry adds bounded branch/join forwarding in
`AsmOptimizerPointerRegions.foldBranchDerivedReloads`. It preserves initial
pointer state, rewrites only immediate memory consumers whose pointer lanes die,
and requires the derived cell to be killed on all paths. Unknown stores, calls,
loops, partial slot reads, changed base slots and alternate entries reject.
A rewritten consumer store terminates forwarding; subsequent derived-cell uses
must be absent, since the store could alias the base slot. No function-name rules.

Focused safety cases and 216 assembled cleanup executions pass; generic tests
and all 2987 compiler executions pass. Final six-ROM artifacts:
/tmp/ngpc-six-roms-cqjew0zt/results.json (six PASS, production unchanged).
The 18 CC900/LLVM scenarios also pass at
/tmp/branch-derived-retained-comparison.csv.

**No additional production enemiesMove match or timing gain was found.** Its
curve cost remains 27,016 and all-fire cost 61,720. These results are not an
argument to permit unknown aliases or cross unproven calls. Pointer availability
across arbitrary stores was deliberately not relaxed: the current assembly lacks
enough proven provenance at those reloads. Further work needs explicit bounded
address provenance and exact rejection diagnostics rather than blanket alias
assumptions.

## Exact reload diagnostic and rejected depth-aware retry

Read-only diagnostic `/tmp/PointerReloadDiagnosis.java` uses the existing backend
recognizers on the retained generated ASM. `/tmp/pointer-reload-diagnosis.txt`
records 15 nearby repeated-load candidates: 13 fail privateFixedFrameCell because
an earlier call/push invalidates its textual frame proof; the other two encounter
a branch or pointer-lane clobber. This is distinct from guarded-cache home
liveness and does not establish that unknown stores are nonaliasing.

A local depth-aware frame-proof experiment passed focused assembled checks,
all 2987 compiler executions and all six ROM checks at
/tmp/ngpc-six-roms-8z2jpfi0 (production unchanged). However, full-pipeline timing
regressed eight-enemy straight movement 19,808 -> 20,136 (+1.66%) and compaction
23,453 -> 23,740 (+1.22%); curve remained 27,016. Evidence:
/tmp/depth-pointer-comparison.csv. The experiment was removed, not enabled or
retained as a new default. Earlier balanced-call rejection must not be relaxed
without checking downstream allocation/cleanup interactions and measured cost.

## Retained final-only pointer reload cleanup

The successful follow-up leaves the earlier pointer pass unchanged and runs
`eliminateLatePointerReloads` at the very end of ASM optimization, after derived
pointer folding and allocation. It uses the existing `availablePointerReloads`
selection; no new Make/Java option. Balanced earlier calls are established by
the frame context, but availability never crosses calls, labels, branches, SP
changes or pointer-lane writes. Existing alias-write barriers remain mandatory.

The generated straight-movement base-relative fold stays intact. Curve movement
loses one redundant four-byte pointer reload per enemy: 29 modeled cycles,
one instruction and four stack-read bytes per enemy. Eight-enemy results:

| Scenario | Previous retained LLVM | Final-only cleanup | Saving |
| --- | ---: | ---: | ---: |
| Straight | 19,808 | 19,808 | unchanged |
| Curve | 27,016 | 26,784 | 232 (0.86%) |
| X overlap/Y miss | 29,856 | 29,624 | 232 (0.78%) |
| All fire | 61,720 | 61,488 | 232 (0.38%) |
| First removed, seven survivors | 23,453 | 23,453 | unchanged |
| Waiting | 16,088 | 16,088 | unchanged |

The one-enemy removal/wave case also improves 40,856 -> 40,421, including
cleanup outside the surviving-enemy loop. The curve gap against current CC900
is now +15.64% (26,784 vs 23,161), not parity.

Validation: focused test 417 checks including 384 assembled seeded comparisons
of full state and device writes; generic suite 23,781 checks; compiler 2987
assembled executions; 18 matched CC900/LLVM scenarios; five option tests.
All six isolated ROM checks pass at /tmp/ngpc-six-roms-wa7yxjy7/results.json,
production_unchanged=true. Profiles: /tmp/late-pointer-comparison/; results:
/tmp/late-pointer-comparison.csv. Compiler log: /tmp/late-pointer-compiler.log.
No C, selected Make defaults or production artifacts were changed.