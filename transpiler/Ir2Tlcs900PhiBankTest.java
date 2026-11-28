import java.util.*;
import java.nio.file.*;

public final class Ir2Tlcs900PhiBankTest {
    private static int checks;
    private static void require(boolean ok,String message) { checks++;if(!ok)throw new AssertionError(message); }
    private static Ir2Tlcs900.FuncTranslator fixture(int bank,boolean live) {
        var body=new ArrayList<>(List.of("define void @probe() {","entry:","%old = add i16 1, 2",
            "store i16 %old, ptr inttoptr (i32 16384 to ptr)","call void @sink()","br label %loop","loop:",
            "%a = phi i16 [ 17, %entry ], [ %b, %loop ]","%b = phi i16 [ 91, %entry ], [ %a, %loop ]",
            "store i16 %a, ptr inttoptr (i32 16386 to ptr)","store i16 %b, ptr inttoptr (i32 16388 to ptr)",
            "br i1 true, label %loop, label %exit","exit:"));
        if(live)body.add("store i16 %old, ptr inttoptr (i32 16390 to ptr)");
        body.addAll(List.of("ret void","}"));
        var ft=new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","",body),Set.of(),Map.of());
        ft.useBank[bank]=true;ft.bankSlotName[bank]="old";ft.bankSlotBits[bank]=16;ft.bankSaveBits[bank]=16;
        for(String name:List.of("old","a","b")) { ft.accessCounts.put(name,3);ft.valueSizeBytes.put(name,2); }
        return ft;
    }
    public static void main(String[] args) throws Exception {
        String old = System.getProperty("ngpc.allocatePhiBanks");
        System.setProperty("ngpc.allocatePhiBanks","false");
        try {
        for(int bank=0;bank<8;bank++) {
            var ft=fixture(bank,false);ft.coalescePhiBankHomes();
            require(Integer.valueOf(bank).equals(ft.bankAlias.get("a")),"PHI shares dead fixed occupant");
            require(!ft.bankAlias.containsKey("b"),"simultaneous PHIs distinct");
            require(ft.slots.containsKey("__phi_register_cycle"),"cycle scratch preallocated");
            var live=fixture(bank,true);live.coalescePhiBankHomes();require(live.bankAlias.isEmpty(),"live-through occupant blocks reuse");
            var width=fixture(bank,false);width.valueSizeBytes.put("a",4);width.valueSizeBytes.put("b",4);
            width.coalescePhiBankHomes();require(width.bankAlias.isEmpty(),"different width blocked");
            var mutable=fixture(bank,false);mutable.originalAllocaNames.add("old");mutable.coalescePhiBankHomes();
            require(mutable.bankAlias.isEmpty(),"alloca occupant blocked");
            var shared=fixture(bank,false);shared.bankAlias.put("other",bank);shared.coalescePhiBankHomes();
            require(!shared.bankAlias.containsKey("a"),"unresolved alias color not modified");
            var multi=fixture(bank,false);multi.bankAlias.put("other",bank);
            multi.valueSizeBytes.put("other",2);
            multi.func.body().addAll(4,List.of("%other = add i16 7, 8","store i16 %other, ptr inttoptr (i32 16400 to ptr)"));
            multi.coalescePhiBankHomes();
            require(Integer.valueOf(bank).equals(multi.bankAlias.get("a")),"disjoint PHI shares existing alias color");
            require(Integer.valueOf(bank).equals(multi.bankAlias.get("other")),"original alias preserved");
            var aliasLive=fixture(bank,false);aliasLive.bankAlias.put("other",bank);aliasLive.valueSizeBytes.put("other",2);
            aliasLive.func.body().add(4,"%other = add i16 7, 8");
            aliasLive.func.body().add(aliasLive.func.body().size()-2,"store i16 %other, ptr inttoptr (i32 16400 to ptr)");
            aliasLive.coalescePhiBankHomes();require(!aliasLive.bankAlias.containsKey("a"),"live alias blocks sharing even when original occupant dead");
            var mixed=fixture(bank,false);mixed.bankAlias.put("other",bank);mixed.valueSizeBytes.put("other",4);
            mixed.func.body().add(4,"%other = add i32 7, 8");mixed.coalescePhiBankHomes();
            require(!mixed.bankAlias.containsKey("a"),"mixed-width alias color reserved");
        }
        if(Arrays.asList(args).contains("--assemble"))assembled();
        System.setProperty("ngpc.allocatePhiBanks","true");
        freeShapes();
        if(Arrays.asList(args).contains("--assemble"))assembledFree();
        if(Arrays.asList(args).contains("--assemble"))assembledTranslation();
        } finally {
            if(old==null)System.clearProperty("ngpc.allocatePhiBanks");else System.setProperty("ngpc.allocatePhiBanks",old);
        }
        System.out.println("Ir2Tlcs900PhiBankTest: PASS ("+checks+" checks)");
    }
    private static Ir2Tlcs900.FuncTranslator freeFixture(int bank,int bits,boolean two) {
        var ft=fixture(bank,false);
        for(int i=0;i<ft.useBank.length;i++) { ft.useBank[i]=true;ft.bankSlotName[i]=null; }
        ft.useBank[bank]=false;
        if(two)ft.useBank[(bank+1)%8]=false;
        for(int i=0;i<ft.func.body().size();i++)ft.func.body().set(i,ft.func.body().get(i).replace("i16","i"+bits));
        for(String name:List.of("old","a","b"))ft.valueSizeBytes.put(name,bits/8);
        return ft;
    }
    private static void freeShapes() {
        for(int bank=0;bank<8;bank++)for(int bits:List.of(8,16,32)) {
            var ft=freeFixture(bank,bits,false);ft.coalescePhiBankHomes();
            require("a".equals(ft.bankSlotName[bank]),"PHI gets previously unused bank without a fixed occupant");
            require(ft.useBank[bank]&&ft.bankSlotBits[bank]==bits&&ft.bankSaveBits[bank]==bits,"physical and save width initialized");
            require(ft.phiCopyLoc("b")==null,"overlapping PHI stays spilled with one free color");
            require(ft.slots.containsKey("__phi_register_cycle"),"new bank reserves cycle scratch");
            var low=freeFixture(bank,bits,false);low.accessCounts.put("a",2);low.accessCounts.put("b",2);
            low.coalescePhiBankHomes();require(!low.useBank[bank],"unprofitable individual colors rejected");
            var width=freeFixture(bank,bits,false);width.valueSizeBytes.put("a",8);width.valueSizeBytes.put("b",8);
            width.coalescePhiBankHomes();require(!width.useBank[bank],"unsupported width rejected");
            var mutable=freeFixture(bank,bits,false);mutable.originalAllocaNames.addAll(List.of("a","b"));
            mutable.coalescePhiBankHomes();require(!mutable.useBank[bank],"mutable participants rejected");
            var asm=freeFixture(bank,bits,false);asm.func.body().add(4,"call void asm sideeffect \"nop\", \"\"()");
            asm.coalescePhiBankHomes();require(!asm.useBank[bank],"inline asm rejected");
            var off=freeFixture(bank,bits,false);System.setProperty("ngpc.allocatePhiBanks","false");
            try { off.coalescePhiBankHomes();require(!off.useBank[bank],"free bank fallback"); }
            finally { System.setProperty("ngpc.allocatePhiBanks","true"); }
            var disjoint=freeFixture(bank,bits,false);
            disjoint.func.body().clear();disjoint.func.body().addAll(List.of("define void @probe() {","entry:",
                "%a = add i"+bits+" 1, 2","br label %next","next:","%b = phi i"+bits+" [ %a, %entry ]",
                "call void @sink()","store i"+bits+" %b, ptr inttoptr (i32 16384 to ptr)","ret void","}"));
            disjoint.accessCounts.put("a",2);disjoint.accessCounts.put("b",2);disjoint.coalescePhiBankHomes();
            require(disjoint.bankSlotName[bank]!=null&&disjoint.bankAlias.containsValue(bank),"profitable disjoint group shares new color");
        }
    }
    private static void copies(Ir2Tlcs900.FuncTranslator ft,String av,String bv) {
        ft.emitParallelPhiCopies(List.of(new Ir2Tlcs900.FuncTranslator.PhiCopy("loop","a","i16",av),
            new Ir2Tlcs900.FuncTranslator.PhiCopy("loop","b","i16",bv)),Map.of());
    }
    private static void assembled() throws Exception {
        Path dir=Files.createTempDirectory("phi-banks-");int executions=0;
        for(int bank=0;bank<8;bank++) for(boolean multiple:List.of(false,true)) {
            byte[][] binary=new byte[2][];
            for(int variant=0;variant<2;variant++) {
                var ft=fixture(bank,false);
                if(multiple) {
                    ft.bankAlias.put("other",bank);ft.valueSizeBytes.put("other",2);
                    ft.func.body().addAll(4,List.of("%other = add i16 7, 8","store i16 %other, ptr inttoptr (i32 16400 to ptr)"));
                }
                if(variant==1)ft.coalescePhiBankHomes();
                ft.allocSlots();ft.preallocTmpSlots();
                if(variant==0)ft.tmpSlot("phi_cycle");
                ft.compactSlots();int frame=ft.frameSize;
                String physical=Ir2Tlcs900.FuncTranslator.BANK_REG_X[bank];
                var code=new ArrayList<>(List.of("\tcpu 93C141","\tmaxmode on","\torg 0200000h",AsmPatterns.BANK_ZERO_ABI,
                    "_probe:","\tpush "+physical,"\tadd xsp, -"+frame));
                ft.emit("ld wa, 3");ft.storeWAtoSlot("old",16);ft.emit("ld (04000h), wa");
                if(multiple) { ft.emit("ld wa, 15");ft.storeWAtoSlot("other",16);ft.emit("ld (04008h), wa"); }
                copies(ft,"17","91");
                for(int swap=0;swap<5;swap++)copies(ft,"%b","%a");
                ft.emit("call _sink");ft.waSlotName=null;ft.loadToWA("%a","i16",Map.of());ft.emit("ld (04002h), wa");
                ft.loadToWA("%b","i16",Map.of());ft.emit("ld (04004h), wa");code.addAll(ft.out);
                code.addAll(List.of("\tadd xsp, "+frame,"\tpop "+physical,"\tcp wa, 0","\tret","_sink:","\tld xwa, 0","\tret","\tend"));
                String name="bank"+bank+"multi"+multiple+"v"+variant;Files.write(dir.resolve(name+".asm"),code);
                AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe",name+".asm");
                AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe","-r","$-$",name+".p",name+".bin");
                binary[variant]=Files.readAllBytes(dir.resolve(name+".bin"));
            }
            for(int seed=0;seed<128;seed++) {
                var a=AsmOptimizerQAllocationTest.execute(binary[0],seed);var b=AsmOptimizerQAllocationTest.execute(binary[1],seed);
                require(a.state().subList(0,41).equals(b.state().subList(0,41)),"mixed register/stack cycles and call-live state");executions+=2;
            }
        }
        System.out.println("PHI bank assembled: PASS ("+executions+" executions; "+dir+")");
    }
    private static void assembledFree() throws Exception {
        Path dir=Files.createTempDirectory("phi-free-banks-");int executions=0;
        for(int bank=0;bank<8;bank++)for(int bits:List.of(8,16,32))for(boolean two:List.of(false,true)) {
            byte[][] binary=new byte[2][];
            for(int variant=0;variant<2;variant++) {
                var ft=freeFixture(bank,bits,two);
                if(variant==1)ft.coalescePhiBankHomes();
                ft.allocSlots();ft.preallocTmpSlots();if(variant==0)ft.tmpSlot("phi_cycle");ft.compactSlots();
                int frame=ft.frameSize;String type="i"+bits;
                var code=new ArrayList<>(List.of("\tcpu 93C141","\tmaxmode on","\torg 0200000h",AsmPatterns.BANK_ZERO_ABI,"_probe:"));
                // Preserve all banks identically in the two harnesses so the comparison
                // covers the full randomized caller state, including high halves.
                for(String physical:Ir2Tlcs900.FuncTranslator.BANK_REG_X)code.add("\tpush "+physical);
                code.add("\tadd xsp, -"+frame);
                ft.emitParallelPhiCopies(List.of(new Ir2Tlcs900.FuncTranslator.PhiCopy("loop","a",type,"17"),
                    new Ir2Tlcs900.FuncTranslator.PhiCopy("loop","b",type,"91")),Map.of());
                for(int swap=0;swap<3;swap++)ft.emitParallelPhiCopies(List.of(
                    new Ir2Tlcs900.FuncTranslator.PhiCopy("loop","a",type,"%b"),
                    new Ir2Tlcs900.FuncTranslator.PhiCopy("loop","b",type,"%a")),Map.of());
                ft.emit("call _sink");ft.waSlotName=null;ft.loadToWA("%a",type,Map.of());
                ft.emit("ld (04002h), "+(bits==8?"a":bits==16?"wa":"xwa"));
                ft.loadToWA("%b",type,Map.of());ft.emit("ld (04008h), "+(bits==8?"a":bits==16?"wa":"xwa"));
                code.addAll(ft.out);code.add("\tadd xsp, "+frame);
                for(int i=7;i>=0;i--)code.add("\tpop "+Ir2Tlcs900.FuncTranslator.BANK_REG_X[i]);
                code.addAll(List.of("\tld xwa, 0","\tcp wa, 0","\tret","_sink:","\tld xwa, 0","\tld xhl, 0","\tret","\tend"));
                String name="free"+bank+"bits"+bits+"two"+two+"v"+variant;Files.write(dir.resolve(name+".asm"),code);
                AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe",name+".asm");
                AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe","-r","$-$",name+".p",name+".bin");
                binary[variant]=Files.readAllBytes(dir.resolve(name+".bin"));
            }
            for(int seed=0;seed<128;seed++) {
                var a=AsmOptimizerQAllocationTest.execute(binary[0],seed);var b=AsmOptimizerQAllocationTest.execute(binary[1],seed);
                require(a.state().subList(0,41).equals(b.state().subList(0,41)),"free-bank PHI cycle/call full-state equivalence");executions+=2;
            }
        }
        System.out.println("Free PHI bank assembled: PASS ("+executions+" executions; "+dir+")");
    }
    private static void assembledTranslation() throws Exception {
        Path dir=Files.createTempDirectory("phi-free-translated-");int executions=0;
        for(int bits:List.of(8,16,32))for(int selector:List.of(0,1,2)) {
            String type="i"+bits;
            var body=new ArrayList<>(List.of("define void @probe(i16 %arg) {","entry:",
                "call void @sink()","switch i16 "+selector+", label %right [ i16 0, label %left i16 1, label %left ]",
                "left:","br label %loop","right:","br label %loop","loop:",
                "%a = phi "+type+" [ 17, %left ], [ 31, %right ], [ %b, %back ]",
                "%b = phi "+type+" [ 91, %left ], [ 73, %right ], [ %a, %back ]",
                "%count = phi i16 [ 0, %left ], [ 0, %right ], [ %next, %back ]",
                "call void @sink()","%next = add i16 %count, 1","%done = icmp eq i16 %next, 3",
                "br i1 %done, label %exit, label %back","back:","br label %loop","exit:",
                "%narrow = trunc "+type+" %a to i1","%byte = zext i1 %narrow to i8",
                "store i8 %byte, ptr inttoptr (i32 16384 to ptr)",
                "store "+type+" %a, ptr inttoptr (i32 16386 to ptr)",
                "store "+type+" %b, ptr inttoptr (i32 16392 to ptr)",
                "store i16 %arg, ptr inttoptr (i32 16396 to ptr)","ret void","}"));
            // Keep the main five homes occupied. Below, the test controls the
            // free bank pool independently of ordinary non-PHI chain allocation.
            for(int n=0;n<13;n++) {
                body.add(2,"%ext"+n+" = zext i16 %arg to i32");
                for(int use=0;use<12;use++)body.add(body.size()-2,
                    "store i32 %ext"+n+", ptr inttoptr (i32 16416 to ptr)");
            }
            byte[][] binary=new byte[3][];
            for(int variant=0;variant<3;variant++) {
                System.setProperty("ngpc.allocatePhiBanks",variant==0?"false":"true");
                var ft=new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","i16 %arg",body),Set.of(),Map.of()) {
                    @Override void coalesceBankChains() {
                        Arrays.fill(useBank,false);Arrays.fill(bankSlotName,null);bankAlias.clear();
                    }
                };
                var code=new ArrayList<>(List.of("\tcpu 93C141","\tmaxmode on","\torg 0200000h",AsmPatterns.BANK_ZERO_ABI,
                    "_start:","\tpushw 1234","\tcall _probe","\tadd xsp, 2","\tld xwa, 0","\tld xhl, 0","\tcp wa, 0","\tret"));
                code.addAll(ft.translate());
                if(variant>0)require(Arrays.stream(ft.bankSlotName).anyMatch(n -> "a".equals(n)||"b".equals(n)),"whole translator allocates PHI bank: "+Arrays.toString(ft.bankSlotName)+" aliases="+ft.bankAlias+" counts="+ft.accessCounts+" main="+ft.bcSlotName+","+ft.deSlotName+","+ft.ixSlotName+","+ft.iySlotName+","+ft.izSlotName);
                code.addAll(List.of("_sink:","\tld xwa, 0","\tld xhl, 0","\tret","\tend"));
                if(variant==2)code=new ArrayList<>(AsmOptimizer.runPasses(code,false));
                String name="translated"+bits+"s"+selector+"v"+variant;Files.write(dir.resolve(name+".asm"),code);
                AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe",name+".asm");
                AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe","-r","$-$",name+".p",name+".bin");
                binary[variant]=Files.readAllBytes(dir.resolve(name+".bin"));
            }
            for(int seed=0;seed<64;seed++) {
                var before=executeTranslated(binary[0],seed);
                for(int variant=1;variant<3;variant++)require(before.equals(executeTranslated(binary[variant],seed)),"translated switch/cycle/call/argument/partial-width full-state equivalence");
                executions+=3;
            }
        }
        System.setProperty("ngpc.allocatePhiBanks","true");
        System.out.println("Translated free PHI bank assembled: PASS ("+executions+" executions; "+dir+")");
    }
    static List<Integer> executeTranslated(byte[] binary,int seed) {
        var memory=new sim.Memory(binary);var r=new sim.Registers();var random=new Random(seed);
        r.setSR(0x800|(seed&255));
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)r.setBankGP32(bank,pair,random.nextInt());
        r.setXIX(random.nextInt());r.setXIY(random.nextInt());r.setXIZ(random.nextInt());
        r.setXSP(0x6b00);r.setPC(0x200000);memory.writeDword(0x6b00,0x123456);
        var cpu=new sim.Cpu(memory,r);
        for(int step=0;step<2000;step++) {
            if(r.getPC()==0x123456) {
                var state=new ArrayList<Integer>();
                for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)state.add(r.getBankGP32(bank,pair));
                state.addAll(List.of(r.getXIX(),r.getXIY(),r.getXIZ(),r.getXSP(),r.getSR()));
                for(int at=0x4000;at<0x4010;at++)state.add(memory.readByte(at));
                for(int at=0x6b00;at<0x6b10;at++)state.add(memory.readByte(at));
                require(memory.readWord(0x400c)==1234,"argument offsets include new callee saves and cycle frame");
                require(memory.readByte(0x4002)==17||memory.readByte(0x4002)==31,"PHI output has expected even-swap value");
                return state;
            }
            cpu.step();
        }
        throw new AssertionError("translated fixture did not return");
    }
}