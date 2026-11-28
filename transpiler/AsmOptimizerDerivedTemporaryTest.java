import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerDerivedTemporaryTest {
    private static int checks;
    private static void require(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> fixture() {
        var out=new ArrayList<String>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:","\tpush xbc","\tpush xde",
            "\tadd xsp, -16","\tld xbc, 08800h","\tld xde, 08880h"));
        for(int i=1;i<=8;i++)out.addAll(List.of("\tld xhl, xbc","\tinc "+i+", xhl","\tld (xsp+0), xhl",
            "\tld xhl, xde","\tinc "+i+", xhl","\tld (xsp+4), xhl",
            "\tld xhl, (xsp+0)","\tld a, (xhl)","\tld xhl, (xsp+4)","\tld (xhl), a"));
        out.addAll(List.of("\tld xhl, 0","\tld xwa, 0","\tadd xsp, 16","\tpop xde","\tpop xbc","\tret",
            "_caller:","\tcall _probe","\tcp wa, 0","\tret"));
        return out;
    }
    public static void main(String[] args)throws Exception {
        var raw=fixture();var opt=AsmOptimizerPointerRegions.foldDerivedTemporaries(raw);
        require(opt.stream().noneMatch(s->s.contains("(xsp+0)")||s.contains("(xsp+4)")),"all sixteen temporary spills/reloads eliminated");
        require(AsmOptimizerPointerRegions.foldDerivedTemporaries(opt).equals(opt),"idempotence");
        for(String hazard:List.of("\tinc 1, xbc","\tsla 1, bc","\tscc Z, b","\tld xbc0, 0",
                "\tld (xsp+2), wa",".Lentry:","\tcall _opaque","\tpush wa")) {
            var blocked=fixture();blocked.add(10,hazard);
            require(AsmOptimizerPointerRegions.foldDerivedTemporaries(blocked).contains("\tld (xsp+0), xhl"),"retain unsafe lifetime "+hazard);
        }
        var extraRead=fixture();extraRead.add(16,"\tld xwa, (xsp+0)");
        require(AsmOptimizerPointerRegions.foldDerivedTemporaries(extraRead).contains("\tld (xsp+0), xhl"),"retain spill with subsequent read");
        var nested=fixture();nested.add(7,"\tpush xiy");int release=nested.indexOf("\tld xhl, 0");nested.add(release,"\tpop xiy");
        for(int i=8;i<release;i++)nested.set(i,nested.get(i).replace("(xsp+4)","(xsp+8)").replace("(xsp+0)","(xsp+4)"));
        require(AsmOptimizerPointerRegions.foldDerivedTemporaries(nested).stream().noneMatch(s->s.startsWith("\tld (xsp+")),"nested temporary spills removed");
        if(Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("derived-temporaries-");int executions=0;
            for(var input:List.of(raw,nested)) {
                byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"raw",input);
                byte[] b=AsmOptimizerOldIndexTest.assemble(dir,"opt",AsmOptimizerPointerRegions.foldDerivedTemporaries(input));
                for(int seed=0;seed<256;seed++) {
                    var x=AsmOptimizerBytePackingTest.execute(a,seed);var y=AsmOptimizerBytePackingTest.execute(b,seed);
                    require(x.state().equals(y.state()),"caller registers/SR/live stack/tiles");
                    require(x.writes().equals(y.writes()),"memory write order/width/value");
                    require(y.cycles()<x.cycles(),"derived temporaries cheaper");executions+=2;
                }
            }
            System.out.println("Derived temporaries assembled: PASS ("+executions+" executions; "+dir+")");
        }
        System.out.println("AsmOptimizerDerivedTemporaryTest: PASS ("+checks+" checks)");
    }
}