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
    }
}