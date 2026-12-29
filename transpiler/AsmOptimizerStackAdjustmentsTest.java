import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;

/** Compact SP forms: exact stack arithmetic, flag barriers, width/range limits. */
public final class AsmOptimizerStackAdjustmentsTest {
    private static int checks;
    private static void check(boolean ok,String message) { checks++;if(!ok)throw new AssertionError(message); }
    private static List<String> body(String... instructions) {
        var out=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.STACK_POINTER_ABI,"_probe:",AsmPatterns.VOID_SCRATCH_ABI));
        for(String s:instructions)out.add(s.endsWith(":")?s:"\t"+s);
        return out;
    }
    private static List<String> select(List<String> input) {
        var out=AsmPatterns.selectCompactStackAdjustments(input);
        check(AsmPatterns.selectCompactStackAdjustments(out).equals(out),"idempotence");
        return out;
    }
    public static void main(String[] args) throws Exception {
        for(int delta:new int[]{-32768,-128,-10,-8,-1,1,8,10,127,128,32767}) {
            var input=delta==-32768?body("ld xsp, 65536","add xsp, "+delta,"cp bc, 0","ret")
                :body("add xsp, "+delta,"cp bc, 0","ret");
            var out=select(input);
            String expected=Math.abs(delta)<=8?(delta>0?"inc ":"dec ")+Math.abs(delta)+", xsp"
                :"lda xsp, xsp"+(delta>0?"+":"")+delta;
            check(out.contains("\t"+expected),"selection "+delta);
        }
        for(String insn:List.of("add xsp, 10","sub xsp, 10","add xsp, 2")) {
            for(String use:List.of("jr z, .Lbb_exit","scc c, a","adc wa, bc","push sr")) {
                var input=body(insn,use,".Lbb_exit:","ret");
                check(select(input).equals(input),"live flags "+insn+" / "+use);
            }
        }
        for(String insn:List.of("add sp, 10","add xsp, 32768","add xsp, -32769","add xsp, 4294967296",
                "add xsp, xwa","add xsp, _symbol","add xsp, 0")) {
            var input=body(insn,"cp bc, 0","ret");check(select(input).equals(input),"unsupported "+insn);
        }
        check(select(body("add xsp, 0fffffff6h","cp bc, 0","ret")).contains("\tlda xsp, xsp-10"),"unsigned negative delta");
        check(select(body("sub xsp, -10","cp bc, 0","ret")).contains("\tlda xsp, xsp+10"),"SUB negative immediate");
        check(select(body("lda xsp, (xsp-8)","scc z, a","ret")).contains("\tdec 8, xsp"),"neutral LDA with live flags");
        check(select(body("inc 8, xsp","inc 2, xsp","ret")).contains("\tlda xsp, xsp+10"),"merge INC pair");
        check(select(body("dec 8, xsp","dec 2, xsp","ret")).contains("\tlda xsp, xsp-10"),"merge DEC pair");
        var barrier=body("inc 8, xsp",".Lbb_join:","inc 2, xsp","ret");
        check(select(barrier).equals(barrier),"label blocks merge");
        var unknown=body("add xsp, 10","ret");check(select(unknown).equals(unknown),"unknown return flag ABI");
        var noBank=body("add xsp, 10","cp bc, 0","ret");noBank.remove(0);
        check(select(noBank).equals(noBank),"bank ABI required");
        var noRange=body("add xsp, 10","cp bc, 0","ret");noRange.remove(1);
        check(select(noRange).contains("\tinc 8, xsp"),"unknown stack uses 32-bit INC fallback");
        var unknownLda=body("lda xsp, xsp-8","scc z, a","ret");unknownLda.remove(1);
        check(select(unknownLda).equals(unknownLda),"unknown high SP byte prevents LDA to DEC");
        check(AsmOptimizer.stripExplanatoryComments(body("ret")).contains(AsmPatterns.STACK_POINTER_ABI),"stack ABI survives comment stripping");
        String oldSwitch=System.getProperty("ngpc.compactStackAdjustments");
        try {
            System.setProperty("ngpc.compactStackAdjustments","false");
            var disabled=body("add xsp, 10","cp bc, 0","ret");
            check(select(disabled).equals(disabled),"property disables selection");
        } finally {
            if(oldSwitch==null)System.clearProperty("ngpc.compactStackAdjustments");
            else System.setProperty("ngpc.compactStackAdjustments",oldSwitch);
        }
        var join=body("cp bc, 0","jr z, .Lbb_high","ld xsp, 06b00h","jr .Lbb_join",
            ".Lbb_high:","ld xsp, 0ab006b00h",".Lbb_join:","add xsp, 20","cp de, 0","ret");
        check(select(join).contains("\tadd xsp, 20"),"noncanonical predecessor blocks LDA at join");
        join.set(join.indexOf("\tld xsp, 0ab006b00h"),"\tld xsp, 06b04h");
        check(select(join).contains("\tlda xsp, xsp+20"),"canonical predecessors allow LDA at join");
        var changingLoop=body("ld xsp, 06b00h",".Lbb_loop:","add xsp, 2","cp bc, 0","jr nz, .Lbb_loop",
            "add xsp, 20","cp de, 0","ret");
        check(select(changingLoop).contains("\tadd xsp, 20"),"unbounded stack loop invalidates range proof");
        var indirect=body("add xsp, 20","cp bc, 0","jp xwa");
        check(select(indirect).contains("\tadd xsp, 20"),"unresolved indirect jump invalidates CFG ranges");
        var qualified=body("add xsp, 20","cp bc, 0","jp _probe.Lbb_unknown");
        check(select(qualified).contains("\tadd xsp, 20"),"unresolved qualified local jump invalidates ranges");
        var spCounter=body(".Lbb_loop:","djnz sp, .Lbb_loop","add xsp, -20","cp bc, 0","ret");
        check(select(spCounter).contains("\tadd xsp, -20"),"SP counter invalidates ranges");
        var noCEntry=body("add xsp, 20","cp bc, 0","ret");noCEntry.remove(AsmPatterns.VOID_SCRATCH_ABI);
        check(select(noCEntry).equals(noCEntry),"entry contract requires a C function ABI declaration");
        var caller=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.STACK_POINTER_ABI,"_callee:",AsmPatterns.VOID_SCRATCH_ABI,"\tadd xsp, -10","\tadd xsp, 10","\tret",
            "_caller:",AsmPatterns.VOID_SCRATCH_ABI,"\tcall _callee","\tcp bc, 0","\tret"));
        check(select(caller).contains("\tlda xsp, xsp+10"),"return flags killed by known caller");
        caller.add(1,AsmPatterns.PARTIAL_MODULE_MARKER);
        check(select(caller).contains("\tadd xsp, 10"),"partial module cannot prove all callers");
        var callerBit=List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.STACK_POINTER_ABI,
            "_callee:",AsmPatterns.VOID_SCRATCH_ABI,"\tadd xsp, -160","\tadd xsp, 160","\tret",
            "_caller:",AsmPatterns.VOID_SCRATCH_ABI,"\tcall _callee","\tbit 4, a","\tjr Z, .Lalt","\tcp xde, 10","\tret",
            ".Lalt:","\tand xwa, 040h","\tret");
        check(select(callerBit).contains("\tlda xsp, xsp+160"),"return flags killed across bit + jr Z branches");
        var callerLiveCarry=List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.STACK_POINTER_ABI,
            "_callee:",AsmPatterns.VOID_SCRATCH_ABI,"\tadd xsp, -160","\tadd xsp, 160","\tret",
            "_caller:",AsmPatterns.VOID_SCRATCH_ABI,"\tcall _callee","\tbit 4, a","\tjr C, .Lalt","\tcp xde, 10","\tret",
            ".Lalt:","\tand xwa, 040h","\tret");
        check(select(callerLiveCarry).contains("\tadd xsp, 160"),"bit does not kill C read by jr C");
        var passThrough=List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.STACK_POINTER_ABI,
            "_main:",AsmPatterns.VOID_SCRATCH_ABI,"\tadd xsp, 2","\tpushw 0","\tcall _neutral","\tinc 2, xsp","\tcall _kills","\tret",
            "_neutral:",AsmPatterns.VOID_SCRATCH_ABI,"\tld wa, (xsp+4)","\tld (083e0h), wa","\tret",
            "_kills:",AsmPatterns.VOID_SCRATCH_ABI,"\tsla 2, wa","\tret");
        check(select(passThrough).contains("\tinc 2, xsp")&&!select(passThrough).contains("\tadd xsp, 2"),
            "flag-preserving callee passes through to subsequent flag kill");
        var readsFlagCallee=List.of(AsmPatterns.BANK_ZERO_ABI,AsmPatterns.STACK_POINTER_ABI,
            "_main:",AsmPatterns.VOID_SCRATCH_ABI,"\tadd xsp, 2","\tcall _reads","\tcall _kills","\tret",
            "_reads:",AsmPatterns.VOID_SCRATCH_ABI,"\tjr C, .Lr","\tret",".Lr:","\tret",
            "_kills:",AsmPatterns.VOID_SCRATCH_ABI,"\tcp wa, 0","\tret");
        check(select(readsFlagCallee).contains("\tadd xsp, 2"),"callee reading flags blocks pass-through");
        var pipeline=AsmOptimizer.runPasses(body("add xsp, -10","cp bc, 0","ret"),false,Set.of("selectCompactStackAdjustments"));
        check(pipeline.contains("\tlda xsp, xsp-10"),"pipeline dispatch");
        if(Arrays.asList(args).contains("--assemble"))assembled();
        System.out.println("AsmOptimizerStackAdjustmentsTest: PASS ("+checks+" checks)");
    }
    private static void assembled() throws Exception {
        Method assemble=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("assemble",Path.class,String.class,List.class);
        Method execute=AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("execute",byte[].class,int.class,int.class,int.class);
        assemble.setAccessible(true);execute.setAccessible(true);
        Path dir=Files.createTempDirectory("compact-stack-");int runs=0;
        for(int delta:new int[]{-32768,-128,-10,-8,-1,1,8,10,127,128,32767})
            for(long initial:new long[]{0,1,0x6b00,0x00ffffffL,0xab006b00L,0x7fffffffL,0x80000000L,0xffffffffL}) {
                var input=body("ld xsp, "+initial,"add xsp, "+delta,"ld xwa, xsp","cp bc, 0","ld xsp, 06b00h","ret");
                var changed=select(input);
                byte[] old=(byte[])assemble.invoke(null,dir,"old",input),newer=(byte[])assemble.invoke(null,dir,"new",changed);
                check(newer.length<=old.length,"stack encoding never grows");
                if(!changed.equals(input))check(newer.length<old.length,"selected stack encoding shrinks");
                Method state=null,cycles=null;
                for(int seed=0;seed<16;seed++) {
                    Object a=execute.invoke(null,old,seed,6,0x4008),b=execute.invoke(null,newer,seed,6,0x4008);
                    if(state==null){state=a.getClass().getDeclaredMethod("state");state.setAccessible(true);cycles=a.getClass().getDeclaredMethod("cycles");cycles.setAccessible(true);}
                    check(state.invoke(a).equals(state.invoke(b)),"state/flags delta="+delta+" initial="+initial);
                    check((long)cycles.invoke(b)<=(long)cycles.invoke(a),"modeled timing does not regress");runs+=2;
                }
            }
        for(List<String> adjustment:List.of(List.of("lda xsp, xsp+8"),List.of("lda xsp, xsp-8"),
                List.of("inc 8, xsp","inc 2, xsp"),List.of("dec 8, xsp","dec 2, xsp"),
                List.of("lda xsp, xsp+2","dec 1, xsp"),List.of("lda xsp, xsp+2","inc 1, xsp"),
                List.of("lda xsp, xsp+2","lda xsp, xsp+2"),List.of("lda xsp, xsp+0","inc 8, xsp")))
            for(long initial:new long[]{0,0x6b00,0x00fffffeL,0xab006b00L}) {
                var input=body("ld xsp, "+initial);for(String insn:adjustment)input.add("\t"+insn);
                input.addAll(List.of("\tld xwa, xsp","\tld xsp, 06b00h","\tret"));
                var changed=select(input);
                byte[] old=(byte[])assemble.invoke(null,dir,"old",input),newer=(byte[])assemble.invoke(null,dir,"new",changed);
                check(newer.length<=old.length,"neutral stack sequence never grows");
                Method state=null;
                for(int seed=0;seed<8;seed++) {
                    Object a=execute.invoke(null,old,seed,6,0x4008),b=execute.invoke(null,newer,seed,6,0x4008);
                    if(state==null){state=a.getClass().getDeclaredMethod("state");state.setAccessible(true);}
                    check(state.invoke(a).equals(state.invoke(b)),"neutral sequence state/flags "+adjustment+" / "+initial);
                    runs+=2;
                }
            }
        System.out.println("Compact stack assembled: PASS ("+runs+" executions)");
    }
}
