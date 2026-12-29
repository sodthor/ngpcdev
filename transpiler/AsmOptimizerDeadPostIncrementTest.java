import java.util.*;

public final class AsmOptimizerDeadPostIncrementTest {
    private static void check(boolean ok,Object message) {
        if(!ok)throw new AssertionError(message);
    }
    public static void main(String[] args) {
        for(String ptr:List.of("xwa","xbc","xde","xhl","xix","xiy","xiz")) {
            String dst=ptr.equals("xwa")?"b":"a";
            for(String op:List.of("ld","and","or","xor","cp","add","sub")) {
                var in=List.of("\t"+op+" "+dst+", ("+ptr+"+) ; keep","\tld "+ptr+", 0","\tret");
                var out=AsmOptimizerAutoIncrement.removeDeadPostIncrements(in,Map.of());
                check(out.get(0).equals(in.get(0).replace("+)",")")),out);
                check(AsmOptimizerAutoIncrement.removeDeadPostIncrements(out,Map.of()).equals(out),"idempotence");
                var live=List.of(in.get(0),"\tpush "+ptr,"\tret");
                check(AsmOptimizerAutoIncrement.removeDeadPostIncrements(live,Map.of()).equals(live),live);
            }
        }
        var partial=List.of("\tand a, (xhl+)","\tld hl, 0x9000","\textz xhl","\tret");
        check(AsmOptimizerAutoIncrement.removeDeadPostIncrements(partial,Map.of()).get(0).equals("\tand a, (xhl)"),partial);
        for(var hazard:List.of(
                List.of("\tld hl, (xhl+)","\tld xhl, 0","\tret"),
                List.of("\tand a, (xhl+)","\tjr z, live","\tld xhl, 0","\tret","live:","\tpush xhl","\tret"),
                List.of("\tand a, (xhl+)","\tld hl, 0","\tpush xhl","\tret"),
                List.of("\tand a, (xhl+)","\tcall opaque","\tld xhl, 0","\tret"))) {
            check(AsmOptimizerAutoIncrement.removeDeadPostIncrements(hazard,Map.of()).equals(hazard),hazard);
        }
        System.out.println("AsmOptimizerDeadPostIncrementTest: PASS");
    }
}
