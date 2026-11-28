import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerPointerReloadTest {
    private static int checks;
    private static void require(boolean ok,String message) { checks++;if(!ok)throw new AssertionError(message); }
    private static List<String> fixture(String pointer) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:","\tadd xsp, -32",
            "\tld "+pointer+", 08800h","\tld (xsp+8), "+pointer,
            "\tld wa, 4660","\tld "+pointer+", (xsp+8)","\tld ("+pointer+"), wa",
            "\tld wa, 22136","\tld "+pointer+", (xsp+8)","\tld ("+pointer+"+2), wa",
            "\tld "+pointer+", 0","\tld xiz, 0","\tld (xsp+8), xiz","\tadd xsp, 32","\tret"));
    }
    public static void main(String[] args) throws Exception {
        String old=System.getProperty("ngpc.availablePointerReloads");System.setProperty("ngpc.availablePointerReloads","true");
        try {
            for(String pointer:List.of("xhl","xbc","xix")) {
                var input=fixture(pointer);var output=AsmPatterns.eliminateAvailablePointerReloads(input);
                require(output.size()==input.size()-2,"two loads removed");
                require(AsmPatterns.eliminateAvailablePointerReloads(output).equals(output),"idempotence");
                for(String hazard:List.of("\tsla 1, "+pointer,"\tsrl 1, "+pointer,"\tsra 1, "+pointer,
                        "\tsla 1, "+pointer.substring(1),"\tscc Z, "+pointer.substring(1))) {
                    var shifted=fixture(pointer);shifted.add(5,hazard);
                    var retained=AsmPatterns.eliminateAvailablePointerReloads(shifted);
                    require(retained.contains("\tld "+pointer+", (xsp+8)"),"second-operand write invalidates pointer: "+hazard);
                }
                for(String hazard:List.of("\tld "+pointer.substring(1)+", 1","\tinc 1, "+pointer,
                        "\tld (xsp+10), wa",".Lentry:","\tcall _opaque","\tpush xiz","\tld sr, 0","\tld a, ("+pointer+"+)")) {
                    var blocked=fixture(pointer);blocked.add(5,hazard);
                    var retained=AsmPatterns.eliminateAvailablePointerReloads(blocked);
                    require(retained.contains("\tld "+pointer+", (xsp+8)"),"hazard "+hazard);
                }
                if(Arrays.asList(args).contains("--assemble")) {
                    Path dir=Files.createTempDirectory("pointer-reloads-");
                    byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"raw",input),b=AsmOptimizerOldIndexTest.assemble(dir,"opt",output);
                    for(int seed=0;seed<128;seed++) {
                        var x=AsmOptimizerOldIndexTest.execute(a,seed);var y=AsmOptimizerOldIndexTest.execute(b,seed);
                        require(x.state().equals(y.state()),"full state");require(x.writes().equals(y.writes()),"device width/order");
                        require(y.cycles()<x.cycles(),"cheaper");
                    }
                    for(String hazard:List.of("\tsla 1, "+pointer,"\tsrl 1, "+pointer,"\tsra 1, "+pointer,
                            "\tsla 1, "+pointer.substring(1),"\tscc Z, "+pointer.substring(1))) {
                        var changed=fixture(pointer);changed.add(5,hazard);
                        byte[] raw=AsmOptimizerOldIndexTest.assemble(dir,"hazardRaw",changed);
                        byte[] opt=AsmOptimizerOldIndexTest.assemble(dir,"hazardOpt",AsmPatterns.eliminateAvailablePointerReloads(changed));
                        for(int seed=0;seed<32;seed++) {
                            var x=AsmOptimizerOldIndexTest.execute(raw,seed);var y=AsmOptimizerOldIndexTest.execute(opt,seed);
                            require(x.state().equals(y.state()),"shift/condition destination full state");
                            require(x.writes().equals(y.writes()),"shift/condition destination device trace");
                        }
                    }
                }
            }
        } finally {if(old==null)System.clearProperty("ngpc.availablePointerReloads");else System.setProperty("ngpc.availablePointerReloads",old);}
        System.out.println("AsmOptimizerPointerReloadTest: PASS ("+checks+" checks)");
    }
}