# Current enemiesMove: LLVM versus rebuilt CC900

## Update 2026-11-26: generic pointer-home/branch optimizations

After [LOOP_POINTER_HOMES.md](LOOP_POINTER_HOMES.md) (backend only, no C or
build-option changes). Fixtures set `cur_curv=1`, player far away, no firing
unless stated. "Before" is the backend immediately preceding these changes.

| Scenario | n | CC900 | LLVM before | LLVM now | vs CC900 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Straight | 8 | 16,345 | 19,808 | 15,713 | -3.9% |
| Curve | 8 | 23,161 | 26,784 | 21,481 | -7.3% |
| Curve, X overlaps/Y misses | 8 | 23,617 | 27,292 | 21,940 | -7.1% |
| Curve, all fire | 8 | 54,849 | 61,488 | 53,697 | -2.1% |
| First removed, compaction | 8 | 18,317 | 23,453 | 19,374 | +5.8% |
| Waiting | 8 | 16,505 | 18,080 | 14,449 | -12.5% |
| Straight | 1 | 2,408 | 3,316 | 2,791 | +15.9% |
| All 18 scenarios (1/4/8) | | 289,583 | 332,070 | 283,903 | -2.0% |

Remaining gaps: one-enemy calls pay the 13-register prologue/epilogue (CC900
saves only XIZ); compaction copies the padded 16-byte record (CC900: 10 bytes).
A 3,000-seed randomized differential against the previous LLVM ROM compares all
non-stack RAM and callee-saved registers: identical.

## Previous measurement (2026-11-25)
Fresh modeled-cost comparison, 2026-11-25. No game C, backend code or build
selections changed. CC900 is the rebuilt PDROMS3_CC900.ngp/map in the project;
LLVM is the latest six-ROM isolated output, byte-identical to production.
LLVM selects O3, SET_SPRITE_INLINE, ENEMY=16 and SHOOT=8 padding; CC900's
makefile selects O3 without those padding/inline defines (ENEMY=10, SHOOT=6).
This compares current selected builds, not identical layout options.

## Eight enemies

| Scenario | CC900 cycles | LLVM cycles | LLVM change |
| --- | ---: | ---: | ---: |
| Straight, no firing | 16,345 | 19,920 | +21.87% |
| Curve, no firing | 23,161 | 27,128 | +17.13% |
| Curve, X overlaps/Y misses | 24,841 | 29,968 | +20.64% |
| Curve, all eight fire | 54,849 | 62,064 | +13.15% |
| First removed, seven straight survivors | 18,317 | 23,551 | +28.57% |
| Waiting enemies | 15,113 | 16,200 | +7.19% |

The six scenarios at 1/4/8 enemies pass 18 logical-state comparisons. Record
padding is excluded; player, enemies, shots, explosions, bonuses and related
counts/state are compared. The one-enemy removal case triggers wave/bonus work,
so it is not a pure compaction cost. Instruction profile totals independently
match all 36 measured runs. No ISR dispatch or physical hardware timing.

## LLVM hotspots

Eight-enemy nonfiring curve costs:

- Curve update: 7,536 cycles (27.78%), 336 instructions, 240 stack read bytes.
- Record address / X collision: 6,072 (22.38%), 320 instructions.
- Expiry / curve-length checks: 3,720 (13.71%), 184 instructions.
- Loop backedge: 2,310 (8.52%), 137 instructions.
- Destination / wait check: 2,008 (7.40%), 88 instructions.
- Cooldown decrement: 1,768 (6.52%), 88 instructions.

Curve execution has 1,341 instructions versus CC900's 967, and 438/299 stack
read/write bytes versus 162/199. Stack traffic includes saves and returns,
not just spills. Straight has 997 versus 647 instructions.

Assembly inspection confirms duplicated curve-base computation between length
and coordinate access. LLVM uses widening plus shifts/adds for index*2050;
CC900 uses MULS, but also recomputes the base, including for the second coordinate.
LLVM spills the coordinate base and idx+1, repeatedly reloads the enemy pointer,
and uses a 32-bit compaction comparison. CC900 uses byte comparison, direct
relative memory operations and fewer saved homes. LLVM saves 35 bytes and has a
44-byte private frame. Its 16-byte compaction copy additionally transfers padding;
CC900 copies 10 bytes. These are generic optimizer opportunities, not grounds
for function-specific rewrites or weakening cache liveness.

Firing costs 26,792 cycles in callees (43.17% of total). Compaction-region cost
with seven survivors is 4,774 cycles versus a 984-cycle no-copy comparison region.

## Evidence and limits

Scratch harness: /tmp/EnemiesCompare.java; summary: /tmp/summarize-enemies.py.
CSV: /tmp/enemies-current-comparison.csv; per-PC profiles and region JSON:
/tmp/enemies-current-comparison/; region text: /tmp/enemies-current-regions.txt.

ROM SHA256:
- LLVM: 26ce377083b0e602708564bb30fefb1a8bea846169713b6f87b5af680252f61b
- CC900: 006d32e4e44b65f88f374210618b767afdf89863962c9da84e744cbdea610c91

Fixtures explicitly select curve 1; earlier ASM-only measurements used the
default curve 0. Do not interpret small differences as a new optimizer gain.
A separate whole-stage LoadDiagnostic attempt passes shootsMove/enemiesMove
for its first state but fails showSprites state equality; no fresh renderer or
whole-game equivalence claim follows from this enemiesMove comparison.