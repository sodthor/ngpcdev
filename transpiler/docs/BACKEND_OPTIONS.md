# LLVM makefile backend options

All six `/home/i51314/ngpc/src/{mode7,SAMPLE_2,bomberman,mix,pdroms3,pdroms4}/makefile.llvm`
files take the transpiler/optimizer switches from the defaults built into the Java
backend (`System.getProperty("ngpc.<name>", "<default>")`); they declare no option
table. The only hook is `BACKEND_JAVA_FLAGS` (empty by default), which is passed to
both Java code-generation commands and recorded in `.llvm-flags`. Changing it or
the project makefile invalidates generated output on the next build.

Deviate from a default by passing the Java property:

```sh
make -C /home/i51314/ngpc/src/mode7 -f makefile.llvm \
  BACKEND_JAVA_FLAGS="-Dngpc.useBank3=true"
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm \
  BACKEND_JAVA_FLAGS="-Dngpc.wordBlockCopies=false -Dngpc.availablePointerReloads=false"
```

Direct runs (`java -cp ../transpiler Ir2Tlcs900 ...`, `AsmOptimizer ...`) use the
same defaults, so a standalone run matches a makefile build.

## Defaults (Java backend, identical for all six projects)

| Default | Properties (`ngpc.` prefix) |
| --- | --- |
| `false` | `useBank3`, `narrowRangeComparisons`, `loopAddressRecurrences`, `oldIndexBackedges`, `liveDerivedPointers` |
| `true` | `trustBiosWrappers`, `comparisonConjunctions`, `narrowIntegerExpressions`, `packedByteExpressions`, `availablePointerReloads`, `byteHomePacking`, `pointerRegions`, `smallBlockCopies`, `wordBlockCopies`, `availableStackReloads`, `symbolBaseStores`, `derivedPointerLifetimes`, `packedByteCleanup`, `mergeLoopContext`, `shareOccupiedBanks`, `coalescePhiBanks`, `allocatePhiBanks`, `loopPhiBanks`, `coalescePhiSpills`, `costGateAddressRecurrences` |

The defaults enable every option that is sound and useful on the six ROMs. The
table with purposes is in README.MD; `test_backend_options.py` checks that it
matches the Java sources.

`ngpc.compactStackAdjustments=true` enables final SP encoding selection. It keeps
earlier frame-analysis forms intact, requires dead arithmetic flags, and uses
`LDA` only when the resulting SP is proven to fit 24 bits. The LLVM generator
emits the standard NGPC C-stack entry contract; explicit SP writes and unknown
instructions invalidate inferred ranges. See `COMPACT_STACK_ADJUSTMENTS.md`.

## Evaluation of the options that stay off (all six ROMs, current backend)

Each option was built alone on top of the makefile defaults (clang-22, each
project's own OPT) and compared with the defaults.

| Option | Result | Decision |
| --- | --- | --- |
| `LIVE_DERIVED_POINTERS` | `.asm` byte-identical to defaults on all six ROMs | no effect, left off |
| `OLD_INDEX_BACKEDGES` | `.asm` byte-identical to defaults on all six ROMs | no effect, left off |
| `LOOP_ADDRESS_RECURRENCES` | translator crash on Bomberman, MIX and PDROMS4 (`register-only value %N is not resident in WA`) is **fixed**: a single-use `%p = inttoptr i32 %a to ptr` was classified register-only and its load was silently dropped (the pass introduces such pointers). With the fix all six ROMs build and the output is byte-identical to the defaults, because the cost gate rejects every candidate | no gain, left off |
| `NARROW_RANGE_COMPARISONS` | Bomberman 2 `cp xwa,xwa2` -> `cp wa,rwa2`; PDROMS3 2 compares narrowed (-2 bytes); MIX 16 lines worse (+8 bytes, extra `ld hl,wa`); MODE7/PDROMS4/SAMPLE_2 identical | no measurable gain, regresses MIX, left off |
| `USE_BANK3` | faster in the simulator (MODE7 identical-camera cycles -0.69%, 224/224 cameras faster; PDROMS3 `enemiesMove` -4.82% over 1000 randomized cases) but ROM grows on every project (+72 .. +1043 bytes, SAMPLE_2 +1.4%) | **not enabled**: the hardware guide (Hardware-Registers.md rule G8) reserves bank 3 for the system; the simulator cannot validate real BIOS/interrupt use of bank 3 |

`-Dngpc.useBank3=true` remains an explicit opt-in for users who accept that risk and
can confirm on hardware.

## Project settings

* PDROMS3 keeps `STRUCT_PADDING=true`, caps 16/7, and its Clang
  O3/sprite-inlining selection. Struct padding remains a PDROMS3-specific option.
* Each makefile keeps its own `OPT` (see README.MD).
* `ngpc.useBank3=false` remains the default everywhere; see BANK3_ALLOCATION.md
  before opting in.

Tests: `python3 -m unittest discover -s /home/i51314/ngpc/src/transpiler -p test_backend_options.py -v`.
They check that every property read by the Java sources is documented with the
same default, that the makefiles declare no option table and pass no `-Dngpc.*` by
default, that `BACKEND_JAVA_FLAGS` reaches both Java stages and the stamp, real
stamp writes/idempotence in temporary projects, and each project's OPT against the
README. Production ROMs and stamps are not rebuilt by these tests.

## Default-off guarded-cache experiments

`ngpc.guardedAddressReuse`, `ngpc.registerGuardedAddressReuse` and
`ngpc.borrowGuardedAddressHomes` are direct Java properties, not among the 25
backend switches above. The stack-cache candidate regressed measured curve-path cost;
register caching/borrowing has no demonstrated production enemiesMove match.
Do not enable these as validated performance defaults. See README.MD and
GUARDED_ADDRESS_REUSE.md / REGISTER_GUARDED_ADDRESS_REUSE.md for usage and limits.
The option tests also check these defaults against the Java sources.
