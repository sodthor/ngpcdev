# Register-only comparison conjunction branches

`AsmOptimizerBooleanBranches` recognizes two CP/SCC conditions combined through
register copies and AND into a JR/JRL NZ. It retains the first SCC/copy, inserts
an inverse-condition branch after it, and replaces the second boolean materialization
with a direct condition branch. Keeping the first boolean preserves banked homes
which remain live after the conjunction. No source-C or named-function rules.

Skipped instructions are register-only LD/ADD/SUB. Memory accesses, calls, stack
changes, alternate entries, reads of boolean aliases and overwrites of the saved
first boolean reject the candidate. All changed register lanes must be dead on
both original successors. Flags must be overwritten before observation on both
successors. Signed and unsigned conditions are preserved individually. Original
branch-target spelling and comments are retained; protected functions are skipped.

The focused assembled test passed 1024 executions, including signed boundary
values, first-condition failure and both second-condition outcomes. The generic
suite passed. The final alias-overwrite guard subsequently passed 1024 assembled
executions, and full compiler/PDROMS3/MIX validation has now passed as well.

Two collision conjunctions match the current production enemiesMove assembly.
An isolated production-shape build at `/tmp/boolean-production` includes this
pass plus the previous stack-derived-pointer fold:

| Eight-enemy scenario | Original | Both folds | Reduction |
| --- | ---: | ---: | ---: |
| Straight movement | 21280 | 20296 | 4.62% |
| Curve movement | 28256 | 27272 | 3.48% |
| Curve, X overlaps but Y misses | 31488 | 30168 | 4.19% |
| Curve, eight enemies fire sixteen shots | 63192 | 62208 | 1.56% |
| First enemy dies, seven survivors | 24741 | 23880 | 3.48% |

Counts are modeled CPU cycles, not hardware timings. Non-firing/firing fixtures
return with expected enemy/shot counts, but these measurements are not complete
gameplay validation. Full compiler validation passes 2987 assembled executions;
PDROMS3 and MIX full checks pass, including the later conservative address-reuse
pass (see REGISTER_INDEXED_ADDRESS_REUSE.md). Production outputs and selected
options are unchanged.