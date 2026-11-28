import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerAvailableStackReloadTest {
    private static int checks;
    private static void require(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> fixture(String reg) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:","\tpush xbc","\tadd xsp, -24",
            "\tld xhl, 08800h","\tld xwa, 123456","\tld (xsp+12), xwa",
            "\tld "+reg+", (xsp+12)","\tld (xsp+8), "+reg,"\tld "+reg+", (xsp+12)",
            "\tld (xhl), "+reg,"\tadd xsp, 24","\tpop xbc","\tret"));
    }
    public static void main(String[] args)throws Exception {
        for(String reg:List.of("a","wa","xwa","b","bc","xbc")) {
            var raw=fixture(reg);var opt=AsmPatterns.eliminateAvailableStackReloads(raw);
            require(Collections.frequency(opt,"\tld "+reg+", (xsp+12)")==1,"one reload "+reg);
            require(AsmPatterns.eliminateAvailableStackReloads(opt).equals(opt),"idempotent");
            for(String hazard:List.of("\tld (xsp+12), wa","\tld (xhl), wa","\tcall _opaque",
                    ".Lentry:","\tpush wa","\tinc 1, xsp","\tld sr, 0","\tldf 1",
                    "\tsla 1, "+reg,"\tscc Z, "+reg,"\tld "+reg+", 0")) {
                var blocked=fixture(reg);blocked.add(9,hazard);
                require(Collections.frequency(AsmPatterns.eliminateAvailableStackReloads(blocked),"\tld "+reg+", (xsp+12)")==2,"hazard "+hazard);
            }
            if(Arrays.asList(args).contains("--assemble")) {
                Path dir=Files.createTempDirectory("available-stack-");
                byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"raw",raw),b=AsmOptimizerOldIndexTest.assemble(dir,"opt",opt);
                for(int seed=0;seed<128;seed++) {
                    var x=AsmOptimizerBytePackingTest.execute(a,seed);var y=AsmOptimizerBytePackingTest.execute(b,seed);
                    require(x.state().equals(y.state()),"full caller/stack/SR/output");
                    require(x.writes().equals(y.writes()),"device trace");require(y.cycles()<x.cycles(),"cheaper");
                }
            }
        }
        var sibling=fixture("a");sibling.add(9,"\tld w, 42");
        require(Collections.frequency(AsmPatterns.eliminateAvailableStackReloads(sibling),"\tld a, (xsp+12)")==1,"sibling byte does not clobber A");
        var alias=fixture("a");alias.add(9,"\tld rwa0, 42");
        require(Collections.frequency(AsmPatterns.eliminateAvailableStackReloads(alias),"\tld a, (xsp+12)")==2,"bank-zero word alias clobbers A");
        var escape=fixture("a");escape.add(4,"\tlda xbc, (xsp+12)");
        require(AsmPatterns.eliminateAvailableStackReloads(escape).equals(escape),"escaped frame");
        var global=fixture("a");global.replaceAll(s->s.equals("\tld a, (xsp+12)")?"\tld a, (08035h)":s);
        require(AsmPatterns.eliminateAvailableStackReloads(global).equals(global),"MMIO reload remains");
        System.out.println("AsmOptimizerAvailableStackReloadTest: PASS ("+checks+" checks)");
    }
}