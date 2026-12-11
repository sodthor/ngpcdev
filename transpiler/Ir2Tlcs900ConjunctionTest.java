import java.nio.file.*;
import java.util.*;

public final class Ir2Tlcs900ConjunctionTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static Ir2Tlcs900.FuncTranslator fixture(String join, String extra) {
        return new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "", new ArrayList<>(List.of(
            "define void @probe() {", "entry:", "%a = icmp slt i32 4, 8", "%b = icmp ugt i32 12, 3",
            join, "br i1 %c, label %yes, label %no", "yes:", extra, "ret void", "no:", "ret void", "}"))), Set.of(), Map.of());
    }
    public static void main(String[] args) throws Exception {
        String previous = System.getProperty("ngpc.comparisonConjunctions");
        System.setProperty("ngpc.comparisonConjunctions", "true");
        try {
            for (String join : List.of("%c = and i1 %a, %b", "%c = select i1 %a, i1 %b, i1 false",
                    "%c = or i1 %a, %b", "%c = select i1 %a, i1 true, i1 %b")) {
                var f = fixture(join, "%unused = add i8 1, 2");
                f.currentBlock = f.parseBody().get(0);
                require(f.emitComparisonConjunction(f.currentBlock.instrs().subList(0,4), Map.of()) == 4, "accepted conjunction");
                require(f.out.stream().noneMatch(s -> s.strip().startsWith("scc")), "no materialized predicates");
                var live = fixture(join, "%live = select i1 %a, i8 1, i8 0");live.currentBlock=live.parseBody().get(0);
                require(live.emitComparisonConjunction(live.currentBlock.instrs().subList(0,4),Map.of()) == 0, "live predicate rejected");
            }
            var between = new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "", new ArrayList<>(List.of(
                "define void @probe() {", "entry:", "%a = icmp slt i32 4, 8", "%s = add i32 9, 3", "%b = icmp ugt i32 %s, 3",
                "%c = select i1 %a, i1 %b, i1 false", "br i1 %c, label %yes, label %no", "yes:", "ret void", "no:", "ret void", "}"))), Set.of(), Map.of());
            between.currentBlock = between.parseBody().get(0);
            require(between.emitComparisonConjunction(between.currentBlock.instrs(), Map.of()) == 5, "operand arithmetic between comparisons");
            var escaping = new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "", new ArrayList<>(List.of(
                "define void @probe() {", "entry:", "%a = icmp slt i32 4, 8", "%s = add i32 9, 3", "%b = icmp ugt i32 12, 3",
                "%c = select i1 %a, i1 %b, i1 false", "br i1 %c, label %yes, label %no", "yes:", "%t = add i32 %s, 1", "ret void", "no:", "ret void", "}"))), Set.of(), Map.of());
            escaping.currentBlock = escaping.parseBody().get(0);
            require(escaping.emitComparisonConjunction(escaping.currentBlock.instrs(), Map.of()) == 0, "skipped value used outside rejected");
            if (Arrays.asList(args).contains("--assemble")) assembled();
        } finally {
            if (previous == null) System.clearProperty("ngpc.comparisonConjunctions");
            else System.setProperty("ngpc.comparisonConjunctions", previous);
        }
        System.out.println("Ir2Tlcs900ConjunctionTest: PASS ("+checks+" checks)");
    }
    private static void assembled() throws Exception {
        Path dir=Files.createTempDirectory("comparison-conjunctions-"); int executions=0;
        for(boolean spaced:List.of(false,true))
        for(boolean variable:List.of(false,true)) for(int x:new int[]{-1,0,3,4,127,255})for(int y:new int[]{0,3,4,255}) {
            String loads=variable ? "%x = load volatile i32, ptr inttoptr (i32 16384 to ptr)\n"
                +"%y = load volatile i32, ptr inttoptr (i32 16388 to ptr)\n" : "";
            String yv=variable?"%y":Integer.toString(y);
            String second=spaced ? "%s = add i32 "+yv+", 1\n%b = icmp ugt i32 %s, 4\n" : "%b = icmp ugt i32 "+yv+", 3\n";
            String ir="define void @probe() {\nentry:\n"+loads+"%a = icmp slt i32 "+(variable?"%x":x)+", 4\n"+second
                +"%c = select i1 %a, i1 %b, i1 false\nbr i1 %c, label %yes, label %no\n"
                +"yes:\nbr label %done\nno:\nbr label %done\ndone:\n"
                +"%value = phi i16 [ 4660, %yes ], [ 22136, %no ]\n"
                +"store volatile i16 %value, ptr inttoptr (i32 34816 to ptr)\nret void\n}\n";
            Path input=dir.resolve("input.ll");Files.writeString(input,ir);byte[][] binaries=new byte[2][];
            for(int v=0;v<2;v++) {
                Path asm=dir.resolve("case"+x+"_"+y+"_"+v+".asm");
                var command=new ArrayList<>(List.of("java"));if(v==0)command.add("-Dngpc.comparisonConjunctions=false");
                command.addAll(List.of("-cp",Path.of("").toAbsolutePath().toString(),"Ir2Tlcs900",input.toString(),"-o",asm.toString()));
                Process p=new ProcessBuilder(command)
                    .redirectErrorStream(true).redirectOutput(dir.resolve("compile.log").toFile()).start();
                require(p.waitFor()==0,"translation");
                var body=new ArrayList<>(Files.readAllLines(asm));
                body.removeIf(s -> s.strip().startsWith("include") || s.strip().equals("end"));
                // Standalone fixtures observe device writes and normalize
                // scratch/live-out state equally before returning.
                // Frame size may differ by admission; clear dead locals in a
                // fixed common region below the restored entry stack pointer.
                String clear="\tld xwa, 0\n\tld xhl, 0\n";
                for(int offset=32;offset>0;offset-=4)clear+="\tld (xsp-"+offset+"), xwa\n";
                final String epilogue=clear+"\tcp wa, 0\n\tret";
                body.replaceAll(s -> s.strip().equals("ret") ? epilogue : s);
                int entry=body.indexOf("_probe:");
                if(variable)body.add(entry+1,"\tld xwa, "+Integer.toUnsignedString(x)+"\n\tld (04000h), xwa\n"
                    +"\tld xwa, "+Integer.toUnsignedString(y)+"\n\tld (04004h), xwa");
                binaries[v]=AsmOptimizerOldIndexTest.assemble(dir,"assembled"+x+"_"+y+"_"+v,body);
            }
            for(int seed=0;seed<8;seed++) {
                var a=AsmOptimizerOldIndexTest.execute(binaries[0],seed);var b=AsmOptimizerOldIndexTest.execute(binaries[1],seed);
                require(a.writes().equals(b.writes()),"device output and phi edges");
                require(a.state().equals(b.state()),"full state");executions+=2;
            }
        }
        System.out.println("Conjunction assembled: PASS ("+executions+" executions; "+dir+")");
    }
}