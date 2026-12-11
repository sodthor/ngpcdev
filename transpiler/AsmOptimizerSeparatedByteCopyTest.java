import java.util.*;
import java.nio.file.*;

/** Stack-byte forwarding must unblock pointer folding without moving reads. */
public final class AsmOptimizerSeparatedByteCopyTest {
    private static int checks;
    private static void require(boolean ok,String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:",AsmPatterns.VOID_SCRATCH_ABI,
            "\tadd xsp, -14", "\tld xwa, 0", "\tld a, (xsp+18)",
            "\tld xhl, 08c00h", "\tadd xhl, xwa", "\tld (xsp+0), xhl",
            "\tsla 2, xwa", "\tadd xwa, 08800h", "\tld (xsp+4), xwa",
            "\tld wa, (xsp+20)", "\tor w, (xsp+28)",
            "\tld xhl, (xsp+4)", "\tinc 2, xhl", "\tld (xsp+10), xhl",
            "\tld xhl, (xsp+4)", "\tld (xhl+0), wa",
            "\tld h, (xsp+24)", "\tld a, (xsp+22)", "\tld w, h",
            "\tld xhl, (xsp+10)", "\tld (xhl+0), wa",
            "\tld xhl, (xsp+0)", "\tld a, (xsp+26)", "\tld (xhl+0), a",
            "\tadd xsp, 14", "\tret", "_caller:", "\tcall _probe", "\tcp wa, 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        var raw=fixture();var output=AsmOptimizer.runPasses(raw,false);
        require(output.stream().noneMatch(s->s.startsWith("\tpush xde")||s.startsWith("\tpop xde")),"rematerialized pointer needs no callee save");
        require(output.contains("\tld xhl, 08c00h") && output.contains("\tld l, (xsp+4)"),"rematerialize page-indexed pointer");
        require(output.contains("\tld (xhl+0), wa") && output.contains("\tld (xhl+2), wa"),"base-relative stores");
        require(output.contains("\tld w, (xsp+10)"),"byte forwarded with rebased incoming argument");
        require(output.contains("\tld wa, (xsp+6)") && output.contains("\tor w, (xsp+14)"),
            "high-byte OR stays folded after frame removal");
        require(output.stream().noneMatch(s->s.matches("\\s*ld \\(xsp\\+.*")),"no local spills");
        require(output.stream().noneMatch(s->s.equals("\tld w, h")),"no H copy");
        for (String hazard:List.of("\tld a, h","\tld hl, 0","\tld w, 9","\tld xwa, 0",
                "\tld (04000h), a","\tpush xbc",".Lentry:","\tcall _opaque","\tsla 1, a")) {
            var blocked=fixture();blocked.add(20,hazard);
            require(AsmPatterns.foldSeparatedStackByteCopies(blocked).equals(blocked),"barrier "+hazard);
        }
        var live=fixture();live.add(22,"\tld a, h");
        require(AsmPatterns.foldSeparatedStackByteCopies(live).equals(live),"source live after copy");
        var noAbi=fixture();noAbi.remove(0);
        require(AsmPatterns.foldSeparatedStackByteCopies(noAbi).equals(noAbi),"requires current-bank ABI");
        var comments=fixture();comments.set(19,comments.get(19)+" ; original read");comments.set(21,comments.get(21)+" ; original copy");
        String text=String.join("\n",AsmPatterns.foldSeparatedStackByteCopies(comments));
        require(text.contains("; original read") && text.contains("; original copy"),"comments preserved");
        if (Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("separated-byte-copy-");
            // Supply incoming API arguments and kill caller scratch lanes before
            // checking full caller state. Both variants retain all device writes.
            var caller=new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_entry:"));
            for (int value:List.of(0x89,0x67,0x45,0x23,0x1234,7))caller.add("\tpushw "+value);
            caller.addAll(List.of("\tcall _probe","\tadd xsp, 12","\tld xwa, 0","\tld xhl, 0","\tcp wa, 0","\tret"));
            var before=new ArrayList<>(caller);before.addAll(raw.subList(1,raw.indexOf("_caller:")));
            var after=new ArrayList<>(caller);after.addAll(output.subList(1,output.indexOf("_caller:")));
            byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"before",before);
            byte[] b=AsmOptimizerOldIndexTest.assemble(dir,"after",after);
            for (int seed=0;seed<256;seed++) {
                var x=AsmOptimizerBytePackingTest.execute(a,seed);var y=AsmOptimizerBytePackingTest.execute(b,seed);
                require(x.state().equals(y.state()),"caller registers/SR/stack/memory");
                require(x.writes().equals(y.writes()),"device access width/value/order");
                require(y.cycles()<x.cycles(),"modeled cycles reduced");
            }
            System.out.println("Separated byte copy assembled: PASS (512 executions; "+dir+")");
        }
        System.out.println("AsmOptimizerSeparatedByteCopyTest: PASS ("+checks+" checks)");
    }
}