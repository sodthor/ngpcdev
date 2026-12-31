# Optional bank-3 allocation

The backend switches default inside the Java backend; the LLVM makefiles only
forward `BACKEND_JAVA_FLAGS` to both Java stages.
See [docs/BACKEND_OPTIONS.md](docs/BACKEND_OPTIONS.md) for the option table.

Pass `-Dngpc.useBank3=true` to **both** Java commands (`Ir2Tlcs900` and
`AsmOptimizer`), before the main class name. The default is `false`.
The six LLVM ROM makefiles forward it through `BACKEND_JAVA_FLAGS` and record it
in their rebuild stamps. For example:

```sh
make -C /home/i51314/ngpc/src/mode7 -f makefile.llvm BACKEND_JAVA_FLAGS=-Dngpc.useBank3=true
```

This extends alternate-bank allocation with BC3/DE3/HL3/WA3, without changing the
current-bank-zero ABI. See [docs/BANK3_ALLOCATION.md](docs/BANK3_ALLOCATION.md)
for preservation rules, regression coverage and the MODE7 performance regression.

# LLVM-to-TLCS-900/H Transpiler

Build Neo Geo Pocket Color ROMs from C using Clang, a Java LLVM-IR backend,
and the AS cross-assembler.

This is a project-oriented backend, not a complete implementation of LLVM IR
or a drop-in replacement for every cc900 feature. Existing ports include
MODE7, Bomberman, SAMPLE_2, MIX, PDROMS3, PDROMS4, and XENON.

The [optimizer genericity audit](docs/OPTIMIZER_GENERICITY.md) documents active
register-role patterns, target/ABI constraints, and historical MODE7-specific
windows deliberately excluded from production optimization.

## 1. Build pipeline

```text
C sources
   |
   | Clang: --target=arm-none-eabi -S -emit-llvm -DCLANG
   v
LLVM IR (.ll)
   |
   | Ir2Tlcs900
   v
TLCS-900/H assembly (.asm) + ROM constants (.inc)
   |
   | AsmOptimizer
   v
Optimized assembly
   |
   | AS assembler through Wine / build.bat
   v
Assembler output (.p) + symbol map (.map)
   |
   | P2BIN
   v
NGPC ROM (.ngp)
```

Clang's ARM target is used to obtain suitable 32-bit LLVM IR. No ARM machine
code is generated or executed. The Java backend emits TLCS-900/H assembly.

The LLVM build does not use cc900 to compile C.

## 2. Requirements

The existing makefiles are intended to run under Linux/WSL with:

- GNU Make.
- Clang: the makefiles default to `clang-22`; comments also document
  compatibility with `clang-18`.
- A modern JDK providing `java` and `javac`.
- Wine, for the Windows assembler and conversion tools.
- AS and P2BIN under `as/bin` at the repository root.
- Shared assembler includes under `src/asm`:
  `stddef96.inc`, `HARDWARE.INC`, and `SYSTEM.INC`.
- The project's existing headers, assets, build.bat, and build prerequisites.

Grouped targets in MODE7 and the PDROMS builds require GNU Make 4.3 or newer.

Run builds from the game directory, not from the transpiler directory.

## 3. Quick start

For MODE7:

```sh
cd src/mode7
make -f makefile.llvm
```

Other existing ports:

```sh
cd src/bomberman
make -f makefile.llvm
```

```sh
cd src/SAMPLE_2
make -f makefile.llvm
```

```sh
cd src/mix
make -f makefile.llvm
```

Output ROM names:

| Project directory | Default ROM |
| --- | --- |
| mode7 | MODE7.ngp |
| bomberman | BOMBERMAN.ngp |
| SAMPLE_2 | SAMPLE.ngp |
| mix | MIX.ngp |
| pdroms3 | PDROMS3.ngp |
| pdroms4 | PDROMS401.ngp |
| xenon | XENON.ngp |

Missing or outdated backend classes are compiled automatically by the
makefiles.

### Select Clang and its optimization level

```sh
make -f makefile.llvm CC=clang-18
make -f makefile.llvm CC=clang-22 OPT=-O2
```

Current project defaults:

| Project | CC | OPT |
| --- | --- | --- |
| MODE7 | clang-22 | -O3 |
| Bomberman | clang-22 | -O3 -DSET_SPRITE_INLINE |
| SAMPLE_2 | clang-22 | -O1 |
| MIX | clang-22 | -O1 |
| PDROMS3 | clang-22 | -O3 -DSET_SPRITE_INLINE |
| PDROMS4 | clang-22 | -O3 |
| XENON | clang-22 | -O3 |

The makefiles track changes to `CC` and `OPT` in `.llvm-flags`, causing the
LLVM IR to be rebuilt when those settings change.

PDROMS3 also records its extra Clang flags, BIOS-wrapper setting and backend
optimization switches in that stamp. A changed backend switch triggers
regeneration, rather than silently retaining assembly from different settings.

A higher Clang optimization level does not necessarily produce faster
TLCS-900/H code. Preserve the project's default unless testing a change.

## 4. makefile.llvm variables and targets

All six normal LLVM build paths now use Java backend helpers, with no Python
compilation steps. MODE7 affine range-check versioning runs generically inside
`LoopRegisterAllocator`; PDROMS3 padding metadata uses `StructPaddingConfig`. The Make-exposed isolated validation targets
also use Java drivers. See [Java build preparation](docs/JAVA_BUILD_PREPARATION.md)
for commands, parity checks, dependencies and remaining external tools.

### PDROMS3 recommended build

```sh
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm validate-sprite-emission
```

The default is **O3 with `SET_SPRITE_INLINE` and ordinary Clang inlining**.
The measured generic winners are the defaults of the Java backend, so the
makefiles pass nothing to the Java stages.

Backend switches are Java system properties with the defaults below,
shared by every project and by direct `Ir2Tlcs900` / `AsmOptimizer` runs. To
deviate, pass `-Dngpc.<name>=<value>` through `BACKEND_JAVA_FLAGS`; Make forwards
it to both stages and records it in `.llvm-flags`. (Properties go before the
Java main class when invoking Java directly.)

| Java property (`-D`) | Default | Purpose |
| --- | --- | --- |
| `ngpc.useBank3` | `false` | Optional bank-3 allocation; preservation checks apply. |
| `ngpc.registerParameters` | `true` | Destination-guided parameter layouts in XWA/XHL and proven dead-at-call BC/DE lanes, with verified local branches and optional preserved argument homes; opt out with `-Dngpc.registerParameters=false`; see [BACKEND_OPTIONS.md](docs/BACKEND_OPTIONS.md#experimental-register-parameters). |
| `ngpc.inlineSmallFunctions` | `true` | Late size-bounded inlining of straight-line functions with up to three direct call sites, balanced stacks and verified stack rebasing; see [BACKEND_OPTIONS.md](docs/BACKEND_OPTIONS.md#small-function-inlining). |
| `ngpc.trustBiosWrappers` | `true` | Trusted project BIOS-wrapper contracts. |
| `ngpc.comparisonConjunctions` | `true` | Supported single-use comparison conjunction lowering. |
| `ngpc.narrowIntegerExpressions` | `true` | Interval-proven closed integer-expression narrowing. |
| `ngpc.narrowRangeComparisons` | `false` | Optional range-comparison narrowing. |
| `ngpc.packedByteExpressions` | `true` | Packed-byte expression selection. |
| `ngpc.availablePointerReloads` | `true` | Proven private-pointer reload elimination, including alias-write barriers. |
| `ngpc.byteHomePacking` | `true` | Pack independent byte homes and release pointer registers. |
| `ngpc.pointerRegions` | `true` | Local pointer caching with dead-register or saved-register allocation. |
| `ngpc.loopAddressRecurrences` | `false` | Experimental address induction with cost admission. |
| `ngpc.oldIndexBackedges` | `false` | Optional old-index copy/backedge folding. |
| `ngpc.liveDerivedPointers` | `false` | Experimental live derived-pointer handling. |
| `ngpc.smallBlockCopies` | `true` | Nonvolatile constant 6–32-byte memcpy lowering. |
| `ngpc.wordBlockCopies` | `true` | Use LDIRW for even small-copy lengths, BC = bytes/2. |
| `ngpc.availableStackReloads` | `true` | Remove proven repeated private-stack reads. |
| `ngpc.compactStackAdjustments` | `true` | Final flag-safe SP encoding selection: INC/DEC for small adjustments, LDA only with a proven 24-bit result. |
| `ngpc.forwardStackStores` | `true` | Forward a private-stack store to a later straight-line reload through a free register. |
| `ngpc.rotateLoopBackedges` | `true` | Turn `jr cc, exit; jr head` loop latches into one taken conditional back edge. |
| `ngpc.comparisonChains` | `true` | Lower AND/OR trees of three or more single-use comparisons as compare-and-branch chains. |
| `ngpc.sinkConstantGeps` | `true` | Sink single-use constant-offset GEPs (and constant-base GEPs whose index stays live) to their load/store so they need no home. |
| `ngpc.selectConditionalOp` | `true` | Rewrite `select c, x, (x op K)` (op = or/xor/add) as `x op (select c, 0, K)` so neither arm needs a home across the branch. |
| `ngpc.callerDeadSaves` | `true` | Drop a callee save when the function is only called directly and the register is dead after every call site (needs readable `include` files). |
| `ngpc.byteResidentAlu` | `true` | Use 8-bit register/stack ALU operands instead of 16-bit HL round trips for byte ops. |
| `ngpc.packedShiftedBytes` | `true` | Select byte lanes for `(X << 8) or (Y & 255)` word packing. |
| `ngpc.packedByteLaneLoads` | `true` | Load packed high/low bytes directly instead of through H. |
| `ngpc.displacementFolding` | `true` | Fold a dead pointer's `add`/`inc`/`dec` into the following access displacement. |
| `ngpc.repeatedRegisterCopies` | `true` | Late removal of repeated register copies, including bank registers. |
| `ngpc.separatedCompareOperands` | `true` | Compare directly against stack operands loaded only for the compare. |
| `ngpc.lateDerivedTemporaries` | `true` | Late derived-pointer temporary folding, admitting bank-register bases. |
| `ngpc.loopFlagPaths` | `true` | Allocated-loop flag/scratch liveness across byte counters, back edges and void-return exits. |
| `ngpc.symbolBaseStores` | `true` | Available symbolic-base and relative-offset stores. |
| `ngpc.derivedPointerLifetimes` | `true` | Lifetime-aware private derived-pointer cleanup. |
| `ngpc.packedByteCleanup` | `true` | Late packed-byte cleanup. |
| `ngpc.mergeLoopContext` | `true` | Merge supported loop register contexts. |
| `ngpc.shareOccupiedBanks` | `true` | Proven sharing of occupied bank homes. |
| `ngpc.coalescePhiBanks` | `true` | Coalesce compatible PHI bank homes. |
| `ngpc.allocatePhiBanks` | `true` | Allocate eligible PHI values to bank homes. |
| `ngpc.loopPhiBanks` | `true` | Eligible loop PHI bank residency. |
| `ngpc.coalescePhiSpills` | `true` | Coalesce proven compatible PHI spill slots. |
| `ngpc.costGateAddressRecurrences` | `true` | Reject recurrence proposals with losing modeled cost. |

Other PDROMS3 build variables:

| Make variable | Default | Purpose |
| --- | --- | --- |
| `EXTRA_CFLAGS` | empty | Extra Clang flags, e.g. `-fno-inline` in isolated direct-call fixtures. |
| `STRUCT_PADDING` | `true` | Opt-in backend layout experiment, currently selected by this project. |
| `STRUCT_PADDING_MAX_SIZE` | `16` | Maximum final padded record size. |
| `STRUCT_PADDING_MAX_BYTES` | `7` | Maximum added padding bytes per record. |

`OPT=-O3 -DSET_SPRITE_INLINE` activates the project's sprite macro. The spelling
has **no trailing underscore**; `SET_SPRITE_INLINE_` does not activate it.
Overriding `OPT=-O3` removes that macro from the build.

For a differential build, override individual switches, for example:

```sh
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm \
  BACKEND_JAVA_FLAGS="-Dngpc.packedByteExpressions=false"
```

Direct Java invocations (`Ir2Tlcs900`, `AsmOptimizer`) use the same defaults
without any `-Dngpc.*` property, so a standalone run matches a makefile build.
Pass `-Dngpc.<name>=false` (or `=true` for the opt-in ones) only to deviate.
See [PDROMS LLVM builds](docs/PDROMS_LLVM_BUILD.md) for build details.

### Current PDROMS3 measurements and limits

**Historical backward-scroll regression:** private-pointer reload elimination
was reported to corrupt scroll-plane tiles.
A missing second-operand register-write barrier for shifts/SCC has been fixed
and regression tests added. Corrected-enabled/disabled simulator ROMs pass 64
backward-scroll cases and 96 fillLine differential cases; the gameplay suite
also passes. The corrected pass is enabled by default (`ngpc.availablePointerReloads`).
Hardware backward scrolling remains unverified; simulator validation is not a
hardware guarantee.

Experimental [byte-home packing](docs/BYTE_HOME_PACKING.md) can pack independent
byte values into one ordinary pair and cache private pointers in the released
register. It is enabled by default (`ngpc.byteHomePacking`): branch-local register saves
plus removal of the redundant original pair save improve enemy compaction
1.70% in matched seeded simulator candidates and save 38 modeled cycles on
non-compacting calls in those historical fixtures. Other project defaults vary.

Experimental [local pointer registers](docs/POINTER_REGIONS.md) extend this to
dead-register-first allocation and profitable borrowing of live registers with
nested local saves. It is enabled by default (`ngpc.pointerRegions`); matched enemy compaction
improves 1.30% and the candidate private frame shrinks from 40 to 32 bytes.
Derived pointer-temporary folding now removes repeated source/destination
spills within that copy region using the existing bases; a subsequent matched
compaction differential improves 16.29%, with no further frame shrink.

[Loop pointer homes and field-offset folding](docs/LOOP_POINTER_HOMES.md) let
loop-accessed GEP pointers own callee-saved registers, fold constant field offsets
into `(xR+d)` operands, schedule comparisons next to their branch/select and branch
directly on materialized conditions. Always on; PDROMS3 `enemiesMove` -14.5%.

[Private-stack reload availability](docs/AVAILABLE_STACK_RELOADS.md) now removes
repeated reads into unchanged register lanes across disjoint private stores.
It runs last, is enabled by default, and excludes arbitrary pointer/global/MMIO
and incoming-argument loads.

[Symbolic-base store reuse](docs/SYMBOL_BASE_STORES.md) reuses an available
address for absolute stores and folds dead flag-neutral address increments into
relative offsets, including initialization store runs.

[Small block copies](docs/SMALL_BLOCK_COPIES.md) preserve nonvolatile constant
LLVM memcpy operations of 6–32 bytes and lower them to balanced `LDIRB` regions
instead of expanding them into scalar pointer temporaries. Even byte counts
use `LDIRW` with half the count.

[Struct-padding experiment](docs/STRUCT_PADDING_EXPERIMENT.md) compares isolated
SHOOT 6→8 and ENEMY 10→16 layouts with explicit layout-aware test fixtures;
PDROMS3 currently selects `STRUCT_PADDING=true`; other projects do not expose
this layout experiment. `STRUCT_PADDING_MAX_SIZE=16` and `STRUCT_PADDING_MAX_BYTES=7` cap the
final record size and additional bytes respectively.

Current numbers (2026-12-10, default backend options, `PDROMS3.ngp` against the
rebuilt `PDROMS3_CC900.ngp`/`.map` in the project). The CC900 ROM is the project's
`makefile` O3 build without sprite inlining and without struct padding (ENEMY=10,
SHOOT=6 bytes); LLVM is built with `-O3 -DSET_SPRITE_INLINE` and ENEMY=16, SHOOT=8
padding. This compares the two selected production builds, not identical layout
options.

| ROM | Bytes |
| --- | ---: |
| `PDROMS3_CC900.ngp` | 1,496,153 |
| `PDROMS3.ngp` (LLVM) | 1,426,483 (-4.66%) |

`Pdroms3CodegenBench` (36 interior states and all 1,280 sprite/color bytes identical):

| Mean renderer metric | CC900 O3 | LLVM recommended build |
| --- | ---: | ---: |
| Modeled cycles | 58,410.2 | 50,970.7 (-12.74%) |
| Instructions | 2,590.4 | 2,251.3 (-13.09%) |
| Stack bytes read | 1,046.3 | 617.1 (-41.02%) |
| Stack bytes written | 505.3 | 542.6 (+7.39%) |
| Instruction bytes fetched | 7,308.2 | 6,420.2 (-12.15%) |

`Pdroms3EnemiesMoveBench bench` (18 scenarios of 1/4/8 enemies; total
289,325 -> 283,429 cycles, **-2.04%**):

| Enemies | Straight | Curve | Curve, all fire | Waiting | First removed |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | +20.4% | +9.1% | +3.6% | +6.8% | -1.8% |
| 4 | +3.8% | -3.9% | -2.2% | -11.7% | +7.7% |
| 8 | +0.5% | -6.4% | -3.2% | -15.4% | +8.2% |

Remaining gaps are one-enemy calls (13-register prologue/epilogue) and the
compaction path (padded 16-byte record copy).

`Pdroms3LoadDiagnostic -Dngpc.fullFrame=true`, twelve shots per bank, all six work
stages (per-stage state equality passes for every case). "Work" includes VBL
handler cycles:

| Enemies | CC900 work | LLVM work | Change | VBLs CC900 / LLVM |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 161,833 | 160,277 | -0.96% | 2 / 2 |
| 4 | 222,466 | 188,677 | -15.19% | 3 / 2 |
| 5 | 241,572 | 197,828 | -18.11% | 3 / 2 |
| 8 | 287,558 | 213,964 | -25.59% | 3 / 3 |

The savings come from `shootsMove` (-27% to -39%) and `showSprites` (-6% to -10%).
`playerMove`, `bonusMove` and `scrollLevel` are slower in relative terms (for
example `playerMove` 576 -> 1,815 cycles) but cost under 4,000 cycles per call;
they have not been investigated. Use matching ROM/map pairs and record flags; do
not substitute the discarded, output-mismatching CC900 inline experiment as a
valid baseline.

These are simulator-modeled costs, not physical hardware timing. The six-stage
deadline diagnostic models VBL dispatch and a final wait, but not exact polling,
audio/timer behavior or every firing/explosion-heavy scenario. General loop
pointer residency is still experimental: tested unguarded recurrences regressed,
and the cost guard rejects them in the current PDROMS3 build (`ngpc.loopAddressRecurrences`
stays off by default).

Implementation and validation notes:

- [Comparison conjunctions](docs/COMPARISON_CONJUNCTIONS.md)
- [Closed integer narrowing](docs/CLOSED_INTEGER_NARROWING.md)
- [Available pointer reloads](docs/AVAILABLE_POINTER_RELOADS.md)
- [Packed expressions and frame diagnostics](docs/PACKED_EXPRESSIONS_AND_FRAME_DIAGNOSTIC.md)
- [Address recurrence cost admission](docs/ADDRESS_RECURRENCE_COST_GATE.md)

### Recent generic ASM passes (no extra Make switch)

These passes run through `AsmOptimizer`; their safety proofs remain mandatory:

- [Movement cleanup](docs/MOVEMENT_CLEANUP.md): proven unread call-frame stores,
  register-bound counter-copy forwarding and ordinary comparison-source folding.
  Current measured enemiesMove gains are small (0.41% curve, 0.55% all-fire).
  Final-only pointer reload cleanup adds a further 0.86% curve improvement,
  retaining the existing straight-movement folds; it uses `AVAILABLE_POINTER_RELOADS`.

- [Stack-base derived pointers](docs/STACK_BASE_DERIVED_POINTERS.md), including
  initial base-relative memory access and dead INC removal.
- [Separated stack-byte copies](docs/SEPARATED_BYTE_COPIES.md), which unblock
  pointer cleanup and the existing high-byte word-OR fold.
- [Comparison boolean branches](docs/COMPARISON_BOOLEAN_BRANCHES.md), separate
  from LLVM-IR `COMPARISON_CONJUNCTIONS` lowering.
- [Register-indexed symbolic address reuse](docs/REGISTER_INDEXED_ADDRESS_REUSE.md).
  Conservative reuse has no additional demonstrated production enemiesMove match.
- [Six-ROM build/simulator validation](docs/SIX_ROM_ASM_VALIDATION.md). This records
  a particular snapshot, not validation of every subsequent opt-in experiment.

### Guarded-cache experiments (default-off Java properties)

These are **not** among the 25 backend switches above or recommended defaults. They
remain experimental; successful correctness fixtures do not establish speedups.

| Java property | Default | Status |
| --- | --- | --- |
| `ngpc.guardedAddressReuse` | `false` | Stack key/address cache; matched curve path regressed 1.90%, rejected as a default optimization. |
| `ngpc.registerGuardedAddressReuse` | `false` | Register key/address cache; no production enemiesMove match has been demonstrated. |
| `ngpc.borrowGuardedAddressHomes` | `false` | Optional saved register homes; requires register-guard option and complete lane/stack proofs. Still no demonstrated production match. |

For a standalone ASM experiment (writes only the requested scratch output):

```sh
java -Dngpc.registerGuardedAddressReuse=true -Dngpc.borrowGuardedAddressHomes=true \
  -cp /home/i51314/ngpc/src/transpiler AsmOptimizer \
  /tmp/candidate-input.asm /tmp/candidate-output.asm
```

This direct invocation does not inherit project `BACKEND_JAVA_FLAGS`; supply
any other selected properties explicitly. Do not replace the Make flag block
just to enable these experiments. See [stack guarded reuse](docs/GUARDED_ADDRESS_REUSE.md)
and [register guarded reuse/borrowing](docs/REGISTER_GUARDED_ADDRESS_REUSE.md).

### Variables

| Variable | Purpose |
| --- | --- |
| `NAME` | Output basename, such as MODE7 or BOMBERMAN. |
| `CC` | Clang executable. Override on the make command line. |
| `OPT` | Clang optimization options; normally a single `-O` level. |
| `LL` | LLVM IR inputs corresponding to the project's C translation units. |

When adding a C translation unit, add its `.ll` output to `LL`. Preserve
subdirectory names, as the Bomberman and MIX makefiles do.

These makefiles do not expose a general `CFLAGS`, `LDFLAGS`, or
`TRANSPILER_FLAGS` interface. Additional include directories, defines, or
backend options must use the relevant recipe or explicitly exposed variables.
PDROMS3 exposes `EXTRA_CFLAGS`; all six projects forward the 25 backend switches
through `BACKEND_JAVA_FLAGS`.

### Targets

| Target | Purpose |
| --- | --- |
| `all` | Default build, including the project's declared prerequisites and ROM. |
| `clean` | Remove the generated files listed by that project's clean recipe. |
| `bench` | MODE7: run the default ROM's motion benchmark with renderer verification. |
| `validate` | MODE7: isolated differential rendering validation (`JavaRomValidation mode7`). |
| `validate-optimizer` | MIX: isolated preopt/optimized gameplay validation. |
| `validate-sprite-emission` | PDROMS3: isolated direct-call gameplay/sprite validation. |
| `test` | PDROMS3/PDROMS4: declared startup/ISR and project-specific checks. |

The clean recipes differ between projects; do not assume they remove every
generated map, include, listing, or diagnostic file.

## 5. Flags used by the build

### Clang

A representative compilation is:

```sh
clang-22 --target=arm-none-eabi -S -O3 -Wall -emit-llvm \
  -DCLANG main.c -o main.ll
```

| Flag | Meaning |
| --- | --- |
| `--target=arm-none-eabi` | Select the frontend's 32-bit target/data layout. This is not the final machine-code target. |
| `-S` | Produce textual output rather than an object file. |
| `-emit-llvm` | With `-S`, produce textual LLVM IR. |
| `-O1`, `-O2`, `-O3` | Select Clang's optimization level before translation. |
| `-Wall` | Enable common C diagnostics. Review warnings when porting legacy sources. |
| `-DCLANG` | Enable the source compatibility branches used by these ports. |
| `-I.` | Search the current project directory for headers; used by Bomberman and MIX. |
| `-Imusix` | Add MIX's music-header directory. |
| `-fno-builtin-strlen` | MIX: prevent Clang from treating the project's strlen as its standard builtin. |
| `-o FILE` | Select the output path, particularly for sources in subdirectories. |

`-DCLANG` is a project compatibility define, not a Clang target-selection flag.

### Ir2Tlcs900

```sh
java -cp ../transpiler Ir2Tlcs900 main.ll library.ll \
  -o GAME.asm --data-output GAME.inc
```

| Argument | Meaning |
| --- | --- |
| `file1.ll file2.ll ...` | LLVM modules to translate together. |
| `-o FILE` | Write assembly to FILE; otherwise assembly is printed to stdout. |
| `--data-output FILE` | Write ROM constants to a separate include referenced by the assembly. Without it, constants remain inline. |
| `--experimental-register-allocation FUNCTION` | Enable the experimental loop allocator for a named C function. Repeat for multiple functions. |
| `--shorten-jumps-from-warnings ASM LOG` | Separate maintenance mode: rewrite eligible jumps using assembler warnings, update ASM, and print the number changed. |

Important: the translator also discovers additional `.ll` files in the
directory of the first input. It does not recursively discover subdirectories.
Keep stale or unrelated `.ll` files out of that directory, and explicitly list
subdirectory inputs.

### AsmOptimizer

```sh
java -cp ../transpiler AsmOptimizer GAME.asm -v \
  --pre-opt-output GAME.preopt.asm
```

| Argument | Meaning |
| --- | --- |
| `input.asm` | Assembly to optimize. |
| `output.asm` | Optional separate output; otherwise the input is overwritten. |
| `-v` | Print optimization statistics to stderr. |
| `--dry-run` | Run analysis and print statistics without writing files. |
| `--pre-opt-output FILE` | Save the input before standalone optimizer passes; ignored in dry-run mode. |

The pre-optimization snapshot is the input to the standalone optimizer.
The translator has already performed its own optimizations.

### AS and P2BIN

The project build.bat files use commands equivalent to:

```bat
..\..\as\bin\asl -i ..\asm -g map GAME.asm
..\..\as\bin\p2bin -r $-$ GAME.p GAME.ngp
```

Bomberman and MIX additionally use AS's `-U`.

| Flag | Meaning |
| --- | --- |
| AS `-i ..\asm` | Add the shared assembler include directory. |
| AS `-g map` | Generate the symbol map used by diagnostics and simulator tests. |
| AS `-U` | Enable case-sensitive symbols. Preserve this for projects that require it. |
| P2BIN `-r $-$` | Convert the assembler output using its occupied address range. |

The make recipe assembles, reads the assembler warnings, shortens eligible
jumps, and repeats until no further changes are reported. Keep this loop when
adapting a makefile; a single manual assembler invocation is not equivalent.

## 6. Adapting original cc900 C sources

Most ordinary C gameplay and rendering code can remain shared. The main
changes concern compiler extensions, inline assembly, types, interrupts, and
library declarations.

Keep cc900-specific behavior under conditional compilation rather than
replacing it globally.

### 6.1 Compiler compatibility definitions

Existing ports put these definitions in ngpc.h:

```c
#ifdef CLANG
#define __interrupt
#define __ASM __asm
#endif
```

This lets Clang parse sources using cc900's interrupt spelling and assembly
macro. It does not make Clang understand TLCS-900/H registers or instructions.

Keep these compatibility definitions visible before declarations using them.

### 6.2 Audit integer and pointer assumptions

For the Clang target used here:

- char is 8 bits.
- short is 16 bits.
- int and long are 32 bits.
- Pointers are 32 bits.

cc900 uses a 16-bit int. Its pointer representation also depends on the
compiler's memory model and near/far qualifiers.

Prefer explicit project types such as u8, u16, u32, s16, and s32 where width
matters. Audit:

- sizeof(int), structures, and serialized data.
- Integer promotions, overflow, shifts, and signedness.
- Pointer-to-integer conversions.
- Inline-assembly argument offsets.
- Shared C/assembly data layouts.

Do not assume that Clang and cc900 give every C expression identical semantics.
The backend includes compatibility lowering, but explicit widths are still
important.

If the original code uses __far or an NGP_FAR abstraction, provide a
Clang-compatible conditional definition. The current LLVM path uses 32-bit
pointers; it does not use cc900's near-pointer representation.

### 6.3 Preserve volatile hardware access

Hardware registers, polling locations, and values modified by interrupts
must retain appropriate volatile declarations:

```c
#define JOYPAD (*(volatile u8 *)0x6f82)

extern volatile u8 VBCounter;
```

Without volatile, Clang may remove, combine, or move accesses, or turn a
polling loop into a loop that never rereads memory.

### 6.4 Convert inline-assembly syntax where necessary

Assembly strings are passed through to AS. Clang does not assemble them.

Existing ports use conditional branches for assembler-specific hexadecimal
notation:

```c
#ifdef CLANG
__asm("ld xix,0fffe00h");
#else
__asm("ld xix,0xfffe00");
#endif
```

Use a leading zero when an AS hexadecimal literal would otherwise begin with
a letter, for example `0f7h`.

Also review raw `db` byte lists, EQU definitions, and symbol names.

The generated assembly already includes stddef96.inc, HARDWARE.INC, and
SYSTEM.INC. Avoid redefining their hardware or BIOS symbols inside the
Clang path. Existing hicolor, movie-player, and flash sources demonstrate
these conditional exclusions.

### 6.5 Replace cc900 register pseudo-variables

Clang does not understand cc900 expressions such as:

```c
return __L;
return __HL;
return __XHL;
```

Prefer a normal C implementation where possible. For example, the ports
replace the hand-written Multiply32bit implementation with C multiplication
under CLANG.

For a deliberately assembly-only wrapper, the existing linkkit code moves the
result into the required return register, executes an explicit assembly `ret`,
and supplies an unreachable C return to satisfy the frontend.

That technique is for assembly-owned functions, not arbitrary mixed C/assembly
functions.

### 6.6 Respect raw-assembly and mixed-function boundaries

The backend recognizes a narrow assembly-only function pattern and suppresses
its normal frame and parameter-spill code. This supports existing routines
that read arguments directly at entry-relative `(xsp+N)` offsets.

Adding C arithmetic, loads, stores, branches, or calls can make the function
a normal translated function with a stack frame.

Therefore:

- Do not assume entry-relative stack offsets remain valid in mixed functions.
- Do not put an early assembly `ret` into a framed C function.
- Treat raw assembly as responsible for its register and stack discipline.
- Reinspect generated assembly after changing an assembly wrapper.

The supported pattern is not a general GCC-style extended-assembly interface
with arbitrary operands, outputs, and clobbers.

### 6.7 Interrupt handlers need special attention

Defining __interrupt as empty only makes the source parse.

The current backend identifies translated interrupt handlers by a
case-insensitive `interrupt` substring in the function name.

A C handler named `myVBLInterrupt` is recognized. A differently named handler
does not become an ISR merely because the original source used __interrupt.

For normal translated C handlers, use an appropriate name and verify that the
generated function saves/restores the necessary state and returns with `reti`.

Some existing handlers, such as MODE7's myHBL Clang branch, are raw assembly
with an explicit `reti`. Preserve that distinction: an explicit `reti` is not
a substitute for restoring a generated C frame.

Always inspect and test interrupt changes.

### 6.8 Declare project library functions correctly

Clang needs declarations matching the definitions and call sites.

Review legacy functions named memcpy, memset, strlen, and similar standard
library names. Existing projects sometimes use nonstandard signatures and
provide their own implementations.

MIX adds Clang-only declarations/implementations and uses
`-fno-builtin-strlen`. SAMPLE_2 supplies a hand-written memcpy.

Do not blindly add hosted system headers: they may declare incompatible
signatures or introduce assumptions unsuitable for this ROM environment.

Resolve compiler warnings rather than hiding conflicting declarations.

### 6.9 Preserve compatibility with cc900

If both toolchains must remain usable:

- Keep the existing cc900 build scripts.
- Use CLANG branches for frontend/assembler differences.
- Retain C syntax accepted by the original compiler in shared code.
- Rebuild both versions after changing shared interfaces or layouts.
- Compare behavior, not just whether both versions compile.

## 7. Assembly interface

The backend follows a CC900-style __cdecl stack interface:

- Arguments are pushed right-to-left.
- Each argument occupies at least two bytes.
- A far call leaves a four-byte return address.
- At raw function entry, the first argument starts at `(xsp+4)`.
- The caller removes arguments after the call.

Return registers:

| Result | Register |
| --- | --- |
| u8 / s8 | L |
| u16 / s16 | HL |
| u32 / s32 / pointer | XHL |

A raw wrapper taking a pointer followed by a u16 therefore finds the pointer
at `(xsp+4)` and the u16 at `(xsp+8)`.

Do not generalize these offsets to arbitrary original cc900 memory models or
to functions after a generated prologue.

BIOS wrappers must also preserve the required status/register-bank state.
See the existing linkkit wrappers for examples.

## 8. Experimental register allocation

The current makefiles use automatic register-allocation selection through
`--auto-register-allocation`. They do not expose the historical MODE7
`allocated` / `bench-allocated` targets. To test explicitly selected supported
functions, use an isolated translator invocation with a separate output name:

```sh
java -cp ../transpiler Ir2Tlcs900 main.ll library.ll \
  --experimental-register-allocation firstFunction \
  --experimental-register-allocation secondFunction \
  -o GAME_ALLOCATED.asm --data-output GAME_ALLOCATED.inc
```

Use C function names without the assembler's leading underscore.

A missing or unsupported selected function is an error, not a silent fallback.

The allocator currently supports a restricted closed-natural-loop subset.
Restrictions include calls inside the region, volatile/atomic accesses,
variable shifts, signed comparisons, unsupported pointer forms, and SSA
values escaping the region. ISR and raw-assembly functions are not supported.

Selected functions carry named protection fences. Legacy passes stay outside
them; explicitly dispatched generic global passes can run inside supported
fenced functions under their own safety proofs (see the genericity audit).
Do not remove the markers or fences.

The allocator is opt-in because support is incomplete and performance is
function-dependent. Some tested functions become faster; others become slower.
Passing correctness tests does not guarantee a performance improvement.

## 9. Validation

### Compile the backend and simulator

From src/transpiler:

```sh
classes=/tmp/ngpc-transpiler-classes
mkdir -p "$classes"
javac -d "$classes" *.java sim/*.java sim/tests/*.java \
  sim/mode7/*.java sim/bomberman/*.java sim/sample2/*.java
```

This produces an independent class directory rather than relying on existing
.class files next to the sources.

### Run compiler regression tests

From the same directory:

```sh
java -cp "$classes" Ir2Tlcs900CorrectnessTest
java -cp "$classes" AsmOptimizerGenericTest
java -cp "$classes" AsmOptimizerAddressTest
java -cp "$classes" AsmOptimizerDeadSpillTest
java -cp "$classes" AsmOptimizerColorBitTest
java -cp "$classes" AsmOptimizerPhiAccumulatorTest
```

Focused allocator tests:

```sh
java -cp "$classes" Ir2Tlcs900CorrectnessTest --allocator-only
```

Assembled correctness tests additionally require Clang, Wine, and AS/P2BIN.

### Verify a ROM

Use a ROM and map from the same completed build. For MODE7, from
src/transpiler:

```sh
java -cp "$classes" sim.mode7.Mode7GraphicsTest \
  ../mode7/MODE7.ngp ../mode7/MODE7.map

java -cp "$classes" sim.tests.IsrRegisterPreservationTest \
  ../mode7/MODE7.ngp ../mode7/MODE7.map

java -cp "$classes" sim.mode7.Mode7MotionBench \
  ../mode7/MODE7.ngp ../mode7/MODE7.map --verify
```

### PDROMS3 renderer and high-load checks

The recommended inline ROM may omit standalone API symbols required by older
direct-call tests. Use `validate-sprite-emission` to build and test an isolated
O3/no-inline fixture without replacing the production ROM.

For exact ROM/map comparisons, from `/home/i51314/ngpc/src/transpiler`:

```sh
java -cp "$classes" sim.tests.Pdroms3CodegenBench \
  /absolute/path/to/baseline.ngp /absolute/path/to/baseline.map \
  /home/i51314/ngpc/src/pdroms3/PDROMS3.ngp \
  /home/i51314/ngpc/src/pdroms3/PDROMS3.map

java -cp "$classes" sim.tests.Pdroms3LoadDiagnostic \
  /absolute/path/to/baseline.ngp /absolute/path/to/baseline.map \
  /home/i51314/ngpc/src/pdroms3/PDROMS3.ngp \
  /home/i51314/ngpc/src/pdroms3/PDROMS3.map
```

Replace the baseline paths with an output-correct ROM/map pair. The renderer
benchmark requires output equivalence; the load diagnostic checks seeded
projectile/enemy/render stages at up to sixteen shots per bank. Add
`-Dngpc.fullFrame=true` **before the class name** to execute all six work stages
and model periodic VBL interrupts and the final wait. These seeded diagnostics
do not cover all gameplay paths or establish hardware FPS.

The simulator also includes Bomberman, SAMPLE_2, MIX and PDROMS4-specific checks.
XENON has a lock-step comparison against its cc900 ROM; see
[docs/XENON_LLVM_BUILD.md](docs/XENON_LLVM_BUILD.md).

Simulator cycle counts are comparative estimates, not guaranteed hardware
timings. Validate timing-sensitive graphics, interrupts, audio, and link
behavior on hardware where possible.

## 10. Troubleshooting checklist

- **Clang rejects cc900 keywords:** check -DCLANG and compatibility definitions.
- **Unknown __L/__HL/__XHL:** replace register pseudo-variable returns.
- **Duplicate assembler symbols:** check definitions already supplied by includes.
- **Incorrect inline-assembly constants:** check AS syntax in the CLANG branch.
- **Incorrect assembly argument values:** check argument widths and whether a
  generated frame changed XSP.
- **Interrupt corruption:** check handler naming, register preservation, and reti.
- **Polling loop hangs:** check volatile and the hardware/simulator behavior.
- **Unexpected extra code or duplicate modules:** remove stale .ll inputs.
- **Code-size or speed regression:** compare both Clang optimization levels and
  complete backend pipelines; do not assume -O3 or the allocator always wins.
- **ROM/map disagreement:** wait for the build to finish and use matching outputs.
