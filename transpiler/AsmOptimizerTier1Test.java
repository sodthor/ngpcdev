import java.util.List;

public class AsmOptimizerTier1Test {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }
    private static List<String> body(String... code) {
        var out = new java.util.ArrayList<String>();
        out.add(AsmPatterns.BANK_ZERO_ABI);
        out.add("_probe:");
        out.add(AsmPatterns.VOID_SCRATCH_ABI);
        for (String line : code) out.add("\t" + line);
        return out;
    }
    public static void main(String[] args) {
        var same = body("ld (xsp+4), wa", "ld wa, (xsp+4)", "ret");
        check(!AsmPatterns.foldAdjacentStackReloads(same).contains("\tld wa, (xsp+4)"), "same register");
        var copy = body("ld (xsp+4), hl", "ld wa, (xsp+4)", "ret");
        check(AsmPatterns.foldAdjacentStackReloads(copy).contains("\tld wa, hl"), "copy");
        var mixed = body("ld (xsp+4), a", "ld wa, (xsp+4)", "ret");
        check(AsmPatterns.foldAdjacentStackReloads(mixed).equals(mixed), "mixed width");
        var abs = body("ld xhl, 0a001h", "ld (xhl+0), a", "ld xhl, 0", "ret");
        check(AsmPatterns.foldAbsolutePointerStores(abs).contains("\tld (0a001h), a"), "absolute store");
        var live = body("ld xhl, 0a001h", "ld (xhl+0), a", "push xhl", "ret");
        check(AsmPatterns.foldAbsolutePointerStores(live).equals(live), "live pointer");
        var alias = body("ld xhl, 0a001h", "ld (xhl+0), hl", "ld xhl, 0", "ret");
        check(AsmPatterns.foldAbsolutePointerStores(alias).equals(alias), "pointer value alias");
        var mask = body("and wa, 0ffh", "ld (xsp+4), a", "ld w, 0", "cp a, 0", "ret");
        check(!AsmPatterns.eliminateDeadByteMasks(mask).contains("\tand wa, 0ffh"), "dead mask");
        var flags = body("and wa, 0ffh", "jr Z, .Lend", ".Lend:", "ret");
        check(AsmPatterns.eliminateDeadByteMasks(flags).equals(flags), "live flags");
        var high = body("and wa, 0ffh", "push wa", "cp a, 0", "ret");
        check(AsmPatterns.eliminateDeadByteMasks(high).equals(high), "live high byte");
        var cfg = body("add wa, 1", "jr .Lnext", ".Lnext:", "cp a, 0", "ret");
        check(AsmOptimizer.foldAddSubToIncDec(cfg, true, true).contains("\tinc 1, wa"), "CFG flags");
        var call = body("add wa, 1", "call _opaque", "ret");
        check(AsmOptimizer.foldAddSubToIncDec(call).equals(call), "opaque call flags");
        var calls = body("call _target", "incb 1, (_counter)", "ldirb (xde+), (xhl+)", "_target:", "ret");
        check(AsmOptimizer.shortenLocalCalls(calls).contains("\tcalr _target"), "standard instruction bounds");
        System.out.println("AsmOptimizerTier1Test: PASS (12 checks)");
    }
}
