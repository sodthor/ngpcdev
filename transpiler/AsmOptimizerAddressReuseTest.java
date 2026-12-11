import java.util.*;
import java.nio.file.*;
public final class AsmOptimizerAddressReuseTest {
    private static int checks;
    private static void require(boolean ok,String message) {checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> fixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:",
            "\tld xwa, xiz","\tsla 4, xwa","\tlda xhl, _records","\tadd xhl, xwa",
            "\tld wa, (xhl+0)","\tcp wa, 0","\tjr Z, .Ljoin","\tld xhl, 0",".Ljoin:",
            "\tld xwa, xiz","\tsla 4, xwa","\tlda xhl, _records","\tadd xhl, xwa",
            "\tld wa, (xhl+0)","\tld (04000h), wa",
            "\tld xwa, 0","\tld xhl, 0","\tld xbc, 0","\tld xde, 0",
            "\tld xix, 0","\tld xiy, 0","\tld xiz, 0",
            "\tld xbc1, 0","\tld xde1, 0","\tld xhl1, 0","\tld xwa1, 0",
            "\tld xbc2, 0","\tld xde2, 0","\tld xhl2, 0","\tld xwa2, 0",
            "\tcp wa, 0","\tret","_records:","\tdw 1234"));
    }
    public static void main(String[] args)throws Exception {
        var input=fixture();var output=AsmOptimizerAddressReuse.run(input);
        require(output.stream().anyMatch(s->s.contains("cached symbolic address")),"cache created");
        require(output.contains("\tld xhl, xbc"),"cached address reused");
        require(AsmOptimizerAddressReuse.run(output).equals(output),"idempotence");
        var numeric=fixture();numeric.set(4,"\tld xhl, 08200h");numeric.set(13,"\tld xhl, 08200h");
        var numericOutput=AsmOptimizerAddressReuse.run(numeric);
        require(numericOutput.contains("\tld xhl, xbc"),"numeric address reused");
        require(AsmOptimizerAddressReuse.run(numericOutput).equals(numericOutput),"numeric idempotence");
        var different=new ArrayList<>(numeric);different.set(13,"\tld xhl, 08202h");
        require(AsmOptimizerAddressReuse.run(different).equals(different),"different numeric bases");
        var numericFlags=new ArrayList<>(numeric);numericFlags.add(15,"\tscc Z, b");
        require(AsmOptimizerAddressReuse.run(numericFlags).equals(numericFlags),"numeric flags live");
        var numericIndex=new ArrayList<>(numeric);numericIndex.set(9,"\tld iz, 9");
        require(AsmOptimizerAddressReuse.run(numericIndex).equals(numericIndex),"numeric index clobber");
        var straight=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_straight:",
            "\tld xwa, xiy","\tsla 1, xwa","\tld xhl, 08200h","\tadd xhl, xwa",
            "\tld wa, (xix+0)","\tld (xhl+0), wa",
            "\tld xwa, xiy","\tsla 1, xwa","\tld xhl, 08200h","\tadd xhl, xwa",
            "\tld wa, (xix+2)","\tld (xhl+2), wa","\tld xwa, 0","\tcp wa, 0","\tret"));
        var retained=AsmOptimizerAddressReuse.run(straight);
        require(retained.stream().filter(s->s.equals("\tld xhl, 08200h")).count()==1,"retain numeric pointer without cache");
        require(retained.stream().noneMatch(s->s.contains("cached symbolic address")),"no extra register");
        for(String hazard:List.of("\tld hl, 0","\tld iy, 0","\tcall _opaque",".Lentry:","\tld sr, 0")) {
            var blocked=new ArrayList<>(straight);blocked.add(8,hazard);
            require(AsmOptimizerAddressReuse.run(blocked).stream().noneMatch(s->s.contains("retained computed address")),"retention barrier "+hazard);
        }
        for(String hazard:List.of("\tld iz, 9","\tcall _opaque","\tld sr, 0","\tpush xbc",
                "\tjr .Loutside")) {
            var blocked=fixture();blocked.set(9,hazard);
            require(AsmOptimizerAddressReuse.run(blocked).equals(blocked),"barrier "+hazard);
        }
        var bypass=fixture();bypass.add(2,"\tjr .Ljoin");
        require(AsmOptimizerAddressReuse.run(bypass).equals(bypass),"seed does not dominate reuse");
        var memory=fixture();memory.set(2,"\tld xwa, (_index)");memory.set(11,"\tld xwa, (_index)");
        require(AsmOptimizerAddressReuse.run(memory).equals(memory),"no inferred global memory stability");
        var flags=fixture();flags.add(15,"\tscc Z, b");
        require(AsmOptimizerAddressReuse.run(flags).equals(flags),"flags live");
        var live=fixture();live.add(15,"\tld (04004h), xwa");
        require(AsmOptimizerAddressReuse.run(live).equals(live),"scaled scratch live");
        var pointerAlias=fixture();pointerAlias.set(2,"\tld xwa, xhl");pointerAlias.set(11,"\tld xwa, xhl");
        require(AsmOptimizerAddressReuse.run(pointerAlias).equals(pointerAlias),"pointer overwrites index");
        var sp=fixture();sp.set(2,"\tld xwa, xsp");sp.set(11,"\tld xwa, xsp");
        require(AsmOptimizerAddressReuse.run(sp).equals(sp),"stack pointer is not an index");
        var labels=fixture();labels.add(13,".Lmiddle:");labels.add(2,"\tjr .Lmiddle");
        require(AsmOptimizerAddressReuse.run(labels).equals(labels),"alternate entry into expression");
        var partial=fixture();partial.set(9,"\tld izh, 1");
        require(AsmOptimizerAddressReuse.run(partial).equals(partial),"partial index overwrite");
        var comments=fixture();comments.set(11,comments.get(11)+" ; reuse");
        require(String.join("\n",AsmOptimizerAddressReuse.run(comments)).contains("; reuse"),"comments");
        if(Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("symbol-address-reuse-");
            byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"before",input);
            byte[] b=AsmOptimizerOldIndexTest.assemble(dir,"after",output);
            var numericMachine=new ArrayList<>(numeric);
            numericMachine.set(4,"\tld xhl, 04000h");numericMachine.set(13,"\tld xhl, 04000h");
            var straightMachine=new ArrayList<>(straight);
            straightMachine.set(4,"\tld xhl, 04000h");straightMachine.set(10,"\tld xhl, 04000h");
            for(var fixture:List.of(numericMachine,straightMachine)) {
                byte[] beforeCode=AsmOptimizerOldIndexTest.assemble(dir,"numeric-before",fixture);
                byte[] afterCode=AsmOptimizerOldIndexTest.assemble(dir,"numeric-after",AsmOptimizerAddressReuse.run(fixture));
                for(int value:new int[]{0,1,2,3,127,255})for(int seed=0;seed<32;seed++) {
                    var before=AsmOptimizerAddressSchedulingTest.execute(beforeCode,value,seed);
                    var after=AsmOptimizerAddressSchedulingTest.execute(afterCode,value,seed);
                    require(before.state().equals(after.state()),"numeric full live state");
                    require(after.cycles()<before.cycles(),"numeric cycles reduced");
                }
            }
            for(int value:new int[]{0,1,2,3,127,255})for(int seed=0;seed<32;seed++) {
                var before=AsmOptimizerAddressSchedulingTest.execute(a,value,seed);
                var after=AsmOptimizerAddressSchedulingTest.execute(b,value,seed);
                require(before.state().equals(after.state()),"full live state");
                require(after.cycles()<before.cycles(),"cycles reduced");
            }
            System.out.println("Symbol address reuse assembled: PASS (384 executions; "+dir+")");
        }
        System.out.println("AsmOptimizerAddressReuseTest: PASS ("+checks+" checks)");
    }
}
