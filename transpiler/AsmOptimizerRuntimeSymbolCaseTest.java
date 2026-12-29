import java.nio.file.*;
import java.nio.charset.StandardCharsets;

public final class AsmOptimizerRuntimeSymbolCaseTest {
    public static void main(String[] args) throws Exception {
        Path dir=Files.createTempDirectory("asm900-symbol-case-");
        Path src=dir.resolve("case.asm"),dst=dir.resolve("case.opt.asm");
        Files.writeString(dir.resolve("vars.inc"),
                "HUD_ZCH equ 497\nSPR_MAX equ 49\nHALT_BEI equ 99\n",StandardCharsets.ISO_8859_1);
        Files.writeString(src,"f_code section code large\n\t$INCLUDE \"vars.inc\"\n"
                +"\textern large hud_zch\nentry:\n"
                +"\tld xhl,hud_zch\n\tld xix,HUD_ZCH\n"
                +"\tld a,(spr_max)\n\tld (spr_max),a\n\tcp a,SPR_MAX\n"
                +"\tld wa,(halt_bei)\n\tcp wa,HALT_BEI\n\tret\n\tend\n",
                StandardCharsets.ISO_8859_1);
        AsmOptimizerRuntime.run(src.toString(),dst.toString(),false,false);
        String out=Files.readString(dst,StandardCharsets.ISO_8859_1);
        for(String expected:new String[]{"\tld\txhl,hud_zch","\tld\txix,HUD_ZCH",
                "(spr_max)","a,SPR_MAX","(halt_bei)","wa,HALT_BEI"})
            if(!out.contains(expected))throw new AssertionError(expected+" missing:\n"+out);
        if(out.contains("(SPR_MAX)")||out.contains("(HALT_BEI)")||out.contains("__asm900_case_"))
            throw new AssertionError(out);
        // Case-colliding `public` label must retain its `public` export barrier (not assume local-only callers!).
        Path pubSrc=dir.resolve("pub.asm"), pubDst=dir.resolve("pub.opt.asm");
        Files.writeString(pubSrc,"f_code section code large\n\tpublic foo\nFOO equ 16\n"
                +"top:\n\tcalr foo\n\tcp a, 0\n\tret\n"
                +"foo:\n\tld b, FOO\n\tadd xhl, 8\n\tret\n\tend\n",StandardCharsets.ISO_8859_1);
        AsmOptimizerRuntime.run(pubSrc.toString(),pubDst.toString(),false,false);
        String pubOut=Files.readString(pubDst,StandardCharsets.ISO_8859_1);
        if(!pubOut.contains("\tadd\txhl,8")||pubOut.contains("\tinc\t8,xhl")||pubOut.contains("__asm900_case_"))
            throw new AssertionError("case-colliding public label lost public protection:\n"+pubOut);
        System.out.println("AsmOptimizerRuntimeSymbolCaseTest: PASS");
    }
}
