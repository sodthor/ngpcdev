import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerLoopContextTest {
    private static int checks;
    private static void require(boolean ok,String why) { checks++;if(!ok)throw new AssertionError(why); }
    private static List<String> fixture(String reg,String low) {
        return new ArrayList<>(List.of("; experimental-loop-register-allocation",AsmPatterns.BANK_ZERO_ABI,
            "; experimental-register-function-begin probe","_probe:",
            "; function-abi: return=void clobbers=xwa,xhl","\tpush "+low,
            "\tadd xsp, -8\t; frame: 8 bytes","\tld wa, (xsp+"+(12+(low.startsWith("x")?4:2))+")",
            "\tld (xsp+0), wa",".Lentry:","\tpush "+reg,
            "\tadd xsp, -4\t; experimental loop frame","\tld xwa, (xsp+8)",
            "\tld (xsp+0), xwa","\tld "+reg+", xwa",".Lloop:",
            "\tld xwa, "+reg,"\tld (04000h), xwa","\tld xwa, (xsp+0)",
            "\tld (04008h), xwa","\tadd xsp, 4","\tpop "+reg,LoopRegisterAllocator.CONTEXT_END,
            "\tjrl .Lexit",".Lexit:","\tadd xsp, 8\t; free frame","\tpop "+low,"\tret",
            "; experimental-register-function-end probe"));
    }
    public static void main(String[] args) throws Exception {
        for(String reg:List.of("xbc","xde","xix","xiy","xiz","xbc1","xde2","xhl1"))
            for(boolean full:List.of(false,true)) {
                String low=full?reg:reg.matches("x(?:bc|de|hl)[12]")?"r"+reg.substring(1):reg.substring(1);
                var input=fixture(reg,low);var merged=AsmOptimizer.mergeTerminalLoopContext(input);
                require(merged.stream().filter(s -> s.equals("\tpush "+reg)).count()==1,"one full save");
                require(merged.stream().noneMatch(s -> s.contains("experimental loop frame")),"one frame");
                require(merged.contains("\tadd xsp, -12\t; frame: 12 bytes"),"disjoint slots in shared frame");
                require(merged.contains("\tld wa, (xsp+20)"),"incoming arg tracks widened save and frame");
                require(merged.contains("\tld xwa, (xsp+4)"),"enclosing slot shifted below shared scratch");
                require(AsmOptimizer.mergeTerminalLoopContext(merged).equals(merged),"idempotence");
                for(String hazard:List.of("\tcall _opaque","\tld xhl, xsp","\tpush wa","\tjr .Lloop")) {
                    var blocked=new ArrayList<>(input);blocked.add(9,hazard);
                    require(AsmOptimizer.mergeTerminalLoopContext(blocked).equals(blocked),"prefix barrier "+hazard);
                }
                var after=new ArrayList<>(input);after.add(after.indexOf(".Lexit:")+1,"\tld xwa, "+reg);
                require(AsmOptimizer.mergeTerminalLoopContext(after).equals(after),"outer value needed after loop");
                var savedCell=new ArrayList<>(input);savedCell.add(savedCell.indexOf(".Lloop:")+1,"\tld xwa, (xsp+4)");
                require(AsmOptimizer.mergeTerminalLoopContext(savedCell).equals(savedCell),"save-cell access blocks");
                var flag=new ArrayList<>(input);flag.add(flag.indexOf(".Lloop:")+1,"\tadc wa, 0");
                require(AsmOptimizer.mergeTerminalLoopContext(flag).equals(flag),"live stack flags block merge");
                var nonvoid=new ArrayList<>(input);nonvoid.set(4,"; function-abi: return=i32 clobbers=xwa,xhl");
                require(AsmOptimizer.mergeTerminalLoopContext(nonvoid).equals(nonvoid),"nonvoid accumulator restoration retained");
            }
        if(Arrays.asList(args).contains("--assemble"))assembled();
        System.out.println("AsmOptimizerLoopContextTest: PASS ("+checks+" checks)");
    }
    private static void assembled() throws Exception {
        Path dir=Files.createTempDirectory("shared-loop-context-");int executions=0;
        for(String reg:List.of("xbc","xde","xix","xiy","xiz","xbc1","xde2","xhl1")) {
            String low=reg.matches("x(?:bc|de|hl)[12]")?"r"+reg.substring(1):reg.substring(1);
            byte[][] binaries=new byte[2][];
            for(int v=0;v<2;v++) {
                var code=new ArrayList<>(List.of("\tcpu 93C141","\tmaxmode on","\torg 0200000h",
                    "_start:","\tpushw 1234","\tcall _probe","\tadd xsp, 2","\tld xwa, 0","\tld xhl, 0","\tcp wa, 0","\tret"));
                var body=fixture(reg,low);code.addAll(v==0?body:AsmOptimizer.mergeTerminalLoopContext(body));code.add("\tend");
                String n=reg+v;Files.write(dir.resolve(n+".asm"),code);
                AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe",n+".asm");
                AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe","-r","$-$",n+".p",n+".bin");
                binaries[v]=Files.readAllBytes(dir.resolve(n+".bin"));
            }
            for(int seed=0;seed<128;seed++) {
                var before=AsmOptimizerQAllocationTest.execute(binaries[0],seed);
                var after=AsmOptimizerQAllocationTest.execute(binaries[1],seed);
                require(before.state().equals(after.state()),"full caller lanes/SR/stack/output");executions+=2;
            }
        }
        System.out.println("Shared loop context assembled: PASS ("+executions+" executions; "+dir+")");
    }
}