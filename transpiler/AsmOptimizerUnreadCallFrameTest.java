import java.util.*;

public final class AsmOptimizerUnreadCallFrameTest {
    private static List<String> fixture(String callee, String... body) {
        var lines = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_arbitrary:",
            "push xbc", "add xsp, -32", "ld (xsp+20), a"));
        lines.addAll(List.of(body));
        lines.addAll(List.of("add xsp, 32", "pop xbc", "ret", "_callee:"));
        lines.addAll(List.of(callee.split("\n")));
        return lines;
    }
    private static void check(boolean remove, String callee, String... body) {
        var input = fixture(callee, body);
        var output = AsmPatterns.eliminateUnreadCallFrameStores(input);
        if (output.contains("ld (xsp+20), a") == remove) throw new AssertionError(input.toString());
        if (!AsmPatterns.eliminateUnreadCallFrameStores(output).equals(output)) throw new AssertionError("idempotence");
    }
    public static void main(String[] args) {
        check(true, "ld wa, (xsp+4)\nret", "pushw 2", "call _callee", "inc 2, xsp");
        check(true, "push xhl\nld wa, (xsp+8)\npop xhl\nret", "pushw 2", "call _callee", "inc 2, xsp");
        check(false, "ld wa, (xsp+26)\nret", "pushw 2", "call _callee", "inc 2, xsp");
        check(false, "ret", "pushw 2", "ld a, (xsp+22)", "call _callee", "inc 2, xsp");
        check(false, "ret", "ld wa, (xsp+19)", "call _callee");
        check(false, "ret", "call _unknown");
        check(false, "lda xhl, (xsp+4)\nret", "call _callee");
        check(false, "call _callee\nret", "call _callee");
        check(false, "ret", "lda xhl, (xsp+20)", "call _callee");
        check(false, "ret", "jr Z, .Lread", "jr .Ldone", ".Lread:", "ld a, (xsp+20)", ".Ldone:", "call _callee");
        check(true, "jr Z, .Lreturn\nld wa, (xsp+4)\n.Lreturn:\nret", "pushw 2", "call _callee", "inc 2, xsp");
        System.out.println("AsmOptimizerUnreadCallFrameTest: PASS (11 safety cases)");
    }
}