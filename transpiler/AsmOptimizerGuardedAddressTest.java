import java.util.*;
import java.nio.file.*;
public final class AsmOptimizerGuardedAddressTest {
    private static int checks;
    private static void require(boolean ok,String message) {checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> expression() {
        return List.of("\tld a, (_index)","\textz wa","\textz xwa","\tsla 1, xwa",
            "\tld xhl, xwa","\tsla 3, xwa","\tadd xwa, xhl","\tlda xhl, _records","\tadd xhl, xwa");
    }
    static List<String> fixture(int mode) {
        var s=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_entry:","\tld wa, "+mode,
            "\tld (_index), a","\tcall _probe","\tcp wa, 0","\tret","_probe:",
            "\tpush xbc","\tadd xsp, -8","\tcp wa, 2","\tjr Z, .Lbypass"));
        s.addAll(expression());s.addAll(List.of("\tld wa, (xhl+0)","\tld (04000h), wa",
            "\tcp wa, 0","\tjr NZ, .Ljoin","\tld wa, 1","\tld (_index), a",".Lbypass:",".Ljoin:"));
        s.addAll(expression());s.addAll(List.of("\tld wa, (xhl+0)","\tld (04002h), wa",
            "\tld xhl, 0","\tld xwa, 0","\tcp wa, 0","\tadd xsp, 8","\tpop xbc","\tret",
            "_index:","\tdb 0","_records:","\tdb "+String.join(", ",Collections.nCopies(100,"0"))));
        return s;
    }
    public static void main(String[] args)throws Exception {
        String previous=System.getProperty("ngpc.guardedAddressReuse");
        System.setProperty("ngpc.guardedAddressReuse","false");
        require(AsmOptimizerAddressReuse.guardedByteIndexReuse(fixture(0)).equals(fixture(0)),"default disabled");
        System.setProperty("ngpc.guardedAddressReuse","true");
        try { test(args); }
        finally {
            if(previous==null)System.clearProperty("ngpc.guardedAddressReuse");
            else System.setProperty("ngpc.guardedAddressReuse",previous);
        }
    }
    private static void test(String[] args)throws Exception {
        var input=fixture(0);var out=AsmOptimizerAddressReuse.guardedByteIndexReuse(input);
        require(out.stream().anyMatch(s->s.contains("guarded address cache")),"cache");
        require(out.stream().anyMatch(s->s.contains("invalid guarded address key")),"invalid sentinel");
        require(out.contains("\tadd xsp, -16"),"private frame growth");
        require(AsmOptimizerAddressReuse.guardedByteIndexReuse(out).equals(out),"idempotence");
        var escaped=fixture(0);escaped.add(12,"\tlda xhl, (xsp+0)");
        require(AsmOptimizerAddressReuse.guardedByteIndexReuse(escaped).equals(escaped),"escaped frame");
        var flags=fixture(0);flags.set(flags.indexOf("\tcp wa, 0"),"\tadc wa, 0");
        require(AsmOptimizerAddressReuse.guardedByteIndexReuse(flags).equals(flags),"caller flags live");
        var bank=fixture(0);bank.add(12,"\tldf 1");
        require(AsmOptimizerAddressReuse.guardedByteIndexReuse(bank).equals(bank),"bank barrier");
        var noAbi=fixture(0);noAbi.remove(0);
        require(AsmOptimizerAddressReuse.guardedByteIndexReuse(noAbi).equals(noAbi),"ABI required");
        var live=fixture(0);int second=live.lastIndexOf("\tadd xhl, xwa");
        live.add(second+1,"\tld (04004h), xwa");
        require(AsmOptimizerAddressReuse.guardedByteIndexReuse(live).equals(live),"scaled scratch live");
        var observed=fixture(0);second=observed.lastIndexOf("\tadd xhl, xwa");
        observed.add(second+1,"\tscc Z, b");
        require(AsmOptimizerAddressReuse.guardedByteIndexReuse(observed).equals(observed),"result flags live");
        var alternate=fixture(0);second=alternate.lastIndexOf("\tadd xhl, xwa");
        alternate.add(second,".Lalternate:");alternate.add(12,"\tjr .Lalternate");
        require(AsmOptimizerAddressReuse.guardedByteIndexReuse(alternate).equals(alternate),"alternate expression entry");
        if(Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("guarded-address-");
            for(int mode=0;mode<3;mode++) {
                var raw=fixture(mode);var optimized=AsmOptimizerAddressReuse.guardedByteIndexReuse(raw);
                require(!optimized.equals(raw),"all modes optimized");
                byte[] before=AsmOptimizerOldIndexTest.assemble(dir,"before"+mode,raw);
                byte[] after=AsmOptimizerOldIndexTest.assemble(dir,"after"+mode,optimized);
                for(int seed=0;seed<32;seed++) {
                    var a=AsmOptimizerBytePackingTest.execute(before,seed);
                    var b=AsmOptimizerBytePackingTest.execute(after,seed);
                    require(a.state().equals(b.state()),"full state hit/miss/bypass");
                    require(a.writes().equals(b.writes()),"device writes");
                }
            }
            System.out.println("Guarded address assembled: PASS (192 executions; "+dir+")");
        }
        System.out.println("AsmOptimizerGuardedAddressTest: PASS ("+checks+" checks)");
    }
}