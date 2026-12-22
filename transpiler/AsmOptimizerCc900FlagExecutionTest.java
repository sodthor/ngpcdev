import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;

/** Exercise each supported inverse predicate, including signed-overflow cases. */
public final class AsmOptimizerCc900FlagExecutionTest {
    public static void main(String[] args) throws Exception {
        Method assemble=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("assemble",Path.class,String.class,List.class);
        Method execute=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("execute",byte[].class,int.class,int.class,int.class);
        assemble.setAccessible(true);execute.setAccessible(true);
        Path dir=Files.createTempDirectory("cc900-flags-");int runs=0;
        String[][] pairs={{"z","nz"},{"ge","lt"},{"gt","le"},{"uge","ult"},{"ugt","ule"},{"c","nc"}};
        for(String[] pair:pairs)for(int reverse=0;reverse<2;reverse++)for(int value:List.of(0,1,2,32768,65535)) {
            String cc=pair[reverse],inverse=pair[1-reverse];
            for(boolean same:List.of(false,true)) {
                var body=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.PARTIAL_MODULE_MARKER,"_probe:",
                    "\tld wa, "+value,"\tcp wa, 1","\tjr "+cc+", .Lbb_taken","\tret",".Lbb_taken:",
                    "\tjr "+(same?cc:inverse)+", .Lbb_exit","\tld l, 7",".Lbb_exit:","\tret"));
                var changed=AsmOptimizerCc900Passes.threadFlags(body);
                if(changed.equals(body))throw new AssertionError("no thread "+cc);
                byte[] old=(byte[])assemble.invoke(null,dir,"old",body),newer=(byte[])assemble.invoke(null,dir,"new",changed);
                Method state=null;
                for(int seed=0;seed<16;seed++) {
                    Object a=execute.invoke(null,old,seed,6,0x4008),b=execute.invoke(null,newer,seed,6,0x4008);
                    if(state==null){state=a.getClass().getDeclaredMethod("state");state.setAccessible(true);}
                    if(!state.invoke(a).equals(state.invoke(b)))throw new AssertionError("state/flags "+cc+" value="+value);
                    runs+=2;
                }
            }
        }
        System.out.println("AsmOptimizerCc900FlagExecutionTest: PASS ("+runs+" assembled executions)");
    }
}
