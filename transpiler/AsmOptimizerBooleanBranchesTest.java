import java.util.*;
import java.nio.file.*;
public final class AsmOptimizerBooleanBranchesTest {
    private static int checks;
    private static void require(boolean ok,String message) {checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> fixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:",
            "\tcp wa, hl","\tscc LT, a","\tld ra2, a",
            "\tld wa, iy","\tadd wa, de","\tcp wa, hl",
            "\tscc UGT, a","\tld l, a","\tld a, ra2","\tand a, l","\tjr NZ, .Ltrue",
            "\tld (04000h), bc","\tjr .Ldone",".Ltrue:","\tld (04000h), de",
            ".Ldone:","\tld xwa, 0","\tld xhl, 0","\tld xwa2, 0","\tcp wa, 0","\tret"));
    }
    public static void main(String[] args)throws Exception {
        var input=fixture();var output=AsmOptimizerBooleanBranches.run(input);
        require(output.stream().anyMatch(s->s.contains("\tjrl ge,")),"first condition inverted");
        require(output.contains("\tjr ugt, .Ltrue"),"second condition direct and symbol case retained");
        require(AsmOptimizerBooleanBranches.run(output).equals(output),"idempotence");
        for(String hazard:List.of("\tld wa, (04000h)","\tadc wa, de","\tld wa, rwa2",
                ".Lalternate:","\tcall _opaque","\tpush wa")) {
            var blocked=fixture();blocked.set(5,hazard);
            require(AsmOptimizerBooleanBranches.run(blocked).equals(blocked),"barrier "+hazard);
        }
        var live=fixture();live.add(18,"\tld (04004h), ra2");
        require(!AsmOptimizerBooleanBranches.run(live).equals(live),"first boolean preserved when live at join");
        var flags=fixture();flags.add(13,"\tadc bc, 0");
        require(AsmOptimizerBooleanBranches.run(flags).equals(flags),"flags live on false edge");
        var noAbi=fixture();noAbi.remove(0);
        require(AsmOptimizerBooleanBranches.run(noAbi).equals(noAbi),"ABI");
        var alias=fixture();alias.set(8,"\tld ra2, a");
        require(AsmOptimizerBooleanBranches.run(alias).equals(alias),"second boolean aliases first");
        var flagsTrue=fixture();flagsTrue.add(16,"\tscc Z, b");
        require(AsmOptimizerBooleanBranches.run(flagsTrue).equals(flagsTrue),"flags live on true edge");
        var sideEffect=fixture();sideEffect.set(5,"\tld (04004h), wa");
        require(AsmOptimizerBooleanBranches.run(sideEffect).equals(sideEffect),"skipped store");
        var taintedCompare=fixture();taintedCompare.set(7,"\tcp wa, rwa2");
        require(AsmOptimizerBooleanBranches.run(taintedCompare).equals(taintedCompare),"comparison reads boolean alias");
        var overwrite=fixture();overwrite.set(5,"\tld rwa2, iy");
        require(AsmOptimizerBooleanBranches.run(overwrite).equals(overwrite),"first boolean overwritten by word alias");
        var comments=fixture();comments.set(3,comments.get(3)+" ; first boolean");
        require(String.join("\n",AsmOptimizerBooleanBranches.run(comments)).contains("; first boolean"),"comments");
        if(Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("boolean-branches-");
            for(int add:new int[]{10,30}) {
            var prepared=fixture();prepared.addAll(2,List.of("\tld hl, 100","\tld iy, 80","\tld de, "+add));
            byte[] before=AsmOptimizerOldIndexTest.assemble(dir,"before"+add,prepared);
            byte[] after=AsmOptimizerOldIndexTest.assemble(dir,"after"+add,AsmOptimizerBooleanBranches.run(prepared));
            for(int value:new int[]{0,1,127,255,256,32767,32768,65535})for(int seed=0;seed<32;seed++) {
                var a=AsmOptimizerAddressSchedulingTest.execute(before,value,seed);
                var b=AsmOptimizerAddressSchedulingTest.execute(after,value,seed);
                require(a.state().equals(b.state()),"assembled full live state");
            }
            }
            System.out.println("Boolean branches assembled: PASS (1024 executions; "+dir+")");
        }
        setConditionChecks(args);
        System.out.println("AsmOptimizerBooleanBranchesTest: PASS ("+checks+" checks)");
    }
    private static List<String> setFixture(String cc,String test,String branch) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:",
            "\tcp wa, 1000","\tscc "+cc+", a","\tld rc1, a","\tld (04000h), a",test,"\tjr "+branch+", .Ltrue",
            "\tld (04002h), bc","\tjr .Ldone",".Ltrue:","\tld (04002h), de",
            ".Ldone:","\tld xwa, 0","\tld xhl, 0","\tcp wa, 0","\tret"));
    }
    private static void setConditionChecks(String[] args) throws Exception {
        var input=setFixture("ULT","\tor a, a","NZ");
        var output=AsmOptimizerBooleanBranches.branchOnSetCondition(input);
        require(output.contains("\tjr ult, .Ltrue")&&output.stream().noneMatch(s->s.strip().equals("or a, a")),"set condition branch");
        require(AsmOptimizerBooleanBranches.branchOnSetCondition(output).equals(output),"set condition idempotence");
        require(AsmOptimizerBooleanBranches.branchOnSetCondition(setFixture("LT","\tcp a, 0","Z")).contains("\tjr ge, .Ltrue"),"inverted test");
        for(String hazard:List.of("\tld a, 5","\tinc 1, a",".Lmid:","\tld wa, bc")) {
            var blocked=setFixture("Z","\tor a, a","NZ");blocked.add(5,hazard);
            require(AsmOptimizerBooleanBranches.branchOnSetCondition(blocked).equals(blocked),"set condition barrier "+hazard);
        }
        var flagsLive=setFixture("Z","\tor a, a","NZ");flagsLive.add(8,"\tadc bc, 0");
        require(AsmOptimizerBooleanBranches.branchOnSetCondition(flagsLive).equals(flagsLive),"flags live after test");
        var otherRegister=setFixture("Z","\tor b, b","NZ");
        require(AsmOptimizerBooleanBranches.branchOnSetCondition(otherRegister).equals(otherRegister),"test of another register");
        if(!Arrays.asList(args).contains("--assemble"))return;
        Path dir=Files.createTempDirectory("set-condition-branches-");int executions=0,variant=0;
        for(String cc:List.of("Z","NZ","C","NC","LT","GE","LE","GT","UGT","ULE","MI","PL","OV","NOV"))
            for(String test:List.of("\tor a, a","\tand a, a","\tcp a, 0"))
                for(String branch:List.of("NZ","Z")) {
                    var prepared=setFixture(cc,test,branch);
                    var changed=AsmOptimizerBooleanBranches.branchOnSetCondition(prepared);
                    require(!changed.equals(prepared),"admitted "+cc+test+branch);
                    byte[] before=AsmOptimizerOldIndexTest.assemble(dir,"sb"+variant,prepared);
                    byte[] after=AsmOptimizerOldIndexTest.assemble(dir,"sa"+variant,changed);variant++;
                    for(int value:new int[]{0,1,999,1000,1001,32767,32768,65535,0x7fff03e8})for(int seed=0;seed<4;seed++) {
                        var a=AsmOptimizerAddressSchedulingTest.execute(before,value,seed);
                        var b=AsmOptimizerAddressSchedulingTest.execute(after,value,seed);
                        require(a.state().equals(b.state()),"set condition assembled state "+cc+test+branch+" "+value);
                        executions+=2;
                    }
                }
        System.out.println("Set-condition branches assembled: PASS ("+executions+" executions; "+dir+")");
    }
}