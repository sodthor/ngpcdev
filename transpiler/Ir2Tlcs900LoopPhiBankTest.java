import java.nio.file.*;
import java.util.*;

public final class Ir2Tlcs900LoopPhiBankTest {
    private static int checks;
    private static void require(boolean ok,String message) { checks++;if(!ok)throw new AssertionError(message); }
    private static Ir2Tlcs900.FuncTranslator fixture(int bank,int width,boolean live) {
        var body=new ArrayList<>(List.of("define void @probe() {","entry:",
            "%old = add i"+width+" 1, 2","%alias = add i"+width+" 3, 4",
            "store i"+width+" %alias, ptr inttoptr (i32 16384 to ptr)","call void @sink()","br label %loop","loop:",
            "%value = phi i32 [ 17, %entry ], [ %next, %loop ]",
            "%next = add i32 %value, 2","store i32 %value, ptr inttoptr (i32 16386 to ptr)",
            "%done = icmp eq i32 %value, 31","br i1 %done, label %exit, label %loop","exit:"));
        if(live)body.add("store i"+width+" %alias, ptr inttoptr (i32 16390 to ptr)");
        body.addAll(List.of("ret void","}"));
        var ft=new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","",body),Set.of(),Map.of());
        ft.useBank[bank]=true;ft.bankSlotName[bank]="old";ft.bankSlotBits[bank]=width;ft.bankSaveBits[bank]=width;
        ft.bankAlias.put("alias",bank);
        for(String n:List.of("old","alias"))ft.valueSizeBytes.put(n,width/8);
        ft.valueSizeBytes.put("value",4);ft.accessCounts.put("value",6);
        return ft;
    }
    public static void main(String[] args) throws Exception {
        for(int bank=0;bank<8;bank++)for(int width:List.of(8,16)) {
            var ft=fixture(bank,width,false);ft.allocateLoopPhiBanks();
            require(Integer.valueOf(bank).equals(ft.bankAlias.get("value")),"hot PHI reuses narrow color");
            require(ft.bankSaveBits[bank]==32,"all caller lanes saved");
            require(ft.bankValueBits("old",bank)==width&&ft.bankValueBits("alias",bank)==width,"immutable original reload widths");
            ft.storeWAtoSlot("alias",width);require(ft.bankValueBits("value",bank)==32,"narrow store cannot change PHI width");
            ft.loadToWA("%value","i32",Map.of());require(ft.out.get(ft.out.size()-1).contains(Ir2Tlcs900.FuncTranslator.BANK_REG_X[bank]),"wide reload after narrow textual store");
            var live=fixture(bank,width,true);live.allocateLoopPhiBanks();require(!live.bankAlias.containsKey("value"),"live alias blocks");
            var low=fixture(bank,width,false);low.accessCounts.put("value",5);low.allocateLoopPhiBanks();require(!low.bankAlias.containsKey("value"),"low score blocks");
            var call=fixture(bank,width,false);call.func.body().add(9,"call void @sink()");call.allocateLoopPhiBanks();require(!call.bankAlias.containsKey("value"),"call in loop blocks");
            var mutable=fixture(bank,width,false);mutable.originalAllocaNames.add("alias");mutable.allocateLoopPhiBanks();require(!mutable.bankAlias.containsKey("value"),"mutable alias blocks");
            var unresolved=fixture(bank,width,false);unresolved.bankAlias.put("missing",bank);unresolved.allocateLoopPhiBanks();require(!unresolved.bankAlias.containsKey("value"),"unresolved alias blocks");
            var asm=fixture(bank,width,false);asm.func.body().add(5,"call void asm sideeffect \"nop\", \"\"()");asm.allocateLoopPhiBanks();require(!asm.bankAlias.containsKey("value"),"inline assembly blocks");
            var overlap=fixture(bank,width,false);overlap.func.body().add(9,"%second = phi i32 [ 91, %entry ], [ %value, %loop ]");
            overlap.func.body().add(10,"store i32 %second, ptr inttoptr (i32 16400 to ptr)");
            overlap.valueSizeBytes.put("second",4);overlap.accessCounts.put("second",6);overlap.allocateLoopPhiBanks();
            require(overlap.bankAlias.containsKey("value")&&!overlap.bankAlias.containsKey("second"),"simultaneous PHIs cannot share widened color");
            var off=fixture(bank,width,false);String previous=System.getProperty("ngpc.loopPhiBanks");
            System.setProperty("ngpc.loopPhiBanks","false");
            try { off.allocateLoopPhiBanks();require(!off.bankAlias.containsKey("value"),"fallback retains spills"); }
            finally { if(previous==null)System.clearProperty("ngpc.loopPhiBanks");else System.setProperty("ngpc.loopPhiBanks",previous); }
        }
        if(Arrays.asList(args).contains("--assemble"))assembled();
        System.out.println("Ir2Tlcs900LoopPhiBankTest: PASS ("+checks+" checks)");
    }
    private static void assembled() throws Exception {
        Path dir=Files.createTempDirectory("loop-phi-width-");int executions=0;
        String previous=System.getProperty("ngpc.loopPhiBanks");
        try {
        for(int bank=0;bank<8;bank++)for(int width:List.of(8,16)) {
            byte[][] binary=new byte[3][];
            final int color=bank;
            for(int variant=0;variant<3;variant++) {
                System.setProperty("ngpc.loopPhiBanks",variant==0?"false":"true");
                var body=new ArrayList<>(List.of("define void @probe(i16 %arg) {","entry:",
                    "%old = load i"+width+", ptr inttoptr (i32 16416 to ptr)","store i"+width+" %old, ptr inttoptr (i32 16384 to ptr)",
                    "call void @sink()","br label %loop","loop:",
                    "%value = phi i32 [ 305397777, %entry ], [ %next, %loop ]",
                    "%next = add i32 %value, 2","store i32 %value, ptr inttoptr (i32 16386 to ptr)",
                    "%done = icmp eq i32 %value, 305397791","br i1 %done, label %exit, label %loop","exit:",
                    "%later = load i"+width+", ptr inttoptr (i32 16418 to ptr)","store i"+width+" %later, ptr inttoptr (i32 16392 to ptr)",
                    "store i16 %arg, ptr inttoptr (i32 16396 to ptr)","ret void","}"));
                var ft=new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","i16 %arg",body),Set.of(),Map.of()) {
                    @Override void assignRegisters() {
                        regOnly.removeAll(List.of("old","later","value"));
                        xhlOnly.removeAll(List.of("old","later","value"));
                        valueSizeBytes.put("old",width/8);valueSizeBytes.put("later",width/8);
                        useBank[color]=true;bankSlotName[color]="old";bankSlotBits[color]=width;bankSaveBits[color]=width;
                        bankAlias.put("later",color);accessCounts.put("value",6);
                    }
                    @Override void coalesceBankChains() {}
                    @Override void coalescePhiBankHomes() {}
                };
                var code=new ArrayList<>(List.of("\tcpu 93C141","\tmaxmode on","\torg 0200000h",AsmPatterns.BANK_ZERO_ABI,
                    "_start:","\tpushw 1234","\tcall _probe","\tadd xsp, 2","\tld xwa, 0","\tld xhl, 0","\tcp wa, 0","\tret"));
                code.addAll(ft.translate());
                if(variant>0)require(ft.loopBankValueBits.containsKey("value"),"translation activates loop residency: "+ft.func.body()+" sizes="+ft.valueSizeBytes+" counts="+ft.accessCounts+" reg="+ft.regOnly+" xhl="+ft.xhlOnly);
                code.addAll(List.of("_sink:","\tld xwa, 0","\tld xhl, 0","\tret","\tend"));
                if(variant==2)code=new ArrayList<>(AsmOptimizer.runPasses(code,false));
                String name="bank"+bank+"w"+width+"v"+variant;Files.write(dir.resolve(name+".asm"),code);
                AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe",name+".asm");
                AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe","-r","$-$",name+".p",name+".bin");
                binary[variant]=Files.readAllBytes(dir.resolve(name+".bin"));
            }
            for(int seed=0;seed<64;seed++) {
                var before=Ir2Tlcs900PhiBankTest.executeTranslated(binary[0],seed);
                for(int v=1;v<3;v++)require(before.equals(Ir2Tlcs900PhiBankTest.executeTranslated(binary[v],seed)),"full-state loop residency equivalence");
                executions+=3;
            }
        }
        } finally { if(previous==null)System.clearProperty("ngpc.loopPhiBanks");else System.setProperty("ngpc.loopPhiBanks",previous); }
        System.out.println("Loop PHI width assembled: PASS ("+executions+" executions; "+dir+")");
    }
}