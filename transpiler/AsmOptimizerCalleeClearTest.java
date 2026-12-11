import java.util.*;

public final class AsmOptimizerCalleeClearTest {
    private static List<String> fixture() {
        return List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\txor w, w",
            "\tld (_count), a", "\tpushw 4", "\tcall _callee", "\tld wa, 0", "\tret",
            "_callee:", "; function-abi: return=void clobbers=xwa,xhl", "\txor w, w", "\tret");
    }
    public static void main(String[] args) throws Exception {
        var input = fixture();
        var output = AsmOptimizer.eliminateClearsBeforeCalleeClear(input);
        if (!output.get(2).isEmpty() || !output.get(10).equals(input.get(10))) throw new AssertionError("clear removal");
        if (!AsmOptimizer.eliminateClearsBeforeCalleeClear(output).equals(output)) throw new AssertionError("idempotence");
        for (String hazard : List.of("\tld (_count), wa", "\tld a, w", "\tpush wa", "\tadc a, 0",
                "\tjr Z, _callee", ".Lentry:", "\tld sr, 0", "\tcall _unknown")) {
            var blocked = new ArrayList<>(input); blocked.set(3, hazard);
            if (!AsmOptimizer.eliminateClearsBeforeCalleeClear(blocked).equals(blocked)) throw new AssertionError(hazard);
        }
        for (String entry : List.of("\tld a, w", "\txor a, a", "\tpush wa", "\tret")) {
            var blocked = new ArrayList<>(input); blocked.set(10, entry);
            if (!AsmOptimizer.eliminateClearsBeforeCalleeClear(blocked).equals(blocked)) throw new AssertionError(entry);
        }
        if (Arrays.asList(args).contains("--assemble")) {
            var machine = new ArrayList<>(input);
            machine.add(6, "\tinc 2, xsp");
            // Normalize dead call-return slots, whose relocated code addresses differ.
            machine.addAll(8, List.of("\tld xhl, 0", "\tld (xsp-6), xhl"));
            machine.addAll(List.of("_count:", "\tdb 0"));
            var dir = java.nio.file.Files.createTempDirectory("callee-clear-");
            byte[] beforeCode = AsmOptimizerOldIndexTest.assemble(dir, "before", machine);
            byte[] afterCode = AsmOptimizerOldIndexTest.assemble(dir, "after", AsmOptimizer.eliminateClearsBeforeCalleeClear(machine));
            for (int value : new int[]{0, 1, 127, 255}) for (int flags = 0; flags < 32; flags++) {
                var before = AsmOptimizerAddressSchedulingTest.execute(beforeCode, value, flags);
                var after = AsmOptimizerAddressSchedulingTest.execute(afterCode, value, flags);
                if (!before.state().equals(after.state()) || before.cycles() <= after.cycles())
                    throw new AssertionError("state or cycle mismatch: " + before + " / " + after);
            }
        }
        System.out.println("AsmOptimizerCalleeClearTest: PASS");
    }
}
