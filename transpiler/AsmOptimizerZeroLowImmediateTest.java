import java.util.*;

public final class AsmOptimizerZeroLowImmediateTest {
    private static List<String> run(String... lines) {
        return AsmOptimizerPeepholes.narrowZeroLowImmediates(List.of(lines), Map.of(), null);
    }
    private static void expect(List<String> out, String line, boolean present, String what) {
        if (out.contains(line) != present) throw new AssertionError(what + ": " + out);
    }
    public static void main(String[] args) {
        String tail = "\tcp a, 0";
        expect(run("f:", "\tadd xwa, 0x300000", tail, "\tret"), "\tadd qwa, 0x30", true, "32-bit add");
        expect(run("f:", "\tadd xiz, 3145728", tail, "\tret"), "\tadd qiz, 0x30", true, "decimal, index register");
        expect(run("f:", "\tsub wa, 0x1200", tail, "\tret"), "\tsub w, 0x12", true, "16-bit sub");
        expect(run("f:", "\tand xhl, 0xFFFFFF", tail, "\tret"), "\tand qhl, 0xff", true, "and with all-ones low half");
        expect(run("f:", "\tor de, 0x4000", tail, "\tret"), "\tor d, 0x40", true, "16-bit or");
        // Carry is identical, so a live carry does not block it.
        expect(run("f:", "x:", "\tadd xwa, 0x10000", "\tjr c, x", tail, "\tret"), "\tadd qwa, 0x1", true, "live carry");
        // Zero flag reflects only the upper half after narrowing: keep.
        expect(run("f:", "x:", "\tadd xwa, 0x10000", "\tjr z, x", tail, "\tret"), "\tadd xwa, 0x10000", true, "live zero");
        // Flags reaching an unknown caller: keep.
        expect(run("f:", "\tadd xwa, 0x300000", "\tret"), "\tadd xwa, 0x300000", true, "flags at ret");
        // Non-zero low half, index 16-bit (ixh is slower), xsp: untouched.
        expect(run("f:", "\tadd xwa, 0x300001", tail, "\tret"), "\tadd xwa, 0x300001", true, "low half set");
        expect(run("f:", "\tadd ix, 0x1200", tail, "\tret"), "\tadd ix, 0x1200", true, "ix");
        expect(run("f:", "\tadd xsp, 0x10000", tail, "\tret"), "\tadd xsp, 0x10000", true, "xsp");
        System.out.println("AsmOptimizerZeroLowImmediateTest: PASS");
    }
}
