import java.util.*;

/** Focused bridge/CFG regressions; ROM and instruction execution checks are separate. */
public final class AsmOptimizerCc900PassesTest {
    private static List<String> fixture(String body) {
        return new ArrayList<>(Arrays.asList(("f_code section code large align=1,1\n_f:\n"+body).split("\n")));
    }
    private static String run(String body,String pass) {
        return String.join("\n",AsmOptimizerCc900.transform(fixture(body),Set.of(pass),false).lines());
    }
    private static void check(boolean b,String message) {if(!b)throw new AssertionError(message);}
    public static void main(String[] args) {
        String same="\tcp\tIX,0\n\tj\tge,L1\n\tld\tH,1\nL1:\n\tj\tge,L2\n\tneg\tWA\nL2:\n\tret\n";
        check(run(same,"threadCc900FlagEdges").contains("\tcp\tIX,0\n\tj\tge,L2\n\tld\tH,1"),"same-condition thread");
        String opposite="\tcp\tA,0\n\tj\tne,L1\n\tret\nL1:\n\tj\teq,L2\n\tdec\t1,A\nL2:\n\tret\n";
        String result=run(opposite,"threadCc900FlagEdges");
        check(result.contains("LB_cc900_thread_"),"opposite condition gets edge-specific label");
        check(result.contains("\tj\tz,L2"),"other predecessors keep their branch");
        check(!run(opposite.replace("L1:\n","L1:\n\tcp\tA,1\n"),"threadCc900FlagEdges").contains("LB_cc900_thread_"),"flag definition blocks threading");
        String tail="\tld\tL,7\n\tj\t_Other\n";
        var t=AsmOptimizerCc900.transform(fixture(tail),Set.of(),false);
        check(t.translatedFunctions()==1&&String.join("\n",t.lines()).contains("\tj\t_Other"),"terminal direct tail jump roundtrip");
        String liveTail=String.join("\n",AsmOptimizerCc900.transform(fixture("\tld\tL,7\n\tld\tXWA,123\n\tj\t_Other\n"),AsmOptimizerCc900.DEFAULT_PASSES,false).lines());
        check(liveTail.contains("\tld\tL,7")&&liveTail.contains("\tld\tXWA,123")&&liveTail.contains("\tj\t_Other"),"unknown tail callee keeps argument/return lanes live");
        check(AsmOptimizerCc900.transform(fixture("\tj\teq,_Other\n\tret\n"),Set.of(),false).opaque().containsKey("_f"),"conditional tail remains opaque");
        check(AsmOptimizerCc900.transform(fixture("\tj\tXIX+WA\n"),Set.of(),false).opaque().containsKey("_f"),"computed jump stays opaque");
        String address="\tld\tA,IZL\n\textz\tWA\n\tmuls\tXWA,10\n\tlda\tXBC,_table\n\tlda\tXBC,XBC+WA\n";
        String use="\tld\tE,(XBC)\n";
        String body=address+use+address+use+"\tld\tXWA,0\n\tcp\tE,0\n\tret\n";
        result=run(body,"reuseCc900IndexedAddresses");
        check(result.indexOf("\tmuls") == result.lastIndexOf("\tmuls"),"retained indexed address");
        String otherRegs=body.replace("A,IZL","C,IZL").replace("extz\tWA","extz\tBC")
            .replace("muls\tXWA","muls\tXBC").replace("lda\tXBC,_table","lda\tXDE,_table")
            .replace("lda\tXBC,XBC+WA","lda\tXDE,XDE+BC").replace("E,(XBC)","L,(XDE)")
            .replace("XWA,0","XBC,0").replace("cp\tE,0","cp\tL,0");
        check(run(otherRegs,"reuseCc900IndexedAddresses").split("muls",-1).length==2,"register-agnostic address reuse");
        check(run(body.replace("A,IZL","W,IZL"),"reuseCc900IndexedAddresses").split("muls",-1).length==3,"high-byte load is not a zero-extended index");
        check(run(body.replace("A,IZL","WA,IX").replace("extz\tWA","extz\tXWA"),"reuseCc900IndexedAddresses").split("muls",-1).length==2,"word register index reuse");
        check(run(body.replace("muls\tXWA,10","sll\t3,WA"),"reuseCc900IndexedAddresses").split("sll",-1).length==2,"shift-scaled index reuse");
        String opaque="f_const section romdata large align=2,2\nS1:\n\tdw\t1\nf_code section code large align=1,1\n";
        check(run(address+use+opaque+address+use+"\tld\tXWA,0\n\tcp\tE,0\n\tret\n","reuseCc900IndexedAddresses").split("muls",-1).length==3,"verbatim block blocks CSE");
        check(run(address+use+"\tld\tIZL,1\n"+address+use+"\tret\n","reuseCc900IndexedAddresses").split("muls",-1).length==3,"index write invalidates address");
        check(run(address+use+"\tcal\t_Other\n"+address+use+"\tret\n","reuseCc900IndexedAddresses").split("muls",-1).length==3,"call invalidates address");
        String baseLoop="\tld\tL,0\nL1:\n\tld\tC,L\n\textz\tBC\n\tlda\tXDE,_table\n\tld\tA,(XDE+BC)\n\tcp\tA,0\n\tj\tz,L2\n\tinc\t1,A\nL2:\n\tinc\t1,L\n\tj\tnz,L1\n\tret\n";
        check(run(baseLoop,"reuseCc900IndexedAddresses").contains("\tlda\tXDE,_table\nL1:"),"symbolic base hoisted across local CFG");
        check(!run(baseLoop.replace("\tld\tC,L","\tcal\t_Other\n\tld\tC,L"),"reuseCc900IndexedAddresses").contains("\tlda\tXDE,_table\nL1:"),"call blocks base hoisting");
        String loop="\tld\tIZL,0\nL1:\n"+address+use+"\tld\tXWA,0\n\tinc\t1,IZL\n\tcp\tIZL,8\n\tj\tult,L1\n\tld\tXIX,0\n\tld\tXIY,0\n\tret\n";
        result=run(loop,"strengthReduceCc900IndexedLoops");
        check(!result.contains("\tmuls"),"bounded pointer recurrence");
        check(run(loop.replace("IZL,8","IZL,256"),"strengthReduceCc900IndexedLoops").contains("\tmuls"),"byte wrap rejected");
        check(run(loop.replace("XWA,10","XWA,5000"),"strengthReduceCc900IndexedLoops").contains("\tmuls"),"signed word overflow rejected");
        check(AsmOptimizerCc900.DEFAULT_PASSES.contains("foldAutoUpdateMemory"),"auto-update default");
        System.out.println("AsmOptimizerCc900PassesTest: PASS");
    }
}
