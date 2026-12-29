import java.util.*;
import java.nio.file.*;
import sim.*;
public final class AsmOptimizerDjnzTest {
    public static void main(String[] args) throws Exception {
        for(String decrement:List.of("dec 1, b","sub b, 1")) {
            var input=List.of("_loop:","\t"+decrement,"\tjr nz, _loop","\tpop sr","\tret");
            var out=AsmOptimizerCountedLoops.fold(input);
            if(!out.equals(List.of("_loop:","\tdjnz b, _loop","\tpop sr","\tret")))throw new AssertionError(out);
            if(!AsmOptimizerCountedLoops.fold(out).equals(out))throw new AssertionError("idempotence");
            var live=new ArrayList<>(input);live.set(3,"\tpush sr");
            if(!AsmOptimizerCountedLoops.fold(live).equals(live))throw new AssertionError("live exit flags");
            var back=new ArrayList<>(input);back.add(1,"\tadc a, 0");
            if(!AsmOptimizerCountedLoops.fold(back).equals(back))throw new AssertionError("live loop flags");
            var far=new ArrayList<>(input);for(int i=0;i<150;i++)far.add(1,"\tnop");
            if(!AsmOptimizerCountedLoops.fold(far).equals(far))throw new AssertionError("range");
            var label=new ArrayList<>(input);label.add(2,".Lbranch:");
            if(!AsmOptimizerCountedLoops.fold(label).equals(label))throw new AssertionError("branch entry label");
        }
        var cc900=List.of("\tmodule test", "f_code section code large align=1,1", "\tpublic _f",
            "_f:", "L1:", "\tdec\t1,b", "\tj\tnz,L1", "\tcp\ta,0", "\tret");
        var ccOut=AsmOptimizerCc900.transform(cc900,Set.of("foldCountedLoops"),false).lines();
        if(ccOut.stream().noneMatch(s->s.startsWith("\tdjnz\tB,L1")))throw new AssertionError(ccOut);
        var byteKill=List.of("om_s:","\tand a, 31","\tdec 1, c","\tjr nz, om_s",
                "\tincb 1, (ov_cy)","\tret");
        if(!AsmOptimizerCountedLoops.fold(byteKill).contains("\tdjnz c, om_s"))
            throw new AssertionError("INC byte kills DEC-produced flags");
        var carryLive=new ArrayList<>(byteKill);carryLive.set(2,"\tsub c, 1");
        if(!AsmOptimizerCountedLoops.fold(carryLive).equals(carryLive))
            throw new AssertionError("INC byte does not kill SUB carry");
        var nibble=List.of("entry:","\tld wa, 8","zr_nib:","\tpush xwa","\trlc 4, xbc",
                "\tld a, c","\tand a, 15","\tadd a, a","\tor de, (xhl+wa)","\tpop xwa",
                "\tdec 1, a","\tjr nz, zr_nib","\tcp xiy, 0x4000","\tret");
        var nibbleOut=AsmOptimizerCountedLoops.fold(nibble);
        if(!nibbleOut.contains("\tdjnz a, zr_nib"))throw new AssertionError("circular rotate loop");
        var tabNibble=nibble.stream().map(AsmOptimizerRuntime::formatOutputLine).toList();
        if(AsmOptimizerCountedLoops.fold(tabNibble).stream().noneMatch(s->s.contains("djnz a, zr_nib")))
            throw new AssertionError("tab-formatted nibble loop");
        var carryRotate=new ArrayList<>(nibble);carryRotate.set(4,"\trl 4, xbc");
        if(!AsmOptimizerCountedLoops.fold(carryRotate).equals(carryRotate))throw new AssertionError("carry rotate barrier");
        // File-local (non-public) multi-hop caller return-flag liveness + bit/jr z loop!
        var localCaller=List.of(
            "top:", "\tcalr mid", "\tcpb (fk), 0", "\tret",
            "mid:", "\tpush xix", "\tcalr leaf", "\tpop xix", "\tret",
            "leaf:", "\tpush xhl", "\tld b, 32",
            "oan_l:", "\tbit 7, (xhl)", "\tjr z, oan_n", "\tldb (ov), 1",
            "oan_n:", "\tadd xhl, 8", "\tdec 1, b", "\tjr nz, oan_l", "\tpop xhl", "\tret");
        var lcAddr=AsmOptimizerSmallAddressOps.fold(localCaller);
        if(!lcAddr.contains("\tinc 8, xhl"))throw new AssertionError("local caller inc: "+lcAddr);
        var lcDjnz=AsmOptimizerCountedLoops.fold(lcAddr);
        if(!lcDjnz.contains("\tdjnz b, oan_l"))throw new AssertionError("local caller djnz: "+lcDjnz);
        var pubCaller=new ArrayList<>(localCaller);pubCaller.add(0,"\tpublic leaf");
        if(AsmOptimizerCountedLoops.fold(AsmOptimizerSmallAddressOps.fold(pubCaller)).contains("\tdjnz b, oan_l"))
            throw new AssertionError("public function must not assume callers kill flags");

        // Pointer-end-compare -> DJNZ loops:
        // 1. Save/restore 16-bit pair when counter reg is live after loop (e.g. `slot_leeren` pattern)
        var ptrSave=List.of(
            "slot_leeren:",
            "\tld xhl, 0x5000", "\tld xwa, 0xFFFFFFFF",
            "sle_l:", "\tld (xhl+), xwa", "\tcp xhl, 0x5000+0x40", "\tjr nz, sle_l",
            "\tadd a, 1", "\tret");
        var ptrSaveOut=AsmOptimizerCountedLoops.fold(ptrSave);
        if(!ptrSaveOut.contains("\tpush bc")||!ptrSaveOut.contains("\tld b, 16")
                ||!ptrSaveOut.contains("\tdjnz b, sle_l")||!ptrSaveOut.contains("\tpop bc"))
            throw new AssertionError("ptr loop with push/pop bc: "+ptrSaveOut);
        if(!AsmOptimizerCountedLoops.fold(ptrSaveOut).equals(ptrSaveOut))
            throw new AssertionError("ptr loop idempotence");
        // 2. Dead counter register needs NO push/pop!
        var ptrFree=List.of(
            "f:", "\tld xhl, 0x5000", "\tld xwa, 0",
            "lp:", "\tld (xhl+), xwa", "\tcp xhl, 0x5000+0x40", "\tjr nz, lp",
            "\tld b, 9", "\tadd a, 1", "\tret");
        var ptrFreeOut=AsmOptimizerCountedLoops.fold(ptrFree);
        if(ptrFreeOut.contains("\tpush bc")||!ptrFreeOut.contains("\tld b, 16")||!ptrFreeOut.contains("\tdjnz b, lp"))
            throw new AssertionError("ptr loop with free b: "+ptrFreeOut);
        // 3. Exact 256 iterations uses `ld b, 0` (DJNZ decrements first) and >256 uses 16-bit `djnz bc`
        var ptr256=List.of("f:", "\tld hl, 0x8800", "\textz xhl",
            "l256:", "\tldb (xhl+), 0", "\tcp xhl, 0x8900", "\tjr nz, l256", "\tld b, 1", "\tadd a, 1", "\tret");
        if(!AsmOptimizerCountedLoops.fold(ptr256).contains("\tld b, 0"))
            throw new AssertionError("256-iter ptr loop: "+AsmOptimizerCountedLoops.fold(ptr256));
        var ptr2048=List.of("f:", "\tld hl, 0x9000", "\textz xhl",
            "l2048:", "\tldw (xhl+), 0", "\tcp xhl, 0xA000", "\tjr nz, l2048", "\tld bc, 1", "\tadd a, 1", "\tret");
        if(!AsmOptimizerCountedLoops.fold(ptr2048).contains("\tld bc, 2048")
                ||!AsmOptimizerCountedLoops.fold(ptr2048).contains("\tdjnz bc, l2048"))
            throw new AssertionError("2048-iter ptr loop: "+AsmOptimizerCountedLoops.fold(ptr2048));
        // 4. Guards: live flags, external entry into loop, or SP reference blocking push/pop
        var ptrLiveFlags=List.of("f:", "\tld xhl, 0x5000", "lp:", "\tldb (xhl+), 0", "\tcp xhl, 0x5040", "\tjr nz, lp", "\tret");
        if(!AsmOptimizerCountedLoops.fold(ptrLiveFlags).equals(ptrLiveFlags))
            throw new AssertionError("live exit flags must block ptr loop");
        var ptrMultiEntry=List.of("f:", "\tjr lp", "\tld xhl, 0x5000", "lp:", "\tldb (xhl+), 0", "\tcp xhl, 0x5040", "\tjr nz, lp", "\tadd a, 1", "\tret");
        if(!AsmOptimizerCountedLoops.fold(ptrMultiEntry).equals(ptrMultiEntry))
            throw new AssertionError("multi-entry loop must not convert");
        var ptrUsesSp=List.of("f:", "\tld xhl, 0x5000", "lp:", "\tld a, (xsp+4)", "\tld (xhl+), a", "\tcp xhl, 0x5040", "\tjr nz, lp", "\tadd a, 1", "\tret");
        if(AsmOptimizerCountedLoops.fold(ptrUsesSp).contains("\tpush bc"))
            throw new AssertionError("SP-referencing loop must not insert push/pop");
        // 5. Case preservation: mixed-case LLVM local labels (.Lbb_*) must NOT be lowercased,
        //    and case-distinct symbols (boss_sin vs BOSS_SIN) must NOT be conflated.
        var mixedCaseLbl=List.of("_oam_pool_init:", "\tld xhl, 0x5000",
            ".Lbb_oam_pool_init_1:", "\tldb (xhl+), 0", "\tcp xhl, 0x5010", "\tjr nz, .Lbb_oam_pool_init_1",
            "\tld b, 1", "\tadd a, 1", "\tret");
        var mixedCaseOut=AsmOptimizerCountedLoops.fold(mixedCaseLbl);
        if(!mixedCaseOut.contains("\tdjnz b, .Lbb_oam_pool_init_1"))
            throw new AssertionError("mixed-case local label must be preserved: "+mixedCaseOut);
        var caseDistinctSyms=List.of("f:", "\tld xhl, boss_sin",
            ".L1:", "\tldb (xhl+), 0", "\tcp xhl, BOSS_SIN+16", "\tjr nz, .L1", "\tld b, 1", "\tadd a, 1", "\tret");
        if(!AsmOptimizerCountedLoops.fold(caseDistinctSyms).equals(caseDistinctSyms))
            throw new AssertionError("case-distinct symbols must not be conflated: "+AsmOptimizerCountedLoops.fold(caseDistinctSyms));

        // 6. Small counted-loop unrolling (`unrollSmallLoops`)
        // 6a. 16-byte constant zero fill into VRAM (>= 0x100) widens to 4x 32-bit `ld (xhl+), xR`!
        var gsZ447=List.of("f:", "\tld xhl, 0xBBF0", "\tld a, 16",
            "gs_z447:", "\tldb (xhl+), 0", "\tdjnz a, gs_z447", "\tld xwa, 1", "\tret");
        var gsZ447Out=AsmOptimizerCountedLoops.unrollSmallLoops(gsZ447,Map.of());
        long store32Count=gsZ447Out.stream().filter(s->s.equals("\tld (xhl+), xwa")).count();
        if(store32Count!=4||gsZ447Out.stream().anyMatch(s->s.contains("djnz"))||gsZ447Out.contains("\tld a, 16"))
            throw new AssertionError("gs_z447 32-bit widened unroll: "+gsZ447Out);
        // 6b. Generic small 2-insn loop unroll with dead counter deletes `ld b, 4`
        var unrollDead=List.of("f:", "\tld b, 4", "lp:", "\tld (xhl+), a", "\tadd a, a", "\tdjnz b, lp", "\tld b, 9", "\tret");
        var unrollDeadOut=AsmOptimizerCountedLoops.unrollSmallLoops(unrollDead,Map.of());
        if(unrollDeadOut.stream().filter(s->s.equals("\tadd a, a")).count()!=4||unrollDeadOut.contains("\tld b, 4"))
            throw new AssertionError("generic unroll dead counter: "+unrollDeadOut);
        // 6c. Live counter preserves final `b == 0` via `ld b, 0`
        var unrollLive=List.of("f:", "\tld b, 3", "lp:", "\tsrl 1, h", "\trr 1, l", "\tdjnz b, lp", "\tret");
        var unrollLiveOut=AsmOptimizerCountedLoops.unrollSmallLoops(unrollLive,Map.of());
        if(unrollLiveOut.stream().filter(s->s.equals("\tsrl 1, h")).count()!=3||!unrollLiveOut.contains("\tld b, 0"))
            throw new AssertionError("generic unroll live counter: "+unrollLiveOut);
        // 6d. Body reading counter `b` must NOT unroll
        var usesCounter=List.of("f:", "\tld b, 4", "lp:", "\tadd a, b", "\tdjnz b, lp", "\tret");
        if(!AsmOptimizerCountedLoops.unrollSmallLoops(usesCounter,Map.of()).equals(usesCounter))
            throw new AssertionError("body using counter must not unroll");
        // 6e. Enclosing short `jr` near 127-byte limit blocks unrolling so range never overflows
        List<String> nearJr=new ArrayList<>();
        nearJr.add("f:"); nearJr.add("\tjr skip");
        for(int k=0;k<55;k++)nearJr.add("\tld a, 0"); // 110 bytes
        nearJr.add("\tld b, 16"); nearJr.add("lp:"); nearJr.add("\tld (xhl+), c"); nearJr.add("\tdjnz b, lp");
        nearJr.add("skip:"); nearJr.add("\tret");
        if(!AsmOptimizerCountedLoops.unrollSmallLoops(nearJr,Map.of()).equals(nearJr))
            throw new AssertionError("enclosing short jr must block unrolling");
        // 6f. 15-iteration 2-insn bit-table loop (75 B <= 80 B) unrolls cleanly (`gs_bitw`)
        var gsBitw=List.of("f:", "\tld wa, 2", "\tld b, 15",
            "gs_bitw:", "\tld (xhl+), wa", "\tadd wa, wa", "\tdjnz b, gs_bitw", "\tld b, 0", "\tret");
        var gsBitwOut=AsmOptimizerCountedLoops.unrollSmallLoops(gsBitw,Map.of());
        if(gsBitwOut.stream().filter(s->s.equals("\tld (xhl+), wa")).count()!=15||gsBitwOut.contains("\tld b, 15"))
            throw new AssertionError("gs_bitw 15-iter unroll: "+gsBitwOut);
        // 6g. 20-byte fill (5x 32-bit) and 8x2 word zero fill (8x 32-bit) widen to 32-bit stores
        var fill20=List.of("f:", "\tld xhl, 0x65E6", "\tld b, 20",
            "shp_0:", "\tldb (xhl+), 0", "\tdjnz b, shp_0", "\tld xwa, 1", "\tld b, 1", "\tret");
        var fill20Out=AsmOptimizerCountedLoops.unrollSmallLoops(fill20,Map.of());
        if(fill20Out.stream().filter(s->s.equals("\tld (xhl+), xwa")).count()!=5||fill20Out.stream().anyMatch(s->s.contains("djnz")))
            throw new AssertionError("20-byte 32-bit widened unroll: "+fill20Out);
        var fill32w=List.of("f:", "\tld xix, 0x6000", "\tld b, 8",
            "bz_c:", "\tldw (xix+), 0", "\tldw (xix+), 0", "\tdjnz b, bz_c", "\tld xwa, 1", "\tld b, 1", "\tret");
        var fill32wOut=AsmOptimizerCountedLoops.unrollSmallLoops(fill32w,Map.of());
        if(fill32wOut.stream().filter(s->s.equals("\tld (xix+), xwa")).count()!=8||fill32wOut.stream().anyMatch(s->s.contains("djnz")))
            throw new AssertionError("8x2 word 32-bit widened unroll: "+fill32wOut);

        if(Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("djnz-nibble-");byte[][] roms=new byte[2][];
            for(int variant=0;variant<2;variant++) {
                Path source=dir.resolve("case"+variant+".asm");
                Files.writeString(source,"\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n"
                        +String.join("\n",variant==0?nibble:nibbleOut)+"\n\tend\n");
                roms[variant]=Tlcs900Assembler.assemble(source,source.getFileName().toString(),false,List.of(dir),false).rom();
            }
            for(int seed=0;seed<32;seed++) {
                List<Integer> baseline=null;long baselineCycles=0;
                for(int variant=0;variant<2;variant++) {
                    Memory mem=new Memory(roms[variant]);Registers reg=new Registers();Cpu cpu=new Cpu(mem,reg);
                    reg.setSR(0x0800|seed);reg.setDword32(0,0xabcd0000|seed);reg.setDword32(1,0x12345678^seed);
                    reg.setDword32(2,seed);reg.setXHL(0x4000);reg.setXIY(0x4000);reg.setXSP(0x6b00);
                    for(int n=0;n<16;n++)mem.writeWord(0x4000+n*2,1<<n);
                    mem.writeDword(0x6b00,0x20fff0);reg.setPC(0x200000);
                    int steps=0;while(reg.getPC()!=0x20fff0&&steps++<1000)cpu.step();
                    if(reg.getPC()!=0x20fff0)throw new AssertionError("return");
                    List<Integer> state=new ArrayList<>();for(int r=0;r<8;r++)state.add(reg.getDword32(r));state.add(reg.getSR());
                    if(variant==0){baseline=state;baselineCycles=cpu.getCycles();}
                    else if(!state.equals(baseline)||cpu.getCycles()>=baselineCycles)throw new AssertionError("nibble state/cycles seed="+seed);
                }
            }
            // Differential execution of ptr-end-compare -> DJNZ + ld xwa, 0xFFFFFFFF -> ld xwa, 0; dec 1, xwa
            var ptrOpt=AsmOptimizerPeepholes.splitLoad32Imm16(ptrSaveOut,Map.of());
            byte[][] proms=new byte[2][];
            for(int variant=0;variant<2;variant++) {
                Path source=dir.resolve("ptr"+variant+".asm");
                Files.writeString(source,"\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n"
                        +String.join("\n",variant==0?ptrSave:ptrOpt)+"\n\tend\n");
                proms[variant]=Tlcs900Assembler.assemble(source,source.getFileName().toString(),false,List.of(dir),false).rom();
            }
            if(proms[1].length>=proms[0].length)throw new AssertionError("ptrOpt ROM must be smaller: "+proms[0].length+" -> "+proms[1].length);
            List<Integer> pBase=null; long pBaseCyc=0;
            for(int variant=0;variant<2;variant++) {
                Memory mem=new Memory(proms[variant]);Registers reg=new Registers();Cpu cpu=new Cpu(mem,reg);
                reg.setSR(0x0855);reg.setDword32(1,0x11223344);reg.setXSP(0x6b00);
                for(int k=0;k<0x48;k++)mem.writeByte(0x5000+k,k);
                mem.writeDword(0x6b00,0x20fff0);reg.setPC(0x200000);
                int steps=0;while(reg.getPC()!=0x20fff0&&steps++<2000)cpu.step();
                if(reg.getPC()!=0x20fff0)throw new AssertionError("ptr return");
                List<Integer> state=new ArrayList<>();
                for(int r=0;r<8;r++)state.add(reg.getDword32(r));
                state.add(reg.getSR());
                for(int k=0;k<0x48;k++)state.add(mem.readByte(0x5000+k));
                if(variant==0){pBase=state;pBaseCyc=cpu.getCycles();}
                else if(!state.equals(pBase)||cpu.getCycles()>=pBaseCyc-200)
                    throw new AssertionError("ptr diff failed: cyc "+pBaseCyc+" -> "+cpu.getCycles());
            }
        }
        System.out.println("AsmOptimizerDjnzTest: PASS");
    }
}
