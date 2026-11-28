import java.util.*;
import java.nio.file.*;

public final class PhiSpillCoalescerTest {
    private static int checks;
    private static void require(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static Ir2Tlcs900.FuncTranslator fixture() {
        var body = new ArrayList<>(List.of("define void @probe() {", "entry:", "call void @sink()", "br label %first",
            "first:", "%a = phi i32 [ 17, %entry ], [ %b, %first ]", "%b = phi i32 [ 91, %entry ], [ %a, %first ]",
            "store i32 %a, ptr inttoptr (i32 16384 to ptr)", "store i32 %b, ptr inttoptr (i32 16388 to ptr)",
            "br i1 true, label %first, label %second", "second:",
            "%c = phi i32 [ 23, %first ], [ %d, %second ]", "%d = phi i32 [ 71, %first ], [ %c, %second ]",
            "store i32 %c, ptr inttoptr (i32 16392 to ptr)", "store i32 %d, ptr inttoptr (i32 16396 to ptr)",
            "br i1 true, label %second, label %exit", "exit:", "ret void", "}"));
        var ft = new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "", body), Set.of(), Map.of());
        for (String n : List.of("a", "b", "c", "d")) ft.allocSlot(n,4);
        return ft;
    }
    private static Ir2Tlcs900.FuncTranslator switchFixture() {
        var ft=fixture();
        int first=ft.func.body().indexOf("br i1 true, label %first, label %second");
        ft.func.body().remove(first);
        ft.func.body().addAll(first,List.of("switch i8 %selector, label %second [","i8 0, label %first","i8 1, label %first",
            "i8 2, label %second",
            "]"));
        int second=ft.func.body().indexOf("br i1 true, label %second, label %exit");
        ft.func.body().remove(second);
        ft.func.body().addAll(second,List.of("switch i8 %selector, label %exit [","i8 0, label %second", "]"));
        return ft;
    }
    public static void main(String[] args) throws Exception {
        var ft=fixture();var graph=PhiSpillCoalescer.interference(ft.parseBody(),new LinkedHashSet<>(List.of("a","b","c","d")));
        require(graph.get("a").contains("b"),"simultaneous loop PHIs interfere");
        require(graph.get("c").contains("d"),"second swap sources interfere");
        require(!graph.get("a").contains("c"),"disjoint loop stages");
        require(PhiSpillCoalescer.run(ft),"coalesced");require(ft.frameSize==12,"8 shared data bytes + 4 isolated scratch");
        require(ft.slots.get("a")[0]==ft.slots.get("c")[0],"noninterfering PHIs share");
        require(ft.slots.get("a")[0]!=ft.slots.get("b")[0],"swap members remain distinct");
        var live=fixture();live.func.body().add(live.func.body().size()-2,"store i32 %a, ptr inttoptr (i32 16400 to ptr)");
        require(!PhiSpillCoalescer.run(live),"live-through value prevents profitable sharing");
        var pinned=fixture();pinned.originalAllocaNames.add("a");pinned.originalAllocaNames.add("b");
        require(!PhiSpillCoalescer.run(pinned),"mutable storage excluded");
        var experimental=fixture();experimental.experimentalRegisterAllocation=true;
        require(!PhiSpillCoalescer.run(experimental),"experimental allocator excluded");
        var noCall=fixture();noCall.func.body().remove("call void @sink()");
        require(!PhiSpillCoalescer.run(noCall),"non-call functions retain old layout");
        var unknown=fixture();unknown.func.body().set(3,"br label %missing");
        require(!PhiSpillCoalescer.run(unknown),"unknown edge falls back");
        var width=fixture();width.slots.get("c")[1]=2;width.slots.get("d")[1]=2;
        require(!PhiSpillCoalescer.run(width),"unequal widths not coalesced");
        var external=fixture();external.func.body().add(2,"%keep = add i32 1, 2");external.allocSlot("keep",4);
        require(PhiSpillCoalescer.run(external),"non-PHI slots retained");
        require(external.slots.get("keep")[0]!=external.slots.get("a")[0],"ordinary slots do not join PHI bins");
        var switches=switchFixture();require(PhiSpillCoalescer.run(switches),"switch PHI stages admitted");
        require(switches.slots.get("a")[0]==switches.slots.get("c")[0],"disjoint switch stages share bins");
        var caseLive=switchFixture();caseLive.func.body().add(caseLive.func.body().size()-2,
            "store i32 %a, ptr inttoptr (i32 16400 to ptr)");
        require(!PhiSpillCoalescer.run(caseLive),"default-edge live value prevents unsafe sharing");
        String old=System.getProperty("ngpc.coalescePhiSpills");
        try { System.setProperty("ngpc.coalescePhiSpills","false");require(!PhiSpillCoalescer.run(fixture()),"diagnostic fallback"); }
        finally { if(old==null)System.clearProperty("ngpc.coalescePhiSpills");else System.setProperty("ngpc.coalescePhiSpills",old); }
        if(Arrays.asList(args).contains("--assemble"))assembled();
        System.out.println("PhiSpillCoalescerTest: PASS ("+checks+" checks)");
    }
    private static void copies(Ir2Tlcs900.FuncTranslator ft,String a,String b,String av,String bv) {
        ft.emitParallelPhiCopies(List.of(new Ir2Tlcs900.FuncTranslator.PhiCopy("test",a,"i32",av),
            new Ir2Tlcs900.FuncTranslator.PhiCopy("test",b,"i32",bv)),Map.of());
    }
    private static void assembled() throws Exception {
        Path dir=Files.createTempDirectory("phi-spills-");byte[][] binary=new byte[2][];
        for(int v=0;v<2;v++) {
            var ft=fixture();if(v==1)PhiSpillCoalescer.run(ft);
            // The old emitter also needs its cycle scratch reserved before entry.
            if(v==0)ft.tmpSlot("phi_cycle");
            var code=new ArrayList<>(List.of("\tcpu 93C141","\tmaxmode on","\torg 0200000h",AsmPatterns.BANK_ZERO_ABI,
                "_probe:","\tadd xsp, -"+ft.frameSize));
            copies(ft,"a","b","17","91");
            for(int swap=0;swap<3;swap++)copies(ft,"a","b","%b","%a");
            ft.waSlotName=null;ft.loadToWA("%a","i32",Map.of());ft.emit("ld (04000h), xwa");
            ft.loadToWA("%b","i32",Map.of());ft.emit("ld (04004h), xwa");
            copies(ft,"c","d","23","71");
            for(int swap=0;swap<4;swap++)copies(ft,"c","d","%d","%c");
            ft.waSlotName=null;ft.loadToWA("%c","i32",Map.of());ft.emit("ld (04008h), xwa");
            ft.loadToWA("%d","i32",Map.of());ft.emit("ld (0400ch), xwa");code.addAll(ft.out);
            code.addAll(List.of("\tadd xsp, "+ft.frameSize,"\tcp wa, 0","\tret","\tend"));
            String name="variant"+v;Files.write(dir.resolve(name+".asm"),code);
            AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe",name+".asm");
            AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe","-r","$-$",name+".p",name+".bin");
            binary[v]=Files.readAllBytes(dir.resolve(name+".bin"));
        }
        for(int seed=0;seed<256;seed++) {
            var a=AsmOptimizerQAllocationTest.execute(binary[0],seed);var b=AsmOptimizerQAllocationTest.execute(binary[1],seed);
            require(a.state().subList(0,41).equals(b.state().subList(0,41)),"all registers/flags/output/caller stack");
        }
        System.out.println("PHI spills assembled: PASS (512 executions; "+dir+")");
        assembledSwitches(dir);
    }
    private static void dispatch(Ir2Tlcs900.FuncTranslator ft,String block,int selector) {
        ft.scanPhis();
        ft.currentBlock=ft.parseBody().stream().filter(b->b.label().equals(block)).findFirst().orElseThrow();
        ft.currentInstrIndex=0;
        while(!ft.currentBlock.instrs().get(ft.currentInstrIndex).startsWith("switch "))ft.currentInstrIndex++;
        ft.emit("ld wa, "+selector);ft.waSlotName="selector";ft.waSlotBits=8;ft.regOnly.add("selector");
        ft.emitSwitch("i8","selector",block.equals("first")?"second":"exit",Map.of());
    }
    private static void assembledSwitches(Path dir) throws Exception {
        int executions=0;
        for(int selector:new int[]{2,7,255}) {
            byte[][] binary=new byte[2][];
            for(int v=0;v<2;v++) {
                var ft=switchFixture();if(v==1)require(PhiSpillCoalescer.run(ft),"switch executable fixture coalesces");
                if(v==0)ft.tmpSlot("phi_cycle");
                var code=new ArrayList<>(List.of("\tcpu 93C141","\tmaxmode on","\torg 0200000h",AsmPatterns.BANK_ZERO_ABI,
                    "_probe:","\tadd xsp, -"+ft.frameSize));
                copies(ft,"a","b","17","91");
                for(int swap=0;swap<3;swap++)copies(ft,"a","b","%b","%a");
                ft.waSlotName=null;ft.loadToWA("%a","i32",Map.of());ft.emit("ld (04000h), xwa");
                ft.loadToWA("%b","i32",Map.of());ft.emit("ld (04004h), xwa");
                dispatch(ft,"first",selector);
                ft.out.add(ft.bbPrefix+"first:");ft.emit("halt"); // Unselected backedge must never execute.
                ft.out.add(ft.bbPrefix+"second:");ft.waSlotName=null;
                for(int swap=0;swap<4;swap++)copies(ft,"c","d","%d","%c");
                ft.waSlotName=null;ft.loadToWA("%c","i32",Map.of());ft.emit("ld (04008h), xwa");
                ft.loadToWA("%d","i32",Map.of());ft.emit("ld (0400ch), xwa");
                dispatch(ft,"second",selector);ft.out.add(ft.bbPrefix+"exit:");code.addAll(ft.out);
                code.addAll(List.of("\tadd xsp, "+ft.frameSize,"\tcp wa, 0","\tret","\tend"));
                String name="switch"+selector+"v"+v;Files.write(dir.resolve(name+".asm"),code);
                AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe",name+".asm");
                AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe","-r","$-$",name+".p",name+".bin");
                binary[v]=Files.readAllBytes(dir.resolve(name+".bin"));
            }
            for(int seed=0;seed<128;seed++) {
                var a=AsmOptimizerQAllocationTest.execute(binary[0],seed);var b=AsmOptimizerQAllocationTest.execute(binary[1],seed);
                require(a.state().subList(0,41).equals(b.state().subList(0,41)),"switch coalesced full live state");executions+=2;
            }
        }
        System.out.println("Switch PHI spills assembled: PASS ("+executions+" executions; "+dir+")");
    }
}