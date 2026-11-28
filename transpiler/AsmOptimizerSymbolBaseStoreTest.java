import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerSymbolBaseStoreTest {
    private static int checks;
    private static void require(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> fixture(boolean increments) {
        var out=new ArrayList<String>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:","\tld a, 42","\tlda xhl, _buffer"));
        if(increments)out.addAll(List.of("\tinc 2, xhl","\tld (xhl+0), a","\tlda xhl, _buffer","\tinc 1, xhl","\tld (xhl+0), a"));
        else out.addAll(List.of("\tld (xhl+2), a","\tld (xhl+1), a"));
        out.addAll(List.of("\tld (_buffer), a","\tld xhl, 0","\tret","_buffer equ 08800h"));return out;
    }
    public static void main(String[] args)throws Exception {
        for(boolean increments:List.of(false,true)) {
            var raw=fixture(increments);var opt=AsmPatterns.foldSymbolBaseStores(raw);
            require(opt.contains("\tld (xhl+0), a"),"absolute store uses base");
            require(opt.contains("\tld (xhl+1), a")&&opt.contains("\tld (xhl+2), a"),"relative stores");
            require(AsmPatterns.foldSymbolBaseStores(opt).equals(opt),"idempotence");
            if(increments)require(opt.stream().noneMatch(s->s.strip().startsWith("inc")),"dead address increments removed");
            for(String hazard:List.of("\tcall _opaque",".Lentry:","\tld a, h","\tld sr, 0","\tadd xhl, 1")) {
                var blocked=fixture(increments);blocked.add(blocked.indexOf("\tld (_buffer), a"),hazard);
                require(AsmPatterns.foldSymbolBaseStores(blocked).contains("\tld (_buffer), a"),"barrier "+hazard);
            }
            if(Arrays.asList(args).contains("--assemble")) {
                Path dir=Files.createTempDirectory("symbol-base-stores-");
                byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"raw",raw),b=AsmOptimizerOldIndexTest.assemble(dir,"opt",opt);
                for(int seed=0;seed<256;seed++) {
                    var x=AsmOptimizerBytePackingTest.execute(a,seed);var y=AsmOptimizerBytePackingTest.execute(b,seed);
                    require(x.state().equals(y.state()),"caller state/SR/stack/output");
                    require(x.writes().equals(y.writes()),"store order/width/value");require(y.cycles()<x.cycles(),"cheaper");
                }
            }
        }
        var live=fixture(true);live.set(live.indexOf("\tld xhl, 0"),"\tld (08810h), xhl");
        require(AsmPatterns.foldSymbolBaseStores(live).contains("\tinc 2, xhl"),"live final pointer preserved");
        var preceding=new ArrayList<String>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:","\tld a, 128",
            "\tld (_buffer), a","\tlda xhl, _buffer","\tinc 1, xhl","\tld (xhl+0), a",
            "\tld xhl, 0","\tret","_buffer equ 08800h"));
        var moved=AsmPatterns.foldSymbolBaseStores(preceding);
        require(moved.indexOf("\tlda xhl, _buffer")<moved.indexOf("\tld (xhl+0), a"),"base precedes first store");
        require(moved.contains("\tld (xhl+1), a")&&!moved.contains("\tld (_buffer), a"),"both stores use base");
        require(AsmPatterns.foldSymbolBaseStores(moved).equals(moved),"preceding store idempotence");
        for(String value:List.of("h","l","hl","xhl")) {
            var blocked=new ArrayList<>(preceding);blocked.set(3,"\tld (_buffer), "+value);
            require(AsmPatterns.foldSymbolBaseStores(blocked).contains("\tld (_buffer), "+value),"preserve old pointer data "+value);
        }
        var label=new ArrayList<>(preceding);label.add(4,".Lentry:");
        require(AsmPatterns.foldSymbolBaseStores(label).contains("\tld (_buffer), a"),"no hoisting across label");
        if(Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("preceding-symbol-store-");
            byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"raw",preceding),b=AsmOptimizerOldIndexTest.assemble(dir,"opt",moved);
            for(int seed=0;seed<256;seed++) {
                var x=AsmOptimizerBytePackingTest.execute(a,seed);var y=AsmOptimizerBytePackingTest.execute(b,seed);
                require(x.state().equals(y.state()),"preceding store full state");
                require(x.writes().equals(y.writes()),"preceding store trace order/width/value");
                require(y.cycles()<x.cycles(),"preceding store cheaper");
            }
        }
        System.out.println("AsmOptimizerSymbolBaseStoreTest: PASS ("+checks+" checks)");
    }
}