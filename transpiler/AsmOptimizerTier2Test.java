import java.nio.file.Files;
import java.util.*;

public class AsmOptimizerTier2Test {
    static List<String> body(String... code) {
        var out = new ArrayList<String>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:"));
        for (String line : code) out.add("\t" + line);
        return out;
    }
    static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }
    static void verify(List<String> before) throws Exception {
        var after = AsmPatterns.selectTier2Instructions(before);
        verify(before, after);
    }
    static void verify(List<String> before, List<String> after) throws Exception {
        check(!before.equals(after), "no optimization " + before);
        var dir = Files.createTempDirectory("tier2-");
        byte[] a = AsmOptimizerOldIndexTest.assemble(dir, "before", before);
        byte[] b = AsmOptimizerOldIndexTest.assemble(dir, "after", after);
        check(b.length <= a.length, "code size " + a.length + " -> " + b.length + " " + before);
        for (int value : new int[]{0,1,7,127,255,256,65535,0x12345678,-1,Integer.MIN_VALUE})
            for (int flags : new int[]{0,1,16,31}) {
                var x = AsmOptimizerAddressSchedulingTest.execute(a, value, flags);
                var y = AsmOptimizerAddressSchedulingTest.execute(b, value, flags);
                check(x.state().equals(y.state()), "equivalence " + value + " " + before);
            }
    }
    public static void main(String[] args) throws Exception {
        verify(body("or xwa, 3", "cp a, 0", "ret"));
        verify(body("xor xwa, 127", "cp a, 0", "ret"));
        verify(body("srl 8, wa", "sla 8, wa", "cp a, 0", "ret"));
        verify(body("xor w, w", "ld a, c", "srl 4, wa", "ld w, 0", "cp a, 0", "ret"));
        verify(body("extz wa", "extz xwa", "sla 8, xwa", "ld qwa, 0", "cp a, 0", "ret"));
        verify(body("and xwa, 8", "jr Z, .Lzero", "ld xwa, 1", "cp a, 0", "ret",
            ".Lzero:", "ld xwa, 0", "cp a, 0", "ret"));
        var booleanStack = body("add xsp, -4", "cp a, 7", "scc Z, a", "ld (xsp+0), a",
            "cpb (xsp+0), 0", "jr Z, .Lzero", "cp a, 0", "add xsp, 4", "ret",
            ".Lzero:", "cp a, 0", "add xsp, 4", "ret");
        verify(booleanStack, AsmOptimizerBooleanBranches.branchOnSetCondition(booleanStack));
        for (var negative : List.of(
                body("ld xwa, 0", "cp a, 0", "ret"),
                body("or xwa, 3", "jr Z, .Lexit", ".Lexit:", "ret"),
                body("sla 16, xwa", "or xde, xwa", "push xwa", "cp a, 0", "ret"),
                body("and xwa, 8", "jr Z, .Lexit", ".Lexit:", "push xwa", "ret"),
                body("xor w, w", "ld a, w", "srl 4, wa", "cp a, 0", "ret")))
            check(AsmPatterns.selectTier2Instructions(negative).equals(negative), "negative " + negative);
        System.out.println("AsmOptimizerTier2Test: PASS (assembled equivalence and safety controls)");
    }
}
