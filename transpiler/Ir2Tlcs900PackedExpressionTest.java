import java.nio.file.*;
import java.util.*;

public final class Ir2Tlcs900PackedExpressionTest {
    private static int checks;
    private static void require(boolean ok,String m){checks++;if(!ok)throw new AssertionError(m);}
    public static void main(String[] args)throws Exception {
        Path dir=Files.createTempDirectory("packed-expressions-");int executions=0;
        String ir="define void @probe() {\nentry:\n%y = load volatile i8, ptr inttoptr (i32 16384 to ptr)\n"
            +"%x = load volatile i8, ptr inttoptr (i32 16385 to ptr)\n"
            +"%hy = zext i8 %y to i16\n%shifted = shl i16 %hy, 8\n%lx = zext i8 %x to i16\n"
            +"%packed = or i16 %shifted, %lx\nstore volatile i16 %packed, ptr inttoptr (i32 34816 to ptr)\nret void\n}\n";
        Path input=dir.resolve("input.ll");Files.writeString(input,ir);
        String old=System.getProperty("ngpc.packedByteExpressions");System.setProperty("ngpc.packedByteExpressions","true");
        try {
            var translator=new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("negative","void","",
                new ArrayList<>(List.of("define void @negative() {","entry:","%hy = zext i8 %y to i16",
                    "%shifted = shl i16 %hy, 8","%lx = zext i8 %x to i16","%packed = or i16 %shifted, %lx",
                    "store i16 %hy, ptr @out","ret void","}"))),Set.of("out"),Map.of());
            translator.currentBlock=translator.parseBody().get(0);
            require(!translator.emitPackedByteExpression(translator.currentBlock.instrs().subList(0,4),Map.of()),"live intermediate rejected");
            var stable=new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("negative","void","",
                new ArrayList<>(List.of("define void @negative() {","entry:","%hy = zext i8 %y to i16",
                    "%shifted = shl i16 %hy, 8","%lx = zext i8 %x to i16","%packed = or i16 %shifted, %lx",
                    "store i16 %packed, ptr @out","ret void","}"))),Set.of("out"),Map.of());
            stable.currentBlock=stable.parseBody().get(0);
            require(!stable.emitPackedByteExpression(stable.currentBlock.instrs().subList(0,4),Map.of()),"unstable low operand rejected");
        }finally{if(old==null)System.clearProperty("ngpc.packedByteExpressions");else System.setProperty("ngpc.packedByteExpressions",old);}
        for(int high:new int[]{0,1,127,128,255})for(int low:new int[]{0,1,128,255}) {
            byte[][] binaries=new byte[2][];
            for(int v=0;v<2;v++) {
                Path asm=dir.resolve("out.asm");var command=new ArrayList<>(List.of("java"));if(v==0)command.add("-Dngpc.packedByteExpressions=false");
                command.addAll(List.of("-cp",Path.of("").toAbsolutePath().toString(),"Ir2Tlcs900",input.toString(),"-o",asm.toString()));
                Process p=new ProcessBuilder(command)
                    .redirectErrorStream(true).redirectOutput(dir.resolve("compile.log").toFile()).start();require(p.waitFor()==0,"translation");
                var body=new ArrayList<>(Files.readAllLines(asm));body.removeIf(s->s.strip().startsWith("include")||s.strip().equals("end"));
                if(v==1)require(body.contains("\tld w, h"),"byte lane selected");
                body.add(body.indexOf("_probe:")+1,"\tld a, "+high+"\n\tld (04000h), a\n\tld a, "+low+"\n\tld (04001h), a");
                String clear="\tld xwa, 0\n\tld xhl, 0\n";for(int off=128;off>0;off-=4)clear+="\tld (xsp-"+off+"), xwa\n";
                final String tail=clear+"\tcp wa, 0\n\tret";body.replaceAll(s->s.strip().equals("ret")?tail:s);
                binaries[v]=AsmOptimizerOldIndexTest.assemble(dir,"case"+high+"_"+low+"_"+v,body);
            }
            for(int seed=0;seed<8;seed++) {
                var a=AsmOptimizerOldIndexTest.execute(binaries[0],seed);var b=AsmOptimizerOldIndexTest.execute(binaries[1],seed);
                require(a.state().equals(b.state()),"full state");require(a.writes().equals(b.writes()),"device trace");executions+=2;
            }
        }
        System.out.println("Packed expressions: PASS ("+checks+" checks; "+executions+" executions; "+dir+")");
    }
}