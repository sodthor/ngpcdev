import java.util.*;
public final class AsmOptimizerUpperWordTest {
    private static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
    public static void main(String[] args) throws Exception {
        for (String op : List.of("add", "sub")) {
            var input = List.of("\t"+op+" xiz, 0x10000", "\tpop sr", "\tret");
            var out = AsmOptimizerUpperWord.select(input);
            check(out.get(0).equals("\t"+(op.equals("add")?"inc":"dec")+" 1, qiz"), "upper quick op");
            var live = List.of(input.get(0), "\tjr c, .Lend");
            check(AsmOptimizerUpperWord.select(live).equals(live), "live flags");
        }
        var zero = List.of("\textz xiz", "\tadd xiz, 0x300000", "\tpop sr");
        check(AsmOptimizerUpperWord.select(zero).get(1).equals("\tld qiz, 48"), "known zero upper");
        var unknown = List.of("\tld xiz, xhl", "\tadd xiz, 0x300000", "\tpop sr");
        check(AsmOptimizerUpperWord.select(unknown).equals(unknown), "unknown upper");
        for (long x : new long[]{0,1,65535,65536,0xffff0000L,0xffffffffL})
            check(((x-65536)&0xffffffffL)==((((((x>>>16)-1)&65535)<<16)|(x&65535))), "wraparound");
        var mapped = List.of("\tld iz, de", "\tand iz, 0x1fff", "\tor iz, 0x4000",
                "\textz xiz", "\tld xde, xiz", "\tld xiz, 0", "\tpop sr");
        var out = AsmOptimizer.foldMappedCopyDestination(mapped);
        check(out.contains("\tand d, 31") && out.contains("\tor d, 64") && out.contains("\textz xde"), "mapped destination");
        var live = new ArrayList<>(mapped); live.set(5,"\tld xhl, xiz");
        check(AsmOptimizer.foldMappedCopyDestination(live).equals(live), "live scratch");
        var stack = List.of("\tpush xbc", "\tld iz, bc", "\tsub iz, wa", "\tld (xsp), iz",
                "\tld bc, wa", "\tld xiz, 0");
        var folded = AsmOptimizer.foldAdjustedWordPush(stack);
        check(folded.equals(List.of("\tsub bc, wa", "\tpush xbc", "\tld bc, wa", "\tld xiz, 0")), "adjusted push");
        var stackLive = new ArrayList<>(stack); stackLive.set(5,"\tld xhl, xiz");
        check(AsmOptimizer.foldAdjustedWordPush(stackLive).equals(stackLive), "live adjusted-push scratch");
        var range = List.of("\tcp iz, 0xc000", "\tjr c, shl_rom", "\tand iz, 0x1fff",
                "\tset 14, iz", "\tpop sr", "\tret");
        check(AsmOptimizerUpperWord.foldRangeMasks(range).equals(List.of(range.get(0), range.get(1),
                "\tand izh, 95", "\tpop sr", "\tret")), "range mask");
        var wrongRange = new ArrayList<>(range); wrongRange.set(1,"\tjr nc, shl_rom");
        check(AsmOptimizerUpperWord.foldRangeMasks(wrongRange).equals(wrongRange), "wrong range rejected");
        var liveFlags = new ArrayList<>(range); liveFlags.set(4,"\tpush sr");
        check(AsmOptimizerUpperWord.foldRangeMasks(liveFlags).equals(liveFlags), "range live flags");
        for(int iz=0xc000;iz<=0xffff;iz++)if(((iz&0x1fff)|0x4000)!=(iz&0x5fff))throw new AssertionError("range equivalence");
        System.out.println("AsmOptimizerUpperWordTest: PASS");
    }
}
