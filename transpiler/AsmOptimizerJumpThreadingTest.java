import java.util.*;
import java.nio.file.*;
import sim.*;
public final class AsmOptimizerJumpThreadingTest {
    public static void main(String[] args) throws Exception {
        var input=List.of("sbf_iy:","\tpop sr","\tjp _fallback","entry:","\tjr nz, sbn_iy_0266 ; conditional",
            "\tpop sr","\tjp Z000266","sbn_iy_0266:","\tjr sbf_iy");
        var out=AsmOptimizerJumpThreading.fold(input);
        if(!out.contains("\tjr nz, sbf_iy ; conditional")||!out.contains("sbn_iy_0266:")
                ||!AsmOptimizerJumpThreading.fold(out).equals(out))throw new AssertionError(out);
        var tabs=input.stream().map(AsmOptimizerRuntime::formatOutputLine).toList();
        if(AsmOptimizerJumpThreading.fold(tabs).stream().noneMatch(s->s.contains("jr nz, sbf_iy")))
            throw new AssertionError("tab-formatted range proof");
        var chain=List.of("\tjr z, first","first:","\tjr second","second:","\tjp last","last:","\tret");
        if(!AsmOptimizerJumpThreading.fold(chain).get(0).equals("\tjr z, last"))throw new AssertionError("chain");
        var cycle=List.of("\tjr z, first","first:","\tjr second","second:","\tjr first");
        if(!AsmOptimizerJumpThreading.fold(cycle).equals(cycle))throw new AssertionError("cycle");
        var modifies=List.of("\tjr z, first","first:","\tpop sr","\tjr last","last:","\tret");
        if(!AsmOptimizerJumpThreading.fold(modifies).equals(modifies))throw new AssertionError("side effect");
        var far=new ArrayList<>(List.of("last:","\tret"));
        for(int n=0;n<60;n++)far.add("\tld a, 1");
        far.addAll(List.of("\tjr nz, first","first:","\tjr last"));
        if(AsmOptimizerJumpThreading.fold(far).stream().noneMatch(s->s.equals("\tjrl nz, last")))throw new AssertionError("long range");
        var opaque=List.of("last:","\tret","\tinclude \"unknown.inc\"","\tjr nz, first","first:","\tjr last");
        if(!AsmOptimizerJumpThreading.fold(opaque).equals(opaque))throw new AssertionError("unknown size");
        var cc900=List.of("\tmodule test","f_code section code large align=1,1","\tpublic _f","_f:",
            "\tj\tnz,L1","\tld\ta,1","\tj\tL3","L1:","\tj\tL2","L2:","\tld\ta,2","L3:","\tret");
        var ccOut=AsmOptimizerCc900.transform(cc900,Set.of("threadConditionalJumpTrampolines"),false).lines();
        if(!ccOut.contains("\tj\tnz,L2"))throw new AssertionError("cc900 emission: "+ccOut);
        if(Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("jump-threading-");
            var sample=List.of("_probe:","\tcp a, 0","\tjr nz, .Ltramp","\tld bc, 0x1234","\tret",
                ".Ltramp:","\tjr .Ltarget",".Ltarget:","\tld bc, 0x5678","\tret");
            byte[][] roms=new byte[2][];
            for(int variant=0;variant<2;variant++) {
                Path source=dir.resolve("case"+variant+".asm");
                Files.writeString(source,"\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n"
                    +String.join("\n",variant==0?sample:AsmOptimizerJumpThreading.fold(sample))+"\n\tend\n");
                roms[variant]=Tlcs900Assembler.assemble(source,source.getFileName().toString(),false,List.of(dir),false).rom();
            }
            for(int seed=0;seed<32;seed++) {
                List<Integer> before=null;long beforeCycles=0;
                for(int variant=0;variant<2;variant++) {
                    Memory mem=new Memory(roms[variant]);Registers reg=new Registers();Cpu cpu=new Cpu(mem,reg);
                    reg.setSR(0x0800|seed);reg.setDword32(0,seed);reg.setXSP(0x6b00);mem.writeDword(0x6b00,0x20fff0);reg.setPC(0x200000);
                    int steps=0;while(reg.getPC()!=0x20fff0&&steps++<100)cpu.step();
                    if(reg.getPC()!=0x20fff0)throw new AssertionError("return");
                    List<Integer> state=new ArrayList<>();for(int r=0;r<8;r++)state.add(reg.getDword32(r));state.add(reg.getSR());
                    if(variant==0){before=state;beforeCycles=cpu.getCycles();}
                    else if(!state.equals(before)||seed>0&&cpu.getCycles()>=beforeCycles)throw new AssertionError("state/cycles seed="+seed);
                }
            }
        }
        System.out.println("AsmOptimizerJumpThreadingTest: PASS");
    }
}
