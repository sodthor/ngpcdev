import java.util.*;
import java.nio.file.*;
import java.lang.reflect.*;

public final class AsmOptimizerIncDecZeroTest {
    static List<String> fixture(String op, String target, String compare) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\t"+op+" 1, "+target, "\t"+compare+" "+target+", 0", "\tjr z, .Lzero",
            "\tcp bc, 0", "\tret", ".Lzero:", "\tcp bc, 0", "\tret"));
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        for (String op : List.of("inc", "dec")) {
            for (String target : List.of("a", "b", "c", "d", "e", "h", "l", "w",
                    "(xwa)", "(xbc)", "(xde)", "(xhl)", "(xix+2)", "(xiy-4)", "(xiz)", "(xsp+6)", "(_counter)")) {
                var input = fixture(op, target, "cp");
                check(AsmPatterns.eliminateIncDecZeroComparisons(input).size() == input.size()-1);
            }
            for (String target : List.of("wa", "xwa", "ix", "xsp", "(xwa+)", "(-xbc)")) {
                var input = fixture(op, target, "cp");
                check(AsmPatterns.eliminateIncDecZeroComparisons(input).equals(input));
            }
        }
        var cc = fixture("decb", "(xiy+2)", "cpb");
        check(AsmPatterns.eliminateIncDecZeroComparisons(cc).size() == cc.size()-1);
        var bridge = new ArrayList<>(List.of("f_code section code large align=1,1", "_probe:",
            "\tdecb\t1,(XIZ+2)", "\tcpb\t(XIZ+2),0", "\tj\tz,L1",
            "\tcp\tBC,0", "\tret", "L1:", "\tcp\tBC,0", "\tret"));
        check(!String.join("\n", AsmOptimizerCc900.transform(bridge,
            Set.of("eliminateIncDecZeroComparisons"), false).lines()).contains("cpb"));
        for (int successor : List.of(5, 8)) {
            var input = fixture("dec", "a", "cp");
            input.set(successor, "\tjr c, .Lzero");
            check(AsmPatterns.eliminateIncDecZeroComparisons(input).equals(input));
        }
        for (String op : List.of("decw", "incw")) {
            var input = fixture(op, "(xwa)", "cpw");
            check(AsmPatterns.eliminateIncDecZeroComparisons(input).equals(input));
        }
        Method assemble = AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("assemble", Path.class, String.class, List.class);
        Method execute = AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("execute", byte[].class, int.class, int.class, int.class);
        assemble.setAccessible(true); execute.setAccessible(true);
        Path dir = Files.createTempDirectory("inc-dec-zero-");
        int runs = 0;
        for (String op : List.of("inc", "dec")) {
            var input = fixture(op, "a", "cp");
            byte[] before = (byte[])assemble.invoke(null, dir, "old", input);
            byte[] after = (byte[])assemble.invoke(null, dir, "new", AsmPatterns.eliminateIncDecZeroComparisons(input));
            for (int seed = 0; seed < 256; seed++) {
                Object a = execute.invoke(null, before, seed, 6, 0x4008);
                Object b = execute.invoke(null, after, seed, 6, 0x4008);
                Method state = a.getClass().getDeclaredMethod("state"); state.setAccessible(true);
                check(state.invoke(a).equals(state.invoke(b))); runs += 2;
            }
        }
        System.out.println("AsmOptimizerIncDecZeroTest: PASS ("+runs+" assembled executions)");
    }
}
