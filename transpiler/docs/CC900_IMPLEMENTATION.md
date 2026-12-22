# cc900 pass implementation

The opportunities in [CC900_PASS_OPPORTUNITIES.md](CC900_PASS_OPPORTUNITIES.md) are now implemented in the Java optimizer.

## Defaults and integration

`AsmOptimizerCc900.DEFAULT_PASSES` now includes 35 passes: the previous 31,
`foldAutoUpdateMemory`, `threadCc900FlagEdges`, `reuseCc900IndexedAddresses`,
and `strengthReduceCc900IndexedLoops`. The existing foreign-safe set derives from these defaults.
The three new cc900 passes are registered in `AsmOptimizer.runPasses` but do nothing without both
the bank-zero ABI and cc900 partial-module markers, so the ordinary LLVM pipeline is unaffected.

- **Auto-update:** uses the existing final-stage selector, after all explicit-write dataflow passes.
- **Direct tail jumps:** the bridge accepts unconditional `j _callee`, normalizes it to `jp _callee`,
  and re-emits `j _callee`. Shared CFG walkers already recognize `jp`; an unresolved external target
  deliberately prevents speculative liveness/stack proofs. Conditional tails, computed jumps,
  inline assembly and interrupt handlers remain excluded.
- **Flag-edge threading:** follows a taken conditional edge to another conditional branch, using
  exact matching or inverse predicates. Opposite predicates get an edge-specific landing label;
  other predecessors retain the original branch. No intervening flag-defining instruction is crossed.
- **Indexed-address reuse:** recognizes byte/word register indices, zero extension, constant signed
  multiplication or left shift, a symbolic base, and a word-indexed `lda`. Register roles are not fixed
  to `A/WA/XWA`. Reuse requires unchanged index/address lanes, dead temporary lanes and dead result flags.
  Calls, unknown operations, labels, verbatim blocks and implicit updates block straight-line CSE.
- **Symbolic-base LICM:** hoists a flag-neutral `lda reg,_symbol[+offset]` from single-entry loops when
  the base register has no other definition and no use before the original definition. It supports
  internal conditional blocks, without borrowing another register or speculating a memory read.
- **Pointer recurrences:** currently restricted to zero-initialized, single-block, bounded byte/word
  counter loops with one backedge and a dead spare ordinary register. The unsigned bound must be
  1..255 and `bound*scale <= 32767`, preserving cc900 signed-word indexing. Backedge pointer updates
  use flag-neutral `lda`, after the original compare. Multi-block/calling recurrence loops remain
  unchanged until stronger CFG/range proofs are available.
- **RMW-aware stack promotion:** `AsmOptimizerCc900StackAlloc` now supports register-source
  `add/sub/and/or/xor` on private slots. ALU operations execute in a legal ordinary register and
  copy back to the saved bank register. A commutative source is borrowed only when dead afterward;
  otherwise a distinct dead scratch register is required. Expansions are flattened before later
  passes. Conservative copy costs and a mandatory save/restore byte-cost floor prevent the legacy
  hot-loop size-growth allowance from enabling these new RMW candidates.

These are conservative implementations, not a claim that every surveyed hotspot is optimized.
In particular, mutable-global load caching and arbitrary multi-block pointer recurrences are not enabled.
`shortenLocalCalls` remains rejected.

## Regression tests

New source-tree tests:

- `AsmOptimizerCc900PassesTest`: bridge compatibility, live tail inputs, conditional/computed-tail
  rejection, branch edges/flag barriers, available-address invalidation, symbolic-base hoisting,
  and byte-wrap/signed-index bounds.
- `AsmOptimizerCc900RmwTest`: 3,840 assembled executions across 8/16/32-bit
  add/sub/and/or/xor promotion, comparing register banks, condition flags and sampled memory.
- `AsmOptimizerCc900AddressExecutionTest`: 1,536 assembled executions of address CSE,
  bounded pointer recurrences and multi-block symbolic-base hoisting.
- `AsmOptimizerCc900FlagExecutionTest`: 3,840 assembled executions across all supported inverse
  predicate pairs, both edge-threading forms, equality and signed-overflow boundary values.

The existing `AsmOptimizerCc900Test` and `AsmOptimizerAutoUpdateTest --assemble` also pass;
the latter performs 14,528 differential executions and 8,918 checks.

Compile into an isolated directory rather than overwriting checked-in classes, for example from `transpiler/`:

```sh
mkdir -p "$CLASSES"
javac -nowarn -Xprefer:source -cp "$CLASSES" -sourcepath . -d "$CLASSES" \
  AsmOptimizerCc900Test.java AsmOptimizerCc900PassesTest.java \
  AsmOptimizerCc900RmwTest.java AsmOptimizerCc900AddressExecutionTest.java \
  AsmOptimizerCc900FlagExecutionTest.java AsmOptimizerAutoUpdateTest.java
java -cp "$CLASSES" AsmOptimizerCc900Test
java -cp "$CLASSES" AsmOptimizerCc900PassesTest
java -cp "$CLASSES" AsmOptimizerCc900RmwTest
java -cp "$CLASSES" AsmOptimizerCc900AddressExecutionTest
java -cp "$CLASSES" AsmOptimizerCc900FlagExecutionTest
java -cp "$CLASSES" AsmOptimizerAutoUpdateTest --assemble
```

Set `CLASSES` and `java.io.tmpdir` to an approved scratch directory for your environment.
Toshiba-assembled ROM builds and simulator game/function checks are required in addition to these fixtures.

## Combined validation results

Both variants used the same retained compiler assembly and project assembler/linker flags.
Every code/data module with retained cc900 assembly was reoptimized and assembled;
unchanged hand-written objects/libraries were shared. All seven Toshiba assembler/linker/converter
pipelines succeeded in isolated scratch directories. Baseline is the previous 31-pass defaults.

| Project | Baseline ROM | Combined defaults | Bytes saved |
|---|---:|---:|---:|
| PDROMS3 | 1,495,857 | 1,495,871 | **−14** |
| Xenon | 348,708 | 348,682 | 26 |
| Bomberman | 1,913,936 | 1,913,932 | 4 |
| MODE7 | 583,056 | 583,054 | 2 |
| PDROMS4 | 1,685,554 | 1,685,552 | 2 |
| SAMPLE_2 | 9,986 | 9,985 | 1 |
| MIX | 849,869 | 849,869 | 0 |
| **Net** | | | **21** |

PDROMS3's 14-byte growth is an explicit speed/size tradeoff, not a claim that all ROMs shrink.
`Cc900RomDiff` passed 1,000 seeds each for `showSprites` and `showScore`, with identical checked
registers, RAM and sprite/video memory. `showSprites` cycles fell from 66,288,578 to 65,686,942
(**−0.91%**); `showScore` was unchanged. These function harnesses do not compare flags;
the assembled fixtures above cover the new flag-sensitive instruction transformations.

`RomFunctionDiff ClearScreen:1` passed 64 seeds with zero skips in all seven projects:
−7.07% cycles in PDROMS3/Bomberman, −7.37% in Xenon/MODE7/PDROMS4/SAMPLE_2, unchanged in MIX.

The first Xenon benchmark used a public-symbol fallback because tulink's normal map omits private
state symbols. A second benchmark exported only `_game_start`, `_g_dma_table`, `_g_scroll_y`
and `_g_state` in scratch assembly. Both resulting ROMs were verified **byte-identical** to their
corresponding ordinary builds, so this changed instrumentation metadata only.

That benchmark reached active play and checked **600 matched STATE_PLAY frames**, with 183 scroll
updates and **zero VRAM, rendered-pixel or DMA differences**. Active cycles fell from
61,671,716 to 61,568,854 (**−0.17%**); p95 fell **0.11%**.
This is a bounded gameplay window, not validation of every level or real-time interrupt schedule.

Evidence is retained under `C:\Users\I051314\AppData\Local\Temp\opencode`:
`cc900-implemented-validate/`, `cc900-bench-symbols/xenon/active-bench.log`, and isolated test classes.
Existing project ROMs and checked-in `.class` files were not overwritten.

A final snapshot check reoptimized all **48 retained assembly modules** after conservative
verbatim-block barrier hardening and confirmed that their output was unchanged from the
Toshiba-assembled and simulator-validated snapshots.
