import java.util.*;
import sim.*;

public final class AsmOptimizerAdjacentShiftsTest {
    public static void main(String[] args) {
        String[] ops={"rlc","rrc","rl","rr","sla","sra","sll","srl"};
        for(int op=0;op<ops.length;op++) {
            var in=List.of("\t"+ops[op]+" 1, xde ; first","\t"+ops[op]+" 4, xde ; second","\tcp a, 0","\tret");
            var out=AsmOptimizerPeepholes.mergeAdjacentShifts(in,Map.of());
            if(!out.get(0).equals("\t"+ops[op]+" 5, xde ; first")||!out.contains("\t; second"))throw new AssertionError(out);
            if(!AsmOptimizerPeepholes.mergeAdjacentShifts(out,Map.of()).equals(out))throw new AssertionError("idempotence");
            for(String barrier:List.of("middle:","\tld a, e","\tpush sr")) {
                var blocked=new ArrayList<>(in);blocked.add(1,barrier);
                if(!AsmOptimizerPeepholes.mergeAdjacentShifts(blocked,Map.of()).equals(blocked))throw new AssertionError(blocked);
            }
            var flags=List.of(in.get(0),in.get(1),"\tjr c, done","done:","\tret");
            if(!AsmOptimizerPeepholes.mergeAdjacentShifts(flags,Map.of()).equals(flags))throw new AssertionError("live carry");
            // Execute Toshiba register encodings: EA E8+op count for XDE.
            byte[][] roms={ {(byte)0xEA,(byte)(0xE8+op),1,(byte)0xEA,(byte)(0xE8+op),4},
                            {(byte)0xEA,(byte)(0xE8+op),5} };
            for(int seed=0;seed<128;seed++) {
                int value=0x91234567^(seed*0x1020304),expected=0;
                for(int v=0;v<2;v++) {
                    Memory mem=new Memory(roms[v]);Registers reg=new Registers();Cpu cpu=new Cpu(mem,reg);
                    reg.setXDE(value);reg.setSR(0x0800|(seed&1));reg.setPC(0x200000);
                    for(int k=0;k<(v==0?2:1);k++)cpu.step();
                    if(v==0)expected=reg.getXDE();else if(reg.getXDE()!=expected)throw new AssertionError(ops[op]+" seed "+seed);
                }
            }
            // Exhaustive 8-bit flag + value equivalence across all 256 byte values and both Carry states:
            // C9 E8+op count encodes op #count, A (r8 code 1 = A).
            byte[][] roms8={ {(byte)0xC9,(byte)(0xE8+op),1,(byte)0xC9,(byte)(0xE8+op),1,(byte)0xC9,(byte)(0xE8+op),1,(byte)0xC9,(byte)(0xE8+op),1},
                             {(byte)0xC9,(byte)(0xE8+op),4} };
            for(int val=0;val<256;val++) for(int c0=0;c0<=1;c0++) {
                int expA=0, expSR=0;
                for(int v=0;v<2;v++) {
                    Memory mem=new Memory(roms8[v]);Registers reg=new Registers();Cpu cpu=new Cpu(mem,reg);
                    reg.setA(val);reg.setSR(0x0800|c0);reg.setPC(0x200000);
                    for(int k=0;k<(v==0?4:1);k++)cpu.step();
                    if(v==0){expA=reg.getA();expSR=reg.getSR();}
                    else if(reg.getA()!=expA||reg.getSR()!=expSR)
                        throw new AssertionError("8-bit flag mismatch "+ops[op]+" val="+val+" c="+c0);
                }
            }
        }
        // 8-bit rlc 1,a x4 folds to rlc 4,a even with live flags at ret!
        var rlc4=List.of("f:","\trlc 1, a","\trlc 1, a","\trlc 1, a","\trlc 1, a","\tret");
        if(!AsmOptimizerPeepholes.mergeAdjacentShifts(rlc4,Map.of()).equals(List.of("f:","\trlc 4, a","\tret")))
            throw new AssertionError("8-bit rlc x4: "+AsmOptimizerPeepholes.mergeAdjacentShifts(rlc4,Map.of()));
        // Repeated `add hl, hl` / `add a, a` folds to `sll k, r` when H,V dead (even with live C/Z/S!),
        // and stays untouched when V is live (e.g. `jr ov`).
        var addHl3=List.of("f:","\tadd hl, hl","\tadd hl, hl","\tadd hl, hl","\tjr c, done","done:","\tcp a, 0","\tret");
        if(!AsmOptimizerPeepholes.mergeAdjacentShifts(addHl3,Map.of()).get(1).equals("\tsll 3, hl"))
            throw new AssertionError("add hl,hl x3 -> sll 3,hl: "+AsmOptimizerPeepholes.mergeAdjacentShifts(addHl3,Map.of()));
        var addA2=List.of("f:","\tadd a, a","\tadd a, a","\tjr z, done","done:","\tcp a, 0","\tret");
        if(!AsmOptimizerPeepholes.mergeAdjacentShifts(addA2,Map.of()).get(1).equals("\tsll 2, a"))
            throw new AssertionError("add a,a x2 -> sll 2,a: "+AsmOptimizerPeepholes.mergeAdjacentShifts(addA2,Map.of()));
        var addLiveOv=List.of("f:","\tadd a, a","\tadd a, a","\tjr ov, done","done:","\tret");
        if(!AsmOptimizerPeepholes.mergeAdjacentShifts(addLiveOv,Map.of()).equals(addLiveOv))
            throw new AssertionError("live V must block add->sll");
        System.out.println("AsmOptimizerAdjacentShiftsTest: PASS");
    }
}
