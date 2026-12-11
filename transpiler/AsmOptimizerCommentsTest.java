import java.util.*;

public final class AsmOptimizerCommentsTest {
    public static void main(String[] args) {
        var input = List.of("; retained computed address", "\tld xhl, 08200h ; base",
            "; function-abi: return=void clobbers=xwa,xhl", AsmPatterns.BANK_ZERO_ABI,
            "; experimental-register-function-begin probe", "\tdb \"a;b\" ; text", "");
        var expected = List.of("\tld xhl, 08200h", input.get(2), input.get(3), input.get(4), "\tdb \"a;b\"", "");
        var output = AsmOptimizer.stripExplanatoryComments(input);
        if (!output.equals(expected)) throw new AssertionError(output);
        if (!AsmOptimizer.stripExplanatoryComments(output).equals(output)) throw new AssertionError("idempotence");
        var spaced = List.of("", "_first:", "\tld a, 0", "", "\tret", "", " ", "_second:", "\tret", "");
        var compact = List.of("_first:", "\tld a, 0", "\tret", "", "_second:", "\tret");
        if (!AsmOptimizer.compactAssemblyBlankLines(spaced).equals(compact)) throw new AssertionError("function spacing");
        if (!AsmOptimizer.compactAssemblyBlankLines(compact).equals(compact)) throw new AssertionError("spacing idempotence");
        System.out.println("AsmOptimizerCommentsTest: PASS");
    }
}
