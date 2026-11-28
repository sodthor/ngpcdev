import java.nio.file.*;
import java.util.*;

public final class Ir2Tlcs900RangeCompareTest {
    private static int checks;
    private static void require(boolean ok, String message) { checks++;if(!ok)throw new AssertionError(message); }
    private static Ir2Tlcs900.FuncTranslator fixture() {
        return new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","",new ArrayList<>(List.of(
            "define void @probe() {","entry:","%x = load volatile i8, ptr inttoptr (i32 16384 to ptr)",
            "%wide = zext i8 %x to i32","%radius = select i1 %condition, i32 14, i32 32",
            "%lower = sub i32 %wide, %radius","%upper = add i32 %wide, %radius",
            "%huge = add i32 %wide, 65536","%overflow = add i32 %wide, 2147483647",
            "%cycle = add i32 %cycle, 1","ret void","}"))),Set.of(),Map.of());
    }
    public static void main(String[] args) throws Exception {
        var f=fixture();
        require(f.comparisonFitsWord("slt","%lower","%wide"),"negative lower bound stays signed");
        require(f.comparisonFitsWord("ugt","%upper","%wide"),"positive upper bound");
        require(!f.comparisonFitsWord("ult","%lower","%wide"),"unsigned negative rejected");
        require(!f.comparisonFitsWord("eq","%huge","%wide"),"high bits rejected");
        require(!f.comparisonFitsWord("slt","%overflow","%wide"),"overflow rejected");
        require(!f.comparisonFitsWord("slt","%cycle","%wide"),"cycle rejected");
        require(!f.comparisonFitsWord("slt","%unknown","%wide"),"unknown rejected");
        String old=System.getProperty("ngpc.narrowRangeComparisons");System.setProperty("ngpc.narrowRangeComparisons","true");
        try { if(Arrays.asList(args).contains("--assemble"))assembled(); }
        finally { if(old==null)System.clearProperty("ngpc.narrowRangeComparisons");else System.setProperty("ngpc.narrowRangeComparisons",old); }
        System.out.println("Ir2Tlcs900RangeCompareTest: PASS ("+checks+" checks)");
    }
    private static void assembled() throws Exception {
        Path dir=Files.createTempDirectory("range-compares-");int executions=0;
        for(String predicate:List.of("slt","sge","ugt","ule","eq","ne")) for(int radius:List.of(14,32)) {
            String ir="define void @probe() {\nentry:\n%x = load volatile i8, ptr inttoptr (i32 16384 to ptr)\n"
                +"%y = load volatile i8, ptr inttoptr (i32 16385 to ptr)\n%wx = zext i8 %x to i32\n%wy = zext i8 %y to i32\n"
                +"%bound = "+(predicate.startsWith("s")?"sub":"add")+" i32 %wx, "+radius+"\n"
                +"%cond = icmp "+predicate+" i32 %bound, %wy\nbr i1 %cond, label %yes, label %no\n"
                +"yes:\nstore volatile i16 4660, ptr inttoptr (i32 34816 to ptr)\nret void\n"
                +"no:\nstore volatile i16 22136, ptr inttoptr (i32 34816 to ptr)\nret void\n}\n";
            Path input=dir.resolve("input.ll");Files.writeString(input,ir);
            for(int x:new int[]{0,14,32,127,255})for(int y:new int[]{0,32,255}) {
                byte[][] binaries=new byte[2][];
                for(int v=0;v<2;v++) {
                    Path asm=dir.resolve("output.asm");
                    String property=System.getProperty("ngpc.rangeTestAdmission", "ngpc.narrowRangeComparisons");
                    Process p=new ProcessBuilder("java","-D"+property+"="+(v==1),"-cp",Path.of("").toAbsolutePath().toString(),
                        "Ir2Tlcs900",input.toString(),"-o",asm.toString()).redirectErrorStream(true).redirectOutput(dir.resolve("compile.log").toFile()).start();
                    require(p.waitFor()==0,"translate");
                    var body=new ArrayList<>(Files.readAllLines(asm));body.removeIf(s->s.strip().startsWith("include")||s.strip().equals("end"));
                    String clear="\tld xwa, 0\n\tld xhl, 0\n";for(int off=32;off>0;off-=4)clear+="\tld (xsp-"+off+"), xwa\n";
                    final String epilogue=clear+"\tcp wa, 0\n\tret";body.replaceAll(s->s.strip().equals("ret")?epilogue:s);
                    int entry=body.indexOf("_probe:");body.add(entry+1,"\tld a, "+x+"\n\tld (04000h), a\n\tld a, "+y+"\n\tld (04001h), a");
                    binaries[v]=AsmOptimizerOldIndexTest.assemble(dir,"case"+predicate+radius+"_"+x+"_"+y+"_"+v,body);
                }
                var a=AsmOptimizerOldIndexTest.execute(binaries[0],x+y);
                var b=AsmOptimizerOldIndexTest.execute(binaries[1],x+y);
                require(a.writes().equals(b.writes()),"signed/unsigned branch output");require(a.state().equals(b.state()),"full state");executions+=2;
            }
        }
        System.out.println("Range comparisons assembled: PASS ("+executions+" executions; "+dir+")");
    }
}