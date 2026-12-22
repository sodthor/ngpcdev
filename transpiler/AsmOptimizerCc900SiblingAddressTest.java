import java.util.*;
import java.nio.file.*;
import java.lang.reflect.*;

public final class AsmOptimizerCc900SiblingAddressTest {
    static void check(boolean b,String message) {if(!b)throw new AssertionError(message);}
    static List<String> fixture(String temp,String base,String origin) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.PARTIAL_MODULE_MARKER,"_probe:",
            "\tlda "+origin+", 04008h", "\tlda "+base+", "+origin+"+1", "\tcpb ("+base+"), 155",
            "\tjr ugt, .Lskip", "\tlda "+temp+", "+origin+"+2", "\tdecb 1, ("+temp+")",
            "\tjr z, .Lskip", "\tld bc, 12", ".Lskip:", "\tld "+temp+", 0", "\tcp bc, 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        Method assemble=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("assemble",Path.class,String.class,List.class);
        Method execute=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("execute",byte[].class,int.class,int.class,int.class);
        assemble.setAccessible(true);execute.setAccessible(true);Path dir=Files.createTempDirectory("cc900-sibling-");int runs=0;
        for(String temp:List.of("xwa","xix","xiy","xiz")) {
            var input=fixture(temp,"xbc","xde");var output=AsmPatterns.foldCc900SiblingAddresses(input);
            check(output.stream().anyMatch(s->s.contains("decb 1, (xbc+1)")),"selection");
            byte[] old=(byte[])assemble.invoke(null,dir,"old",input),newer=(byte[])assemble.invoke(null,dir,"new",output);
            check(newer.length<old.length,"smaller ROM");
            for(int seed=0;seed<256;seed++) {
                Object a=execute.invoke(null,old,seed,6,0x4008),b=execute.invoke(null,newer,seed,6,0x4008);
                Method state=a.getClass().getDeclaredMethod("state");state.setAccessible(true);
                check(state.invoke(a).equals(state.invoke(b)),"state");runs+=2;
                if(seed==0) {Method cycles=a.getClass().getDeclaredMethod("cycles");cycles.setAccessible(true);
                    System.out.println(temp+": bytes "+old.length+" -> "+newer.length+"; clocks "+cycles.invoke(a)+" -> "+cycles.invoke(b));}
            }
        }
        for(String barrier:List.of("ld c, 1", "ld de, 2", "call _unknown", ".Lentry:", "ld a, (xbc+)", "cpb (xbc+), 0")) {
            var input=fixture("xwa","xbc","xde");input.add(7,"\t"+barrier);
            check(AsmPatterns.foldCc900SiblingAddresses(input).equals(input),"barrier "+barrier);
        }
        var live=fixture("xwa","xbc","xde");live.set(12,"\tld xhl, xwa");
        check(AsmPatterns.foldCc900SiblingAddresses(live).equals(live),"live temporary");
        System.out.println("AsmOptimizerCc900SiblingAddressTest: PASS ("+runs+" assembled executions)");
        for(String path:args) {
            var input=Files.readAllLines(Path.of(path),java.nio.charset.StandardCharsets.ISO_8859_1);
            var result=AsmOptimizerCc900.transform(input,Set.of("foldCc900SiblingAddresses"),false);
            Path output=Path.of(System.getProperty("java.io.tmpdir"),Path.of(path).getParent().getFileName()+"-"+Path.of(path).getFileName()+".siblings.asm");
            Files.write(output,result.lines(),java.nio.charset.StandardCharsets.ISO_8859_1);
            long before=input.stream().filter(s->s.stripLeading().toLowerCase().startsWith("lda\t")).count();
            long after=result.lines().stream().filter(s->s.stripLeading().toLowerCase().startsWith("lda\t")).count();
            System.out.println(path+": removed "+(before-after)+" LDAs; output "+output);
            if(result.opaque().containsKey("_shootsMove"))System.out.println("_shootsMove opaque: "+result.opaque().get("_shootsMove"));
        }
    }
}
