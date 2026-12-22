# cc900 optimizer opportunities — 2026-12-22

**Implementation update:** the recommendations below have since been implemented.
See [CC900_IMPLEMENTATION.md](CC900_IMPLEMENTATION.md) for current defaults, safety restrictions and tests.
The measurements below describe the earlier investigation, not the final combined implementation.

## Conclusion

Prefer target-aware adaptations over adding more LLVM-backend pattern passes:

1. Enable **`foldAutoUpdateMemory`** after cc900-specific validation. It already recognizes real code.
2. Add **cc900 array-address CSE and loop strength reduction**; the existing recognizers expect a different register/operand layout.
3. Model **direct non-local tail jumps** as terminal control flow, so otherwise ordinary functions are not rejected wholesale.
4. Add **edge-aware flag/branch simplification**, starting with two concrete redundant branch paths.
5. Extend **stack-slot promotion for register-source memory RMW**, but only with legal instruction selection and a revised cost model.

No production optimizer defaults, existing assembly, objects or ROMs were changed for this investigation.
All experimental compiler classes and builds were placed under
`C:\Users\I051314\AppData\Local\Temp\opencode`.

## Scope and method

- Surveyed 45 code-bearing `.cc900.asm` modules across seven projects. Data-only modules were excluded.
- `monex` has no retained cc900 assembly in this workspace and was not measured.
- Recompiled the current Java sources into scratch classes; `AsmOptimizerCc900Test` passed.
- Tested 44 additional existing passes, each added individually to the current 31 defaults.
- Compared against a matched two-stage control: selecting a non-foreign-safe pass causes the bridge to run a strict stage followed by the foreign-safe defaults. Without this control, an extra cleanup instruction in each of three modules misleadingly appears to be a benefit of almost every candidate.
- These count compiler-style instructions recognized by the survey, **not ROM bytes or cycles**. Preserved opaque code contributes where its spelling matches the same instruction subset; hand-written instruction forms are not exhaustively counted.

| Project | Code modules | Translated functions | Opaque functions | Input instructions | Current-default instructions |
|---|---:|---:|---:|---:|---:|
| SAMPLE_2 | 3 | 28 | 8 | 999 | 977 |
| bomberman | 9 | 92 | 29 | 7,929 | 7,794 |
| mix | 12 | 122 | 31 | 10,749 | 10,442 |
| mode7 | 3 | 31 | 11 | 1,321 | 1,300 |
| pdroms3 | 7 | 53 | 17 | 5,288 | 5,172 |
| pdroms4 | 8 | 72 | 22 | 5,277 | 5,229 |
| xenon | 3 | 417 | 36 | 32,556 | 32,001 |
| **Total** | **45** | **815** | **154** | **64,119** | **62,915** |

The existing `CC900_OPTIMIZATION.md` includes historical measurements from several stages of development; the table above is from the current source and retained compiler output.

## 1. Existing pass with new matches: auto-update addressing

`AsmPatterns.foldAutoUpdateMemory` is already the final pass in `AsmOptimizer.runPasses`, but is not a cc900 default.

```asm
; before
ldw (XWA),0
inc 2,XWA
; after
ldw (XWA+),0
```

The controlled survey found **20 folds in 11 modules**, with **19 net instructions removed**. The difference is a retained `and L,255` in Bomberman caused by interaction with the bridge's two-stage pipeline, not a twenty-first optimization.

| Project | Modules with matches | Auto-update folds |
|---|---:|---:|
| SAMPLE_2 | 1 | 1 |
| bomberman | 3 | 4 |
| mode7 | 1 | 1 |
| pdroms3 | 2 | 2 |
| pdroms4 | 2 | 2 |
| xenon | 2 | 10 |

Most sites are screen/sprite-buffer clearing and initialization, so these counts should not be presented as a per-frame speedup.
The existing auto-update fixture suite passed **8,918 checks** and **14,528 differential executions**, including register state, memory, flags, pointer wraparound and assembled instruction forms.

For adoption, add the pass to `DEFAULT_PASSES`, which also makes it foreign-safe through the existing `Set.copyOf(DEFAULT_PASSES)`. This preserves the ordinary one-stage pipeline. Merely supplying `--passes <defaults>,foldAutoUpdateMemory` currently selects the two-stage fallback and is not the same experiment.

The other 43 candidates found no independent successful changes in the strict-stage survey. `mergeDuplicateReturnTails` additionally failed on `mix/dynamate/dynabase.cc900.asm`: its generated `.Ltail_lbb_l50000_1` label is rejected by the bridge's `.Lbb_`-only invented-label mapping. This is a bridge compatibility issue, not proof that tail merging is safe or profitable.

### Toshiba-assembled, linked ROM experiment

A scratch copy of `AsmOptimizerCc900` added auto-update to its defaults/foreign-safe set, exercising the intended **one-stage** adoption path. Affected modules were rebuilt for both variants with each project's `makefile.cc900` assembler flags; unchanged objects were shared. Toshiba `asm900`, `tulink`, `tuconv` and `s242ngp` all succeeded.

| Project | Current defaults, bytes | Defaults + auto-update, bytes | Reduction |
|---|---:|---:|---:|
| pdroms3 | 1,495,857 | 1,495,855 | 2 B |
| xenon | 348,708 | 348,688 | 20 B |
| bomberman | 1,913,936 | 1,913,932 | 4 B |
| mode7 | 583,056 | 583,055 | 1 B |
| pdroms4 | 1,685,554 | 1,685,552 | 2 B |
| SAMPLE_2 | 9,986 | 9,985 | 1 B |
| **Total** | | | **30 B** |

The one-stage experiment selected **32 new auto-update instructions**: Xenon 20, Bomberman 4, PDROMS3 3, PDROMS4 3, MODE7 1 and SAMPLE_2 1. This exceeds the strict-stage survey's 20 folds because adding the pass to the foreign-safe defaults also exposes functions with Q-lane/other foreign forms.

`RomFunctionDiff ClearScreen:1` passed **64 seeds, zero skipped**, for each of the six ROMs. Its measured function cycles fell **7.07%** in PDROMS3/Bomberman and **7.37%** in the other four. This is a screen-clear result, **not a game-frame speedup**; flags are covered by the separate assembled fixture tests, not `RomFunctionDiff`.

MIX had no match through the tested strict-stage path and was not rebuilt; foreign-safe coverage there still needs a separate check. The small code-size gain reinforces that larger wins need cc900-specific address/CFG adaptations. These builds do not establish whole-game equivalence.

## 2. Adapt GVN/LICM/loop-reduce to cc900 indexed addresses

Concrete retained optimized assembly:

- `pdroms3/main.cc900opt.asm:181418`: `_enemiesMove` repeatedly computes `_enmy + index*10`; the sequence recurs around lines 181451, 181464, 181476 and 181487.
- `pdroms3/main.cc900opt.asm:181554`: `_cur_curv*2050 + _curves` is reconstructed again around line 181571.
- `xenon/xenon.cc900opt.asm:60481`: `_bullets_update` computes `_g_bullets + index*8`, then reconstructs related addresses after calls around lines 60541 and 60610.
- `bomberman/main.cc900opt.asm:242858`: `_moveEnemy` repeatedly computes `_chars + index*18`, including a reconstruction after `_checkMap` around line 242884.
- `mix/dynamate/dynabase.cc900opt.asm:49`: `_dm_init_level` reloads the constant `_DATA+8` destination base inside its 256-iteration loop.

The existing `AsmOptimizerAddressReuse.expression` primarily recognizes a 32-bit register copy, shift, symbolic base and register addition. `strengthReduceAffineLoopAddresses` additionally expects specific `XWA`/`XHL` roles and a narrow single-block loop form. cc900 instead uses byte/word indices, `muls`, and `lda XBC,XBC+WA`, often with several blocks or calls. Adding those existing passes unchanged found no independent matches.

Suggested implementation sequence:

1. Recognize symbolic base + byte/word-scaled-index expressions independently of register names.
2. Reuse already-live addresses within a basic block without adding a save or cache register.
3. Hoist pure symbolic bases into profitable saved registers.
4. Replace repeated index scaling with a pointer recurrence in bounded loops.

Required proofs: index version and register-lane aliasing, dominating definitions, every loop exit/backedge, cc900 word truncation and signed extension, and preservation across calls. Do not assume that `muls` followed by a word use equals an unrestricted 32-bit multiplication. Do not hoist mutable globals/MMIO reads just because their symbolic address is constant.

## 3. Tail-jump-aware machine CFG

**24 otherwise opaque functions** have a direct non-local jump as their first reported rejection reason; seven others have computed jumps.
Examples include Xenon's `_boss_update`, `_beam_update`, `_boss_take_damage` and several sound wrappers; MIX's `_ClearAll`; PDROMS4's `_resetBack`; and Bomberman's `_lk_on_hello`.

The bridge currently rejects `j _callee` in `AsmOptimizerCc900.checkSupported`, which prevents all default optimizations in the containing function.
Represent a direct tail jump as an opaque **terminal** instruction and preserve it when re-emitting. It must not fall through like an unknown ordinary instruction, and must not be rewritten as `cal _callee; ret`.
This requires shared terminal/successor handling across dataflow walkers. Keep computed switches, interrupt handlers and inline assembly excluded until separately modeled.

## 4. Edge-aware branch simplification

Two immediate, verified pattern locations:

```asm
; pdroms3/main.cc900opt.asm:181586, _enemiesMove
j nz,L208
; other code
L208:
j z,L212         ; impossible on the nz incoming edge
dec 1,A
```

```asm
; pdroms4/main.cc900opt.asm:209497, _printi
cp IX,0
j ge,L22
ld H,1           ; flag-neutral
L22:
j ge,L23         ; the taken ge edge can go straight to L23
```

Implement edge threading before a full SCCP/range solver. Track individual condition flags and reject any intervening flag definition. A fact on one predecessor must not be applied to all predecessors; preserving/removing a block needs an explicit incoming-edge proof.

## 5. RMW-aware stack-slot promotion: useful gap, illegal naive rewrite

`AsmOptimizerCc900StackAlloc.rewriteSlotAccess` accepts register-destination ALU operations with stack sources and immediate byte/word memory-destination operations, but not register-source memory-destination ALU operations:

```asm
add (XSP+36),XWA
or  (XSP+40),BC
```

Consequently, one such access can disqualify an otherwise hot slot. MODE7 `_update` has repeated examples at `mode7/main.cc900opt.asm:78173` and subsequent division-result updates; PDROMS3 `_showSprites` has a packed-coordinate example around line 182138.

A scratch-only extension reduced counted SP-memory operands by 41 in PDROMS3 main, 45 in MODE7 main, 51 in Xenon main and 23 in Bomberman main. **Every experimental module failed assembly.** For example, `add XBC2,XWA` is rejected by `asm900` with operand-type mismatch. These are not usable optimizations or measured savings.

Use legal current-bank scratch ALU forms plus bank-register copies, with a scratch-liveness proof. A commutative operation may use its source as scratch only if that source is dead afterward; subtraction needs a different legal sequence. Account for all extra copies and save/restore costs before choosing promotion. Also consider already-saved, free bank-0 registers.

## LLVM relationship and validation gates

LLVM passes cannot be run directly on cc900 assembly. Adapt their analyses/ideas: `gvn`/EarlyCSE for available expressions; `licm` and `loop-reduce` for loop addresses; `jump-threading`/`simplifycfg` for edges; `mem2reg`/machine register allocation for private slots; KnownBits/ranges for safe narrowing.
The separate LLVM build already uses Clang `-O3`; adding those IR passes there does not improve the cc900 pipeline.

Do not transplant LLVM's undefined-overflow/poison assumptions into machine code. cc900 word truncation, partial-register writes, condition flags and encoded shift count zero (which can mean 16) must retain their actual TLCS-900 semantics. Likewise, source-level volatile information is absent from assembly: memory optimizations need explicit alias/side-effect proofs rather than treating every repeated load as reusable.

Before changing cc900 defaults:

- Assemble with Toshiba `asm900`, not only the Java assembler.
- Compare linked ROM sizes and inspect individual changed functions.
- Run `sim.tests.Cc900RomDiff`, relevant `sim.tests.RomFunctionDiff` functions and a whole-game benchmark.
- Test flags explicitly: `RomFunctionDiff` does **not** compare them.
- Include Q-lane aliasing, runtime helpers, conditional returns, interrupts, recursion, escaped locals, mixed-width slot accesses and multiple CFG predecessors.
- Keep `shortenLocalCalls` rejected: its distance proof cannot see verbatim code.

References: [LLVM pass overview](https://llvm.org/docs/Passes.html), [LLVM target-independent code generator](https://llvm.org/docs/CodeGenerator.html), and [existing cc900 pipeline documentation](CC900_OPTIMIZATION.md).

Scratch evidence under `C:\Users\I051314\AppData\Local\Temp\opencode`:
`cc900-survey/inventory.tsv`, `cc900-survey/results.tsv`,
`cc900-survey/controlled-results.tsv`, `cc900-assembly-inventory.json`,
`cc900-rmw-probe/`, and `cc900-auto-validate/`.
