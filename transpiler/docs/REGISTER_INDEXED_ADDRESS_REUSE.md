# Conservative register-indexed symbolic address reuse

`AsmOptimizerAddressReuse` handles repeated generated assembly sequences:

```asm
ld xwa, xiz
sla 4, xwa
lda xhl, _records
add xhl, xwa
```

A free register caches the first address. A dominated repetition becomes one
register copy; the second scaled scratch result and changed flags must be dead.
One cache copy replaces four recomputation instructions, a net saving of two
instructions. Symbol spelling in the original definition remains untouched.

The index must be a register, not memory or XSP. All intervening instructions
must be supported, the index must remain unmodified (including partial aliases),
and the cache must be untouched in the region and dead afterward. Calls, stack
operations, block transfers, unknown effects and branches outside the bounded
region reject reuse. A 2000-node entry-path proof rejects any path reaching the
reuse without the seed. Expressions with alternate entries are rejected. Bank
changes and protected functions reject the function. No extra saves are added.

The pass is dispatched after comparison-boolean folding. All six standalone
makefiles now track both new Java helper sources as optimizer dependencies;
selected options/defaults are unchanged.

## Validation and limitations

- Focused test: 384 assembled executions, complete live-state comparison and
  reduced modeled cycles; dominance, partial aliases, live flags/scratch, memory
  sources, stack pointers and alternate entries have negative regressions.
- Generic suite passes, including the new test.
- Compiler suite passes 2987 assembled executions.
- PDROMS3 isolated gameplay/sprites pass at
  `/tmp/ngpc-pdroms3-sprites-0xew_h_1`.
- MIX preopt/optimized validation passes; summary at `/tmp/address-reuse-mix.log`.

**No production-shape match or additional enemiesMove saving was found.**
The duplicated curve address starts from a global-memory index and has paths
which do not execute the first calculation. This pass intentionally does not
guess memory stability or carry an uninitialized cache through a join.
Compaction contains block-transfer/preservation barriers and is not accepted.
Implementing safe guarded availability or memory-aware CFG reuse remains future
work. Production ROM/map and C files were not changed.