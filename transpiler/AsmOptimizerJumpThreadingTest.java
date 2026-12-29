import java.util.*;
import java.nio.file.*;
import sim.*;
public final class AsmOptimizerJumpThreadingTest {
    public static void main(String[] args) throws Exception {
        var input=List.of("fallback:","\tpop sr","\tjp _error","entry:","\tjr nz, trampoline ; conditional",
            "\tpop sr","\tjp _destination","trampoline:","\tjr fallback");
        var out=AsmOptimizerJumpThreading.fold(input);
        if(!out.contains("\tjr nz, fallback ; conditional")||!out.contains("trampoline:")
                ||!AsmOptimizerJumpThreading.fold(out).equals(out))throw new AssertionError(out);
        var tabs=input.stream().map(AsmOptimizerRuntime::formatOutputLine).toList();
        if(AsmOptimizerJumpThreading.fold(tabs).stream().noneMatch(s->s.contains("jr nz, fallback")))
            throw new AssertionError("tab-formatted range proof");
        var chain=List.of("\tjr z, first","first:","\tjr second","second:","\tjp last","last:","\tret");
        if(!AsmOptimizerJumpThreading.fold(chain).get(0).equals("\tjr z, last"))throw new AssertionError("chain");
        var cycle=List.of("\tjr z, first","first:","\tjr second","second:","\tjr first");
        if(!AsmOptimizerJumpThreading.fold(cycle).equals(cycle))throw new AssertionError("cycle");
        var modifies=List.of("\tjr z, first","first:","\tpop sr","\tjr last","last:","\tret");
        if(!AsmOptimizerJumpThreading.fold(modifies).equals(modifies))throw new AssertionError("side effect");
        var far=new ArrayList<>(List.of("last:","\tret"));
        for(int n=0;n<65;n++)far.add("\tld a, 1");
        far.addAll(List.of("\tjr nz, first","first:","\tjr last"));
        if(!AsmOptimizerJumpThreading.fold(far).equals(far))throw new AssertionError("JR must not widen");
        var longBranch=new ArrayList<>(far);longBranch.set(longBranch.size()-3,"\tjrl nz, first");
        if(AsmOptimizerJumpThreading.fold(longBranch).stream().noneMatch(s->s.equals("\tjrl nz, last")))
            throw new AssertionError("existing JRL may thread");
        var opaque=List.of("last:","\tret","\tinclude \"unknown.inc\"","\tjr nz, first","first:","\tjr last");
        if(!AsmOptimizerJumpThreading.fold(opaque).equals(opaque))throw new AssertionError("unknown size");
        var cc900=List.of("\tmodule test","f_code section code large align=1,1","\tpublic _f","_f:",
            "\tj\tnz,L1","\tld\ta,1","\tj\tL3","L1:","\tj\tL2","L2:","\tld\ta,2","L3:","\tret");
        var ccOut=AsmOptimizerCc900.transform(cc900,Set.of("threadConditionalJumpTrampolines"),false).lines();
        if(!ccOut.contains("\tj\tnz,L2"))throw new AssertionError("cc900 emission: "+ccOut);

        // Unconditional -> unconditional threading
        var uncond=List.of("\tjr mid","mid:","\tjr dst","dst:","\tret");
        if(!AsmOptimizerJumpThreading.fold(uncond).get(0).equals("\tjr dst"))throw new AssertionError("uncond->uncond");
        var selfLoop=List.of("spin:","\tjr spin");
        if(!AsmOptimizerJumpThreading.fold(selfLoop).equals(selfLoop))throw new AssertionError("self-loop must stay");

        // User's carry-proven unconditional -> conditional threading (with verbatim rcf/scf!)
        var carryTaken=List.of("entry:","\tpush sr","\tadd hl, hl","\tjr c, lbl_c","\tpop sr","rv_0","\tjr lbl_e",
            "lbl_c:","\tpop sr","rv_1","lbl_e:","z00c0:","\tjr nc, target","z00c2:","\tlda xhl, xhl+de","target:","\tret");
        Map<String,String> verb=Map.of("rv_0","\trcf","rv_1","\tscf");
        var carryTakenOut=AsmOptimizerJumpThreading.fold(carryTaken,verb);
        if(!carryTakenOut.get(6).equals("\tjr target"))throw new AssertionError("rcf + jr -> jr nc taken: "+carryTakenOut);

        // rcf + jr -> jr c (guaranteed NOT taken -> thread to fallthrough label!)
        var carryNotTaken=List.of("entry:","rv_0","\tjr lbl_e","lbl_c:","rv_1","lbl_e:","\tjr c, taken","fall:","\tld a, e","taken:","\tret");
        var carryNotTakenOut=AsmOptimizerJumpThreading.fold(carryNotTaken,verb);
        if(!carryNotTakenOut.get(2).equals("\tjr fall"))throw new AssertionError("rcf + jr -> jr c not taken: "+carryNotTakenOut);

        // scf + jr -> jr c (taken) and jr nc (not taken)
        var scfTaken=List.of("rv_1","\tjr lbl_e","lbl_e:","\tjr c, taken","fall:","\tret","taken:","\tret");
        if(!AsmOptimizerJumpThreading.fold(scfTaken,verb).get(1).equals("\tjr taken"))throw new AssertionError("scf taken");
        var scfNotTaken=List.of("rv_1","\tjr lbl_e","lbl_e:","\tjr nc, taken","fall:","\tret","taken:","\tret");
        if(!AsmOptimizerJumpThreading.fold(scfNotTaken,verb).get(1).equals("\tjr fall"))throw new AssertionError("scf not taken");

        // Conditional -> conditional implication, contradiction, and non-implication
        var condImplies=List.of("\tjr ugt, l1","l1:","\tjr nc, l2","l2:","\tret");
        if(!AsmOptimizerJumpThreading.fold(condImplies).get(0).equals("\tjr ugt, l2"))throw new AssertionError("ugt=>nc");
        var condContra=List.of("\tjr nc, l1","l1:","\tjr c, l2","l3:","\tret","l2:","\tret");
        if(!AsmOptimizerJumpThreading.fold(condContra).get(0).equals("\tjr nc, l3"))throw new AssertionError("nc=>!c");
        var condUnknown=List.of("\tjr le, l1","l1:","\tjr nz, l2","l3:","\tret","l2:","\tret");
        if(!AsmOptimizerJumpThreading.fold(condUnknown).equals(condUnknown))throw new AssertionError("le does not imply nz");

        // Fallthrough of conditional branch narrows flags for following unconditional jr
        var fallFlags=List.of("\tjr c, skip","\tjr l1","skip:","\tret","l1:","\tjr nc, l2","l2:","\tret");
        if(!AsmOptimizerJumpThreading.fold(fallFlags).get(1).equals("\tjr l2"))throw new AssertionError("fallthrough flag refine");

        // Constant-carry direct branch folding: `scf; jr nc, L` deleted; `rcf; jr nc, L` -> `jr L`; `scf; ret nc` deleted; `scf; ret c` -> `ret`
        var scfDeadBr=List.of("lbl_c:","\tpop sr","rv_1","\tjr nc, target","\tld a, 1","target:","\tret");
        var scfDeadOut=AsmOptimizerJumpThreading.fold(scfDeadBr,verb);
        if(scfDeadOut.stream().anyMatch(s->s.contains("jr nc")))throw new AssertionError("scf + jr nc must be deleted: "+scfDeadOut);
        var rcfAlwaysBr=List.of("lbl_nc:","\tpop sr","rv_0","\tjr nc, target","\tld a, 1","target:","\tret");
        if(!AsmOptimizerJumpThreading.fold(rcfAlwaysBr,verb).get(3).equals("\tjr target"))throw new AssertionError("rcf + jr nc -> jr");
        var scfRet=List.of("rv_1","\tret nc","\tret c");
        if(!AsmOptimizerJumpThreading.fold(scfRet,verb).equals(List.of("rv_1","\tret")))throw new AssertionError("scf ret fold");

        // DJNZ jump threading (`djnz b, tramp; jr exit; tramp: jr loop` -> `djnz b, loop`) within 8-bit range
        var djnzTramp=List.of("loop:","\tinc 1, de","\tdjnz b, tramp","\tjr exit","tramp:","\tjr loop","exit:","\tret");
        var djnzOut=AsmOptimizerJumpThreading.fold(djnzTramp);
        if(!djnzOut.get(2).equals("\tdjnz b, loop"))throw new AssertionError("djnz trampoline threading: "+djnzOut);
        // Out-of-range DJNZ must keep its trampoline (never widen djnz)
        List<String> djnzFar=new ArrayList<>();
        djnzFar.add("far_loop:");
        for(int k=0;k<70;k++)djnzFar.add("\tld a, 0");
        djnzFar.add("\tdjnz b, far_tramp");
        djnzFar.add("\tret");
        djnzFar.add("far_tramp:");
        djnzFar.add("\tjrl far_loop");
        if(!AsmOptimizerJumpThreading.fold(djnzFar).equals(djnzFar))throw new AssertionError("far djnz must keep trampoline");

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
            // Differential execution of carry-proven threading (push sr / add hl,hl / rcf / jr -> jr nc)
            var diamond=List.of("_probe:","\tpush sr","\tadd hl, hl","\tjr c, .Lc","\tpop sr","\trcf","\tjr .Le",
                ".Lc:","\tpop sr","\tscf",".Le:","\tjr nc, .Lskip","\tld bc, 0x1111",".Lskip:","\tret");
            byte[][] droms=new byte[2][];
            for(int variant=0;variant<2;variant++) {
                Path source=dir.resolve("diam"+variant+".asm");
                Files.writeString(source,"\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n"
                    +String.join("\n",variant==0?diamond:AsmOptimizerJumpThreading.fold(diamond))+"\n\tend\n");
                droms[variant]=Tlcs900Assembler.assemble(source,source.getFileName().toString(),false,List.of(dir),false).rom();
            }
            for(int seed=0;seed<64;seed++) {
                int hlVal=(seed&1)==0?0x1234+seed:0x9234+seed;
                List<Integer> before=null;long beforeCycles=0;
                for(int variant=0;variant<2;variant++) {
                    Memory mem=new Memory(droms[variant]);Registers reg=new Registers();Cpu cpu=new Cpu(mem,reg);
                    reg.setSR(0x0800|(seed&0xFF));reg.setDword32(3,hlVal);reg.setDword32(1,0x5555);
                    reg.setXSP(0x6b00);mem.writeDword(0x6b00,0x20fff0);reg.setPC(0x200000);
                    int steps=0;while(reg.getPC()!=0x20fff0&&steps++<100)cpu.step();
                    if(reg.getPC()!=0x20fff0)throw new AssertionError("diam return");
                    List<Integer> state=new ArrayList<>();for(int r=0;r<8;r++)state.add(reg.getDword32(r));state.add(reg.getSR());
                    if(variant==0){before=state;beforeCycles=cpu.getCycles();}
                    else if(!state.equals(before)||((seed&1)==0&&cpu.getCycles()>=beforeCycles))
                        throw new AssertionError("diam state/cycles seed="+seed);
                }
            }
        }
        System.out.println("AsmOptimizerJumpThreadingTest: PASS");
    }
}
