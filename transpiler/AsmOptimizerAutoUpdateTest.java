import java.nio.file.*;
import java.util.*;
import sim.*;

/** Ordinary auto-update selection, including implicit pointer effects. */
public final class AsmOptimizerAutoUpdateTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> body(String... lines) {
        var out = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:"));
        for (String line : lines) out.add("\t" + line);
        out.add("\tret"); return out;
    }
    private static List<String> fold(List<String> input) {
        var out = AsmPatterns.foldAutoUpdateMemory(input);
        require(AsmPatterns.foldAutoUpdateMemory(out).equals(out), "idempotence");
        require(input != out, "does not mutate input");
        return out;
    }
    public static void main(String[] args) throws Exception {
        for (String base : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz")) {
            String data = base.equals("xwa") ? "bc" : "wa";
            for (String memory : List.of("(" + base + ")", "(" + base + "+0)")) {
                for (String op : List.of("ld", "cp", "sub", "add", "adc", "sbc", "and", "or", "xor")) {
                    var input = body(op + " " + data + ", " + memory, "inc 2, " + base);
                    var out = fold(input);
                    require(out.contains("\t" + op + " " + data + ", (" + base + "+)"), "post " + input);
                    var effects = AsmPatterns.autoUpdateEffects(out.get(2));
                    require(effects != null && effects.delta() == 2 && !effects.pre()
                        && effects.memoryRead() && !effects.memoryWrite()
                        && effects.reads().containsAll(AsmPatterns.registerBytes(base))
                        && effects.writes().containsAll(AsmPatterns.registerBytes(base)), "implicit effects");
                    if (op.equals("cp")) require(Collections.disjoint(effects.writes(), AsmPatterns.registerBytes(data)), "CP does not write data");
                }
                var pre = fold(body("dec 2, " + base, "ld " + data + ", " + memory));
                require(pre.contains("\tld " + data + ", (-" + base + ")"), "pre load");
                var store = fold(body("ld " + memory + ", " + data, "inc 2, " + base));
                require(store.contains("\tld (" + base + "+), " + data), "post store");
                var effects = AsmPatterns.autoUpdateEffects(store.get(2));
                require(effects.memoryWrite() && !effects.memoryRead() && effects.reads().containsAll(AsmPatterns.registerBytes(data)), "store effects");
            }
        }
        for (String data : List.of("a", "wa", "xwa")) {
            int size = AsmPatterns.width(data) / 8;
            require(fold(body("ld " + data + ", (xix)", "inc " + size + ", xix")).contains("\tld " + data + ", (xix+)"), "all widths");
            require(fold(body("dec " + size + ", xix", "ld (xix), " + data)).contains("\tld (-xix), " + data), "pre store widths");
        }
        for (String op : List.of("ldb", "ldw")) {
            int size = op.equals("ldb") ? 1 : 2;
            require(fold(body(op + " (xix), 42", "inc " + size + ", xix")).contains("\t" + op + " (xix+), 42"), "immediate stores");
        }
        var gap = fold(body("ld wa, (xix)", "add wa, 7", "ld (xiy), wa", "inc 2, xix"));
        require(gap.get(2).contains("(xix+)"), "streaming gap");
        var delayed = body("ld (xiy), xbc", "inc 4, xiy");
        for (int n = 0; n < 16; n++) {
            delayed.add(3, "\tld a, 7");
            delayed.add(3, "; delayed update comment");
        }
        var delayedOut = fold(delayed);
        require(delayedOut.contains("\tld (xiy+), xbc") && !delayedOut.contains("\tinc 4, xiy"), "delayed long store");
        var cc900 = new ArrayList<>(List.of("\tmodule test", "f_code section code large align=1,1",
                "\tpublic _f", "_f:", "\tld\t(xiy),xbc"));
        for (int n = 0; n < 16; n++) cc900.add("\tld\ta,7");
        cc900.addAll(List.of("\tinc\t4,xiy", "\tret"));
        var ccOut = AsmOptimizerCc900.transform(cc900, Set.of("foldAutoUpdateMemory"), false).lines();
        require(ccOut.contains("\tld\t(XIY+),XBC"), "cc900 delayed long store");
        var tooFar = body("ld (xiy), xbc", "inc 4, xiy");
        for (int n = 0; n < 34; n++) tooFar.add(3, "\tld a, 7");
        require(fold(tooFar).equals(tooFar), "bounded gap");
        String oldGap = System.getProperty("ngpc.autoUpdateMaxGap");
        try {
            System.setProperty("ngpc.autoUpdateMaxGap", "0");
            require(fold(body("ld (xiy), xbc", "ld a, 7", "inc 4, xiy"))
                    .equals(body("ld (xiy), xbc", "ld a, 7", "inc 4, xiy")), "configurable gap");
        } finally {
            if (oldGap == null) System.clearProperty("ngpc.autoUpdateMaxGap");
            else System.setProperty("ngpc.autoUpdateMaxGap", oldGap);
        }
        require(fold(body("dec 2, xix", "add wa, 7", "ld wa, (xix)")).get(3).contains("(-xix)"), "pre gap");
        for (String hazard : List.of("ld ix, 0", "ld qix, 0", "ld a, ixl", "ld xwa, xix", "ld (xix+2), wa",
                ".Lentry:", "jr Z, .Lentry", "call _opaque", "calr _opaque", "djnz bc, .Lentry",
                "push xwa", "pop xwa", "ldf 1", "exx", "unknown", "db 0", "ld xwa1, 0", "ld qwa, 0")) {
            var post = body("ld wa, (xix)", hazard, "inc 2, xix");
            require(fold(post).equals(post), "post barrier " + hazard);
            var pre = body("dec 2, xix", hazard, "ld wa, (xix)");
            require(fold(pre).equals(pre), "pre barrier " + hazard);
        }
        for (List<String> input : List.of(
                body("ld wa, (xhl)", "inc 4, xhl"), body("ld wa, (xhl+2)", "inc 2, xhl"),
                body("ld hl, (xhl)", "inc 2, xhl"), body("ld (xhl), qhl", "inc 2, xhl"),
                body("ld wa, (xsp)", "inc 2, xsp"), body("ld wa, (xhl)", "inc 2, xsp"),
                body("ld wa, (xhl)", "add xhl, 2"), body("ld wa, (xhl+)", "inc 2, xhl"),
                body("ld wa, (xhl0)", "inc 2, xhl0"))) require(fold(input).equals(input), "negative " + input);
        var comments = fold(body("LD\tWA, (XIX+0) ; load", "; gap", "inc 2, xix ; update"));
        require(comments.contains("\tLD\tWA, (xix+) ; load") && comments.contains("\t; update"), "comments/case/tabs");
        var fenced = body("ld wa, (xix)", "inc 2, xix");
        fenced.add(2, AsmOptimizer.PROTECTED_BEGIN + "_probe");
        fenced.add(fenced.size() - 1, AsmOptimizer.PROTECTED_END + "_probe");
        require(fold(fenced).equals(fenced), "protected function");
        var pipeline = AsmOptimizer.runPasses(body("ld (xhl), wa", "inc 2, xhl", "ld (04000h), xhl"), false, Set.of("foldAutoUpdateMemory"));
        require(pipeline.contains("\tld (xhl+), wa"), "pipeline dispatch");
        var cse = AsmPatterns.eliminateRedundantLoads(body("ld xix, 04000h", "ld xde, 7", "ld xiy, xix",
            "cp wa, (xix+)", "ld xix, 04000h", "ld xde, 7", "ld xiy, xix"));
        require(cse.stream().filter(s -> s.contains("ld xix, 04000h")).count() == 2, "CP invalidates pointer");
        require(cse.stream().filter(s -> s.contains("ld xde, 7")).count() == 1, "unrelated CSE survives");
        require(cse.stream().filter(s -> s.contains("ld xiy, xix")).count() == 2, "pointer source invalidation");
        String old = System.getProperty("ngpc.autoUpdateMemory");
        try {
            System.setProperty("ngpc.autoUpdateMemory", "false");
            var disabled = body("ld wa, (xix)", "inc 2, xix");
            require(AsmPatterns.foldAutoUpdateMemory(disabled).equals(disabled), "selection can be disabled");
        } finally {
            if (old == null) System.clearProperty("ngpc.autoUpdateMemory");
            else System.setProperty("ngpc.autoUpdateMemory", old);
        }
        if (Arrays.asList(args).contains("--assemble")) assembled();
        if (Arrays.asList(args).contains("--roms")) roms();
        System.out.println("AsmOptimizerAutoUpdateTest: PASS (" + checks + " checks)");
    }
    private static byte[] assemble(Path dir, String name, List<String> body) throws Exception {
        var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
        code.addAll(body); code.add("\tend");
        Files.write(dir.resolve(name + ".asm"), code);
        Tlcs900Assembler.assembleBin(dir, name);
        return Files.readAllBytes(dir.resolve(name + ".bin"));
    }
    private record Result(List<Integer> state, long cycles) {}
    private static Result execute(byte[] binary, int seed, int base, int pointer) {
        var memory = new Memory(binary); var r = new Registers(); var random = new Random(seed);
        r.setSR(0x800 | (seed & 255) | ((seed >> 8) & 3) << 8);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(random.nextInt()); r.setXIY(random.nextInt()); r.setXIZ(random.nextInt());
        r.setDword32(base, pointer);
        for (int at = 0x4000; at < 0x4020; at++) memory.writeByte(at, random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        var cpu = new Cpu(memory, r);
        for (int steps = 0; steps < 100; steps++) {
            if (r.getPC() == 0x123456) {
                var state = new ArrayList<Integer>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int at = 0x4000; at < 0x4020; at++) state.add(memory.readByte(at));
                for (int at = 0; at < 16; at++) state.add(memory.readByte(at));
                return new Result(state, cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("auto-update-"); int executions = 0;
        var delayed = body("ld (xiy), xbc", "inc 4, xiy");
        for (int n = 0; n < 16; n++) delayed.add(3, "\tld a, 7");
        byte[] delayedBefore = assemble(dir, "delayed-before", delayed);
        byte[] delayedAfter = assemble(dir, "delayed-after", fold(delayed));
        for (int seed = 0; seed < 32; seed++) {
            Result before = execute(delayedBefore, seed, 5, 0x4008), after = execute(delayedAfter, seed, 5, 0x4008);
            require(before.state().equals(after.state()) && after.cycles() < before.cycles(), "delayed store execution");
        }
        String[] bases = {"xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz"};
        for (int base = 0; base < bases.length; base++) for (String data : base == 0
                ? List.of("c", "bc", "xbc") : List.of("a", "wa", "xwa")) {
            int size = AsmPatterns.width(data) / 8;
            for (boolean pre : List.of(false, true)) for (boolean store : List.of(false, true)) {
                String access = store ? "ld (" + bases[base] + "), " + data : "ld " + data + ", (" + bases[base] + ")";
                var input = pre ? body("dec " + size + ", " + bases[base], access)
                    : body(access, "inc " + size + ", " + bases[base]);
                byte[] before = assemble(dir, "before", input), after = assemble(dir, "after", fold(input));
                require(after.length < before.length, "smaller encoding");
                for (int pointer : new int[]{0x4008, 0xab004008, 0x00ffffff, 0xffffffff, 0, 1, 2, 4}) {
                    for (int seed : new int[]{0, 1, 127, 255, 511, 767, 1023}) {
                        Result a = execute(before, seed, base, pointer), b = execute(after, seed, base, pointer);
                        require(a.state().equals(b.state()), "full state " + bases[base] + " " + data + " " + pre + " " + store + " ptr=" + Integer.toHexString(pointer));
                        if (pointer == 0x4008) require(b.cycles() < a.cycles(), "faster modeled cycles");
                        executions += 2;
                    }
                }
            }
        }
        for (String op : List.of("cp", "sub", "add", "adc", "sbc", "and", "or", "xor")) {
            var input = body(op + " wa, (xiz)", "inc 2, xiz");
            byte[] before = assemble(dir, "before", input), after = assemble(dir, "after", fold(input));
            for (int seed = 0; seed < 256; seed++) {
                require(execute(before, seed, 6, 0xab004008).state().equals(execute(after, seed, 6, 0xab004008).state()), "ALU flags " + op);
                executions += 2;
            }
        }
        for (boolean pre : List.of(false, true)) {
            var input = pre
                ? body("dec 2, xix", "dec 2, xiy", "ld wa, (xix)", "add wa, 7", "ld (xiy), wa")
                : body("ld wa, (xix)", "add wa, 7", "ld (xiy), wa", "inc 2, xix", "inc 2, xiy");
            // Give the other stream a stable mapped address in both variants.
            input.add(2, "\tld xiy, 04010h");
            byte[] before = assemble(dir, "before", input), after = assemble(dir, "after", fold(input));
            require(after.length < before.length, "stream smaller");
            for (int seed = 0; seed < 256; seed++) {
                require(execute(before, seed, 4, 0xab004008).state().equals(execute(after, seed, 4, 0xab004008).state()), "two-stream gap " + pre);
                executions += 2;
            }
        }
        System.out.println("Auto-update assembled: PASS (" + executions + " differential executions; " + dir + ")");
    }
    private static void roms() throws Exception {
        Path root = Path.of("..");
        Path scratch = Files.createTempDirectory("auto-update-roms-");
        for (String[] rom : new String[][]{{"pdroms3", "PDROMS3"}, {"xenon", "XENON"}, {"mode7", "MODE7"},
                {"bomberman", "BOMBERMAN"}, {"mix", "MIX"}, {"SAMPLE_2", "SAMPLE"}, {"pdroms4", "PDROMS401"}}) {
            Path file = root.resolve(rom[0]).resolve(rom[1] + ".asm");
            var input = Files.readAllLines(file); var out = fold(input);
            long before = input.stream().filter(s -> AsmPatterns.autoUpdateEffects(s) != null).count();
            long after = out.stream().filter(s -> AsmPatterns.autoUpdateEffects(s) != null).count();
            System.out.println(file + ": " + (after - before) + " new auto-update instructions (no ROM files changed)");
            if (!out.equals(input)) {
                Path candidate = scratch.resolve(rom[1] + ".asm"); Files.write(candidate, out);
                var includes = List.of(file.getParent().toAbsolutePath(), root.resolve("asm").toAbsolutePath());
                boolean caseSensitive = Set.of("xenon", "bomberman", "mix").contains(rom[0]); // ASM_FLAGS=-U
                byte[] baseline = Tlcs900Assembler.assemble(file, file.toString(), caseSensitive, includes, true).rom();
                byte[] optimized = Tlcs900Assembler.assemble(candidate, candidate.toString(), caseSensitive, includes, true).rom();
                require(optimized.length <= baseline.length, "ROM size did not increase");
                System.out.println(rom[1] + ": assembled in isolation, " + baseline.length + " -> " + optimized.length + " bytes");
            }
        }
    }
}
