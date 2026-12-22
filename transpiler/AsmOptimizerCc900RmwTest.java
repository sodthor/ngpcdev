import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;

/** Assembled execution proof for legal scratch-register RMW promotion. */
public final class AsmOptimizerCc900RmwTest {
    public static void main(String[] args) throws Exception {
        Method assemble=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("assemble",Path.class,String.class,List.class);
        Method execute=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("execute",byte[].class,int.class,int.class,int.class);
        assemble.setAccessible(true);execute.setAccessible(true);
        Path dir=Files.createTempDirectory("cc900-rmw-");int runs=0;
        for(int bits:List.of(8,16,32)) for(String op:List.of("add","sub","and","or","xor")) {
            String source=bits==32?"xwa":bits==16?"wa":"a";
            List<String> reads=bits==32?List.of("xde","xbc","xhl","xiy")
                :bits==16?List.of("de","bc","hl","iy"):List.of("e","c","l","h");
            var body=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.PARTIAL_MODULE_MARKER,"_probe:",
                "\tlda xsp, xsp-8","\tld "+source+", 42","\tld (xsp), "+source,"\tld ix, 0",".Lbb_loop:",
                "\tld "+source+", 3","\t"+op+" (xsp), "+source,"\tld "+source+", 0"));
            for(int repeat=0;repeat<3;repeat++)for(String read:reads)body.add("\tld "+read+", (xsp)");
            body.addAll(List.of("\tinc 1, ix","\tcp ix, 4","\tjr ult, .Lbb_loop","\tlda xsp, xsp+8","\tret"));
            var promoted=AsmOptimizerCc900StackAlloc.run(body);
            if(promoted.equals(body))throw new AssertionError("fixture did not promote "+op);
            var cheap=new ArrayList<String>();boolean keptRead=false;
            for(String line:body) {
                if(line.matches("\\tld (?:xde|xbc|xhl|xiy|de|bc|hl|iy|e|c|l|h), \\(xsp\\)")) {
                    if(keptRead)continue;
                    keptRead=true;
                }
                cheap.add(line);
            }
            if(!AsmOptimizerCc900StackAlloc.run(cheap).equals(cheap))throw new AssertionError("unprofitable RMW promoted "+op+"/"+bits);
            byte[] old=(byte[])assemble.invoke(null,dir,"old",body);
            byte[] newer=(byte[])assemble.invoke(null,dir,"new",promoted);
            Method state=null;
            for(int seed=0;seed<128;seed++) {
                Object a=execute.invoke(null,old,seed,6,0x4008),b=execute.invoke(null,newer,seed,6,0x4008);
                if(state==null){state=a.getClass().getDeclaredMethod("state");state.setAccessible(true);}
                if(!state.invoke(a).equals(state.invoke(b)))throw new AssertionError(op+" state/flags seed "+seed);
                runs+=2;
            }
        }
        System.out.println("AsmOptimizerCc900RmwTest: PASS ("+runs+" assembled executions)");
    }
}
