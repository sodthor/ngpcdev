import java.nio.file.*;
import java.util.*;

public final class Ir2Tlcs900AddressRecurrenceTest {
    private static int checks;
    private static void require(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> body(int stride,int step) {
        return new ArrayList<>(List.of("define void @probe() {","entry:","br label %loop","loop:",
            "%i = phi i32 [ 0, %entry ], [ %next, %latch ]",
            "%p = getelementptr i"+(stride*8)+", ptr inttoptr (i32 34816 to ptr), i32 %i",
            "store volatile i8 42, ptr %p","br label %latch","latch:",
            "%next = add i32 %i, "+step,"%cond = icmp ult i32 %next, 8",
            "br i1 %cond, label %loop, label %done","done:","ret void","}"));
    }
    private static Ir2Tlcs900.FuncTranslator translator(List<String> body) {
        return new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","",body),Set.of(),Map.of());
    }
    public static void main(String[] args)throws Exception {
        String old=System.getProperty("ngpc.loopAddressRecurrences");System.setProperty("ngpc.loopAddressRecurrences","true");
        try {
            var f=translator(body(2,1));f.materializeLoopAddressRecurrences();
            require(f.func.body().stream().anyMatch(s->s.contains("__addrrec_0 = phi")),"pointer phi introduced");
            require(f.func.body().stream().anyMatch(s->s.contains("_next = add i32")&&s.endsWith(", 2")),"byte stride");
            long simple=Ir2Tlcs900.Translator.addressRecurrenceCost(List.of("_probe:",".Lloop:","\tinc 1, xix","\tjr .Lloop"));
            long spilled=Ir2Tlcs900.Translator.addressRecurrenceCost(List.of("_probe:",".Lloop:","\tld xwa, (xsp+4)","\tinc 1, xwa","\tld (xsp+4), xwa","\tjr .Lloop"));
            require(spilled>simple,"cost gate penalizes loop spills");
            var blockCosts=Ir2Tlcs900.Translator.addressBlockCosts(List.of("_probe:","\tnop",".Lloop:","\tld xwa, (xsp+4)","\tjr .Lloop"));
            require(blockCosts.get(".lloop:")>blockCosts.get("_probe:"),"local block cost detects hot-path regression");
            require(Ir2Tlcs900.Translator.addressRecurrenceCost(List.of("_probe:","\tpush xix","\tpop xix"))>simple/8,
                "cost gate includes save traffic");
            for(int step:new int[]{0,9}) {
                var b=body(2,step);var t=translator(b);var original=List.copyOf(b);t.materializeLoopAddressRecurrences();
                require(t.func.body().equals(original),"unsupported step");
            }
            if(Arrays.asList(args).contains("--assemble"))assembled();
        }finally{if(old==null)System.clearProperty("ngpc.loopAddressRecurrences");else System.setProperty("ngpc.loopAddressRecurrences",old);}
        System.out.println("Ir2Tlcs900AddressRecurrenceTest: PASS ("+checks+" checks)");
    }
    private static void assembled()throws Exception {
        Path dir=Files.createTempDirectory("address-recurrences-");int executions=0;
        for(int stride:new int[]{1,2,4})for(int step:new int[]{1,2,3}) {
            Path ir=dir.resolve("input.ll");Files.write(ir,body(stride,step));byte[][] bin=new byte[2][];
            for(int v=0;v<2;v++) {
                Path asm=dir.resolve("out.asm");Process p=new ProcessBuilder("java","-Dngpc.loopAddressRecurrences="+(v==1),"-cp",
                    Path.of("").toAbsolutePath().toString(),"Ir2Tlcs900",ir.toString(),"-o",asm.toString())
                    .redirectErrorStream(true).redirectOutput(dir.resolve("compile.log").toFile()).start();
                require(p.waitFor()==0,"translation");var code=new ArrayList<>(Files.readAllLines(asm));
                code.removeIf(s->s.strip().startsWith("include")||s.strip().equals("end"));
                String clear="\tld xwa, 0\n\tld xhl, 0\n";for(int off=128;off>0;off-=4)clear+="\tld (xsp-"+off+"), xwa\n";
                final String tail=clear+"\tcp wa, 0\n\tret";code.replaceAll(s->s.strip().equals("ret")?tail:s);
                bin[v]=AsmOptimizerOldIndexTest.assemble(dir,"case"+stride+step+v,code);
            }
            for(int seed=0;seed<16;seed++) {
                var a=AsmOptimizerOldIndexTest.execute(bin[0],seed);var b=AsmOptimizerOldIndexTest.execute(bin[1],seed);
                require(a.writes().equals(b.writes()),"device addresses/order");require(a.state().equals(b.state()),"live state");executions+=2;
            }
        }
        System.out.println("Address recurrences assembled: PASS ("+executions+" executions; "+dir+")");
    }
}