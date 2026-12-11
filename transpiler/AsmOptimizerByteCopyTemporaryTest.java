import java.util.*;

public final class AsmOptimizerByteCopyTemporaryTest {
    private static List<String> fixture() {
        return List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tld a, l", "\tld re2, a",
            ".Lnext:", "\tld a, c", "\tor a, a", "\tret");
    }
    public static void main(String[] args) throws Exception {
        var input = fixture();
        var output = AsmPatterns.foldByteCopyThroughDeadTemporary(input);
        if (!output.contains("\tld re2, l") || output.contains("\tld a, l")) throw new AssertionError(output);
        if (!AsmPatterns.foldByteCopyThroughDeadTemporary(output).equals(output)) throw new AssertionError("idempotence");
        var inverse = List.of(AsmPatterns.BANK_ZERO_ABI, "_inverse:",
            "\tld re2, a", "\tld l, rc1", "\tld a, re2", "\tld rc1, a", "\tld re2, l", "\tret");
        if (AsmPatterns.eliminateAvailableRegisterCopies(inverse).contains("\tld a, re2"))
            throw new AssertionError("inverse byte copy across independent load");
        var pipeline = List.of(AsmPatterns.BANK_ZERO_ABI, "_pipeline:", "\tld re2, a",
            "\tld a, rc1", "\tld l, a", "\tld a, re2", "\tld rc1, a", "\tld re2, l", "\tld a, c", "\tret");
        if (AsmOptimizer.runPasses(pipeline, false).contains("\tld a, re2"))
            throw new AssertionError("late pipeline inverse copy");
        for (String hazard : List.of("\tld a, 1", "\tld wa, 1", "\tld re2, 1", "\tld rde2, 1", ".Lentry:", "\tcall _unknown")) {
            var blocked = new ArrayList<>(inverse); blocked.set(3, hazard);
            if (!AsmPatterns.eliminateAvailableRegisterCopies(blocked).contains("\tld a, re2"))
                throw new AssertionError("inverse hazard " + hazard);
        }
        for (String hazard : List.of("\tld b, a", "\tld bc, wa", "\tcall _unknown", "\tld rfp, 1")) {
            var blocked = new ArrayList<>(input); blocked.set(5, hazard);
            if (!AsmPatterns.foldByteCopyThroughDeadTemporary(blocked).equals(blocked)) throw new AssertionError(hazard);
        }
        var twoBanks = new ArrayList<>(input); twoBanks.set(2, "\tld a, rl1");
        if (!AsmPatterns.foldByteCopyThroughDeadTemporary(twoBanks).equals(twoBanks)) throw new AssertionError("two bank endpoints");
        var entry = new ArrayList<>(input); entry.add(3, ".Lalternate:");
        if (!AsmPatterns.foldByteCopyThroughDeadTemporary(entry).equals(entry)) throw new AssertionError("alternate entry");
        if (Arrays.asList(args).contains("--assemble")) {
            var dir = java.nio.file.Files.createTempDirectory("byte-copy-temporary-");
            byte[] beforeCode = AsmOptimizerOldIndexTest.assemble(dir, "before", input);
            byte[] afterCode = AsmOptimizerOldIndexTest.assemble(dir, "after", output);
            byte[] inverseBefore = AsmOptimizerOldIndexTest.assemble(dir, "inverse-before", inverse);
            byte[] inverseAfter = AsmOptimizerOldIndexTest.assemble(dir, "inverse-after", AsmPatterns.eliminateAvailableRegisterCopies(inverse));
            for (int value : new int[]{0, 1, 127, 255}) for (int flags = 0; flags < 32; flags++) {
                var before = AsmOptimizerAddressSchedulingTest.execute(beforeCode, value, flags);
                var after = AsmOptimizerAddressSchedulingTest.execute(afterCode, value, flags);
                if (!before.state().equals(after.state()) || after.cycles() >= before.cycles()) throw new AssertionError("state/cycles");
                before = AsmOptimizerAddressSchedulingTest.execute(inverseBefore, value, flags);
                after = AsmOptimizerAddressSchedulingTest.execute(inverseAfter, value, flags);
                if (!before.state().equals(after.state()) || after.cycles() >= before.cycles()) throw new AssertionError("inverse state/cycles");
            }
        }
        System.out.println("AsmOptimizerByteCopyTemporaryTest: PASS");
    }
}
