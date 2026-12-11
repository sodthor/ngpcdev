import java.nio.file.Files;
import java.util.*;
import sim.*;

public class AsmOptimizerTier3Test {
    static long lastCycles;
    static List<String> fixture(String reg, int stride, int count) {
        var out = new ArrayList<String>(List.of(AsmPatterns.BANK_ZERO_ABI, "_arbitrary:", "\tpush xbc", "\tpush xhl"));
        for (int i = 0; i < count; i++) out.add("\tld (" + Ir2Tlcs900.fmtImm(0x8800 + i * stride) + "), " + reg);
        out.addAll(List.of("\tpop xhl", "\tpop xbc", "\tcp a, 0", "\tret"));
        return out;
    }
    static List<Integer> execute(byte[] code, int value, int flags) {
        var memory = new Memory(code);
        var r = new Registers();
        r.setSR(0x800 | flags);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++)
            r.setBankGP32(bank, pair, value ^ (bank * 0x12345678 + pair * 0x7654321));
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        for (int address = 0x8800; address < 0x8900; address++) memory.writeByte(address, 0x5a);
        var cpu = new Cpu(memory, r);
        for (int step = 0; step < 10000; step++) {
            if (r.getPC() == 0x123456) {
                var state = new ArrayList<Integer>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.add(r.getSR()); state.add(r.getXSP());
                for (int address = 0x8800; address < 0x8900; address++) state.add(memory.readByte(address));
                for (int address = 0x6a80; address < 0x6b08; address++) state.add(memory.readByte(address));
                lastCycles=cpu.getCycles();
                return state;
            }
            cpu.step();
        }
        throw new AssertionError("no return");
    }
    public static void main(String[] args) throws Exception {
        for (String reg : List.of("a", "wa")) for (int stride : List.of(1,2,4,8)) {
            if (reg.equals("wa") && stride == 1) continue;
            var before = fixture(reg, stride, 32);
            var after = AsmPatterns.rerollVramInitializationStores(before);
            if (before.equals(after) || !AsmPatterns.rerollVramInitializationStores(after).equals(after)
                    || after.stream().noneMatch(s -> s.contains("djnz bc,")))
                throw new AssertionError("selection/idempotence " + reg + " " + stride + " " + after);
            var dir = Files.createTempDirectory("tier3-");
            byte[] a = AsmOptimizerOldIndexTest.assemble(dir, "before", before);
            byte[] b = AsmOptimizerOldIndexTest.assemble(dir, "after", after);
            if (b.length >= a.length) throw new AssertionError("not smaller");
            for (int value : new int[]{0,1,255,65535,0x12345678,-1}) for (int flags : new int[]{0,1,16,31})
                if (!execute(a,value,flags).equals(execute(b,value,flags))) throw new AssertionError("equivalence");
        }
        var live = fixture("wa",2,32);
        live.add(live.size()-4, "\tpush bc");
        if (!AsmPatterns.rerollVramInitializationStores(live).equals(live)) throw new AssertionError("live scratch");
        var flags = fixture("wa",2,32);
        flags.set(flags.size()-2, "\tjr Z, .Lexit"); flags.add(flags.size()-1, ".Lexit:");
        if (!AsmPatterns.rerollVramInitializationStores(flags).equals(flags)) throw new AssertionError("live flags");
        var shortRun = fixture("wa",2,8);
        if (!AsmPatterns.rerollVramInitializationStores(shortRun).equals(shortRun)) throw new AssertionError("short run");
        for(int scale:List.of(1,2,3,4)) for(boolean direct:List.of(false,true)) for(boolean composite:List.of(false,true)) {
            var before=new ArrayList<String>(List.of(AsmPatterns.BANK_ZERO_ABI,"_structWalk:",
                "\tpush xix","\tld xbc1, 0", ".Lloop:",
                "\tld xwa, xbc1","\tsla "+scale+", xwa","\tld xhl, 08800h","\tadd xhl, xwa",
                "\tld wa, 01234h","\tld (xhl+0), wa"));
            if(composite){before.add(6,"\tld xhl, xwa");before.add(8,"\tadd xwa, xhl");}
            if(direct)before.addAll(List.of("\tinc 1, xbc1","\tcp xbc1, 8","\tjr Z, .Lexit"));
            else before.addAll(List.of("\tld xwa, xbc1","\tinc 1, xwa","\tcp xwa, 8","\tjr Z, .Lexit","\tld xbc1, xwa"));
            before.addAll(List.of("\tjr .Lloop",".Lexit:","\tpop xix","\tld xwa, 0","\tcp a, 0","\tret"));
            var after=AsmPatterns.strengthReduceAffineLoopAddresses(before);
            if(after.equals(before)||!AsmPatterns.strengthReduceAffineLoopAddresses(after).equals(after))
                throw new AssertionError("affine selection/idempotence scale="+scale+" direct="+direct+" "+after);
            var dir=Files.createTempDirectory("tier3-affine-");
            byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"before",before);
            byte[] b=AsmOptimizerOldIndexTest.assemble(dir,"after",after);
            for(int value:new int[]{0,1,255,65535,0x12345678,-1})for(int f:new int[]{0,1,16,31}) {
                var oldState=execute(a,value,f);long oldCycles=lastCycles;
                var newState=execute(b,value,f);
                if(!oldState.equals(newState))throw new AssertionError("affine equivalence");
                if(lastCycles>=oldCycles)throw new AssertionError("affine not faster");
            }
            var entry=new ArrayList<>(before);entry.add(3,"\tjr Z, .Lloop");
            if(!AsmPatterns.strengthReduceAffineLoopAddresses(entry).equals(entry))throw new AssertionError("multiple entries");
            var callLoop=new ArrayList<>(before);callLoop.add(10,"\tcall _opaque");
            if(!AsmPatterns.strengthReduceAffineLoopAddresses(callLoop).equals(callLoop))throw new AssertionError("loop call");
        }
        System.out.println("AsmOptimizerTier3Test: PASS (1248 assembled executions; safety controls)");
    }
}
