import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerQAllocationTest {
    private static int checks;
    private static void require(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static List<String> fixture(String pair, String bank) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tpush " + pair, "\tpush " + bank,
            "\tld " + bank + ", wa", "\tld " + pair + ", 1234", "\tadd wa, " + bank,
            "\tinc 1, " + bank, "\tdec 1, " + bank,
            "\tsub wa, " + bank, "\tadc wa, " + bank, "\tsbc wa, " + bank,
            "\tand wa, " + bank, "\tor wa, " + bank, "\txor wa, " + bank, "\tcp wa, " + bank,
            "\tld " + bank + ", 5678", "\tld hl, " + bank, "\tld (04000h), hl",
            "\tpop " + bank, "\tpop " + pair, "\tret"));
    }
    private static List<String> byteFixture(String pair, String bank) {
        String number = bank.substring(3), bankPair = bank.substring(1, 3);
        String hi = "r" + bankPair.charAt(0) + number, lo = "r" + bankPair.charAt(1) + number;
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tpush " + pair, "\tpush " + bank,
            "\tld " + lo + ", a", "\tld " + hi + ", 77", "\tadd a, " + lo, "\tsub a, " + hi,
            "\tadc a, " + lo, "\tsbc a, " + hi, "\tand a, " + lo, "\tor a, " + hi, "\txor a, " + lo, "\tcp a, " + hi,
            "\tinc 1, " + lo, "\tdec 3, " + hi, "\tld l, " + hi, "\tld a, " + lo,
            "\tld (04000h), a", "\tld (04001h), l", "\tpop " + bank, "\tpop " + pair, "\tret"));
    }
    private static void byteLanes() {
        var lanesOf = new HashMap<String, Set<String>>();
        for (String n : List.of("a", "w", "c", "b", "e", "d", "l", "h", "qa", "qw", "qc", "qb", "qe", "qd", "ql", "qh")) {
            lanesOf.put(n, AsmPatterns.registerBytes(n));
            require(lanesOf.get(n).size() == 1, "one physical byte for " + n);
        }
        for (String pair : List.of("wa", "bc", "de", "hl")) {
            Set<String> upper = new HashSet<>(AsmPatterns.registerBytes("q" + pair));
            Set<String> bytes = new HashSet<>(lanesOf.get("q" + pair.charAt(0)));
            bytes.addAll(lanesOf.get("q" + pair.charAt(1)));
            require(bytes.equals(upper), "Q bytes tile the Q word " + pair);
            require(Collections.disjoint(upper, AsmPatterns.registerBytes(pair)), "Q word disjoint from word " + pair);
            require(AsmPatterns.registerBytes("x" + pair).containsAll(bytes), "Q bytes inside the long register " + pair);
            require(!lanesOf.get("q" + pair.charAt(0)).equals(lanesOf.get("q" + pair.charAt(1))), "distinct Q bytes " + pair);
        }
        require(!lanesOf.get("qa").equals(lanesOf.get("a")) && !lanesOf.get("qw").equals(lanesOf.get("w")), "Q byte is not the low byte");
    }
    public static void main(String[] args) throws Exception {
        byteLanes();
        for (String pair : List.of("wa", "bc", "de", "hl"))
            for (String bank : List.of("rwa1", "rbc1", "rde1", "rhl1", "rwa2", "rbc2", "rde2", "rhl2")) {
                var input = byteFixture(pair, bank); var output = AsmOptimizerQAllocation.runLanes(input);
                require(AsmOptimizerQAllocation.run(input).equals(input), "word-only allocation keeps byte homes banked");
                require(output.contains("\tpush x" + pair) && output.contains("\tpop x" + pair), "byte home combined save " + pair + bank);
                require(output.contains("\tld q" + pair.charAt(1) + ", a") && output.contains("\tld q" + pair.charAt(0) + ", 77"),
                    "byte aliases renamed to the Q lanes " + pair + bank);
                require(output.contains("\tinc 1, q" + pair.charAt(1)) && output.contains("\tdec 3, q" + pair.charAt(0)), "byte inc/dec");
                require(output.size() == input.size() - 2, "byte home: two instructions saved");
                require(AsmOptimizerQAllocation.runLanes(output).equals(output), "byte home idempotence");
                String number = bank.substring(3), bankPair = bank.substring(1, 3);
                String hi = "r" + bankPair.charAt(0) + number, lo = "r" + bankPair.charAt(1) + number;
                // Each of these must keep the home banked: undefined word read, two-R form, banked ALU
                // destination, memory operand, and a long alias of the same bank register.
                for (String hazard : List.of("\tld wa, " + bank, "\tld " + hi + ", " + lo, "\tadd " + lo + ", 3",
                        "\tld (04002h), " + lo, "\tld x" + bankPair + number + ", 0")) {
                    var blocked = byteFixture(pair, bank); blocked.add(4, hazard);
                    require(AsmOptimizerQAllocation.runLanes(blocked).equals(blocked), "byte hazard kept banked: " + hazard);
                }
                var readFirst = byteFixture(pair, bank); readFirst.add(4, "\tld a, " + lo);
                require(AsmOptimizerQAllocation.runLanes(readFirst).equals(readFirst), "incoming byte value not replaced");
            }
        for (String pair : List.of("ix", "iy", "iz")) {
            var input = byteFixture(pair, "rbc1");
            require(AsmOptimizerQAllocation.runLanes(input).equals(input), "no Q byte lanes in index registers");
        }
        // A loop-body compare against a home that moved to a Q lane must stay one instruction:
        // `ld a, qc ; cp a, imm` -> `cp qc, imm` exactly as for a banked byte (regression: +17 cycles per iteration).
        for (String source : List.of("rde1", "qc", "qe", "qb", "qw", "ql")) {
            var compare = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_cmp:", "\tld a, " + source, "\tcp a, 097h",
                "\tjrl UGT, .Lbb_out", ".Lbb_out:", "\tld a, 0", "\tret"));
            if (source.equals("rde1")) compare.set(2, "\tld a, re1");
            var folded = AsmPatterns.foldLoadIntoImmediateCompare(compare);
            String operand = source.equals("rde1") ? "re1" : source;
            require(folded.contains("\tcp " + operand + ", 097h") && folded.size() == compare.size() - 1, "compare folds into " + operand);
        }
        var wordCompare = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_cmp:", "\tld wa, qbc", "\tcp wa, 1234",
            "\tjrl UGT, .Lbb_out", ".Lbb_out:", "\tld wa, 0", "\tret"));
        require(AsmPatterns.foldLoadIntoImmediateCompare(wordCompare).contains("\tcp qbc, 1234"), "word compare folds into a Q word");
        var wordAfterBytes = byteFixture("bc", "rde2"); wordAfterBytes.add(wordAfterBytes.size() - 3, "\tld wa, rde2");
        require(AsmOptimizerQAllocation.runLanes(wordAfterBytes).equals(wordAfterBytes), "word read of a byte-defined home");
        var mixedWord = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_mix:", "\tpush bc", "\tpush rde2",
            "\tld rde2, wa", "\tld a, re2", "\tadd wa, rde2", "\tpop rde2", "\tpop bc", "\tret"));
        require(AsmOptimizerQAllocation.runLanes(mixedWord).equals(mixedWord), "word defined, byte read: stays banked");

        for (String pair : List.of("wa", "bc", "de", "hl", "ix", "iy", "iz"))
            for (String bank : List.of("rwa1", "rbc1", "rde1", "rhl1", "rwa2", "rbc2", "rde2", "rhl2")) {
                var input = fixture(pair, bank); var output = AsmOptimizerQAllocation.run(input);
                require(output.contains("\tpush x" + pair) && output.contains("\tpop x" + pair), "combined save " + pair + bank);
                require(output.contains("\tld q" + pair + ", wa") && output.contains("\tadd wa, q" + pair), "renamed definitions/uses");
                require(output.size() == input.size() - 2, "two instructions saved");
                require(AsmOptimizerQAllocation.run(output).equals(output), "idempotence");
                for (String hazard : List.of("\tld x" + pair + ", 0", "\tld wa, q" + pair, "\tcall _opaque", "\tunknown", "\tld sr, 0", "\tincf",
                        "\tld wa, " + bank.replaceFirst("r(..)", "r$1"), "\tld a, r" + bank.charAt(2) + bank.charAt(3))) {
                    var blocked = fixture(pair, bank); blocked.add(4, hazard);
                    require(AsmOptimizerQAllocation.run(blocked).equals(blocked), "barrier " + hazard);
                }
                var readFirst = fixture(pair, bank); readFirst.add(4, "\tld wa, " + bank);
                require(AsmOptimizerQAllocation.run(readFirst).equals(readFirst), "incoming bank value not replaced");
                var bypass = fixture(pair, bank); bypass.add(4, "\tjr Z, .Luse"); bypass.add(6, ".Luse:");
                require(AsmOptimizerQAllocation.run(bypass).equals(bypass), "definition bypass");
            }
        var noAbi = fixture("bc", "rde2"); noAbi.remove(0);
        require(AsmOptimizerQAllocation.run(noAbi).equals(noAbi), "ABI");
        var address = fixture("bc", "rde2"); address.add(6, "\tld wa, (rde2)");
        require(AsmOptimizerQAllocation.run(address).equals(address), "address operand");
        var upperCase = fixture("bc", "rde2"); upperCase.replaceAll(s -> s.toUpperCase(Locale.ROOT));
        upperCase.set(0, AsmPatterns.BANK_ZERO_ABI);
        require(AsmOptimizerQAllocation.run(upperCase).stream().anyMatch(s -> s.strip().equals("LD qbc, WA")), "case-insensitive rewriting");
        var framed = fixture("bc", "rde2"); framed.add(4, "\tdec 8, xsp");
        framed.add(5, "\tld wa, (xsp+16)"); framed.add(framed.size() - 3, "\tadd xsp, 8");
        require(AsmOptimizerQAllocation.run(framed).contains("\tld wa, (xsp+16)"), "argument offsets unchanged");
        require(AsmOptimizerQAllocation.run(framed).contains("\tpush xbc"), "mixed stack frame");
        var combined = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_multi:",
            "\tpush bc", "\tpush de", "\tpush rhl1", "\tpush rwa2", "\tld rhl1, wa", "\tld rwa2, hl",
            "\tadd wa, rhl1", "\tadd hl, rwa2", "\tpop rwa2", "\tpop rhl1", "\tpop de", "\tpop bc", "\tret"));
        var mapped = AsmOptimizerQAllocation.run(combined);
        require(mapped.contains("\tpush xbc") && mapped.contains("\tpush xde"), "multiple disjoint Q allocations");
        require(mapped.contains("\tld qbc, wa") && mapped.contains("\tld qde, hl"), "distinct homes");
        var duplicate = fixture("bc", "rde2"); duplicate.add(4, "\tpush rde2"); duplicate.add(duplicate.size() - 3, "\tpop rde2");
        require(AsmOptimizerQAllocation.run(duplicate).equals(duplicate), "duplicate saves rejected");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerQAllocationTest: PASS (" + checks + " checks)");
    }
    record Result(List<Integer> state, long cycles) {}
    static Result execute(byte[] binary, int seed) {
        var memory = new Memory(binary); var r = new Registers(); var random = new Random(seed);
        r.setSR(0x800 | (seed & 255));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(random.nextInt()); r.setXIY(random.nextInt()); r.setXIZ(random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        var cpu = new Cpu(memory, r);
        for (int i = 0; i < 100; i++) {
            if (r.getPC() == 0x123456) {
                var state = new ArrayList<Integer>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int at = 0x4000; at < 0x4010; at++) state.add(memory.readByte(at));
                for (int at = 0x6b00; at < 0x6b10; at++) state.add(memory.readByte(at));
                return new Result(state, cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("q-allocation-"); int executions = 0;
        for (String pair : List.of("wa", "bc", "de", "hl", "ix", "iy", "iz"))
            for (String bank : List.of("rwa1", "rbc1", "rde1", "rhl1", "rwa2", "rbc2", "rde2", "rhl2")) {
                var input = fixture(pair, bank);
                // WA/HL are also computation temporaries: avoid their upper
                // lanes, and restore every live lane through the paired save.
                byte[][] binary = new byte[2][];
                for (int v = 0; v < 2; v++) {
                    var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                    code.addAll(v == 0 ? input : AsmOptimizerQAllocation.run(input)); code.add("\tend");
                    String name = pair + bank + v; Files.write(dir.resolve(name + ".asm"), code);
                    Tlcs900Assembler.assembleBin(dir, name);
                    binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
                }
                require(binary[1].length == binary[0].length - 6, "six bytes saved");
                for (int seed = 0; seed < 64; seed++) {
                    var before = execute(binary[0], seed); var after = execute(binary[1], seed);
                    require(before.state().equals(after.state()), "full state " + pair + bank + seed);
                    require(before.cycles() - after.cycles() == 50, "50 modeled cycles saved"); executions += 2;
                }
            }
        for (String pair : List.of("wa", "bc", "de", "hl"))
            for (String bank : List.of("rwa1", "rbc1", "rde1", "rhl1", "rwa2", "rbc2", "rde2", "rhl2")) {
                var input = byteFixture(pair, bank); var rewritten = AsmOptimizerQAllocation.runLanes(input);
                byte[][] binary = new byte[2][];
                for (int v = 0; v < 2; v++) {
                    var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                    code.addAll(v == 0 ? input : rewritten); code.add("\tend");
                    String name = "byte" + pair + bank + v; Files.write(dir.resolve(name + ".asm"), code);
                    Tlcs900Assembler.assembleBin(dir, name);
                    binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
                }
                require(binary[1].length == binary[0].length - 6, "six bytes saved (byte home)");
                for (int seed = 0; seed < 64; seed++) {
                    var before = execute(binary[0], seed); var after = execute(binary[1], seed);
                    require(before.state().equals(after.state()), "full state, byte home " + pair + bank + seed);
                    require(before.cycles() - after.cycles() == 50, "50 modeled cycles saved (byte home)"); executions += 2;
                }
            }
        System.out.println("Q allocation assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}