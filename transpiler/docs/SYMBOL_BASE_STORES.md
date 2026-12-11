# Reuse symbolic bases for store runs

`foldSymbolBaseStores[final]` runs after allocation and stack-reload cleanup.
Enabled by default; diagnostic control: `-Dngpc.symbolBaseStores=false`.

For a bounded run beginning with `LDA pointer,symbol`, stores to `(symbol)`
become `(pointer+0)`. Flag-neutral `INC n,pointer` and repeated materialization
of the same symbol can be folded into store displacements when the changed
final pointer is proven dead on all successors. Stores retain their original
width, values and order. Calls, labels, value changes, pointer-as-data uses and
unknown instructions stop the run. ADD-based address updates are not removed.

This covers both the game initialization `_nbx` stores and the fenced
`initLevel` variant with explicit INC instructions. No stack/frame ownership is
changed, so the local pattern can safely run inside allocator-owned functions.

Validation evidence: `/tmp/symbol-base-stores-c5a_rjyf` and
`/tmp/symbol-base-production.log`.

* Focused suite: 1,554 checks / 1,024 assembled executions, randomized caller
  state/SR/live stack/output and ordered device-store comparisons. Negative
  controls cover calls, labels, pointer-dependent data, status changes, ADD
  updates and live final pointers.
* Generic suite and 2,835 compiler executions pass with the combined options.
* Matching directly assembled ROMs pass compaction, renderer/load equivalence,
  full-frame VBL probes, backward-scroll and startup/ISR checks. These paths
  have unchanged timings; the benefit targets initialization store runs.
* Directly assembled no-inline gameplay passes palette/border/shooting/
  trajectory/backward/sprite API gates.
* Production rebuilt with zero assembler errors/warnings. Startup/ISR and all
  64 backward-scroll oracle cases pass. `_nbx` initialization now uses one base
  with displacements 2, 1 and 0, without the redundant INC/LDA sequence.

```sh
javac AsmOptimizerSymbolBaseStoreTest.java
java AsmOptimizerSymbolBaseStoreTest --assemble
```

## Immediately preceding absolute stores

The pass also hoists LDA across an immediately preceding store to the same
symbol, then changes that store to `(pointer+0)`. LDA is flag-neutral and has
no memory access; memory writes remain in order. Hoisting is forbidden when
the stored data references any destination-pointer alias or a label intervenes.
This handles `_player` initialization as one base plus offsets 0 and 1.

Evidence: `/tmp/symbol-base-stores-xnl30gq_` and
`/tmp/preceding-symbol-production.log`. Expanded focused suite passes 2,330
checks / 1,536 assembled executions, including pointer-as-data and alternate
entry controls. Generic/compiler (2,835 executions), matched-ROM differential
and no-inline gameplay gates pass. Production rebuilt with zero errors/warnings;
startup/ISR and all 64 backward-scroll oracle cases pass.