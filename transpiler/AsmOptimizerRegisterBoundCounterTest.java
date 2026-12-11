import java.util.*;

public final class AsmOptimizerRegisterBoundCounterTest {
    static List<String> fixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_random:",
            "ld xwa, xiz", "inc 1, xwa", "ld xbc2, xwa", "ld a, (_bound)",
            "extz wa", "extz xwa", "ld xhl, xwa", "ld xwa, xbc2", "cp xwa, xhl",
            "jr NC, .Lexit", "ld a, rl1", "ld e, a", "ld xwa, xbc2", "ld xiz, xwa",
            "ld xbc2, 0", "jr .Ldone", ".Lexit:", "ld xiz, 0", "ld xbc2, 0",
            ".Ldone:", "ret"));
    }
    static List<String> equalityFixture(String left, String temporary, String source, String condition) {
        var lines = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_equality:"));
        if (AsmPatterns.width(left) == 8) lines.add("ld wa, iz");
        else lines.add("ld " + left + ", " + (AsmPatterns.width(left) == 32 ? "xiz" : "iz"));
        lines.addAll(List.of("ld " + source + ", 0",
            "ld " + temporary + ", " + left, "ld " + left + ", " + source,
            "cp " + left + ", " + temporary, "jr " + condition + ", .Ldifferent",
            "ld iz, 1", "jr .Ldone", ".Ldifferent:", "ld iz, 2", ".Ldone:",
            "ld " + left + ", 0", "ld " + temporary + ", 0", "cp iz, 0", "ld (04000h), iz", "ret"));
        return lines;
    }
    public static void main(String[] args) {
        var input = fixture(); var output = AsmPatterns.foldRegisterBoundCounterCopies(input);
        if (!output.contains("inc 1, xiz") || output.contains("ld xiz, xwa")) throw new AssertionError("positive");
        if (!AsmPatterns.foldRegisterBoundCounterCopies(output).equals(output)) throw new AssertionError("idempotence");
        for (String hazard : List.of("ld xde, xiz", "ld xde, xbc2", "call _opaque", ".Lentry:", "push wa")) {
            var blocked = fixture(); blocked.add(7, hazard);
            if (!AsmPatterns.foldRegisterBoundCounterCopies(blocked).equals(blocked)) throw new AssertionError(hazard);
        }
        var live = fixture(); live.set(18, "ld xde, xiz");
        if (!AsmPatterns.foldRegisterBoundCounterCopies(live).equals(live)) throw new AssertionError("exit live");
        System.out.println("AsmOptimizerRegisterBoundCounterTest: PASS (8 safety cases)");
        var compare = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_compare:",
            "ld xwa, xiz", "cp xwa, xhl", "jr C, .Lkill", "ld xwa, 0", "ret",
            ".Lkill:", "ld xwa, 0", "ret"));
        if (!AsmPatterns.foldCompareRegisterCopies(compare).contains("cp xiz, xhl")) throw new AssertionError("compare source");
        for (String use : List.of("ld xde, xwa", "adc xwa, 0", "call _unknown")) {
            var blocked = new ArrayList<>(compare); blocked.set(5, use);
            if (!AsmPatterns.foldCompareRegisterCopies(blocked).equals(blocked)) throw new AssertionError(use);
        }
        var alias = new ArrayList<>(compare); alias.set(3, "cp xwa, wa");
        if (!AsmPatterns.foldCompareRegisterCopies(alias).equals(alias)) throw new AssertionError("operand alias");
        var bank = new ArrayList<>(compare); bank.set(2, "ld xwa, xbc2");
        if (!AsmPatterns.foldCompareRegisterCopies(bank).equals(bank)) throw new AssertionError("bank addressing");
        System.out.println("Compare register copies: PASS (6 safety cases)");
        for (String[] roles : List.of(new String[]{"wa", "hl", "rde1"}, new String[]{"bc", "de", "ix"},
                new String[]{"xwa", "xhl", "xbc2"}, new String[]{"a", "l", "rc1"})) {
            var equality = equalityFixture(roles[0], roles[1], roles[2], "NZ");
            var folded = AsmPatterns.foldCompareRegisterCopies(equality);
            if (!folded.contains("ld " + roles[1] + ", " + roles[2])
                    || folded.contains("ld " + roles[1] + ", " + roles[0]))
                throw new AssertionError("equality shuffle: " + Arrays.toString(roles));
            if (!AsmPatterns.foldCompareRegisterCopies(folded).equals(folded)) throw new AssertionError("equality idempotence");
        }
        var equality = equalityFixture("wa", "hl", "rde1", "Z");
        for (String condition : List.of("C", "NC", "LT", "UGE", "MI")) {
            var ordered = equalityFixture("wa", "hl", "rde1", condition);
            if (!AsmPatterns.foldCompareRegisterCopies(ordered).equals(ordered)) throw new AssertionError("ordered comparison " + condition);
        }
        for (int at : new int[]{8, 11}) for (String liveUse : List.of("push wa", "push hl", "ld c, a", "ld c, h",
                "adc bc, 0", "scc C, c", "push sr")) {
            var blocked = new ArrayList<>(equality); blocked.add(at, liveUse);
            if (!AsmPatterns.foldCompareRegisterCopies(blocked).equals(blocked))
                throw new AssertionError("live successor at " + at + ": " + liveUse + " -> " + AsmPatterns.foldCompareRegisterCopies(blocked));
        }
        for (String source : List.of("rwa0", "rhl0")) {
            var aliasSource = equalityFixture("wa", "hl", source, "NZ");
            if (!AsmPatterns.foldCompareRegisterCopies(aliasSource).equals(aliasSource)) throw new AssertionError("source aliases shuffle");
        }
        var protectedEquality = new ArrayList<>(equality);
        protectedEquality.add(1, AsmOptimizer.PROTECTED_BEGIN + "equality");
        protectedEquality.add(AsmOptimizer.PROTECTED_END + "equality");
        if (!AsmPatterns.foldCompareRegisterCopies(protectedEquality).equals(protectedEquality))
            throw new AssertionError("protected equality");
        var noAbi = new ArrayList<>(equality); noAbi.remove(0);
        if (!AsmPatterns.foldCompareRegisterCopies(noAbi).equals(noAbi)) throw new AssertionError("equality ABI");
        System.out.println("Equality comparison shuffles: PASS");
    }
}