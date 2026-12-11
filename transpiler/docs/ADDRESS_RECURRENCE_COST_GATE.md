# Address recurrence allocation-cost admission (experimental)

The previous recurrence was output-correct but slower. A generic per-function
admission gate now generates a second candidate from a preserved pre-recurrence
IR body with recurrence suppressed, retaining the same other backend options
and raw-call summaries. It chooses the original code unless the recurrence
reduces both estimated cost and weighted instruction count.

The estimate weights textual backward-edge regions by eight and penalizes
stack memory traffic, saves/restores, immediate loads, address materialization
and expensive operations. It is a conservative heuristic, not hardware timing
or a proof of runtime profitability. No game symbols/constants are used.
`ngpc.costGateAddressRecurrences` defaults true; recurrence admission itself
still defaults off. Reject/accept diagnostics report each function's scores.

## Evidence and iteration

Initial cost-only gate validated: 288 focused assembled executions / 312 checks,
generic suite and 2,835 combined compiler executions pass.
Logs: `/tmp/address-cost-{focused,generic,compiler}.log`.

ROM comparison `/tmp/addressrec-final-ab-lh0n96fq` retained output equivalence
and startup checks but still accepted unprofitable renderer recurrences:
54,526.5 -> 55,462.1 mean cycles (+1.72%), and five enemies/twelve shots
97,401 -> 99,941 (+2.61%). Some unrelated functions were correctly rejected,
but counting spill savings alone underestimated fetch/copy pressure.

The gate was tightened to require a strict reduction in weighted instruction
count as well. Compilation was observed successful before that retry started,
but final execution could not be confirmed after shell integration stalled.
Current retry artifacts `/tmp/addressrec-final-ab-nxdn5bto` lacked renderer and
completion logs at final inspection. `/tmp/address-cost-final-focused.log`
also did not exist. Do not claim the tightened gate is validated or profitable.

Next validation must run the tightened gate, verify renderer/enemy functions
reject their regression, and then evaluate a more precise encoded-cost or
loop-local allocation strategy for any remaining accepted candidates.
Production ROM and flags remain unchanged; recurrence remains off by default.

## Completed follow-up validation

The gate now estimates cleaned-up assembly, requires fewer weighted
instructions, and rejects increases in corresponding basic-block costs.
The baseline translator uses the same automatic allocator selection/fallback
as the recurrence candidate. Rejected transformations restore the original IR
body too; otherwise later passes could see rejected recurrence definitions.

These fixes matter: pre-cleanup scores underestimated eliminated copies;
default-only baseline translation changed comparison scheduling versus the
auto path; aggregate scores hid regressions on individual hot paths.

Final actual ROM/map A/B evidence: `/tmp/addressrec-final-ab-lo_tqfi7`.
Identical O3/SET_SPRITE_INLINE LLVM inputs; packing, integer narrowing,
conjunction fusion and available pointer reloads enabled on both sides.
Both startup checks, 36 renderer states and 60 high-load stage comparisons pass.
The guard rejects PDROMS3's unprofitable recurrences: resulting assembly is
unchanged and the mean remains **54,526.5 cycles**, five-enemy/twelve-shot
rendering **97,401**, enemy movement **14,515**. No new speedup is claimed.

Admission is deliberately conservative and still opt-in: it is not a precise
hardware cost model or a full graph-coloring allocator. It now prevents the
demonstrated PDROMS3 regression rather than silently retaining it.