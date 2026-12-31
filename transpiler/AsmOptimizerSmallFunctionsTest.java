import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerSmallFunctionsTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }

    private static List<String> fixture(int calls, List<String> body) {
        var lines = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, AsmPatterns.STACK_POINTER_ABI,
            "_caller:", AsmPatterns.VOID_SCRATCH_ABI));
        for (int i = 0; i < calls; i++) lines.add("\tcall _probe");
        lines.addAll(List.of("\tld (04000h), a", "\tret", "_probe:", AsmPatterns.VOID_SCRATCH_ABI));
        lines.addAll(body); lines.add("\tret");
        return lines;
    }

    private static List<String> stackFixture() {
        var lines = fixture(1, List.of("\tpush bc", "\tld bc, (xsp+6)", "\tld (04002h), bc", "\tpop bc"));
        lines.add(lines.indexOf("\tcall _probe"), "\tpushw 12345");
        lines.add(lines.indexOf("\tcall _probe") + 1, "\tinc 2, xsp");
        lines.add(lines.indexOf("\tpush bc"), AsmOptimizerRegisterParameters.STACK_ARGS + "2");
        return lines;
    }

    public static void main(String[] args) throws Exception {
        String option = System.getProperty("ngpc.inlineSmallFunctions");
        Set<String> external = AsmPatterns.EXTERNAL_SYMBOLS.get();
        try {
            System.clearProperty("ngpc.inlineSmallFunctions");
            AsmPatterns.EXTERNAL_SYMBOLS.set(Set.of());
            for (int calls = 1; calls <= 3; calls++) {
                var input = fixture(calls, List.of("\tinc 1, a"));
                var output = AsmOptimizerSmallFunctions.run(input);
                require(!output.contains("_probe:") && !output.contains("\tcall _probe"), "inline all " + calls + " calls");
                require(AsmOptimizerSmallFunctions.run(output).equals(output), "stable after deletion");
                assembled(input, output, 4);
            }
            var tooMany = fixture(4, List.of("\tinc 1, a"));
            require(AsmOptimizerSmallFunctions.run(tooMany).equals(tooMany), "four call sites rejected");
            var empty = fixture(3, List.of());
            var emptyOutput = AsmOptimizerSmallFunctions.run(empty);
            require(!emptyOutput.contains("_probe:"), "remove calls to an empty straight-line function");
            assembled(empty, emptyOutput, 4);
            var costly = fixture(2, List.of("\tld xwa, 123456", "\tadd wa, 12345"));
            require(AsmOptimizerSmallFunctions.run(costly).equals(costly), "reject code-size growth");
            var sizeBoundary = fixture(2, List.of("\tld wa, 123", "\tadd wa, 12345"));
            var sizeOutput = AsmOptimizerSmallFunctions.run(sizeBoundary);
            require(!sizeOutput.contains("_probe:"), "accept the seven-byte two-call duplication boundary");
            assembled(sizeBoundary, sizeOutput, 4);
            var bodyBoundary = fixture(1, Collections.nCopies(16, "\tnop"));
            var bodyOutput = AsmOptimizerSmallFunctions.run(bodyBoundary);
            require(!bodyOutput.contains("_probe:"), "accept sixteen body instructions");
            assembled(bodyBoundary, bodyOutput, 4);
            var bounded = fixture(1, Collections.nCopies(17, "\tnop"));
            require(AsmOptimizerSmallFunctions.run(bounded).equals(bounded), "bound the body");
            var input = stackFixture();
            var output = AsmOptimizerSmallFunctions.run(input);
            require(output.contains("\tld bc, (xsp+2)") && !output.contains("_probe:"), "rebase an argument after a save");
            assembled(input, output, 4);
            var pipeline = AsmOptimizer.runPasses(input, false, Set.of("inlineSmallFunctions", "passRegisterParameters"));
            require(!pipeline.contains("_probe:"), "dispatch before register parameters");
            assembled(input, pipeline, 4);
            var locals = stackFixture();
            int save = locals.indexOf("\tpush bc");
            locals.addAll(save + 1, List.of("\tdec 4, xsp", "\tld wa, (xsp+10)", "\tld (xsp+0), wa",
                "\tld hl, (xsp+0)", "\tinc 4, xsp"));
            var localsOutput = AsmOptimizerSmallFunctions.run(locals);
            require(localsOutput.contains("\tld wa, (xsp+6)") && localsOutput.contains("\tld hl, (xsp+0)"),
                "arguments move, initialized locals keep their offsets");
            assembled(locals, localsOutput, 4);
            var byteSave = stackFixture();
            byteSave.replaceAll(l -> l.replace("push bc", "push c").replace("pop bc", "pop c"));
            assembled(byteSave, AsmOptimizerSmallFunctions.run(byteSave), 4);
            var wrapper = fixture(1, List.of("\tpushw 0", "\tpushw 0", "\tld wa, 0",
                "\tld a, (xsp+14)", "\tpush wa", "\tld a, (xsp+14)", "\tpush wa", "\tpushw (xsp+14)",
                "\tld wa, 0", "\tld a, (xsp+14)", "\tpush wa", "\tcall _inner", "\tlda xsp, xsp+12"));
            wrapper.add(wrapper.indexOf("\tpushw 0"), AsmOptimizerRegisterParameters.STACK_ARGS + "1,2,1,1");
            wrapper.addAll(wrapper.indexOf("\tcall _probe"), List.of("\tpushw 4", "\tpushw 3", "\tpushw 258", "\tpushw 1"));
            wrapper.add(wrapper.indexOf("\tcall _probe") + 1, "\tinc 8, xsp");
            wrapper.addAll(List.of("_inner:", AsmPatterns.VOID_SCRATCH_ABI,
                AsmOptimizerRegisterParameters.STACK_ARGS + "1,2,1,1,1,1"));
            for (int p = 0; p < 6; p++)
                wrapper.addAll(List.of("\tld wa, (xsp+" + (4 + p * 2) + ")", "\tld (" + (0x4010 + p * 2) + "), wa"));
            wrapper.addAll(Collections.nCopies(5, "\tnop")); wrapper.add("\tret");
            var wrapperOutput = AsmOptimizerSmallFunctions.run(wrapper);
            require(!wrapperOutput.contains("_probe:") && wrapperOutput.contains("_inner:"), "inline a wrapper, retain its larger callee");
            require(wrapperOutput.contains("\tpushw (xsp+10)") && wrapperOutput.contains("\tlda xsp, xsp+12"),
                "rebase pushed arguments and retain the nested cleanup");
            assembled(wrapper, wrapperOutput, 4);
            var highSP = new ArrayList<>(wrapper);
            highSP.add(highSP.indexOf("\tpushw 4"), "\tld xsp, 0ff006b00h");
            require(AsmOptimizerSmallFunctions.run(highSP).equals(highSP), "LDA must also be canonical at the caller");
            var nestedEscape = new ArrayList<>(wrapper);
            nestedEscape.add(nestedEscape.indexOf("_inner:") + 3, "\tld wa, (xsp+16)");
            require(AsmOptimizerSmallFunctions.run(nestedEscape).equals(nestedEscape), "nested callee cannot inspect the removed return address");
            var nestedByte = new ArrayList<>(wrapper);
            int inner = nestedByte.indexOf("_inner:");
            nestedByte.add(inner + 3, "\tpush c");
            var stack = java.util.regex.Pattern.compile("xsp\\+(\\d+)");
            for (int i = inner + 4; i < nestedByte.size(); i++)
                nestedByte.set(i, stack.matcher(nestedByte.get(i))
                    .replaceAll(m -> "xsp+" + (Integer.parseInt(m.group(1)) + 2)));
            nestedByte.add(nestedByte.size() - 1, "\tpop c");
            var validByteOutput = AsmOptimizerSmallFunctions.run(nestedByte);
            require(!validByteOutput.contains("_probe:"), "nested byte saves use two-byte stack slots");
            assembled(nestedByte, validByteOutput, 4);
            nestedByte.set(nestedByte.indexOf("\tld wa, (xsp+16)"), "\tld a, (xsp+16)");
            nestedByte.addAll(inner + 4, List.of("\tld a, (xsp+5)", "\tld (04030h), a"));
            require(AsmOptimizerSmallFunctions.run(nestedByte).equals(nestedByte), "byte save cannot disguise a nested return-address read");
            var nestedPointer = new ArrayList<>(wrapper);
            nestedPointer.add(nestedPointer.indexOf("_inner:") + 3, "\tlda xhl, xsp+4");
            require(AsmOptimizerSmallFunctions.run(nestedPointer).equals(nestedPointer), "nested stack addresses cannot escape");
            var caseSensitive = stackFixture();
            caseSensitive.add(0, "_DATA equ 04002h");
            caseSensitive.replaceAll(l -> l.replace("(04002h)", "(_DATA)"));
            var caseOutput = AsmOptimizerSmallFunctions.run(caseSensitive);
            require(caseOutput.contains("\tld (_DATA), bc"), "preserve global symbol case");
            assembled(caseSensitive, caseOutput, 4);
            for (String hazard : List.of("\tld wa, (xsp+2)", "\tlda xhl, xsp+4", "\tld xsp, 06b00h",
                    "\tadd xsp, 2", "\tcall _unknown", "\tcall xhl", "\tjp _unknown", "\treti",
                    "\tret NZ", ".Lentry:", "\tdb 0", "\tswi 1", "\tldf 1")) {
                var unsafe = stackFixture(); unsafe.add(unsafe.indexOf("\tpush bc"), hazard);
                require(AsmOptimizerSmallFunctions.run(unsafe).equals(unsafe), "reject " + hazard);
            }
            var uninitialized = fixture(1, List.of("\tdec 2, xsp", "\tld wa, (xsp+0)", "\tinc 2, xsp"));
            require(AsmOptimizerSmallFunctions.run(uninitialized).equals(uninitialized), "uninitialized private stack bytes can differ");
            var unbalanced = fixture(1, List.of("\tpush bc", "\tld a, 7"));
            require(AsmOptimizerSmallFunctions.run(unbalanced).equals(unbalanced), "balanced stack required");
            var recursive = fixture(1, List.of("\tcall _probe"));
            require(AsmOptimizerSmallFunctions.run(recursive).equals(recursive), "recursion rejected");
            for (String ref : List.of("\tdd _probe", "\tlda xhl, _probe", "\tjp _probe")) {
                var escaped = stackFixture(); escaped.add(ref);
                require(AsmOptimizerSmallFunctions.run(escaped).equals(escaped), "non-call reference " + ref);
            }
            for (String marker : List.of(AsmPatterns.PARTIAL_MODULE_MARKER, AsmOptimizerRegisterParameters.REGISTER_ARGS + "wa")) {
                var partial = stackFixture(); partial.add(0, marker);
                require(AsmOptimizerSmallFunctions.run(partial).equals(partial), "ineligible module");
            }
            var protectedCallee = stackFixture();
            protectedCallee.add(0, "; experimental-loop-register-allocation");
            protectedCallee.add(protectedCallee.indexOf("_probe:"), AsmOptimizer.PROTECTED_BEGIN + "probe");
            protectedCallee.add(AsmOptimizer.PROTECTED_END + "probe");
            require(AsmOptimizerSmallFunctions.run(protectedCallee).equals(protectedCallee), "protected callee");
            var protectedCaller = stackFixture();
            protectedCaller.add(0, "; experimental-loop-register-allocation");
            protectedCaller.add(protectedCaller.indexOf("_caller:"), AsmOptimizer.PROTECTED_BEGIN + "caller");
            protectedCaller.add(protectedCaller.indexOf("_probe:"), AsmOptimizer.PROTECTED_END + "caller");
            require(AsmOptimizerSmallFunctions.run(protectedCaller).equals(protectedCaller), "protected caller");
            var adjacentFence = stackFixture();
            adjacentFence.add(0, "; experimental-loop-register-allocation");
            adjacentFence.addAll(List.of(AsmOptimizer.PROTECTED_BEGIN + "other", "_other:", AsmPatterns.VOID_SCRATCH_ABI,
                "\tret", AsmOptimizer.PROTECTED_END + "other"));
            var adjacentOutput = AsmOptimizerSmallFunctions.run(adjacentFence);
            require(!adjacentOutput.contains("_probe:") && adjacentOutput.contains(AsmOptimizer.PROTECTED_BEGIN + "other"),
                "deleting a function retains the following protection fence");
            assembled(adjacentFence, adjacentOutput, 4);
            var raw = stackFixture(); raw.remove(raw.lastIndexOf(AsmPatterns.VOID_SCRATCH_ABI));
            require(AsmOptimizerSmallFunctions.run(raw).equals(raw), "raw assembly without a declared ABI");
            AsmPatterns.EXTERNAL_SYMBOLS.set(Set.of("_probe"));
            require(AsmOptimizerSmallFunctions.run(input).equals(input), "included reference");
            AsmPatterns.EXTERNAL_SYMBOLS.set(null);
            require(AsmOptimizerSmallFunctions.run(input).equals(input), "unknown includes");
            AsmPatterns.EXTERNAL_SYMBOLS.set(Set.of());
            System.setProperty("ngpc.inlineSmallFunctions", "false");
            require(AsmOptimizerSmallFunctions.run(input).equals(input), "explicit opt-out");
        } finally {
            if (option == null) System.clearProperty("ngpc.inlineSmallFunctions");
            else System.setProperty("ngpc.inlineSmallFunctions", option);
            AsmPatterns.EXTERNAL_SYMBOLS.set(external);
        }
        System.out.println("AsmOptimizerSmallFunctionsTest: PASS (" + checks + " checks)");
    }

    private static void assembled(List<String> input, List<String> output, int saved) throws Exception {
        Path dir = Files.createTempDirectory("small-function-inline-");
        try {
            byte[][] roms = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var lines = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                lines.addAll(v == 0 ? input : output); lines.add("\tend");
                Files.write(dir.resolve("p" + v + ".asm"), lines);
                Tlcs900Assembler.assembleBin(dir, "p" + v);
                roms[v] = Files.readAllBytes(dir.resolve("p" + v + ".bin"));
            }
            require(roms[1].length <= roms[0].length, "no encoded ROM growth");
            for (int seed = 0; seed < 32; seed++) {
                Result before = execute(roms[0], seed), after = execute(roms[1], seed);
                require(before.state().equals(after.state()), "registers, flags and output memory");
                require(before.minimumSP() + saved == after.minimumSP(), "exact return-address stack saving");
                require(after.cycles() < before.cycles(), "fewer modeled cycles");
            }
        } finally {
            try (var files = Files.list(dir)) { for (Path file : files.toList()) Files.delete(file); }
            Files.delete(dir);
        }
    }

    private record Result(List<Integer> state, int minimumSP, long cycles) {}
    private static Result execute(byte[] rom, int seed) {
        var m = new Memory(rom); var r = new Registers(); var random = new Random(seed);
        r.setSR(0x800 | (seed & 255));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(random.nextInt()); r.setXIY(random.nextInt()); r.setXIZ(random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); m.writeDword(0x6b00, 0x123456);
        for (int at = 0x4000; at < 0x4100; at++) m.writeByte(at, random.nextInt(256));
        var cpu = new Cpu(m, r); int minimum = r.getXSP();
        for (int step = 0; step < 500; step++) {
            if (r.getPC() == 0x123456) {
                var state = new ArrayList<Integer>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int at = 0x4000; at < 0x4100; at++) state.add(m.readByte(at));
                return new Result(state, minimum, cpu.getCycles());
            }
            cpu.step(); minimum = Math.min(minimum, r.getXSP());
        }
        throw new AssertionError("did not return");
    }
}
