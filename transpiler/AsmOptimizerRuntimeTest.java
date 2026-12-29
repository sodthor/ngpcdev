import java.nio.file.*;
import java.util.*;
public final class AsmOptimizerRuntimeTest {
    private static String normalizedOutput(Path path) throws Exception {
        return Files.readString(path).replace('\t',' ').replaceAll(" +", " ").replace(",", ", ");
    }
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        Path input = dir.resolve("runtime-test-input.asm"), output = dir.resolve("runtime-test-output.asm");
        String original = "\t$MAXIMUM\r\n\tmodule Runtime\r\n\tpublic Entry\r\n"
                + "Value EQU 0x10000\r\nEntry:\r\n\tpush sr\r\n\tsub xiz,0x10000\r\n\tpop sr\r\n\tret\r\n"
                + "\tld a,3 ; unreachable\r\nData:\r\n\tdb \"Keep CASE\"\r\nOther:\r\n\tld a,(ExternalVar)\r\n\tret\r\n";
        Files.writeString(input, original);
        AsmOptimizerRuntime.run(input.toString(), output.toString(), false, false);
        String result = normalizedOutput(output);
        if (!Files.readString(input).equals(original) || !result.contains("dec 1, qiz")
                || !result.contains("Entry:") || !result.contains("public Entry")
                || !result.contains("Value EQU 0x10000") || !result.contains("db \"Keep CASE\"")
                || !result.contains("(ExternalVar)") || result.contains("ld a, 3")
                || !result.contains("; unreachable") || result.replace("\r\n", "").contains("\n"))
            throw new AssertionError(result);
        System.out.println("AsmOptimizerRuntimeTest: PASS");
        String collision="LA_T:\n\tld a, (la_t)\n\tret\nla_t:\n\tdb 1\n";
        Files.writeString(input,collision);
        AsmOptimizerRuntime.run(input.toString(),output.toString(),false,false);
        result=normalizedOutput(output);
        if(!result.contains("LA_T:")||!result.contains("la_t:")||!result.contains("(la_t)")
                ||result.contains("__asm900_case_"))throw new AssertionError("case aliases: "+result);
        Files.writeString(input,"Entry:\n\tld a,0x9\n\tld b,10\n\tld c,31\n\tld d,0ffh\n\tret\n");
        AsmOptimizerRuntime.run(input.toString(),output.toString(),false,false);
        result=normalizedOutput(output);
        for(String expected:java.util.List.of("ld a, 9","ld b, 0xA","ld c, 0x1F","ld d, 0xFF"))
            if(!result.contains(expected))throw new AssertionError("numeric style: "+result);
        String delayed="Entry:\n\tld (xiy),xbc\n";
        for(int n=0;n<16;n++)delayed+="\tld a,7\n";
        delayed+="\tinc 4,xiy\n\tret\n";
        Files.writeString(input,delayed);
        AsmOptimizerRuntime.run(input.toString(),output.toString(),false,false);
        result=normalizedOutput(output);
        if(!result.contains("ld (xiy+), xbc")||result.contains("inc 4, xiy"))
            throw new AssertionError("runtime delayed store: "+result);
        Files.writeString(input,"Z00005F:\t\t; ld a,(hl)\n\tld\ta,(xhl)\n\tret\n");
        AsmOptimizerRuntime.run(input.toString(),output.toString(),false,false);
        String exact=Files.readString(output);
        if(!exact.startsWith("Z00005F:\t\t; ld a,(hl)\n"))
            throw new AssertionError("label comment tabs: "+exact);
        // Unused private labels (and their associated comments) removed as first pass in modules,
        // unlocking peepholes & tail calls, while keeping public, branch, address-taken, and dd-table targets.
        String unusedMod = "\tmodule\tggcode\n\tpublic\tZ000000\n"
                + "Z000000:\t\t; ld a,e\n\tld\ta,e\n"
                + "Z000001:\t\t; ld w,a\n\tld\tw,a\n"
                + "Z000002:\t\t; ld a,d\n\tld\ta,d\n"
                + "Z000003:\t\t; call helper\n\tcall\thelper\n"
                + "Q000003:\n"
                + "Z000004:\t\t; jr z, target\n\tjr\tz,Z000010\n"
                + "\tld\tb,1\n"
                + "Z000010:\t\t; used target\n\tcall\thelper\n"
                + "Z000013:\t\t; unused before ret\n\tret\n"
                + "tab_ref:\n\tdd\tQ000003\n"
                + "addr_ref:\n\tld\txhl,tab_ref\n\tret\n";
        Files.writeString(input, unusedMod);
        AsmOptimizerRuntime.run(input.toString(), output.toString(), false, false);
        String modOut = Files.readString(output);
        if (modOut.contains("Z000001:") || modOut.contains("; ld w,a")
                || modOut.contains("Z000002:") || modOut.contains("; ld a,d")
                || modOut.contains("Z000003:") || modOut.contains("; call helper")
                || modOut.contains("Z000004:") || modOut.contains("Z000013:") || modOut.contains("; unused before ret"))
            throw new AssertionError("unused private labels/comments must be removed:\n" + modOut);
        if (!modOut.contains("Z000000:") || !modOut.contains("Q000003:")
                || !modOut.contains("Z000010:") || !modOut.contains("tab_ref:"))
            throw new AssertionError("public/used/dd/addr-taken labels must be kept:\n" + modOut);
        if (!modOut.contains("\tld\tw,e") || !modOut.contains("\tjp\thelper"))
            throw new AssertionError("removing unused labels must unlock copy-fold and tail-call:\n" + modOut);
        // Sibling-includer fragment: labels referenced by an includer are kept; truly unused internal labels removed.
        Path incDir = Files.createTempDirectory(dir, "runtime-inc-");
        Path frag = incDir.resolve("frag.asm"), fragOut = incDir.resolve("frag.opt.asm");
        Files.writeString(incDir.resolve("host.asm"), "\tmodule host\n\tcalr\tfrag_entry\n\t$INCLUDE \"frag.asm\"\n");
        Files.writeString(frag, "frag_entry:\n\tld\ta,1\nfrag_unused:\t\t; dead note\n\tret\n");
        AsmOptimizerRuntime.run(frag.toString(), fragOut.toString(), false, false);
        String fragRes = Files.readString(fragOut);
        if (!fragRes.contains("frag_entry:") || fragRes.contains("frag_unused:") || fragRes.contains("; dead note"))
            throw new AssertionError("sibling-includer label pruning:\n" + fragRes);
    }
}
