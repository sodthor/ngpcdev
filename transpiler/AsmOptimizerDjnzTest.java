import java.util.*;
public final class AsmOptimizerDjnzTest {
    public static void main(String[] args) {
        for(String decrement:List.of("dec 1, b","sub b, 1")) {
            var input=List.of("_loop:","\t"+decrement,"\tjr nz, _loop","\tpop sr","\tret");
            var out=AsmOptimizerCountedLoops.fold(input);
            if(!out.equals(List.of("_loop:","\tdjnz b, _loop","\tpop sr","\tret")))throw new AssertionError(out);
            if(!AsmOptimizerCountedLoops.fold(out).equals(out))throw new AssertionError("idempotence");
            var live=new ArrayList<>(input);live.set(3,"\tpush sr");
            if(!AsmOptimizerCountedLoops.fold(live).equals(live))throw new AssertionError("live exit flags");
            var back=new ArrayList<>(input);back.add(1,"\tadc a, 0");
            if(!AsmOptimizerCountedLoops.fold(back).equals(back))throw new AssertionError("live loop flags");
            var far=new ArrayList<>(input);for(int i=0;i<150;i++)far.add(1,"\tnop");
            if(!AsmOptimizerCountedLoops.fold(far).equals(far))throw new AssertionError("range");
            var label=new ArrayList<>(input);label.add(2,".Lbranch:");
            if(!AsmOptimizerCountedLoops.fold(label).equals(label))throw new AssertionError("branch entry label");
        }
        var cc900=List.of("\tmodule test", "f_code section code large align=1,1", "\tpublic _f",
            "_f:", "L1:", "\tdec\t1,b", "\tj\tnz,L1", "\tcp\ta,0", "\tret");
        var ccOut=AsmOptimizerCc900.transform(cc900,Set.of("foldCountedLoops"),false).lines();
        if(ccOut.stream().noneMatch(s->s.startsWith("\tdjnz\tB,L1")))throw new AssertionError(ccOut);
        var byteKill=List.of("om_s:","\tand a, 31","\tdec 1, c","\tjr nz, om_s",
                "\tincb 1, (ov_cy)","\tret");
        if(!AsmOptimizerCountedLoops.fold(byteKill).contains("\tdjnz c, om_s"))
            throw new AssertionError("INC byte kills DEC-produced flags");
        var carryLive=new ArrayList<>(byteKill);carryLive.set(2,"\tsub c, 1");
        if(!AsmOptimizerCountedLoops.fold(carryLive).equals(carryLive))
            throw new AssertionError("INC byte does not kill SUB carry");
        System.out.println("AsmOptimizerDjnzTest: PASS");
    }
}
