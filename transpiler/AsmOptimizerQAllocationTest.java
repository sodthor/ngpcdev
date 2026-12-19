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
            var output = AsmOptimizerQAllocation.runLanes(input);
            require(output.contains("\tpush x" + pair) && output.contains("\tpop x" + pair), "index byte Q save " + pair);
            require(output.contains("\tld q" + pair + "l, a") && output.contains("\tld q" + pair + "h, 77"), "index Q byte lanes " + pair);
            require(output.contains("\tinc 1, q" + pair + "l") && output.contains("\tdec 3, q" + pair + "h"), "index Q byte inc/dec " + pair);
        }
        // A loop-body compare against a home that moved to a Q lane must stay one instruction:
        // `ld a, qc ; cp a, imm` -> `cp qc, imm` exactly as for a banked byte (regression: +17 cycles per iteration).
        for (String source : List.of("rde1", "qc", "qe", "qb", "qw", "ql", "qixl", "qixh", "qizl", "qizh")) {
            var compare = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_cmp:", "\tld a, " + source, "\tcp a, 097h",
                "\tjrl UGT, .Lbb_out", ".Lbb_out:", "\tld a, 0", "\tret"));
            if (source.equals("rde1")) compare.set(2, "\tld a, re1");
            var folded = AsmPatterns.foldLoadIntoImmediateCompare(compare);
            String operand = source.equals("rde1") ? "re1" : source;
            require(folded.contains("\tcp " + operand + ", 097h") && folded.size() == compare.size() - 1, "compare folds into " + operand);
        }
        for (String wq : List.of("qbc", "qix", "qiz")) {
            var wordCompare = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_cmp:", "\tld wa, " + wq, "\tcp wa, 1234",
                "\tjrl UGT, .Lbb_out", ".Lbb_out:", "\tld wa, 0", "\tret"));
            require(AsmPatterns.foldLoadIntoImmediateCompare(wordCompare).contains("\tcp " + wq + ", 1234"), "word compare folds into " + wq);
        }
        // Banked home with cp home, imm is still eligible for runLanes.
        var cmpBank = byteFixture("bc", "rde2"); cmpBank.add(cmpBank.size() - 3, "\tcp re2, 098h");
        require(AsmOptimizerQAllocation.runLanes(cmpBank).contains("\tcp qc, 098h"), "cp home, imm moves to Q byte");
        // Both byte lanes written before word read: sound, moves to Q.
        var wordAfterBytes = byteFixture("bc", "rde2"); wordAfterBytes.add(wordAfterBytes.size() - 3, "\tld wa, rde2");
        require(AsmOptimizerQAllocation.runLanes(wordAfterBytes).contains("\tld wa, qbc"), "word read after both bytes defined");
        // Only low byte written before word read: high byte is incoming caller value, must stay banked.
        var partialWord = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_part:", "\tpush bc", "\tpush rde2",
            "\tld re2, a", "\tld wa, rde2", "\tpop rde2", "\tpop bc", "\tret"));
        require(AsmOptimizerQAllocation.runLanes(partialWord).equals(partialWord), "partial byte write before word read stays banked");
        // Word written before byte read: both lanes are defined, moves to Q.
        var mixedWord = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_mix:", "\tpush bc", "\tpush rde2",
            "\tld rde2, wa", "\tld a, re2", "\tadd wa, rde2", "\tpop rde2", "\tpop bc", "\tret"));
        var mixedOut = AsmOptimizerQAllocation.runLanes(mixedWord);
        require(mixedOut.contains("\tld qbc, wa") && mixedOut.contains("\tld a, qc"), "word defined, byte read moves to Q");

        // Private stack spill slot promotion: pair of 8-bit slots packed into one Q word, plus incoming arg shift.
        var stackPair = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_spair:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush bc", "\tadd xsp, -4",
            "\tld a, (xsp+10)", "\tld (xsp+0), a", "\tldb (xsp+2), 5",
            "\tld a, (xsp+0)", "\tadd a, (xsp+2)", "\tcpb (xsp+0), 0", "\tincb 1, (xsp+2)",
            "\tadd xsp, 4", "\tpop bc", "\tret"));
        var stackOut = AsmOptimizerQAllocation.runLanes(stackPair);
        require(stackOut.contains("\tld qa, a") && stackOut.contains("\tld qw, 5"), "caller-saved QWA packs two byte stack slots");
        require(stackOut.contains("\tadd a, qw") && stackOut.contains("\tcp qa, 0") && stackOut.contains("\tinc 1, qw"), "stack ops rewritten to QWA lanes");
        require(stackOut.contains("\tld a, (xsp+10)"), "CALLER_FREE does not shift incoming arg offset");
        // When QWA/QHL are busy (32-bit xwa/xhl), GROW_PUSH grows push bc -> push xbc and shifts incoming args by +2.
        var stackGrow = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_sgrow:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush bc", "\tadd xsp, -4",
            "\tld xwa, 0", "\tld xhl, 0",
            "\tld wa, (xsp+10)", "\tld (xsp+0), wa", "\tld a, (xsp+0)", "\tor wa, (xsp+0)",
            "\tadd xsp, 4", "\tpop bc", "\tret"));
        var growOut = AsmOptimizerQAllocation.runLanes(stackGrow);
        require(growOut.contains("\tpush xbc") && growOut.contains("\tpop xbc"), "GROW_PUSH upgrades push bc -> push xbc");
        require(growOut.contains("\tld wa, (xsp+12)"), "incoming stack arg shifted by +2");
        require(growOut.contains("\tld qbc, wa") && growOut.contains("\tld a, qc") && growOut.contains("\tor wa, qbc"), "mixed 16+8 slot maps to qbc/qc");
        // 16-bit incw (mem) sets flags whereas 16-bit inc qbc does not: must not promote.
        var incwSlot = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_incw:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush bc", "\tadd xsp, -4", "\tld (xsp+0), wa", "\tincw 1, (xsp+0)", "\tld wa, (xsp+0)",
            "\tadd xsp, 4", "\tpop bc", "\tret"));
        require(AsmOptimizerQAllocation.runLanes(incwSlot).equals(incwSlot), "incw (xsp+N) kept on stack for flag safety");
        // Shared dot-local labels across two functions must not block allocation.
        var dotLocal = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,
            "_f1:", "\tjr .Lsel_f_1", ".Lsel_f_1:", "\tret",
            "_f2:", "\tpush bc", "\tpush rde2", "\tjr Z, .Lsel_f_1", ".Lsel_f_1:",
            "\tld rde2, wa", "\tadd wa, rde2", "\tpop rde2", "\tpop bc", "\tret"));
        require(AsmOptimizerQAllocation.runLanes(dotLocal).contains("\tld qbc, wa"), "dot-local label in another function does not block");
        // foldPushRegistersAndStack folds `ld wa, qbc ; push wa` -> `push qbc`.
        var pushQ = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_pq:", "\tld wa, qbc", "\tpush wa", "\tcall _callee", "\tinc 2, xsp", "\tret"));
        require(AsmPatterns.foldPushRegistersAndStack(pushQ).contains("\tpush qbc"), "push qbc folded");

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
        for (String pair : List.of("wa", "bc", "de", "hl", "ix", "iy", "iz"))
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
        // Assembled execution check for private stack slot promotion (both mixed 16+8 and byte-pair packing with incoming args).
        var slotProg = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_slotexec:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush bc", "\tpush ix", "\tadd xsp, -6",
            "\tld xwa, 012345678h", "\tld xhl, 0",
            "\tld wa, (xsp+14)", "\tld (xsp+0), wa", "\tldb (xsp+2), 7", "\tld (xsp+4), a",
            "\tld a, (xsp+0)", "\tadd a, (xsp+2)", "\tincb 1, (xsp+4)", "\tadd a, (xsp+4)",
            "\tor wa, (xsp+0)", "\tcpb (xsp+2), 7",
            "\tadd xsp, 6", "\tpop ix", "\tpop bc", "\tret"));
        var slotOpt = AsmOptimizerQAllocation.runLanes(slotProg);
        require(slotOpt.contains("\tpush xbc") && slotOpt.contains("\tpush xix"), "both stack-slot Q hosts used");
        byte[][] slotBin = new byte[2][];
        for (int v = 0; v < 2; v++) {
            var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
            code.addAll(v == 0 ? slotProg : slotOpt); code.add("\tend");
            String name = "slotexec" + v; Files.write(dir.resolve(name + ".asm"), code);
            Tlcs900Assembler.assembleBin(dir, name);
            slotBin[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
        }
        for (int seed = 0; seed < 64; seed++) {
            var before = execute(slotBin[0], seed); var after = execute(slotBin[1], seed);
            require(before.state().equals(after.state()), "stack slot promotion full state seed " + seed);
            require(after.cycles() < before.cycles(), "stack slot promotion saves cycles"); executions += 2;
        }
        System.out.println("Q allocation assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}