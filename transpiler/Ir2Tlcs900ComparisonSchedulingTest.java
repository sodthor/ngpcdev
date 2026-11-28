import java.util.*;

public final class Ir2Tlcs900ComparisonSchedulingTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static Ir2Tlcs900.FuncTranslator fixture(String gap) {
        return new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "i8 %x", new ArrayList<>(List.of(
            "define void @probe(i8 %x) {", "entry:", "%cond = icmp ult i8 %x, 12", gap,
            "br i1 %cond, label %yes, label %no", "yes:", "ret void", "no:", "ret void", "}"))), Set.of(), Map.of());
    }
    public static void main(String[] args) {
        var moved = fixture("%tmp = add i8 %x, 1"); moved.sinkSingleUseComparisons();
        require(moved.func.body().get(2).startsWith("%tmp"), "pure arithmetic scheduled first");
        require(moved.func.body().get(3).startsWith("%cond"), "comparison adjacent to branch");
        var afterLoad = fixture("%v = load i8, ptr inttoptr (i32 16384 to ptr)"); afterLoad.sinkSingleUseComparisons();
        require(afterLoad.func.body().get(3).startsWith("%cond"), "comparison sinks past a nonvolatile load");
        for (String barrier : List.of("call void @opaque()", "store i8 %x, ptr inttoptr (i32 16384 to ptr)",
                "%v = load volatile i8, ptr inttoptr (i32 16384 to ptr)", "%tmp = add i1 %cond, true")) {
            var blocked = fixture(barrier); var before = List.copyOf(blocked.func.body()); blocked.sinkSingleUseComparisons();
            require(blocked.func.body().equals(before), "effect/multiple-use barrier " + barrier);
        }
        for (String predicate : List.of("eq", "ne", "ult", "ugt", "ule", "uge", "slt", "sgt", "sle", "sge")) {
            var ft = fixture("%tmp = add i8 %x, 1");
            ft.emitIcmpCompare(predicate, "i8", "7", "12", Map.of());
            boolean signed = predicate.startsWith("s");
            require(ft.out.stream().anyMatch(s -> s.startsWith(signed ? "\tcp wa," : "\tcp a,")), "compare width " + predicate);
        }
        var names = new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "", new ArrayList<>(List.of(
            "define void @probe() {", "entry:", "%x = load i8, ptr @input", "%xyz = add i8 1, 2",
            "store i8 %x, ptr @output", "ret void", "}"))), Set.of("input", "output"), Map.of());
        names.analyzeValues();
        require(!names.regOnly.contains("x"), "SSA prefix is not an immediate use");
        System.out.println("Ir2Tlcs900ComparisonSchedulingTest: PASS (" + checks + " checks)");
    }
}