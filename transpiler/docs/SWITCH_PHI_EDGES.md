# Switch-specific PHI edge lowering

Switch comparisons now decide the successor before executing any PHI copy.
Each distinct successor with PHI copies gets one edge stub. Cases sharing a
successor share that stub; the default successor follows the same mechanism.
Edge stubs invalidate accumulator/address residency before lowering parallel
copies. No switch operand spill is required merely to protect it from copies
that used to run before dispatch.

CFG successor enumeration now includes the case-table lines as well as the
default label. This matters for spill/register liveness: a value used only on
a non-default case must not be considered dead on that edge.

The PHI spill coalescer still conservatively rejects whole functions containing
switches. Enabling them is a separate admission change requiring dedicated
coalescing/runtime coverage; switch dispatch correctness is not sufficient to
claim all such frame-sharing cases are validated.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java Ir2Tlcs900SwitchEdgeTest.java Ir2Tlcs900CorrectnessTest.java AsmOptimizerGenericTest.java
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest --switch-phi-only
java Ir2Tlcs900CorrectnessTest
```

Focused checks cover all switch successors, dispatch-before-copies, shared case
stubs and one copy group per edge. Thirty assembled raw/optimized executions
cover byte/word/dword selectors, default/positive/negative values and duplicate
successor edges. PDROMS3 O3/inlining renderer comparison matches all 36 states
with unchanged 73,097.5 mean modeled cycles. This is a correctness/CFG upgrade,
not a measured renderer speedup.

Logs: `/tmp/switch-edges-*.log`; isolated O3 fixture:
`/tmp/ngpc-pdroms3-o3-inline-g23fv_6w/src/pdroms3`.
No game C, production optimization flags or MODE7 specialization fixtures changed.

LTO diagnostics also found that the earlier experimental linked assembly
contained triplicated whole-function definitions, not just local label clashes.
Those stale experimental files are not a valid ROM or performance baseline.
Clean single-module linked regeneration and inline-assembly label scoping remain
separate follow-up work; cross-module optimization is not enabled in production.

Final validation passes 2,709 compiler executions, 30 focused assembled switch
executions, generic suite, PDROMS3 workspace/isolated O3, PDROMS4 startup/ISR,
MODE7 specialization/group/interrupt and MIX preopt/optimized gameplay.
Summary: `/tmp/switch-edges-verified.log`. SAMPLE_2/bomberman runtime and
hardware timing remain outside this increment.