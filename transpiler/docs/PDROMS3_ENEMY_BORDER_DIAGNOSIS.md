# PDROMS3 enemy border diagnosis

The same game source does not produce the same clipping arithmetic in CC900
and Clang. No game-source or shared optimizer change was made in this diagnosis.

For an enemy center X=48, scroll=0, center Y=0..7:

- The CC900 ROM emits the lower two tiles at Y=0..7.
- The LLVM ROM emits none until center Y=8, then emits all four tiles.
- The separately assembled pre-standalone-optimizer ROM behaves like LLVM.

The divergence is already present in `main.ll`. With `yi` a byte, Clang lowers
the lower-row test to `icmp ult i8 %yi, -112` (unsigned yi < 144).
For center Y=0..7, yi=(Y-8)&255 is 248..255, so the test rejects it.
CC900's generated assembly increments the byte Y coordinate by eight before
comparing the result with 152, so that addition wraps before comparison.
Clang's ordinary C integer promotions evaluate `yi+8` as an int before
comparison. This information cannot be recovered generically from optimized
LLVM IR: changing arbitrary byte comparisons or additions would miscompile
other code. `-fnative-int16-type` did not change a minimal Clang probe.

The pixel-overlap oracle is a separate idealized geometric contract, not a
claim that CC900 emits every possible partial tile. Both ROMs omit top-row tiles
while their origin is negative; the observed LLVM-specific regression is the
additional omission of the lower row at center Y=0..7. Thus geometric failures
must not all be attributed to the backend.

## Diagnostic runner

From `/home/i51314/ngpc/src/transpiler`:

```sh
javac sim/tests/Pdroms3EnemyBorderTest.java
java sim.tests.Pdroms3EnemyBorderTest ../pdroms3/PDROMS3.ngp ../pdroms3/PDROMS3.map --report
java sim.tests.Pdroms3EnemyBorderTest ../pdroms3/PDROMS3_CC900.ngp ../pdroms3/PDROMS3_CC900.map --cc900 --report
```

The test seeds 3,519 identical border states across three enemy images and three
scroll positions. It reads emitted enemy sprite entries, compares them against
an independent per-pixel overlap oracle, and checks world coordinates remain
unchanged. LLVM has 1,665 geometric mismatches; CC900 has 1,533. The missing
132 states isolate the extra LLVM omission. `--report` is explicitly diagnostic
and does not claim a passing regression; without it mismatches are failures.
The SOD_IMG layout is 40 bytes in LLVM and 34 bytes in CC900; image width is
three, not two. The writer emits two columns of the three-column image.

Logs: `/tmp/pdroms3-border-{llvm,cc900}.log` and
`/tmp/ngpc-border-preopt/border.log`. The latter preserves an assembled
pre-optimizer ROM. The compiler lowering/assembly passes were not modified.

To restore CC900 behavior without game-source edits requires an explicit,
documented frontend compatibility strategy before LLVM optimization, backed
by byte-arithmetic tests. It must not silently change LLVM arithmetic semantics
or introduce a game-specific assembly pattern. Full hardware raster behavior
and natural gameplay timing remain unvalidated.

## Source-level fix (user-authorized)

Enemy rendering now uses signed 16-bit screen-space tile origins. World X is
converted to screen X before clipping; wrapped center Y=248..255 is explicitly
decoded as -8..-1. Each 8x8 tile is emitted exactly when its rectangle overlaps
the 160x152 viewport. Conversion back to unsigned coordinate bytes happens only
at SetSprite. This restores the missing lower row at center Y=0..7 and also
allows partially visible top/left tiles rather than reproducing CC900's partial
clipping limitations. Y=160..247 remains offscreen, not interpreted as negative.
Movement/world coordinates, tile/palette selection, sprite ordering and other
rendering categories are unchanged. No shared backend or compiler flags changed.

The border runner is now in the makefile test target. All 3,519 border states
pass at workspace O1 and isolated O3/no-inline. The trajectory regression now
checks every geometrically visible tile; its old wrapped-unsigned oracle could
incorrectly expect a sprite at world X=0 with scroll=96. All 960 trajectory checks,
palette, shooting, startup/ISR and 1,024 sprite API checks pass at both levels.

Baseline: `/tmp/ngpc-enemy-clipping-baseline`.
Logs: `/tmp/enemy-clipping-workspace-final.log`,
`/tmp/enemy-clipping-o3-final-tests.log`, `/tmp/enemy-clipping-interior-bench.log`.
The isolated O3 ROM is in `/tmp/ngpc-pdroms3-sprites-nmrycg35/src/pdroms3`.
The 36 unchanged interior renderer states have identical sprite/color memory,
modeled mean cycles 112,485.8 -> 112,273.0 (-0.19%). Border states now emit
additional intended tiles, so their increased workload is not a same-output
performance regression comparison. This is a visibility fix, not a cure for the
overall gameplay slowdown. Rebuilt workspace ROM: existing O1 settings preserved.
Physical clipping/raster behavior and a rebuilt CC900 ROM remain unvalidated.