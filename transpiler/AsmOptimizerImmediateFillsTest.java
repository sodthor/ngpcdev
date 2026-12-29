import java.util.*;

public final class AsmOptimizerImmediateFillsTest {
    public static void main(String[] args) {
        var input=List.of("f:","\tld xix, buffer","\tld b, 32","fill:",
                "\tldb (xix+), 255","\tdjnz b, fill","\tret");
        var out=AsmOptimizerAutoIncrement.hoistImmediateFills(input,Map.of());
        if(!out.contains("\tpush wa")||!out.contains("\tld a, 255")
                ||!out.contains("\tld (xix+), a")||!out.contains("\tpop wa"))throw new AssertionError(out);
        if(!AsmOptimizerAutoIncrement.hoistImmediateFills(out,Map.of()).equals(out))throw new AssertionError("idempotence");
        var dead=new ArrayList<>(input);dead.add(6,"\tld a, 0");
        var free=AsmOptimizerAutoIncrement.hoistImmediateFills(dead,Map.of());
        if(free.contains("\tpush wa")||!free.contains("\tld a, 255"))throw new AssertionError(free);
        var entry=new ArrayList<>(input);entry.add(0,"\tjr fill");
        if(!AsmOptimizerAutoIncrement.hoistImmediateFills(entry,Map.of()).equals(entry))throw new AssertionError("external entry");
        var shortLoop=new ArrayList<>(input);shortLoop.set(2,"\tld b, 2");
        if(!AsmOptimizerAutoIncrement.hoistImmediateFills(shortLoop,Map.of()).equals(shortLoop))throw new AssertionError("cost gate");
        // Boot RAM-clear loop right after `ld xsp, ...` must NEVER insert push/pop (would clobber the stack!).
        var bootClear=List.of("start:","\tld xsp, 0x6C00","\tld hl, 0x4000","\textz xhl",
                "\tld wa, 0x2C00","start_leer:","\tldb (xhl+), 0","\tdjnz wa, start_leer","\tret");
        if(AsmOptimizerAutoIncrement.hoistImmediateFills(bootClear,Map.of()).stream().anyMatch(s->s.contains("push ")))
            throw new AssertionError("boot RAM clear must not push/pop onto cleared RAM");
        System.out.println("AsmOptimizerImmediateFillsTest: PASS");
    }
}
