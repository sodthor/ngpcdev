#!/usr/bin/env python3
"""Build the shared SAMPLE sources with NgpCraft, without staging source copies."""
import argparse
import os
from pathlib import Path
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--toolchain", required=True, type=Path)
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument("--name", default="SAMPLE_NGPCRAFT")
    parser.add_argument("--jobs", type=int, default=3)
    args = parser.parse_args()
    source = Path(__file__).resolve().parent
    toolchain = args.toolchain.resolve()
    output = args.output_dir.resolve()
    if args.jobs < 1:
        parser.error("--jobs must be positive")
    if Path(args.name).name != args.name or args.name in ("", ".", ".."):
        parser.error("--name must be a file name, not a path")
    if not (toolchain / "ngpcraft.py").is_file():
        parser.error(f"NgpCraft toolchain not found: {toolchain}")
    if output == source:
        parser.error("--output-dir must not be the source directory")

    # Match the upstream CLI's deterministic compilation/debug configuration.
    os.environ["PYTHONHASHSEED"] = "0"
    os.environ["V2_WORKERS"] = str(args.jobs)
    os.environ["V2_DEBUG_LIGNES"] = "1"
    os.environ.setdefault("V2_CACHE", str(Path.home() / "NgpCraft/cache/0.1.0-alpha"))
    sys.path.insert(0, str(toolchain))
    import ngpcraft  # Installs the toolchain's module search paths.
    from _compile_cache import assembler, compiler_modules
    import t900ld

    os.chdir(source)
    modules = ("main", "library", "memcpy", "levels")
    defines = {"NGPCRAFT": "1", "NGPC": "1", "__TLCS900__": "1",
               "NGP_FAR": "__far", "NGP_NEAR": "__near"}
    # Relative paths keep debug references tied to the real, shared source files.
    include_paths = [str(source)]
    if ngpcraft.LIB_INCLUDE:
        include_paths.append(ngpcraft.LIB_INCLUDE)
    tasks = [(module + ".c", tuple(include_paths), dict(defines), module + "_c")
             for module in modules]
    objects = output / "build/ngpcraft"
    binary_dir = output / "bin"
    objects.mkdir(parents=True, exist_ok=True)
    binary_dir.mkdir(parents=True, exist_ok=True)
    rom_path = binary_dir / (args.name + ".ngc")
    debug_path = binary_dir / (args.name + ".ngdbg")
    bin_path = objects / (args.name + ".bin")
    map_path = objects / (args.name + ".map")
    work_debug = objects / (args.name + ".ngdbg")
    # Never leave a previous successful ROM masquerading as the current build.
    for path in (rom_path, debug_path, bin_path, map_path, work_debug):
        path.unlink(missing_ok=True)

    print(f"[ngpcraft {ngpcraft.VERSION}] {args.name}: shared sources in {source}", flush=True)
    inputs = []
    for module, (assembly, info) in zip(modules, compiler_modules(tasks, tolerant=True)):
        if assembly is None:
            raise RuntimeError(f"{module}.c: {info}")
        obj = objects / (module + ".t9obj")
        obj.write_text(assembler(assembly, module + ".asm"), encoding="latin-1")
        inputs.append(str(obj))
        print(f"  {module}.c: ok{' (cached)' if info is True else ''}", flush=True)
    libraries = []
    if ngpcraft.LIB:
        libraries.append(ngpcraft.LIB)
    if not t900ld.link(libraries + inputs,
                       str(toolchain / "toolchain/tools/ngpc.lcf"),
                       str(bin_path), str(map_path)):
        raise RuntimeError("NgpCraft link failed")
    rom = bin_path.read_bytes()
    if not rom.startswith((b" LICENSED BY SNK", b"COPYRIGHT BY SNK")):
        raise RuntimeError("ROM is missing its SNK cartridge header")
    size = 1 << max(17, (len(rom) - 1).bit_length())
    rom_path.write_bytes(rom + b"\xff" * (size - len(rom)))
    if work_debug.exists():
        debug_path.write_bytes(work_debug.read_bytes())
    print(f"ROM: {rom_path} ({size // 1024} KB)")
    print(f"Map: {map_path}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError) as error:
        print(f"build_ngpcraft: {error}", file=sys.stderr)
        sys.exit(1)