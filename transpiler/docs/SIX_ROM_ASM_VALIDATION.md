# Six-ROM validation of the latest generic ASM passes

The isolated run at `/tmp/ngpc-six-roms-iefxbru3` completed successfully for all
six projects. Machine-readable build selections, ROM sizes, test logs and final
statuses are in `/tmp/ngpc-six-roms-iefxbru3/results.json`.

The run copied the backend sources and project trees, rebuilt generated LLVM IR,
assembly and ROMs in scratch directories, and used current project selections.
Explicit backend options in existing flag stamps were carried into the scratch
builds; otherwise the project's standalone makefile defaults applied. MODE7 kept
its stamped group-bounds selection and backend overrides. No production rebuild
was performed.

| Project | Scratch ROM bytes | Available simulator checks |
| --- | ---: | --- |
| BOMBERMAN | 1930548 | 30 million instructions, single-player game/moveChar checkpoints, no halt/ROM escape/stuck-loop failure |
| PDROMS3 | 1428934 | Production-shape startup/ISR checks plus isolated non-inline color, border, shooting, trajectory, backward-scroll and sprite checks |
| MODE7 | 319883 | Graphics, ISR preservation, motion verification (38 PASS / 0 FAIL), update benchmark |
| SAMPLE_2 | 9660 | Four movement directions against golden outcomes, level tiles, sprite animation |
| MIX | 882626 | Fresh build plus isolated preopt/optimized gameplay/rendering/save checks |
| PDROMS4 | 1687587 | Startup to presentation, ISR preservation and timer paths |

All entries have `status: PASS`. The final `production_unchanged: true` records
hash equality for the existing production ROM/map/assembly/data outputs, selected
flag stamps and makefiles captured by this run.

PDROMS3 standalone SetSprite remains at 482 modeled cycles / 18 instructions.
MODE7's motion verification checks generated-code results; its reported timings
are simulator-model timings, not hardware measurements or a fresh before/after
performance comparison.

## Scope and remaining work

This closes the pending six-ROM build/simulator validation for stack-derived
pointer folding, comparison-boolean branches and conservative register-indexed
symbolic address reuse. Coverage is the available tests listed above, not an
exhaustive gameplay or hardware certification.

Further optimization is separate: guarded/memory-aware curve-base reuse and
compaction pointer setup remain unimplemented. Conservative address reuse still
has no additional demonstrated production-shape enemiesMove saving. C sources
and production outputs were not changed.

## README consolidation regression run

After consolidating the README's 25 Make options, three default-off guarded-cache
properties, current project defaults and validation limitations, a fresh isolated
run at `/tmp/ngpc-six-roms-uc2te5kc` passes all six projects and their available
simulator checks. Its `results.json` records `production_unchanged: true`.
This run includes the latest backend sources, with guarded-cache experiments
remaining off. PDROMS3's stamped `-DSET_SPRITE_INLINE` is preserved with the
correct spelling in the scratch build.

All five backend-option tests pass, including new checks that the README table
matches every PDROMS3 Make/property default and each project's actual OPT.
Every README local documentation link resolves. Only documentation and option
test coverage changed in this task; no game/backend code or selected Make
defaults were modified.