import java.util.*;
import java.nio.file.*;

/** Fixed bank homes can be shared, but not while both values are live. */
public final class Ir2Tlcs900OccupiedBankTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static Ir2Tlcs900.FuncTranslator fixture(boolean overlap, boolean call) {
        var body = new ArrayList<>(List.of("define void @probe() {", "entry:",
            "%old = add i16 1, 2", "store i16 %old, ptr inttoptr (i32 16384 to ptr)",
            "%fresh = add i16 3, 4", "store i16 %fresh, ptr inttoptr (i32 16386 to ptr)"));
        if (overlap) body.add("store i16 %old, ptr inttoptr (i32 16388 to ptr)");
        if (call) body.add("call void @sink()");
        body.addAll(List.of("ret void", "}"));
        var ft = new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "", body), Set.of(), Map.of());
        ft.accessCounts.put("old", 3); ft.accessCounts.put("fresh", 3);
        ft.valueSizeBytes.put("old", 2); ft.valueSizeBytes.put("fresh", 2);
        // Reserve all banks: only bank zero has an ordinary SSA occupant.
        for (int i = 0; i < ft.useBank.length; i++) {
            ft.useBank[i] = true; ft.bankSlotName[i] = i == 0 ? "old" : "pinned" + i;
            ft.bankSlotBits[i] = 16; ft.bankSaveBits[i] = 16;
            if (i != 0) ft.originalAllocaNames.add("pinned" + i);
        }
        return ft;
    }
    public static void main(String[] args) throws Exception {
        var shared = fixture(false, true); shared.coalesceBankChains();
        require(Integer.valueOf(0).equals(shared.bankAlias.get("fresh")), "disjoint value shares fixed home");
        require(shared.bankSlotName[0].equals("old"), "original home retained");
        var overlap = fixture(true, true); overlap.coalesceBankChains();
        require(!overlap.bankAlias.containsKey("fresh"), "live occupant blocks sharing");
        var noCall = fixture(false, false); noCall.coalesceBankChains();
        require(!noCall.bankAlias.containsKey("fresh"), "non-call code preserves allocation");
        var pinned = fixture(false, true); pinned.originalAllocaNames.add("old"); pinned.coalesceBankChains();
        require(!pinned.bankAlias.containsKey("fresh"), "alloca occupant pinned");
        var width = fixture(false, true); width.valueSizeBytes.put("fresh", 4); width.coalesceBankChains();
        require(!width.bankAlias.containsKey("fresh"), "different-width fixed occupant rejected");
        String previous = System.getProperty("ngpc.shareOccupiedBanks");
        try {
            System.setProperty("ngpc.shareOccupiedBanks", "false");
            var disabled = fixture(false, true); disabled.coalesceBankChains();
            require(!disabled.bankAlias.containsKey("fresh"), "diagnostic fallback");
        } finally {
            if (previous == null) System.clearProperty("ngpc.shareOccupiedBanks");
            else System.setProperty("ngpc.shareOccupiedBanks", previous);
        }
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("Ir2Tlcs900OccupiedBankTest: PASS (" + checks + " checks)");
    }

    private static void assembled() throws Exception {
        Path dir=Files.createTempDirectory("occupied-banks-"); int executions=0;
        for (int bank=0;bank<8;bank++) {
            byte[][] binary=new byte[2][];
            for (int variant=0;variant<2;variant++) {
                var ft=fixture(false,true);
                ft.slots.put("fresh",new int[]{0,2});
                ft.slots.put("old",new int[]{2,2});
                ft.frameSize=4;
                if(variant==1)ft.coalesceBankChains();
                // Move this fixture's fixed/shared color to each physical bank.
                if(bank!=0) {
                    ft.bankSlotName[0]="pinned0";ft.bankSlotName[bank]="old";
                    if(variant==1)ft.bankAlias.put("fresh",bank);
                }
                String physical=Ir2Tlcs900.FuncTranslator.BANK_REG_X[bank];
                var code=new ArrayList<>(List.of("\tcpu 93C141","\tmaxmode on","\torg 0200000h",AsmPatterns.BANK_ZERO_ABI,
                    "_probe:","\tpush "+physical,"\tdec 4, xsp"));
                ft.emit("ld wa, 17");ft.storeWAtoSlot("old",16);
                ft.waSlotName=null;ft.loadToWA("%old","i16",Map.of());ft.emit("ld (04000h), wa");
                ft.emit("ld wa, 91");ft.storeWAtoSlot("fresh",16);
                ft.emit("call _sink");ft.waSlotName=null;ft.loadToWA("%fresh","i16",Map.of());
                ft.emit("ld (04002h), wa");code.addAll(ft.out);
                code.addAll(List.of("\tinc 4, xsp","\tpop "+physical,"\tcp wa, 0","\tret","_sink:","\tld xwa, 0","\tret","\tend"));
                String name="bank"+bank+"v"+variant;Files.write(dir.resolve(name+".asm"),code);
                AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe",name+".asm");
                AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe","-r","$-$",name+".p",name+".bin");
                binary[variant]=Files.readAllBytes(dir.resolve(name+".bin"));
            }
            for(int seed=0;seed<128;seed++) {
                var before=AsmOptimizerQAllocationTest.execute(binary[0],seed);
                var after=AsmOptimizerQAllocationTest.execute(binary[1],seed);
                // Private stack spill bytes are dead after return. Compare all
                // registers/SR, visible stores and the caller return-address bytes.
                require(before.state().subList(0,41).equals(after.state().subList(0,41)),"call-live state bank "+bank);
                require(after.cycles()<=before.cycles(),"no modeled slowdown");executions+=2;
            }
        }
        System.out.println("Occupied banks assembled: PASS ("+executions+" executions; "+dir+")");
    }
}