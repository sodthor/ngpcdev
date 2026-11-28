import java.util.*;

/** Pointer and scalar-alloca homes must not share load semantics. */
public final class Ir2Tlcs900PromotedPointerTest {
    public static void main(String[] args) {
        for (String home : List.of("bc", "de", "ix", "iy", "iz"))
            for (String type : List.of("i8", "i16", "i32", "ptr")) {
                var ft = new Ir2Tlcs900.FuncTranslator(
                    new Ir2Tlcs900.IrFunction("probe", "void", "", new ArrayList<>()), Set.of(), Map.of());
                switch (home) {
                    case "bc" -> { ft.bcSlotName = "p"; ft.bcSlotBits = 32; }
                    case "de" -> { ft.deSlotName = "p"; ft.deSlotBits = 32; }
                    case "ix" -> { ft.ixSlotName = "p"; ft.ixSlotBits = 32; }
                    case "iy" -> { ft.iySlotName = "p"; ft.iySlotBits = 32; }
                    default -> { ft.izSlotName = "p"; ft.izSlotBits = 32; }
                }
                ft.slots.put("result", new int[]{0, 4});
                ft.emitLoad("result", type, "%p", Map.of());
                String reg = type.equals("i8") ? "a" : type.equals("i16") ? "wa" : "xwa";
                if (!ft.out.contains("\tld " + reg + ", (x" + home + "+0)"))
                    throw new AssertionError("missing dereference " + home + " " + type + " " + ft.out);
                ft.out.clear();
                ft.allocaSlots.add("p");
                ft.waSlotName = null;
                ft.xhlSlotName = null;
                ft.emitLoad("result", type, "%p", Map.of());
                if (ft.out.stream().anyMatch(line -> line.contains("(xhl")))
                    throw new AssertionError("promoted scalar alloca was dereferenced " + home + " " + type);
            }
        var body = new ArrayList<>(List.of("define void @probe() {", "entry:",
            "%n = load i32, ptr @index, align 4",
            "%b = getelementptr inbounds nuw i8, ptr @table, i32 %n",
            "br label %loop", "loop:",
            "%i = phi i8 [ 0, %entry ], [ %j, %loop ]",
            "%f = getelementptr inbounds nuw i8, ptr %b, i32 5",
            "%v = load i8, ptr %f, align 1",
            "%g = getelementptr inbounds nuw i8, ptr %b, i32 6",
            "store i8 %v, ptr %g, align 1",
            "%w = load i8, ptr %b, align 1",
            "%x = add i8 %w, 1",
            "store i8 %x, ptr %f, align 1",
            "%j = add i8 %i, 1",
            "%c = icmp ult i8 %j, 4",
            "br i1 %c, label %loop, label %done", "done:",
            "ret void", "}"));
        var alias = new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "", body),
            Set.of("index", "table"), Map.of());
        String code = String.join("\n", alias.translate());
        String reg = alias.ordinaryPointerRegister("b");
        if (reg == null || !code.contains("(" + reg + "+5)") || !code.contains("(" + reg + "+6)")
                || !code.contains("(" + reg + "+0)") || code.contains("add xhl, 5") || code.contains("add xhl, 6"))
            throw new AssertionError("constant field offsets not folded into the base register\n" + code);
        var straight = new ArrayList<>(body);
        straight.removeAll(List.of("br label %loop", "loop:", "%i = phi i8 [ 0, %entry ], [ %j, %loop ]",
            "%j = add i8 %i, 1", "%c = icmp ult i8 %j, 4", "br i1 %c, label %loop, label %done", "done:"));
        var cold = new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "", straight),
            Set.of("index", "table"), Map.of());
        cold.translate();
        if (cold.ordinaryPointerRegister("b") != null)
            throw new AssertionError("straight-line pointer promoted to a callee-saved home");
        System.out.println("Ir2Tlcs900PromotedPointerTest: PASS (20 pointer-home/width cases, scalar-alloca controls, field-offset folding)");
    }
}