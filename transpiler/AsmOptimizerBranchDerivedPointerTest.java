import java.util.*;

public final class AsmOptimizerBranchDerivedPointerTest {
    static List<String> fixture(String... middle) {
        var lines=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_arbitrary:","push xbc","add xsp, -32",
            "ld xhl, (xsp+4)","inc 2, xhl","ld (xsp+12), xhl","ld a, (xhl+0)",
            "ld xhl, 0","or a, a","jr Z, .Ljoin"));
        lines.addAll(List.of(middle));
        lines.addAll(List.of(".Ljoin:","ld xhl, (xsp+12)","ld (xhl+0), a","ld xhl, 0",
            "ld (xsp+12), xhl","add xsp, 32","pop xbc","ret"));
        return lines;
    }
    public static void main(String[] args) {
        var input=fixture("inc 1, a");var output=AsmOptimizerPointerRegions.foldBranchDerivedReloads(input);
        if(!output.contains("ld (xhl+2), a")||output.equals(input))throw new AssertionError("match");
        if(!AsmOptimizerPointerRegions.foldBranchDerivedReloads(output).equals(output))throw new AssertionError("idempotence");
        for(String hazard:List.of("call _opaque","ld (xsp+4), xwa","ld a, (xsp+13)","push wa","jr .Ljoin2")) {
            var blocked=fixture(hazard);
            if(!AsmOptimizerPointerRegions.foldBranchDerivedReloads(blocked).equals(blocked))throw new AssertionError(hazard);
        }
        var live=fixture();live.set(live.lastIndexOf("ld xhl, 0"),"ld xde, xhl");
        if(!AsmOptimizerPointerRegions.foldBranchDerivedReloads(live).equals(live))throw new AssertionError("pointer live");
        var entry=fixture();entry.add(4,"jr .Ljoin");
        if(!AsmOptimizerPointerRegions.foldBranchDerivedReloads(entry).equals(entry))throw new AssertionError("alternate entry");
        System.out.println("AsmOptimizerBranchDerivedPointerTest: PASS (9 safety cases)");
    }
}