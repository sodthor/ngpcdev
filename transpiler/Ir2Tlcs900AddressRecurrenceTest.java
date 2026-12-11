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
    /** A single-use `inttoptr` pointer feeding a load was once classified register-only and lost. */
    private static void inttoptrAccumulator()throws Exception {
        Path dir=Files.createTempDirectory("inttoptr-accumulator-");
        Files.write(dir.resolve("input.ll"),List.of("@tbl = global [10 x i32] zeroinitializer, align 4","",
            "define zeroext i16 @f(i8 zeroext %n) {","entry:","  %c = icmp eq i8 %n, 0","  br i1 %c, label %out, label %pre","pre:",
            "  %lim = zext i8 %n to i32","  %a0 = ptrtoint ptr @tbl to i32","  br label %loop","loop:",
            "  %a = phi i32 [ %a0, %pre ], [ %anext, %loop ]","  %i = phi i32 [ 0, %pre ], [ %i1, %loop ]",
            "  %acc = phi i16 [ 0, %pre ], [ %acc1, %loop ]","  %p = inttoptr i32 %a to ptr","  %v = load i32, ptr %p, align 4",
            "  %t = trunc i32 %v to i16","  %acc1 = add i16 %acc, %t","  %i1 = add nuw nsw i32 %i, 1",
            "  %done = icmp eq i32 %i1, %lim","  %anext = add i32 %a, 4","  br i1 %done, label %exit, label %loop",
            "exit:","  ret i16 %acc1","out:","  ret i16 0","}"));
        Process p=new ProcessBuilder("java","-cp",Path.of("").toAbsolutePath().toString(),"Ir2Tlcs900",dir.resolve("input.ll").toString(),
            "--auto-register-allocation","-o",dir.resolve("out.asm").toString(),"--data-output",dir.resolve("out.inc").toString())
            .redirectErrorStream(true).redirectOutput(dir.resolve("compile.log").toFile()).start();
        require(p.waitFor()==0,"inttoptr accumulator translation: "+Files.readString(dir.resolve("compile.log")));
        String asm=Files.readString(dir.resolve("out.asm"));
        require(!asm.contains("load from unknown"),"inttoptr SSA pointer is dereferenced");
        require(asm.matches("(?s).*\\n\\s*ld xwa, \\(x\\w+[^)]*\\).*"),"load through inttoptr pointer emitted");
    }
    private static List<String> addressBody(int stride,boolean load) {
        return new ArrayList<>(List.of("define void @probe() {","entry:","br label %loop","loop:",
            "%i = phi i32 [ 0, %entry ], [ %next, %latch ]",
            "%a = phi i32 [ 34816, %entry ], [ %anext, %latch ]","%p = inttoptr i32 %a to ptr",
            load?"%v = load i32, ptr %p":"store volatile i8 42, ptr %p",
            load?"%t = trunc i32 %v to i16":"%t = add i32 %i, 0",
            load?"store i16 %t, ptr inttoptr (i32 35000 to ptr)":"%u = add i32 %t, 0",
            "br label %latch","latch:","%anext = add i32 %a, "+stride,"%next = add i32 %i, 1",
            "%cond = icmp ult i32 %next, 8","br i1 %cond, label %loop, label %done","done:","ret void","}"));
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
            for(boolean load:new boolean[]{false,true}) {
                var t=translator(addressBody(4,load));
                String asm=String.join("\n",t.translate());
                require(!asm.contains("load from unknown")&&!asm.contains("load unhandled"),"inttoptr SSA pointer is dereferenced");
                if(load)require(asm.matches("(?s).*\\n\\s*ld xwa, \\(x(hl|iy|ix|iz|de|bc)[^)]*\\).*"),"load through inttoptr pointer emitted: "+asm);
            }
            inttoptrAccumulator();
            if(Arrays.asList(args).contains("--assemble"))assembled();
        }finally{if(old==null)System.clearProperty("ngpc.loopAddressRecurrences");else System.setProperty("ngpc.loopAddressRecurrences",old);}
        System.out.println("Ir2Tlcs900AddressRecurrenceTest: PASS ("+checks+" checks)");
    }
    private static void assembled()throws Exception {
        Path dir=Files.createTempDirectory("address-recurrences-");int executions=0;
        for(int stride:new int[]{1,2,4})for(int step:new int[]{1,2,3}) {
            Path ir=dir.resolve("input.ll");Files.write(ir,body(stride,step));byte[][] bin=new byte[2][];
            for(int v=0;v<2;v++) {
                Path asm=dir.resolve("out.asm");var command=new ArrayList<>(List.of("java"));if(v==1)command.add("-Dngpc.loopAddressRecurrences=true");
                command.addAll(List.of("-cp",Path.of("").toAbsolutePath().toString(),"Ir2Tlcs900",ir.toString(),"-o",asm.toString()));
                Process p=new ProcessBuilder(command)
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
        executions+=inttoptrPointers(dir);
        System.out.println("Address recurrences assembled: PASS ("+executions+" executions; "+dir+")");
    }
    private static byte[] build(Path dir,String name,List<String> ir)throws Exception {
        Path work=Files.createDirectories(dir.resolve(name+".d"));
        Path file=work.resolve(name+".ll"),asm=work.resolve(name+".out");Files.write(file,ir);
        Process p=new ProcessBuilder("java","-cp",Path.of("").toAbsolutePath().toString(),
            "Ir2Tlcs900",file.toString(),"-o",asm.toString()).redirectErrorStream(true)
            .redirectOutput(work.resolve("compile.log").toFile()).start();
        require(p.waitFor()==0,"translation "+name);var code=new ArrayList<>(Files.readAllLines(asm));
        code.removeIf(s->s.strip().startsWith("include")||s.strip().equals("end"));
        String clear="\tld xwa, 0\n\tld xhl, 0\n";for(int off=128;off>0;off-=4)clear+="\tld (xsp-"+off+"), xwa\n";
        final String tail=clear+"\tcp wa, 0\n\tret";code.replaceAll(s->s.strip().equals("ret")?tail:s);
        return AsmOptimizerOldIndexTest.assemble(dir,name,code);
    }
    private static int inttoptrPointers(Path dir)throws Exception {
        int executions=0;
        for(int stride:new int[]{1,2,4}) {
            byte[] gep=build(dir,"gep"+stride,body(stride,1)),pointer=build(dir,"itp"+stride,addressBody(stride,false));
            for(int seed=0;seed<16;seed++) {
                var a=AsmOptimizerOldIndexTest.execute(gep,seed);var b=AsmOptimizerOldIndexTest.execute(pointer,seed);
                require(!a.writes().isEmpty(),"device writes observed");
                require(a.writes().equals(b.writes()),"inttoptr pointer device addresses/order");
                require(a.state().equals(b.state()),"inttoptr pointer live state");executions+=2;
            }
        }
        return executions;
    }
}