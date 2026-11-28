import java.util.*;
import java.nio.file.*;

/** Derived-slot forwarding preserves memory order and full live machine state. */
public final class AsmOptimizerStackDerivedPointerTest {
    private static int checks;
    private static void require(boolean ok,String message) {
        checks++;if(!ok)throw new AssertionError(message);
    }
    private static List<String> fixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:",
            "\tpush xbc","\tadd xsp, -8","\tld xhl, 04000h","\tld (xsp+0), xhl",
            "\tld xhl, (xsp+0)","\tinc 6, xhl","\tld (xsp+4), xhl",
            "\tld wa, (xhl+0)","\tld xhl, 0",
            "\tld xhl, (xsp+4)","\tld (xhl+0), wa","\tld xhl, 0",
            "\tld xhl, 04008h","\tld (xsp+4), xhl",
            "\tadd xsp, 8","\tpop xbc","\tret"));
    }
    public static void main(String[] args)throws Exception {
        var input=fixture();var output=AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(input);
        require(output.contains("\tld (xhl+6), wa"),"relative store");
        require(!output.contains("\tld xhl, (xsp+4)"),"derived reload removed");
        require(output.contains("\tld wa, (xhl+6)"),"initial load is base relative");
        require(!output.contains("\tinc 6, xhl"),"initial increment removed");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(output).equals(output),"idempotence");
        for(String hazard:List.of("\tld (xsp+0), wa","\tld a, (xsp+5)","\tpush xbc",
                ".Lentry:","\tcall _opaque","\tld (xsp+4), a")) {
            var blocked=fixture();blocked.add(11,hazard);
            require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(blocked).equals(blocked),"barrier "+hazard);
        }
        var live=fixture();live.set(13,"\tld xwa, xhl");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(live).equals(live),"derived pointer live");
        var alias=fixture();alias.set(12,"\tld (xhl+0), hl");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(alias).equals(alias),"pointer alias store");
        var noAbi=fixture();noAbi.remove(0);
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(noAbi).equals(noAbi),"ABI required");
        for(String pointer:List.of("xbc","xde","xix","xiy","xiz")) {
            var permuted=new ArrayList<String>();
            for(String line:fixture())permuted.add(line.replace("xhl",pointer));
            require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(permuted)
                .contains("\tld ("+pointer+"+6), wa"),"pointer permutation "+pointer);
        }
        var load=fixture();load.set(12,"\tld wa, (xhl+0)");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(load).contains("\tld wa, (xhl+6)"),"relative load");
        var overlapping=fixture();overlapping.set(8,"\tld (xsp+2), xhl");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(overlapping).equals(overlapping),"overlapping definition");
        var escaped=fixture();escaped.add(11,"\tlda xwa, (xsp+4)");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(escaped).equals(escaped),"escaped frame");
        var alternate=fixture();alternate.add(12,".Lalternate:");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(alternate).equals(alternate),"alternate memory entry");
        var comments=fixture();comments.set(8,comments.get(8)+" ; definition");comments.set(12,comments.get(12)+" ; store");
        String text=String.join("\n",AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(comments));
        require(text.contains("; definition")&&text.contains("; store"),"comments retained");
        var initialLive=fixture();initialLive.set(10,"\tld xwa, xhl");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(initialLive).contains("\tinc 6, xhl"),
            "initial pointer live: retain increment");
        var initialAlias=fixture();initialAlias.set(9,"\tld hl, (xhl+0)");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(initialAlias).contains("\tinc 6, xhl"),
            "initial load aliases pointer: retain increment");
        var initialStore=fixture();initialStore.set(9,"\tld (xhl+0), wa");
        require(AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(initialStore).contains("\tld (xhl+6), wa"),
            "initial store is base relative");
        var incrementComment=fixture();incrementComment.set(7,incrementComment.get(7)+" ; address offset");
        require(String.join("\n",AsmOptimizerPointerRegions.foldStackBaseDerivedReloads(incrementComment))
            .contains("; address offset"),"increment comment retained");
        if(Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("stack-derived-pointer-");
            byte[] before=AsmOptimizerOldIndexTest.assemble(dir,"before",input);
            byte[] after=AsmOptimizerOldIndexTest.assemble(dir,"after",output);
            for(int seed=0;seed<256;seed++) {
                var a=AsmOptimizerBytePackingTest.execute(before,seed);
                var b=AsmOptimizerBytePackingTest.execute(after,seed);
                require(a.state().equals(b.state()),"full state");
                require(a.writes().equals(b.writes()),"device writes");
            }
            System.out.println("Stack derived pointer assembled: PASS (512 executions; "+dir+")");
        }
        System.out.println("AsmOptimizerStackDerivedPointerTest: PASS ("+checks+" checks)");
    }
}