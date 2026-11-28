import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerPointerRegionsTest {
    private static int checks;
    private static void require(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> fixture() {
        var out=new ArrayList<String>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:","\tpush bc","\tadd xsp, -16",
            "\tld xwa, (xsp+0)","\tld xwa, (xsp+4)","\tld xwa, (xsp+12)",
            "\tld xhl, 08800h","\tld (xsp+8), xhl","\tld xhl, (xsp+8)"));
        for(int k=0;k<6;k++)out.addAll(List.of("\tld a, (xsp+22)","\tld (xhl+"+k+"), a",
            "\tld xwa, xde","\tld xhl, (xsp+8)"));
        out.addAll(List.of("\tld xhl, 0","\tld xwa, 0","\tadd xsp, 16","\tpop bc","\tret",
            "_caller:","\tcall _probe","\tcp wa, 0","\tret"));
        return out;
    }
    public static void main(String[] args)throws Exception {
        String old=System.getProperty("ngpc.pointerRegions");
        try {
            var raw=fixture();System.setProperty("ngpc.pointerRegions","false");
            require(AsmOptimizerPointerRegions.run(raw).equals(raw),"disabled control");
            System.setProperty("ngpc.pointerRegions","true");var opt=AsmOptimizerPointerRegions.run(raw);
            require(opt.contains("\tpush xbc\t; borrowed region pointer save"),"borrow live XBC when XDE is in use");
            require(opt.contains("\tpop xbc\t; borrowed region pointer restore"),"restore all XBC lanes");
            require(opt.contains("\tld a, (xsp+26)"),"nested incoming argument rebase");
            require(Collections.frequency(opt,"\tld xhl, xbc")==6,"six cached reloads");
            require(AsmOptimizerPointerRegions.run(opt).equals(opt),"idempotence");
            for(String hazard:List.of("\tld sr, 0","\tldf 1","\tlda xwa, (xsp+8)","\tld a, (xsp+16)")) {
                var blocked=fixture();blocked.add(6,hazard);
                require(AsmOptimizerPointerRegions.run(blocked).equals(blocked),"reject ABI/frame hazard "+hazard);
            }
            for(String barrier:List.of(".Lentry:","\tcall _opaque","\tld (xsp+10), wa","\tsla 1, xsp")) {
                var blocked=fixture();blocked.add(17,barrier);
                require(AsmOptimizerPointerRegions.run(blocked).stream().noneMatch(s->s.contains("borrowed region pointer save")),
                    "no cache across "+barrier);
            }
            var dead=fixture();dead.add(dead.indexOf("\tld xhl, 0"),"\tld xbc, 123");
            var deadOpt=AsmOptimizerPointerRegions.run(dead);
            require(deadOpt.contains("\tld xhl, xbc"),"dead register chosen");
            require(deadOpt.stream().noneMatch(s->s.contains("borrowed region pointer save")),"dead register needs no local save");
            var compact=fixture();compact.remove("\tld xwa, (xsp+0)");compact.remove("\tld xwa, (xsp+4)");compact.remove("\tld xwa, (xsp+12)");
            var compactOpt=AsmOptimizerPointerRegions.run(compact);
            require(compactOpt.contains("\tadd xsp, -4\t; compacted private frame"),"unused frame holes compacted with nested save");
            if(Arrays.asList(args).contains("--assemble")) {
                Path dir=Files.createTempDirectory("pointer-regions-");int executions=0;
                for(var input:List.of(raw,dead,compact)) {
                    byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"raw",input);
                    byte[] b=AsmOptimizerOldIndexTest.assemble(dir,"opt",AsmOptimizerPointerRegions.run(input));
                    for(int seed=0;seed<256;seed++) {
                        var x=AsmOptimizerBytePackingTest.execute(a,seed);var y=AsmOptimizerBytePackingTest.execute(b,seed);
                        require(x.state().equals(y.state()),"caller registers/SR/stack/tiles");
                        require(x.writes().equals(y.writes()),"device order/width/value");
                        require(y.cycles()<x.cycles(),"profitable cache");executions+=2;
                    }
                }
                System.out.println("Pointer regions assembled: PASS ("+executions+" executions; "+dir+")");
            }
        } finally {if(old==null)System.clearProperty("ngpc.pointerRegions");else System.setProperty("ngpc.pointerRegions",old);}
        System.out.println("AsmOptimizerPointerRegionsTest: PASS ("+checks+" checks)");
    }
}