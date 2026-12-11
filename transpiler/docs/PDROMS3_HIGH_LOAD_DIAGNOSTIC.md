# PDROMS3 high-load slowdown diagnostic

The user observed slowdown at four/five enemies and many shots. The prior
36-state renderer average is not a whole-frame or high-load performance claim.

Diagnostic runner: `/tmp/Pdroms3LoadDiagnostic.java`, compiled outside the
workspace. Results: `/tmp/load-diagnostic-{workspace,o3-inline}.csv`.
Uses actual ROM/map pairs, the preserved output-correct non-inline CC900 O3
baseline, and separately seeded workloads at 1/4/5/8 enemies and 0/4/8/12/16
shots per bank. Calls shootsMove, enemiesMove and showSprites sequentially.
Checks named gameplay state after each stage, plus sprite/color bytes after
rendering. All 60 stage comparisons for each LLVM candidate match.

The workspace flags record O1, no SetSprite inlining. The isolated candidate
at `/tmp/recurrence-rom-ab-i43dl9c5/enabled/src/pdroms3` uses LLVM O3 with
inlining and SET_SPRITE_INLINE and the opt-in old-index recurrence. CC900 has
no SetSprite inlining. No production artifacts or flags were changed.

| Workload / stage | CC900 cycles | Workspace LLVM | Isolated LLVM O3 |
| --- | ---: | ---: | ---: |
| 4 enemies, 12 shots/bank: shootsMove | 114,805 | 126,315 | 112,629 |
| 4 enemies, 12 shots/bank: enemiesMove | 8,591 | 11,412 | 12,192 |
| 4 enemies, 12 shots/bank: showSprites | 97,472 | 134,246 | 102,679 |
| 5 enemies, 12 shots/bank: shootsMove | 129,215 | 137,098 | 120,949 |
| 5 enemies, 12 shots/bank: enemiesMove | 10,664 | 13,921 | 14,895 |
| 5 enemies, 12 shots/bank: showSprites | 98,889 | 135,415 | 103,603 |

Workspace rendering is about 37% slower in these cases. Even isolated LLVM
O3 rendering crosses from faster at low shot counts to slower at high counts:
4 enemies/16 shots per bank is 100,386 -> 107,452 cycles (+7.04%);
5 enemies/16 is 99,411 -> 104,412 (+5.03%). Enemy movement is approximately
40% slower in the isolated O3 candidate; high-shot projectile movement is faster.

These diagnostics omit playerMove, bonusMove, scrolling, firing in this seeded
enemy state (cooldown starts at 24), explosion-heavy paths, interrupts/frame
waiting and physical hardware timing. They reproduce stage-level scaling, not
the precise observed whole-game FPS. The regular loop resets VBCounter after
doing the work and waits for an interrupt, so extra work can cross display-frame
boundaries; that threshold effect has not been measured here.

Next profiling should focus on dynamic high-shot showSprites paths and
enemiesMove, not on the old low-shot renderer mean or only the clearing loop.
The nested player-projectile/enemy collision loop is another workload-dependent
cost to include with hit/miss, removal/compaction and enemy-firing cases.