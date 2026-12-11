# Bomberman LLVM duel negotiation: truncated payload fix

The existing ROM reproduced negotiation rejection with two real ROM `initLink`
executions and a deterministic BIOS COM model. Its receive buffer contained
`F0 42 42 4D 00 00 00 00`, instead of all eight handshake bytes. The last four
bytes include `AN`, the version and the seed, so the signature check rejected it.

Clang-22 scalarized the link layer's eight-byte arrays to `i64` loads/stores.
The backend's scalar register emitter only handled their low 32 bits. This
affected stage, received payload capture, outgoing packet construction, peek
and initialization. It was not a Python-to-Java preparation issue: Bomberman
has no such preparation step.

`Ir2Tlcs900.Translator.lowerWideMemoryCopies` now lowers pure nonvolatile
`i64` load-to-store copies to two `i32` loads/stores before allocation.
Both source halves are captured before destination writes, preserving overlap
semantics. Constant `i64` stores write both halves too. Other `i64` memory
uses reject rather than silently truncating. This is intentionally not general
64-bit arithmetic support. No game C or link protocol changes are needed.
Low-half truncation consumers (`i8`, `i16`, `i32`) are supported as well; PDROMS3
uses this shape when copying a padded SHOOT and immediately reading its first
byte. Its isolated sprite/gameplay regression suite passes after this correction.

Regression commands, from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java WideMemoryCopyTest.java
java WideMemoryCopyTest
javac sim/bomberman/BombermanLinkTest.java
java sim.bomberman.BombermanLinkTest /tmp/bomber-link-fix/src/bomberman/BOMBERMAN.ngp /tmp/bomber-link-fix/src/bomberman/BOMBERMAN.map
```

The new Bomberman `test-link` Make target rebuilds and tests the normal selected
ROM. The test runs real generated link functions, checks all eight payload
bytes/fresh consumption, and runs two concurrent `initLink` calls to successful
completion with opposite host roles. BIOS services are modeled; this does not
claim electrical cable/serial timing validation on hardware.

Validated candidate (production artifacts not overwritten):
`/tmp/ngpc-java-six-5992907796222101928/src/bomberman/BOMBERMAN.ngp`
and matching `.map` (final backend version).
Evidence logs live in `/tmp/bomber-link-fix/`. A 30-million-instruction
single-player drive also reaches `game`/`moveChar` without regression.