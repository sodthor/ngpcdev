import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerLatePointerReloadTest {
    static List<String> fixture(String pointer) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:","\tpush xbc","\tadd xsp, -32",
            "\tpushw 2","\tcall _callee","\tinc 2, xsp","\tld "+pointer+", 08800h",
            "\tld (xsp+8), "+pointer,"\tld wa, 4660","\tld "+pointer+", (xsp+8)",
            "\tld ("+pointer+"), wa","\tld wa, 22136","\tld "+pointer+", (xsp+8)",
            "\tld ("+pointer+"+2), wa","\tld "+pointer+", 0","\tld xiz, 0","\tld (xsp+8), xiz",
            "\tadd xsp, 32","\tpop xbc","\tret","_callee:","\tret"));
    }
    public static void main(String[] args)throws Exception {
        String old=System.getProperty("ngpc.availablePointerReloads");System.setProperty("ngpc.availablePointerReloads","true");
        int checks=0;
        try {
            for(String pointer:List.of("xhl","xbc","xix")) {
                var raw=fixture(pointer);var opt=AsmPatterns.eliminateLatePointerReloads(raw);
                if(opt.size()!=raw.size()-2)throw new AssertionError("two loads "+pointer);checks++;
                if(!AsmPatterns.eliminateLatePointerReloads(opt).equals(opt))throw new AssertionError("idempotence");checks++;
                for(String hazard:List.of("\tsla 1, "+pointer,"\tscc Z, "+pointer.substring(1),
                        "\tld (xsp+10), wa",".Lentry:","\tcall _opaque","\tpush xiz",
                        "\tld sr, 0","\tld a, ("+pointer+"+)","\tlda xiz, (xsp+8)")) {
                    var blocked=fixture(pointer);blocked.add(10,hazard);
                    if(!AsmPatterns.eliminateLatePointerReloads(blocked).contains("\tld "+pointer+", (xsp+8)"))throw new AssertionError(hazard);checks++;
                }
                if(Arrays.asList(args).contains("--assemble")) {
                    Path dir=Files.createTempDirectory("late-pointer-");
                    byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"raw",raw),b=AsmOptimizerOldIndexTest.assemble(dir,"opt",opt);
                    for(int seed=0;seed<128;seed++) {
                        var x=AsmOptimizerOldIndexTest.execute(a,seed);var y=AsmOptimizerOldIndexTest.execute(b,seed);
                        if(!x.state().equals(y.state())||!x.writes().equals(y.writes())||y.cycles()>=x.cycles())throw new AssertionError("execution "+seed);checks++;
                    }
                }
            }
        } finally {if(old==null)System.clearProperty("ngpc.availablePointerReloads");else System.setProperty("ngpc.availablePointerReloads",old);}
        System.out.println("AsmOptimizerLatePointerReloadTest: PASS ("+checks+" checks)");
    }
}