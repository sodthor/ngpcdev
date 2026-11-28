# Experimental NgpCraft build

The checked-out toolchain is `/home/i51314/ngpc/ngpcraft-toolchain`
(the requested `ngpgraft-toolchain` spelling does not exist). It reports
`ngpcraft 0.1.0-alpha` and uses Python 3.11+ when run from source.

From `/home/i51314/ngpc/src/mode7`, under WSL/Linux:

```sh
make -f makefile.ngpcraft
```

All three methods compile the **same source files** in
`/home/i51314/ngpc/src/mode7`:

- CC900: `make -f makefile` (with the vendor tools available).
- LLVM/Java: `make -f makefile.llvm`.
- NgpCraft: `make -f makefile.ngpcraft`.

Options: `TOOLCHAIN=/absolute/toolchain/path`, `PYTHON=python3`, `JOBS=3`,
`BUILD_DIR=/absolute/output/directory`. NgpCraft compiles `main.c`, `music.c`,
`library.c` and includes their original headers directly; **no sources, headers,
libraries or makefile manifests are copied into the output directory**.
`build_ngpcraft.py` calls the upstream compiler/assembler/linker APIs since its
CLI cannot select a differently named makefile. It defines `NGPCRAFT=1`, retains
native `__interrupt`, and does **not** define `CLANG`. Compiler-specific branches
live in the single shared source tree. Original makefiles and LLVM/CC900 ROMs
are not replaced. Only generated binary/object/map/debug files go into the
NgpCraft build directory.

Default outputs:

- ROM: `/home/i51314/ngpc/src/mode7/build/ngpcraft-mode7/bin/MODE7_NGPCRAFT.ngc`
- Debug: `/home/i51314/ngpc/src/mode7/build/ngpcraft-mode7/bin/MODE7_NGPCRAFT.ngdbg`
- Map: `/home/i51314/ngpc/src/mode7/build/ngpcraft-mode7/build/ngpcraft/MODE7_NGPCRAFT.map`

The compiler, assembler and linker are NgpCraft's, but linking currently pulls
`ldivl` and `lmull` from the existing `C900ML.LIB` for 32-bit arithmetic.
This build is therefore not vendor-library-free. The NgpCraft linker script
specifies a stack top of `0x6000`, unlike the Java simulator's default `0x6c00`.

## Compatibility changes

All changes are guarded by `NGPCRAFT`:

- Isolate renderer division in a small function to avoid the compiler's
  `aide 32 bits : aucun registre pour le résultat` failure.
- Use ordinary locals and a non-compound accumulator shift to avoid its
  `32 bits compound shift needs vreg lhs` failure.
- Separate track-address arithmetic into a helper to avoid invalid mixed-width
  instructions such as `ld WA,XWA` in array indexing.
- Use C accesses for timer registers instead of assembler EQU definitions that
  NgpCraft resolves incorrectly in this module.
- Use unambiguous `ld` register widths in the PCM inline assembly; this
  assembler rejects the existing `ldl` instruction spelling.

## Validation status — not release-ready

All three modules compile/assemble/link successfully: linked binary 322079
bytes, padded ROM 524288 bytes, SNK header and MODE7 title present. A subsequent
cached rebuild also works.

The existing Java `Mode7GraphicsTest`, using a temporary conversion of the
NgpCraft map to its ASL symbol format, reaches `update`, passes startup tile/map
checks, and returns from the renderer. **The track pixel oracle fails at
`x=2, y=2` (plane 1)**. Therefore this is a successful experimental build, not
a claim of correct gameplay/rendering. The remaining compiler code-generation
issue has not been fixed or hidden. Audio/hardware interrupts were not validated.

Evidence: `/tmp/mode7-ngpcraft-build.log` and
`/tmp/mode7-ngpcraft-runtime.txt`. The upstream README explicitly labels its
C compiler alpha and warns about incorrect generated code.