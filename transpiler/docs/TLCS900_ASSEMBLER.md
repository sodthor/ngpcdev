# Tlcs900Assembler: Java replacement for `asl` + `p2bin`

`Tlcs900Assembler` turns the assembly emitted by `Ir2Tlcs900` / `AsmOptimizer` into the cartridge
image (`.ngp`) and the `-g map` debug map (`.map`) without Wine, `asl`, `p2bin` or the
`--shorten-jumps-from-warnings` loop. For all six ROMs (BOMBERMAN, PDROMS3, MODE7, SAMPLE, MIX,
PDROMS401) the `.ngp` is byte-identical and the `.map` text is identical (except the `DATE` / `TIME`
builtin rows) to what the existing pipeline produces, including the shortened `.asm`.

```sh
cd /home/i51314/ngpc/src/transpiler && javac Tlcs900Assembler.java
cd ../pdroms4
java -cp ../transpiler Tlcs900Assembler -i ../asm --shorten-jumps PDROMS401.asm   # PDROMS401.ngp + PDROMS401.map
java -cp ../transpiler Tlcs900Assembler -U -i ../asm --update-asm ../bomberman/BOMBERMAN.asm   # also rewrites jrl -> jr in the .asm
```

| Option | Meaning |
| --- | --- |
| `-U` | case-sensitive symbols (the BOMBERMAN and MIX `build.bat` use it) |
| `-i dir` | include directory (relative to the working directory or the main file) |
| `--shorten-jumps` | run the "short jump possible" pass to a fixed point (in memory) |
| `--update-asm` | as above and rewrite the shortened `jrl` lines in the `.asm` (the old `Ir2Tlcs900 --shorten-jumps-from-warnings` effect) |
| `-o file`, `--map file`, `--no-map` | output names (default: input basename + `.ngp` / `.map`) |
| `--dump-listing file` | per-instruction address/bytes/source dump of the final pass (debugging) |

The same entry is available as `Tlcs900Assembler.assemble(...)` returning `rom()`, `mapText()` and
`shortenedJumps()`.

## Behaviour that matters for equivalence

* **Passes.** The source is assembled repeatedly; unresolved forward symbols take the previous pass's
  value (`$` in the first pass) until every symbol value is unchanged. Operand forms whose size
  depends on a value (`(addr)` direct n8/n16/n24, `(xrr+d)` d8/d16, `jp`/`call` 16/24 bit) are
  therefore re-sized each pass.
* **Short jumps.** `asl` warns "short jump possible" for a `jrl` when `target - (pc + 2)` is within
  `-128..127` in the *current* layout (conservative by one byte compared with the exact `jr`
  distance). The tool applies exactly that rule and repeats until nothing changes, so the result is
  the fixed point the Makefile loop converges to (3 `asl` runs on every ROM).
* **Image.** Lowest to highest written address, gaps (`ds`, `align`, `org`) filled with `0xFF`,
  trailing `ds` excluded: the `p2bin -r $-$` rule.
* **Map.** CRLF text: per-file `line:address` rows (statements that emit or reserve bytes, 5 per
  row), then `Symbols in Segment NOTHING` (constants, builtins) and `CODE` (labels), sorted by
  name. Local labels (`.Lxxx`) are scoped to the preceding global label (`_FUNC.LXXX`). The
  columns "used" and "changeable" follow `asl` (referenced in an expression, builtin / `eval`).
  Include files are named `Z:\abs\path` like Wine does; the main file is printed as given.
* **Encodings.** Quirks verified against `asl`: `ld r,#0..7` and `cp r,#0..7` (byte/word) use the
  quick forms, `ld r,#n` otherwise uses `20/30/40+R`, banked registers `C7/D7/E7 rfa`; `(n)` is n8
  for `<=0xFF`, n16 for `<0xFFFF` and n24 above (so `0xFFFF` is 24 bit); `jp`/`call` with a plain
  address use `1A/1B/1C/1D` (n8 targets use `F0 nn D8/E8`); `push`/`pop (mem)` default to byte size;
  `swi` without operand is `swi 7`; `ret T` is `ret`.
* **Checks.** Immediate/data range overflow (`-2^(n-1)..2^n-1`), relative jump distance, unknown
  instructions and undefined symbols fail the build like `asl` does.

## Makefiles

The six `makefile.llvm` files (bomberman, mix, mode7, pdroms3, pdroms4, SAMPLE_2) now build
`$(NAME).ngp` and `$(NAME).map` (a grouped target, GNU make >= 4.3) with the Java assembler:

```make
$(NAME).ngp $(NAME).map &: $(NAME).asm $(NAME).inc ../transpiler/Tlcs900Assembler.class
	java -cp ../transpiler Tlcs900Assembler $(ASM_FLAGS) -i ../asm --update-asm $(NAME).asm
```

* `ASM_FLAGS` defaults to `-U` for bomberman and mix (matching their old `build.bat`), empty elsewhere.
* `make -f makefile.llvm ASSEMBLER=asl` selects the previous Wine pipeline (`build.bat` + the
  `--shorten-jumps-from-warnings` loop), kept as the reference/fallback.
* `--update-asm` rewrites the shortened `jrl` lines in `$(NAME).asm` *before* the outputs are
  written, so the image stays newer than the assembly and the next `make` is a no-op.
* `clean` also removes `$(NAME).map`; `$(NAME).p` is no longer produced.
* `JavaRomValidation` (mode7/mix paired builds) and all assembled-execution snippet tests
  (`AsmOptimizer*Test --assemble`, `Ir2Tlcs900*Test`, `PhiSpillCoalescerTest`, `RawAsmClobberTest`)
  assemble through `Tlcs900Assembler` (`assembleBin` = `asl` + `p2bin` for one file), so they no
  longer need Wine; only the `ASSEMBLER=asl` makefile fallback does.

## Validation

* `Tlcs900AssemblerTest` (no Wine needed): ~80 asl-verified encodings, shortening boundaries
  (126 vs 127 bytes, forward and backward, chained), a macro/`if`/`include`/`eval` program with
  its exact `.ngp` bytes and `.map` text, `-U`, error reporting.
* Differential runs against the real toolchain (Wine): all six ROMs, `.ngp` and `.map`; the
  shortening loop from a fully `jrl` copy of each ROM (final `.asm` and `.ngp` identical); a
  26,244-instruction sweep of every register class x addressing mode x immediate boundary x
  condition code against `asl` listings (0 mismatches).

Runtime: 0.3-0.8 s per ROM including all passes (the Wine loop takes three `asl` runs plus `p2bin`).
Not implemented (not emitted by the backend): sections/`public`/`extern` directives, `struct`,
floating-point data and `ds` fill values.
