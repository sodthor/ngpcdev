import java.util.*;

public final class AsmOptimizerEncodabilityTest {
    public static void main(String[] args) {
        // Forms Toshiba ASM900 rejects with "Operand type mismatch".
        for (String bad : List.of("\tcp izh, (xbc)", "\tcp izh, (xsp+16)", "\tcp izh, qizl", "\tcp izh, a",
                "\tcp qizl, a", "\tcp qwa, wa", "\tld izh, (xbc)", "\tadd izh, (xbc)", "\tcp qw, (xbc)",
                "\tld izh, qizl", "\tld (xhl), izh", "\tadd (xhl), izh", "\tld (xhl), qw", "\tadd rbc1, wa"))
            if (!AsmPatterns.unencodableRegisterForm(bad)) throw new AssertionError("should be unencodable: " + bad);
        // Forms it accepts.
        for (String ok : List.of("\tcp a, izh", "\tcp izh, 5", "\tadd qwa, 0x30", "\tcp wa, qwa", "\tcp a, (xbc)",
                "\tld izh, a", "\tld a, izh", "\tld rbc1, wa", "\tld wa, rbc1", "\tadd wa, rbc1", "\tld xbc1, 5",
                "\tld (xhl), a", "\tadd xiz, qiz", "\tret", "lbl:"))
            if (AsmPatterns.unencodableRegisterForm(ok)) throw new AssertionError("should be encodable: " + ok);
        // A pass result introducing such a form is discarded as a whole.
        List<String> before = List.of("f:", "\tld a, izh", "\tcp a, (xbc)", "\tret");
        List<String> bad = List.of("f:", "\tcp izh, (xbc)", "\tret");
        if (AsmOptimizer.keepEncodable("t", before, bad) != before) throw new AssertionError("bad result kept");
        List<String> good = List.of("f:", "\tcp a, (xbc)", "\tret");
        if (AsmOptimizer.keepEncodable("t", before, good) != good) throw new AssertionError("good result dropped");
        // Pre-existing unencodable text (e.g. opaque input) does not block a pass.
        List<String> legacy = List.of("f:", "\tld izh, qizl", "\tld a, 1", "\tld a, 1", "\tret");
        List<String> legacyOut = List.of("f:", "\tld izh, qizl", "\tld a, 1", "\tret");
        if (AsmOptimizer.keepEncodable("t", legacy, legacyOut) != legacyOut) throw new AssertionError("legacy line blocked");
        System.out.println("AsmOptimizerEncodabilityTest: PASS");
    }
}
