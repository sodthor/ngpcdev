import java.nio.file.*;
import java.util.*;
import sim.Cpu;
import sim.Memory;
import sim.Registers;

/** Generic byte-lane selection: no function names or hardware addresses in the pass. */
public final class AsmOptimizerByteLaneTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
    private static List<String> body(String word, String source) {
        return List.of("\tld " + word.substring(1) + ", " + source,
            "\textz " + word, "\tsla 8, " + word,
            "\tor " + word + ", (xsp+6)", "\tret");
    }
    public static void main(String[] args) throws Exception {
        for (String word : List.of("wa", "bc", "de", "hl")) {
            for (String source : List.of("(xsp+4)", "0", "255", "0ffh", "0x80", "w", "a", "b", "c", "d", "e", "h", "l")) {
                var input = body(word, source);
                var output = AsmPatterns.foldByteLoadsToHighLanes(input);
                if (AsmPatterns.aliases(word).contains(source)) {
                    require(output.equals(input), "reject overlapping byte " + word + " " + source);
                    continue;
                }
                require(output.equals(List.of("\tld " + word.substring(0, 1) + ", " + source,
                    "\tld " + word.substring(1) + ", 0", input.get(3), input.get(4))), "high-lane selection " + word + " " + source);
                require(AsmPatterns.foldByteLoadsToHighLanes(output).equals(output), "idempotence");
                for (String hazard : List.of("\tadc wa, 0", "\tsbc wa, 0", "\tjr Z, .Luse", "\tscc C, a",
                        "\tpush sr", "\tpop sr", "\tld rfp, 1", "\tcall _opaque", "\tunknown", "\tret", ".Lentry:")) {
                    var blocked = new ArrayList<>(input);
                    blocked.set(3, hazard);
                    require(AsmPatterns.foldByteLoadsToHighLanes(blocked).equals(blocked), "live flags/barrier " + hazard);
                }
            }
            for (String source : List.of("(xhl)", "(xsp+a)", "(xsp-2)", "(04000h)", "(_global)", "wa", "ra1", "-1", "256")) {
                var input = body(word, source);
                require(AsmPatterns.foldByteLoadsToHighLanes(input).equals(input), "unsupported/side-effect source " + source);
            }
            for (String change : List.of("\tsla 7, " + word, "\tsrl 8, " + word, "\tsra 8, " + word,
                    "\tsla 8, x" + word, "\tcall _opaque", ".Lentry:")) {
                var input = new ArrayList<>(body(word, "(xsp+4)"));
                input.set(2, change);
                require(AsmPatterns.foldByteLoadsToHighLanes(input).equals(input), "wrong shift/CFG " + change);
            }
            var partial = List.of("\tld " + word.substring(1) + ", (xsp+4)", "\textz " + word,
                "\tsla 8, " + word, "\tld (xsp+8), x" + word, "\tcp " + word + ", 0", "\tret");
            require(AsmPatterns.foldByteLoadsToHighLanes(partial).size() == 5, "live upper dword preserved");
        }
        var comments = List.of("\tld a, (xsp+4) ; read", "\textz wa ; extend", "\tsla 8, wa ; shift", "\tor wa, (xsp+6)");
        require(AsmPatterns.foldByteLoadsToHighLanes(comments).equals(List.of(
            "\tld w, (xsp+4) ; read", "\tld a, 0 ; extend", "\t; shift", comments.get(3))), "comments retained");
        var pipeline = new ArrayList<String>(List.of(AsmPatterns.BANK_ZERO_ABI, "_arbitrary_packer:", AsmPatterns.VOID_SCRATCH_ABI));
        pipeline.addAll(body("wa", "(xsp+4)"));
        require(AsmOptimizer.runPasses(pipeline, false).contains("\tld w, (xsp+4)"), "pipeline enabled");
        // Word stack load shifted left by 8 feeds foldHighByteWordOr too.
        for (String word : List.of("wa", "bc", "de", "hl")) {
            var wordShift = List.of("\tld " + word + ", (xsp+4)", "\tsla 8, " + word, "\tor " + word + ", (xsp+6)", "\tret");
            var folded = AsmPatterns.foldByteLoadsToHighLanes(wordShift);
            require(folded.equals(List.of("\tld " + word.substring(0, 1) + ", (xsp+4)",
                "\tld " + word.substring(1) + ", 0", "\tor " + word + ", (xsp+6)", "\tret")), "word shift " + word);
            require(AsmPatterns.foldByteLoadsToHighLanes(folded).equals(folded), "word shift idempotence");
            var liveFlags = List.of("\tld " + word + ", (xsp+4)", "\tsla 8, " + word, "\tjr Z, .Luse", "\tret");
            require(AsmPatterns.foldByteLoadsToHighLanes(liveFlags).equals(liveFlags), "word shift live flags");
            var nonStack = List.of("\tld " + word + ", (xhl)", "\tsla 8, " + word, "\tor " + word + ", (xsp+6)", "\tret");
            require(AsmPatterns.foldByteLoadsToHighLanes(nonStack).equals(nonStack), "word shift non-stack");
        }
        var wordOrCombined = List.of(AsmPatterns.BANK_ZERO_ABI, "_combine:",
            "\tld wa, (xsp+18)", "\tsla 8, wa", "\tor wa, (xsp+10)", "\txor a, a", "\tret");
        var combinedOut = AsmPatterns.foldHighByteWordOr(AsmPatterns.foldByteLoadsToHighLanes(wordOrCombined));
        require(combinedOut.contains("\tld wa, (xsp+10)") && combinedOut.contains("\tor w, (xsp+18)"),
            "word shift + high-byte word OR: " + combinedOut);
        if (args.length > 0 && args[0].equals("--assemble")) {
            var dir = Files.createTempDirectory("word-high-lane-");
            var probe = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
                "\tadd xsp, -8", "\tld (xsp+4), bc", "\tld (xsp+6), de",
                "\tld wa, (xsp+4)", "\tsla 8, wa", "\tor wa, (xsp+6)",
                "\txor b, b", "\tadd xsp, 8", "\tret");
            var probeOpt = AsmPatterns.foldHighByteWordOr(AsmPatterns.foldByteLoadsToHighLanes(probe));
            byte[] a = AsmOptimizerOldIndexTest.assemble(dir, "before", probe);
            byte[] b = AsmOptimizerOldIndexTest.assemble(dir, "after", probeOpt);
            for (int v : new int[]{0, 1, 0xff, 0x100, 0x1234, 0x80ff, 0xffff}) {
                var ra = AsmOptimizerAddressSchedulingTest.execute(a, v, 0);
                var rb = AsmOptimizerAddressSchedulingTest.execute(b, v, 0);
                require(ra.state().equals(rb.state()) && rb.cycles() < ra.cycles(), "word shift assembled " + v);
            }
        }
        packedChecks();
        if (args.length > 0 && args[0].equals("--assemble")) { assembled(); packedAssembled(); }
        System.out.println("AsmOptimizerByteLaneTest: PASS (" + checks + " checks)");
    }
    private record Result(List<Integer> state, long cycles) {}
    private static List<String> packed(String word) {
        return List.of(AsmPatterns.BANK_ZERO_ABI, "_generic_pack:", "\tadd xsp, -4",
            "\tld " + word.substring(0, 1) + ", (xsp+8)", "\tld " + word.substring(1) + ", 0",
            "\tld (xsp+0), " + word, "\tld " + word.substring(1) + ", (xsp+10)",
            "\textz " + word, "\tor " + word + ", (xsp+0)",
            "\tld (xsp+12), x" + word, "\tcp " + word + ", 0", "\tadd xsp, 4", "\tret");
    }
    private static void packedChecks() {
        for (String word : List.of("wa", "bc", "de", "hl")) {
            var input = packed(word);
            var output = AsmPatterns.foldPackedByteStackOr(input);
            require(output.size() == input.size() - 2 && !output.contains(input.get(7)) && !output.contains(input.get(8)), "pack selection " + word);
            require(output.contains(input.get(5)), "keep private spill store and other readers");
            require(AsmPatterns.foldPackedByteStackOr(output).equals(output), "stable pack");
            for (String hazard : List.of("\tadc wa, 0", "\tsbc wa, 0", "\tpush sr", "\tcall _opaque", "\tret", "\tunknown")) {
                var blocked = new ArrayList<>(input);
                blocked.set(10, hazard);
                require(AsmPatterns.foldPackedByteStackOr(blocked).equals(blocked), "pack flags/barrier " + hazard);
            }
            var fallthrough = new ArrayList<>(input); fallthrough.add(10, ".Lentry:");
            require(AsmPatterns.foldPackedByteStackOr(fallthrough).size() == fallthrough.size() - 2,
                "label after packing before full flag kill");
            var liveFlags = new ArrayList<>(input); liveFlags.addAll(10, List.of(".Lentry:", "\tscc Z, a"));
            require(AsmPatterns.foldPackedByteStackOr(liveFlags).equals(liveFlags), "flags live across label");
            for (String hazard : List.of("\tlda xix, xsp+0", "\tld xix, xsp", "\tpush wa", "\tinc 2, xsp", "\tadd xsp, -4", "\tcall _opaque")) {
                var blocked = new ArrayList<>(input);
                blocked.add(3, hazard);
                require(AsmPatterns.foldPackedByteStackOr(blocked).equals(blocked), "private-frame rejection " + hazard);
            }
            for (String source : List.of("(xhl)", "(_global)", "(04000h)", "ra1", word.substring(0, 1), "256")) {
                var blocked = new ArrayList<>(input);
                blocked.set(6, "\tld " + word.substring(1) + ", " + source);
                require(AsmPatterns.foldPackedByteStackOr(blocked).equals(blocked), "pack unsafe source " + source);
            }
            for (String cell : List.of("(xsp+4)", "(xsp+3)", "(xhl)", "(_global)")) {
                var blocked = new ArrayList<>(input);
                blocked.set(5, "\tld " + cell + ", " + word);
                blocked.set(8, "\tor " + word + ", " + cell);
                require(AsmPatterns.foldPackedByteStackOr(blocked).equals(blocked), "non-private/overhanging spill " + cell);
            }
            var escaped = new ArrayList<>(input);
            escaped.add(9, "\tlda xix, xsp+0");
            require(AsmPatterns.foldPackedByteStackOr(escaped).equals(escaped), "later escape rejects");
            var noAbi = new ArrayList<>(input); noAbi.remove(0);
            require(AsmPatterns.foldPackedByteStackOr(noAbi).equals(noAbi), "pack requires compiler ABI");
            var changed = new ArrayList<>(input); changed.set(4, "\tld " + word.substring(1) + ", 1");
            require(AsmPatterns.foldPackedByteStackOr(changed).equals(changed), "spill low byte must be zero");
            var boundary = new ArrayList<>(input); boundary.add(7, ".Lentry:");
            require(AsmPatterns.foldPackedByteStackOr(boundary).equals(boundary), "pack contiguous CFG");
        }
    }
    private static Result execute(byte[] binary, int value, int flags, int seed) {
        Random random = new Random(seed);
        Memory memory = new Memory(binary);
        Registers registers = new Registers();
        registers.setSR(flags);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++)
            registers.setBankGP32(bank, pair, random.nextInt());
        registers.setXIX(random.nextInt()); registers.setXIY(random.nextInt()); registers.setXIZ(random.nextInt());
        registers.setXSP(0x6b00);
        memory.writeDword(0x6b00, 0x123456);
        memory.writeByte(0x6b04, value);
        memory.writeByte(0x6b05, random.nextInt());
        memory.writeWord(0x6b06, random.nextInt()); // full word, including overlapping high bits
        registers.setPC(0x200000);
        Cpu cpu = new Cpu(memory, registers);
        for (int step = 0; step < 100; step++) {
            if (registers.getPC() == 0x123456) {
                List<Integer> state = new ArrayList<>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(registers.getBankGP32(bank, pair));
                state.addAll(List.of(registers.getXIX(), registers.getXIY(), registers.getXIZ(), registers.getXSP(), registers.getSR()));
                for (int address = 0x6afc; address < 0x6b10; address++) state.add(memory.readByte(address));
                return new Result(state, cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("execution did not return");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("byte-lane-execution-");
        int executions = 0;
        for (String word : List.of("wa", "bc", "de", "hl"))
            for (String source : List.of("(xsp+4)", "255", word.equals("bc") ? "e" : "c")) {
                byte[][] binary = new byte[2][];
                for (int variant = 0; variant < 2; variant++) {
                    String name = word + "_" + executions + "_" + variant;
                    List<String> code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                    var input = new ArrayList<>(body(word, source));
                    // Observe the unchanged upper dword, and low/high bytes independently.
                    input.add(3, "\tld (xsp+8), x" + word);
                    code.addAll(variant == 0 ? input : AsmPatterns.foldByteLoadsToHighLanes(input));
                    code.add("\tend");
                    Files.write(dir.resolve(name + ".asm"), code);
                    Tlcs900Assembler.assembleBin(dir, name);
                    binary[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
                    if (variant == 1) require(binary[1].length < binary[0].length, "encoding size improves");
                }
                for (int value = 0; value < 256; value++) for (int flags : new int[]{0, 0xff, 0x100, 0x2ff, 0x300}) {
                    Result before = execute(binary[0], value, flags, value + flags);
                    Result after = execute(binary[1], value, flags, value + flags);
                    require(before.state.equals(after.state), "assembled register/memory/status equivalence " + word + " " + source);
                    require(after.cycles < before.cycles, "modeled cycles improve");
                    executions += 2;
                }
            }
        System.out.println("Byte-lane assembled execution: PASS (" + executions + " executions; artifacts " + dir + ")");
    }
    private static void packedAssembled() throws Exception {
        Path dir = Files.createTempDirectory("packed-byte-execution-");
        int executions = 0;
        for (String word : List.of("wa", "bc", "de", "hl")) {
            byte[][] binary = new byte[2][];
            for (int variant = 0; variant < 2; variant++) {
                String name = word + "_" + variant;
                List<String> code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(variant == 0 ? packed(word) : AsmPatterns.foldPackedByteStackOr(packed(word)));
                code.add("\tend");
                Files.write(dir.resolve(name + ".asm"), code);
                Tlcs900Assembler.assembleBin(dir, name);
                binary[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
                if (variant == 1) require(binary[1].length < binary[0].length, "pack encoding improves");
            }
            for (int high = 0; high < 256; high++) for (int low = 0; low < 256; low++) {
                // execute writes high at entry SP+4, low at SP+6; frame shifts
                // these to SP+8/+10. Observe all banks and private spill bytes.
                int seed = high * 256 + low;
                Result before = executePacked(binary[0], high, low, seed);
                Result after = executePacked(binary[1], high, low, seed);
                require(before.state.equals(after.state), "exhaustive byte-pair execution " + word);
                require(after.cycles < before.cycles, "pack modeled cycles improve");
                executions += 2;
            }
        }
        System.out.println("Packed-byte assembled execution: PASS (" + executions + " executions; artifacts " + dir + ")");
    }
    private static Result executePacked(byte[] binary, int high, int low, int seed) {
        // Seed all banks independently and supply both byte inputs explicitly.
        Memory memory = new Memory(binary);
        Registers registers = new Registers();
        Random random = new Random(seed);
        registers.setSR((seed & 3) * 256 | (seed & 255));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) registers.setBankGP32(bank, pair, random.nextInt());
        registers.setXIX(random.nextInt()); registers.setXIY(random.nextInt()); registers.setXIZ(random.nextInt());
        registers.setXSP(0x6b00); registers.setPC(0x200000);
        memory.writeDword(0x6b00, 0x123456);
        memory.writeWord(0x6b04, high | 0xa500); memory.writeWord(0x6b06, low | 0x5a00);
        Cpu cpu = new Cpu(memory, registers);
        for (int step = 0; step < 100; step++) {
            if (registers.getPC() == 0x123456) {
                List<Integer> state = new ArrayList<>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(registers.getBankGP32(bank, pair));
                state.addAll(List.of(registers.getXIX(), registers.getXIY(), registers.getXIZ(), registers.getXSP(), registers.getSR()));
                for (int at = 0x6afc; at < 0x6b10; at++) state.add(memory.readByte(at));
                return new Result(state, cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("packed execution did not return");
    }
    private static void run(Path dir, String tool, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("wine", Path.of("../../as/bin", tool).toAbsolutePath().normalize().toString()));
        command.addAll(List.of(args));
        Path log = dir.resolve("command.log");
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (process.waitFor() != 0) throw new AssertionError(Files.readString(log));
    }
}