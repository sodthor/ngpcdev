import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerByteReturnTest {
    private static int checks;
    private static void require(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static List<String> fixture(String source, String temp, String dest, String zero) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tcall _leaf",
            "\tld (04000h), " + dest, "\tld " + temp + ", 0", "\tld " + zero + ", 0", "\tcp " + dest + ", 0", "\tret",
            "_leaf:", "\tpush xix", "\txor " + zero + ", " + zero,
            "\tld " + temp + ", " + source, "\tld " + dest + ", " + temp, "\tpop xix", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String[] roles : List.of(new String[]{"b", "a", "l", "w"}, new String[]{"c", "e", "h", "d"},
                new String[]{"d", "l", "a", "h"})) {
            var input = fixture(roles[0], roles[1], roles[2], roles[3]); var output = AsmPatterns.foldByteReturnCopies(input);
            require(output.contains("\tld " + roles[2] + ", " + roles[0]), "direct byte copy");
            require(output.size() == input.size() - 2, "copy and zero removed");
            require(AsmPatterns.foldByteReturnCopies(output).equals(output), "idempotence");
            for (String hazard : List.of("\tld (04004h), " + roles[1], "\tadc wa, 0", "\tpush sr", "\tcall _opaque")) {
                var blocked = new ArrayList<>(input); blocked.add(3, hazard);
                var changed = AsmPatterns.foldByteReturnCopies(blocked);
                if (hazard.contains(roles[1]) && hazard.startsWith("\tld")) require(changed.contains("\tld " + roles[1] + ", " + roles[0]), "live intermediate");
                else require(changed.contains("\txor " + roles[3] + ", " + roles[3]), "live/opaque flags");
            }
            var liveZero = new ArrayList<>(input); liveZero.add(3, "\tld (04004h), " + roles[3]);
            require(AsmPatterns.foldByteReturnCopies(liveZero).contains("\txor " + roles[3] + ", " + roles[3]), "live zero lane");
            var escape = new ArrayList<>(input); escape.add("\tdd _leaf");
            require(AsmPatterns.foldByteReturnCopies(escape).equals(escape), "address taken");
            var entry = new ArrayList<>(input); entry.add(12, ".Lentry:");
            require(!AsmPatterns.foldByteReturnCopies(entry).contains("\tld " + roles[2] + ", " + roles[0]), "alternate entry between copies");
        }
        var noCaller = new ArrayList<>(fixture("b", "a", "l", "w").subList(8, 15)); noCaller.add(0, AsmPatterns.BANK_ZERO_ABI);
        require(AsmPatterns.foldByteReturnCopies(noCaller).equals(noCaller), "no caller ABI guessed");
        shiftAndStackChecks(Arrays.asList(args).contains("--assemble"));
        copyThroughTemporaryChecks();
        if (Arrays.asList(args).contains("--assemble")) {
            assembled();
            assembledCopyThroughTemporary();
        }
        System.out.println("AsmOptimizerByteReturnTest: PASS (" + checks + " checks)");
    }
    private static void copyThroughTemporaryChecks() {
        List<String> base = List.of(AsmPatterns.BANK_ZERO_ABI, "_f:", "\tld xwa, xhl", "\tld xde2, xwa",
            "\tld xwa, 0", "\tld (04000h), xwa", "\tret");
        var folded = AsmPatterns.foldCopyThroughDeadTemporary(base);
        require(folded.contains("\tld xde2, xhl") && !folded.contains("\tld xwa, xhl"), "copy bypasses dead temporary");
        require(AsmPatterns.foldCopyThroughDeadTemporary(folded).equals(folded), "copy bypass fixed point");
        var reverse = new ArrayList<>(base); reverse.set(2, "\tld xwa, xbc2"); reverse.set(3, "\tld xhl, xwa");
        require(AsmPatterns.foldCopyThroughDeadTemporary(reverse).contains("\tld xhl, xbc2"), "bank source bypass");
        var bothBanked = new ArrayList<>(base); bothBanked.set(2, "\tld xwa, xbc1");
        require(AsmPatterns.foldCopyThroughDeadTemporary(bothBanked).equals(bothBanked), "no bank-to-bank copy");
        for (String live : List.of("\tld (04004h), xwa", "\tld (04004h), wa", "\tld (04004h), qwa", "\tcall _opaque")) {
            var blocked = new ArrayList<>(base); blocked.add(4, live);
            require(AsmPatterns.foldCopyThroughDeadTemporary(blocked).equals(blocked), "live temporary " + live);
        }
        var overwritten = new ArrayList<>(base); overwritten.set(3, "\tld xhl, xwa");
        require(AsmPatterns.foldCopyThroughDeadTemporary(overwritten).equals(overwritten), "same-register copy rejected");
        var partial = new ArrayList<>(base);
        partial.set(4, "\tld wa, 0");
        partial.add(5, "\tld (04004h), qwa");
        require(AsmPatterns.foldCopyThroughDeadTemporary(partial).equals(partial), "low overwrite retains live upper word");
        partial.set(5, "\textz xwa");
        require(AsmPatterns.foldCopyThroughDeadTemporary(partial).contains("\tld xde2, xhl"),
            "partial overwrite followed by upper-word clear");
        for (String hazard : List.of("\tincf", "\tld sr, 0")) {
            var bankSwitch = new ArrayList<>(base); bankSwitch.add(2, hazard);
            require(AsmPatterns.foldCopyThroughDeadTemporary(bankSwitch).equals(bankSwitch), "bank state barrier " + hazard);
        }
        var unmarked = new ArrayList<>(base); unmarked.remove(0);
        require(AsmPatterns.foldCopyThroughDeadTemporary(unmarked).equals(unmarked), "copy bypass ABI required");
        var entry = new ArrayList<>(base); entry.add(3, ".Lentry:");
        require(AsmPatterns.foldCopyThroughDeadTemporary(entry).equals(entry), "no alternate entry between copies");
        var protectedInput = new ArrayList<>(base);
        protectedInput.add(2, AsmOptimizer.PROTECTED_BEGIN + "f"); protectedInput.add(AsmOptimizer.PROTECTED_END);
        require(AsmPatterns.foldCopyThroughDeadTemporary(protectedInput).equals(protectedInput), "protected copy bypass");
    }

    private static void assembledCopyThroughTemporary() throws Exception {
        Path dir = Files.createTempDirectory("copy-through-temporary-");
        int executions = 0;
        for (String[] roles : List.of(new String[]{"xhl", "xde2"}, new String[]{"xiy", "xbc1"},
                new String[]{"xbc2", "xhl"}, new String[]{"xbc", "xde"})) {
            var input = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
                "\tld xwa, " + roles[0], "\tld " + roles[1] + ", xwa",
                "\tld wa, 01234h", "\textz wa", "\tsla 4, wa",
                "\tld (04000h), a", "\textz xwa", "\tld xwa, " + roles[1],
                "\tld (04004h), xwa", "\tret"));
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : AsmPatterns.foldCopyThroughDeadTemporary(input)); code.add("\tend");
                String name = roles[0] + roles[1] + v; Files.write(dir.resolve(name + ".asm"), code);
                Tlcs900Assembler.assembleBin(dir, name);
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller direct copy " + Arrays.toString(roles));
            for (int seed = 0; seed < 256; seed++) {
                var before = AsmOptimizerQAllocationTest.execute(binary[0], seed);
                var after = AsmOptimizerQAllocationTest.execute(binary[1], seed);
                require(before.state().equals(after.state()), "copy bypass full register/RAM/flags state");
                require(after.cycles() < before.cycles(), "copy bypass modeled speedup");
                executions += 2;
            }
        }
        System.out.println("Copy through temporary: PASS (" + executions + " assembled executions; " + dir + ")");
    }

    private static List<String> shiftFixture(String source, String temp, String op, int count) {
        String lowSource = source.substring(1), lowTemp = temp.substring(1);
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tcall _leaf",
            "\tld (04000h), " + lowSource, "\tld " + source + ", 0", "\tld " + temp + ", 0",
            "\tcp wa, 0", "\tret", "_leaf:", "\tld " + temp + ", " + source,
            "\t" + op + " " + count + ", " + temp, "\tld " + lowSource + ", " + lowTemp, "\tret"));
    }

    private static List<String> stackFixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tcall _leaf", "\tcp wa, 0", "\tret",
            "_leaf:", "\tadd xsp, -20", "\tinc 8, xsp", "\tsrl 15, xhl", "\tadd xsp, 12 ; free frame", "\tret"));
    }

    private static void shiftAndStackChecks(boolean assemble) throws Exception {
        List<List<String>> fixtures = new ArrayList<>();
        for (String[] roles : List.of(new String[]{"xhl", "xwa", "srl", "15"},
                new String[]{"xbc", "xde", "sra", "7"}, new String[]{"wa", "de", "sla", "1"},
                new String[]{"hl", "bc", "srl", "8"}, new String[]{"xix", "xiy", "srl", "16"})) {
            var input = shiftFixture(roles[0], roles[1], roles[2], Integer.parseInt(roles[3]));
            var output = AsmPatterns.foldNarrowingShiftCopies(input);
            require(output.contains("\t" + roles[2] + " " + roles[3] + ", " + roles[0])
                && !output.contains("\tld " + roles[1] + ", " + roles[0]), "retarget narrowing shift " + roles[0]);
            require(AsmPatterns.foldNarrowingShiftCopies(output).equals(output), "narrowing shift fixed point");
            fixtures.add(input);
            for (String live : List.of(roles[0], roles[1])) {
                var blocked = new ArrayList<>(input);
                blocked.add(3, "\tld (04004h), " + live);
                require(AsmPatterns.foldNarrowingShiftCopies(blocked).equals(blocked), "live changed return lanes " + live);
            }
        }
        var shift = fixtures.get(0);
        var escaped = new ArrayList<>(shift); escaped.add("\tdd _leaf");
        require(AsmPatterns.foldNarrowingShiftCopies(escaped).equals(escaped), "address-taken shift return");
        var unmarked = new ArrayList<>(shift); unmarked.remove(0);
        require(AsmPatterns.foldNarrowingShiftCopies(unmarked).equals(unmarked), "shift return ABI required");
        var protectedInput = new ArrayList<>(shift);
        protectedInput.add(8, AsmOptimizer.PROTECTED_BEGIN + "leaf"); protectedInput.add(AsmOptimizer.PROTECTED_END);
        require(AsmPatterns.foldNarrowingShiftCopies(protectedInput).equals(protectedInput), "protected narrowing shift");
        var alternate = new ArrayList<>(shift); alternate.add(10, ".Lentry:");
        require(AsmPatterns.foldNarrowingShiftCopies(alternate).equals(alternate), "no alternate shift entry");
        for (int count : List.of(0, 17)) {
            var invalid = shiftFixture("xhl", "xwa", "srl", count);
            require(AsmPatterns.foldNarrowingShiftCopies(invalid).equals(invalid), "unsupported shift count " + count);
        }
        for (String alias : List.of("qwa", "qhl")) {
            var liveUpper = new ArrayList<>(shift); liveUpper.add(3, "\tld (04004h), " + alias);
            require(AsmPatterns.foldNarrowingShiftCopies(liveUpper).equals(liveUpper), "live upper-word alias " + alias);
            liveUpper.add(3, "\textz " + alias);
            require(AsmPatterns.foldNarrowingShiftCopies(liveUpper).equals(liveUpper), "upper-word EXTZ retains its low byte " + alias);
        }
        var nested = new ArrayList<>(shift);
        nested.add(4, "\tcall _leaf");
        nested.addAll(nested.indexOf("_leaf:") + 1,
            List.of("\tld xwa, 012345678h", "\tpushw 1", "\tcall _wrapper", "\tinc 2, xsp"));
        nested.addAll(List.of("_wrapper:", "\tcall _multiply", "\tret",
            "_multiply:", "\tld hl, qwa", "\tmul xhl, bc", "\tret", "_constant equ 8"));
        require(AsmPatterns.foldNarrowingShiftCopies(nested).contains("\tsrl 15, xhl"), "nested upper-word product kills");
        fixtures.add(nested);
        for (String barrier : List.of("\tld hl, qhl", "\tcall _wrapper", "\tcall _opaque")) {
            var blocked = new ArrayList<>(nested); blocked.set(blocked.indexOf("\tld hl, qwa"), barrier);
            require(AsmPatterns.foldNarrowingShiftCopies(blocked).equals(blocked), "nested kill barrier " + barrier);
        }
        var stack = stackFixture();
        var merged = AsmPatterns.mergeSeparatedStackAdjustments(stack);
        require(merged.contains("\tadd xsp, 20 ; free frame") && !merged.contains("\tinc 8, xsp"), "merge reported stack adjustments");
        require(AsmPatterns.mergeSeparatedStackAdjustments(merged).equals(merged), "stack merge fixed point");
        var decrement = stackFixture();
        decrement.set(7, "\tdec 4, xsp"); decrement.set(9, "\tsub xsp, -24");
        require(AsmPatterns.mergeSeparatedStackAdjustments(decrement).contains("\tadd xsp, 20"), "signed DEC/SUB stack merge");
        fixtures.add(decrement);
        for (String hazard : List.of("\tld a, (xsp+4)", "\tld (04000h), a", "\tld xwa, xsp",
                "\tpush wa", "\tpop wa", ".Lentry:", "\tcall _opaque", "\tadc wa, 0",
                "\tscc Z, a", "\tld sr, 0", "\tsrl 1, xsp", "\tunknown")) {
            var blocked = new ArrayList<>(stack); blocked.add(8, hazard);
            require(AsmPatterns.mergeSeparatedStackAdjustments(blocked).equals(blocked), "stack merge barrier " + hazard);
        }
        var liveFlags = new ArrayList<>(stack); liveFlags.set(3, "\tadc wa, 0");
        require(AsmPatterns.mergeSeparatedStackAdjustments(liveFlags).equals(liveFlags), "stack merge preserves live return flags");
        var localFlags = new ArrayList<>(stack); localFlags.add(10, "\tadc wa, 0");
        require(AsmPatterns.mergeSeparatedStackAdjustments(localFlags).equals(localFlags), "stack merge preserves local flags");
        var stackUnmarked = new ArrayList<>(stack); stackUnmarked.remove(0);
        require(AsmPatterns.mergeSeparatedStackAdjustments(stackUnmarked).equals(stackUnmarked), "stack merge ABI required");
        var stackProtected = new ArrayList<>(stack);
        stackProtected.add(5, AsmOptimizer.PROTECTED_BEGIN + "leaf"); stackProtected.add(AsmOptimizer.PROTECTED_END);
        require(AsmPatterns.mergeSeparatedStackAdjustments(stackProtected).equals(stackProtected), "protected stack cleanup");
        var unknownReturn = new ArrayList<>(stack); unknownReturn.add("\tdd _leaf");
        require(AsmPatterns.mergeSeparatedStackAdjustments(unknownReturn).equals(unknownReturn), "address-taken stack return");
        if (assemble) {
            Path dir = Files.createTempDirectory("narrow-shift-stack-");
            fixtures.add(stack);
            int executions = 0;
            for (int f = 0; f < fixtures.size(); f++) {
                var before = fixtures.get(f);
                var after = AsmPatterns.mergeSeparatedStackAdjustments(AsmPatterns.foldNarrowingShiftCopies(before));
                byte[] a = AsmOptimizerOldIndexTest.assemble(dir, "before" + f, before);
                byte[] b = AsmOptimizerOldIndexTest.assemble(dir, "after" + f, after);
                require(b.length < a.length, "smaller shift/epilogue encoding");
                for (int seed = 0; seed < 256; seed++) {
                    var x = AsmOptimizerQAllocationTest.execute(a, seed);
                    var y = AsmOptimizerQAllocationTest.execute(b, seed);
                    require(x.state().equals(y.state()), "shift/epilogue full caller state " + f + "/" + seed);
                    require(y.cycles() < x.cycles(), "shift/epilogue modeled cycles improve");
                    executions += 2;
                }
            }
            System.out.println("Narrow shifts/stack merging: PASS (" + executions + " assembled executions; " + dir + ")");
        }
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("byte-return-"); int executions = 0;
        for (String[] roles : List.of(new String[]{"b", "a", "l", "w"}, new String[]{"c", "e", "h", "d"}, new String[]{"d", "l", "a", "h"})) {
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var body = fixture(roles[0], roles[1], roles[2], roles[3]);
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? body : AsmPatterns.foldByteReturnCopies(body)); code.add("\tend");
                String name = roles[0] + v; Files.write(dir.resolve(name + ".asm"), code);
                Tlcs900Assembler.assembleBin(dir, name);
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            for (int seed = 0; seed < 256; seed++) {
                var before = AsmOptimizerQAllocationTest.execute(binary[0], seed); var after = AsmOptimizerQAllocationTest.execute(binary[1], seed);
                require(before.state().equals(after.state()), "full caller-live state including flags");
                require(after.cycles() < before.cycles(), "faster modeled execution"); executions += 2;
            }
        }
        System.out.println("Byte return assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}