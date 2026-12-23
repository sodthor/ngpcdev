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
    }
}
