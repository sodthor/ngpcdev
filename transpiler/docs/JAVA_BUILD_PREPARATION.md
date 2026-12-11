# Java-only build preparation and validation drivers

Normal LLVM compilation no longer invokes Python in any of the six projects.
Clang and GNU Make remain required (the Java assembler `Tlcs900Assembler` replaced Wine/`asl`;
see TLCS900_ASSEMBLER.md): “Java-only”
refers to backend processing/build-helper scripts, not replacing the C frontend.
Game C sources, backend switches, padding defaults and MODE7 specialization
admission are unchanged.

## Replacements

| Previous helper | Java implementation | Make integration |
| --- | --- | --- |
| mode7_group_bounds.py | Mode7GroupBounds | MODE7 assembly generation, MODE7_GROUP_BOUNDS=1 |
| struct_padding_config.py | StructPaddingConfig | PDROMS3 stride metadata before ASM optimization |
| validate_mode7_group_bounds.py | JavaRomValidation mode7 | validate-group-bounds |
| validate_pdroms3_sprites.py | JavaRomValidation sprites | validate-sprite-emission |
| validate_mix.py | JavaRomValidation mix | validate-optimizer |

Both preparation classes have explicit Java compilation dependencies in their
project makefiles. MODE7 retains the exact normalized fixture-identity gate,
ABI/fence requirements, external-entry checks, label collision checks and
eight-window admission. It is project-specific, not a generic optimizer rule.
StructPaddingConfig retains limit validation, the same power-of-two admission,
and idempotent metadata insertion before END.

Old Python tools/tests remain available as historical/parity oracles and optional
standalone experiments; they are not called by any LLVM makefile. The optional
four-layout Python padding experiment is not a compilation dependency or a Make
target. The legacy MODE7 validation driver now calls the Java specialization.

## Java tests and isolated validation

From `/home/i51314/ngpc/src/transpiler`:

```sh
javac Mode7GroupBounds.java StructPaddingConfig.java JavaBuildPreparationTest.java JavaRomValidation.java
java JavaBuildPreparationTest /home/i51314/ngpc/src/transpiler
java JavaRomValidation six
java JavaRomValidation mode7 --cc=clang-22 --opt=-O1
java JavaRomValidation sprites --opt=-O3
java JavaRomValidation mix --cc=clang-22 --opt=-O1
```

The driver compiles current backend/simulator sources into scratch classes and
preserves its logs/artifacts. MODE7 and MIX build paired baseline/candidate ROMs;
sprite validation uses an isolated non-inline fixture. `six` copies all projects,
rebuilds their stamped selections and verifies production artifacts/options stay
unchanged. MIX direct-call coverage is performed by the separate `mix` mode.
Out-of-tree class installations can use `--backend /absolute/transpiler/path`;
Mode7GroupBounds can use `--fixture /absolute/fixture.asm`.

## Validation evidence

- Java and historical Python preparation outputs matched byte-for-byte on the
  supported MODE7 fixture and padding boundary selections.
- JavaBuildPreparationTest covers padding admission/limits, metadata idempotence,
  fail-closed specialization, 100,000 randomized endpoint probes and all six Make
  command streams (including Python-free validation recipes).
- Java MODE7 baseline/specialized validation passes 224 cameras / 448 renderer
  executions, full tile RAM/caller state and ISR injection checks:
  `/tmp/ngpc-java-mode7-6504495487996012148`.
- Java sprite/gameplay checks pass (including SetSprite 482 cycles/18 instructions):
  `/tmp/ngpc-java-sprites-14967408828229643256`.
- Java MIX preopt/optimized gameplay checks pass:
  `/tmp/ngpc-java-mix-14570995374037682384`.
- Six-ROM isolated build evidence:
  `/tmp/ngpc-java-six-3417763484730794101/results.txt`.
  All six builds/checks pass; MODE7, PDROMS3, SAMPLE_2 and Bomberman ROMs match
  existing production bytes. MIX and PDROMS4 rebuilds differ from their existing
  production ROMs; no byte-identity claim is made for those older artifacts.
  Production files/options were verified unchanged.

The separate pre-existing Python backend-option suite reports a Bomberman
configuration error: `PACKED_BYTE_EXPRESSIONS ?= truetrue` is not a boolean
default. This port does not silently change that unrelated project selection.

No Python is needed for these commands or their compilation subprocesses.