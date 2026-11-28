import java.util.*;

public final class BankRegisterConfigTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        boolean enabled = BankRegisterConfig.enabled();
        require(Ir2Tlcs900.FuncTranslator.BANK_REG_KEYS.length == (enabled ? 12 : 8), "pool size");
        var body = new ArrayList<String>();
        body.add("define void @pressure() {"); body.add("entry:");
        for (int i=0;i<20;i++) body.add("%v"+i+" = load volatile i32, ptr inttoptr (i32 "+(16640+4*i)+" to ptr)");
        for (int repeat=0;repeat<4;repeat++) for (int i=0;i<20;i++) body.add("store volatile i32 %v"+i+", ptr inttoptr (i32 "+(16384+4*i)+" to ptr)");
        body.add("ret void"); body.add("}");
        var ft = new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("pressure", "void", "", body), Set.of(), Map.of());
        List<String> code = ft.translate();
        require(code.stream().anyMatch(s -> s.contains("xbc3")) == enabled, "transpiler allocation admission");
        if (enabled) for (String bank : BankRegisterConfig.BANK3) {
            require(code.contains("\tpush "+bank), "symmetric save "+bank);
            require(code.stream().anyMatch(s -> s.strip().equals("pop "+bank)), "symmetric restore "+bank);
        }
        body.add(1,"call void asm sideeffect \"nop\", \"\"()");
        var mixed = new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("mixed", "void", "", body), Set.of(), Map.of());
        require(mixed.bankRegisterCount() == 8, "inline assembly reserves bank 3");
        var probe = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,
            "; experimental-loop-register-allocation", AsmOptimizer.PROTECTED_BEGIN+"probe", "_probe:", "\tadd xsp, -8"));
        // Occupy the old pool so standalone promotion must use the extra bank.
        for (String bank : List.of("xbc1","xde1","xhl1","xwa1","xbc2","xde2","xhl2","xwa2")) probe.add("\tld "+bank+", xwa");
        probe.addAll(List.of("\tld (xsp+0), xwa", "\tld xwa, (xsp+0)", "\tadd xwa, (xsp+0)",
            "\tld xhl, (xsp+0)", "\tadd xsp, 8", "\tret", AsmOptimizer.PROTECTED_END+"probe"));
        var promoted = AsmOptimizer.promoteAllocatedFrameSlots(probe);
        require(promoted.contains("\tpush xbc3") == enabled, "optimizer allocation admission");
        if (enabled) require(promoted.contains("\tpop xbc3"), "optimizer save symmetry");
        var context = new ArrayList<>(List.of("\tpush xbc3", "\tadd xsp, -4\t; experimental loop frame",
            "\tld rc3, 7", "\tadd xsp, 4", "\tpop xbc3"));
        LoopRegisterAllocator.compactLoopContext(context,4);
        require(context.contains("\tpush xbc3"), "loop context retains partial bank-3 use");
        if (enabled) {
            var module = new Ir2Tlcs900.Translator("define void @myInterrupt() {\nentry:\nstore volatile i8 1, ptr inttoptr (i32 16384 to ptr)\nret void\n}\n", "probe");
            String isr = module.translate();
            for (String bank : BankRegisterConfig.BANK3) require(isr.contains("push "+bank) && isr.contains("pop "+bank), "ISR bank preservation "+bank);
            require(Ir2Tlcs900.FuncTranslator.RAW_CALLEE_SAVES.containsAll(BankRegisterConfig.BANK3), "unknown raw-call fallback");
        }
        System.out.println("BankRegisterConfigTest: PASS (bank3="+enabled+", "+checks+" checks)");
    }
}