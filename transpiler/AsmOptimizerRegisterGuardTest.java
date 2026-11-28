import java.util.*;
import java.nio.file.*;
public final class AsmOptimizerRegisterGuardTest {
    private static int checks;
    private static void require(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> fixture(int mode) {
        var s=new ArrayList<>(AsmOptimizerGuardedAddressTest.fixture(mode));
        int ret=s.indexOf("\tadd xsp, 8");
        s.addAll(ret,List.of("\tld xbc, 0","\tld xde, 0","\tld xix, 0","\tld xiy, 0","\tld xiz, 0"));
        return s;
    }
    public static void main(String[] args)throws Exception {
        String old=System.getProperty("ngpc.registerGuardedAddressReuse");
        System.setProperty("ngpc.registerGuardedAddressReuse","true");
        try {
            var input=fixture(0);var out=AsmOptimizerAddressReuse.guardedRegisterReuse(input);
            var helper=new ArrayList<>(List.of("_helper:","\tpush xix","\tld xwa, 0","\tpop xix","\tret"));
            require(AsmOptimizerAddressReuse.calleeDoesNotObserve(helper,"_helper",AsmPatterns.registerBytes("xix"),new HashSet<>()),
                "mirrored save without body observation");
            for(String hazard:List.of("\tld xwa, xix","\tld wa, qix","\tld wa, (xsp+0)","\tcall _unknown","\tldf 1")) {
                var observed=new ArrayList<>(helper);observed.add(2,hazard);
                require(!AsmOptimizerAddressReuse.calleeDoesNotObserve(observed,"_helper",AsmPatterns.registerBytes("xix"),new HashSet<>()),
                    "callee observes or opaque effect "+hazard);
            }
            var nested=new ArrayList<>(helper);nested.add(2,"\tcall _nested");
            nested.addAll(List.of("_nested:","\tld wa, 0","\tret"));
            require(AsmOptimizerAddressReuse.calleeDoesNotObserve(nested,"_helper",AsmPatterns.registerBytes("xix"),new HashSet<>()),
                "known nested nonobserving callee");
            require(!input.equals(out),"register cache matched");
            require(out.contains("\tadd xsp, -8"),"frame unchanged");
            require(out.stream().noneMatch(s->s.contains("guarded address cache")),"no stack cache");
            require(AsmOptimizerAddressReuse.guardedRegisterReuse(out).equals(out),"idempotent");
            var call=fixture(0);call.add(call.indexOf(".Ljoin:"),"\tcall _opaque");
            require(AsmOptimizerAddressReuse.guardedRegisterReuse(call).equals(call),"unknown call barrier");
            var bank=fixture(0);bank.add(bank.indexOf(".Ljoin:"),"\tldf 1");
            require(AsmOptimizerAddressReuse.guardedRegisterReuse(bank).equals(bank),"bank change barrier");
            var noAbi=fixture(0);noAbi.remove(0);
            require(AsmOptimizerAddressReuse.guardedRegisterReuse(noAbi).equals(noAbi),"ABI required");
            var flags=fixture(0);flags.add(flags.lastIndexOf("\tadd xhl, xwa")+1,"\tscc Z, b");
            require(AsmOptimizerAddressReuse.guardedRegisterReuse(flags).equals(flags),"live result flags");
            var live=fixture(0);live.add(live.lastIndexOf("\tadd xhl, xwa")+1,"\tld (04004h), xwa");
            require(AsmOptimizerAddressReuse.guardedRegisterReuse(live).equals(live),"live scaled scratch");
            String oldBorrow=System.getProperty("ngpc.borrowGuardedAddressHomes");
            System.setProperty("ngpc.borrowGuardedAddressHomes","true");
            try {
                var raw=AsmOptimizerGuardedAddressTest.fixture(0);
                var borrowed=AsmOptimizerAddressReuse.guardedRegisterReuse(raw);
                require(borrowed.stream().anyMatch(s->s.contains("borrowed guarded address homes")),"borrowed homes matched");
                require(borrowed.contains("\tadd xsp, -8"),"borrowed frame unchanged");
                require(AsmOptimizerAddressReuse.guardedRegisterReuse(borrowed).equals(borrowed),"borrowed idempotence");
                var callerFlags=AsmOptimizerGuardedAddressTest.fixture(0);
                callerFlags.set(callerFlags.indexOf("\tcp wa, 0"),"\tadc wa, 0");
                require(AsmOptimizerAddressReuse.guardedRegisterReuse(callerFlags).equals(callerFlags),"borrowed return flags barrier");
                if(Arrays.asList(args).contains("--assemble")) {
                    Path dir=Files.createTempDirectory("borrowed-register-guard-");
                    for(int mode=0;mode<3;mode++) {
                        var original=AsmOptimizerGuardedAddressTest.fixture(mode);
                        var changed=AsmOptimizerAddressReuse.guardedRegisterReuse(original);
                        require(changed.stream().anyMatch(s->s.contains("borrowed guarded address homes")),"all borrowed modes match");
                        byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"before"+mode,original);
                        byte[] b=AsmOptimizerOldIndexTest.assemble(dir,"after"+mode,changed);
                        for(int seed=0;seed<32;seed++) {
                            var x=AsmOptimizerBytePackingTest.execute(a,seed);var y=AsmOptimizerBytePackingTest.execute(b,seed);
                            require(x.state().equals(y.state()),"borrowed full state");
                            require(x.writes().equals(y.writes()),"borrowed device writes");
                        }
                    }
                    System.out.println("Borrowed register guard: PASS (192 executions; "+dir+")");
                }
            } finally {
                if(oldBorrow==null)System.clearProperty("ngpc.borrowGuardedAddressHomes");
                else System.setProperty("ngpc.borrowGuardedAddressHomes",oldBorrow);
            }
            if(Arrays.asList(args).contains("--assemble")) {
                Path dir=Files.createTempDirectory("register-address-guard-");
                for(int mode=0;mode<3;mode++) {
                    var raw=fixture(mode);var after=AsmOptimizerAddressReuse.guardedRegisterReuse(raw);
                    byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"before"+mode,raw);
                    byte[] b=AsmOptimizerOldIndexTest.assemble(dir,"after"+mode,after);
                    for(int seed=0;seed<32;seed++) {
                        var x=AsmOptimizerBytePackingTest.execute(a,seed);var y=AsmOptimizerBytePackingTest.execute(b,seed);
                        require(x.state().equals(y.state()),"full state");require(x.writes().equals(y.writes()),"device writes");
                    }
                }
                System.out.println("Register address guard: PASS (192 executions; "+dir+")");
            }
            System.out.println("AsmOptimizerRegisterGuardTest: PASS ("+checks+" checks)");
        } finally {if(old==null)System.clearProperty("ngpc.registerGuardedAddressReuse");else System.setProperty("ngpc.registerGuardedAddressReuse",old);}
    }
}