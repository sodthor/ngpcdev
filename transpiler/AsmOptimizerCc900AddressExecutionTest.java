import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;

/** Full-state/flag equivalence of indexed-address CSE and bounded pointer recurrences. */
public final class AsmOptimizerCc900AddressExecutionTest {
    public static void main(String[] args) throws Exception {
        Method assemble=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("assemble",Path.class,String.class,List.class);
        Method execute=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("execute",byte[].class,int.class,int.class,int.class);
        assemble.setAccessible(true);execute.setAccessible(true);
        Path dir=Files.createTempDirectory("cc900-address-");int runs=0;
        List<String> address=List.of("\tld a, izl","\textz wa","\tmuls xwa, 10","\tlda xbc, _table","\tlda xbc, xbc+wa");
        for(int mode:List.of(0,1,2)) {
            boolean loop=mode==1;
            var body=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.PARTIAL_MODULE_MARKER,
                "_table equ 04000h","_probe:","\tld izl, 0"));
            if(loop)body.add(".Lbb_loop:");
            body.addAll(address);body.add("\tld e, (xbc)");
            if(!loop){body.addAll(address);body.add("\tld e, (xbc)");}
            body.add("\tld xwa, 0");
            if(loop)body.addAll(List.of("\tinc 1, izl","\tcp izl, 4","\tjr ult, .Lbb_loop"));
            else body.add("\tcp e, 0");
            body.addAll(List.of("\tld xix, 0","\tld xiy, 0","\tret"));
            List<String> changed=loop?AsmOptimizerCc900Passes.reduceLoops(body):AsmOptimizerCc900Passes.reuseAddresses(body);
            if(mode==2) {
                body=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.PARTIAL_MODULE_MARKER,
                    "_table equ 04000h","_probe:","\tld l, 0",".Lbb_loop:",
                    "\tld c, l","\textz bc","\tlda xde, _table","\tld a, (xde+bc)",
                    "\tcp a, 0","\tjr z, .Lbb_skip","\tinc 1, a",".Lbb_skip:",
                    "\tinc 1, l","\tcp l, 4","\tjr ult, .Lbb_loop","\tret"));
                changed=AsmOptimizerCc900Passes.reuseAddresses(body);
            }
            if(changed.equals(body))throw new AssertionError("no transformation "+loop);
            byte[] old=(byte[])assemble.invoke(null,dir,"old",body),newer=(byte[])assemble.invoke(null,dir,"new",changed);
            Method state=null;
            for(int seed=0;seed<256;seed++) {
                Object a=execute.invoke(null,old,seed,6,0x4008),b=execute.invoke(null,newer,seed,6,0x4008);
                if(state==null){state=a.getClass().getDeclaredMethod("state");state.setAccessible(true);}
                if(!state.invoke(a).equals(state.invoke(b)))throw new AssertionError("state/flags loop="+loop+" seed="+seed);
                runs+=2;
            }
        }
        System.out.println("AsmOptimizerCc900AddressExecutionTest: PASS ("+runs+" assembled executions)");
    }
}
