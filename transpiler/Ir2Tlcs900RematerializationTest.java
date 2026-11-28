import java.util.*;

public final class Ir2Tlcs900RematerializationTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static Ir2Tlcs900.FuncTranslator fixture(String... body) {
        var lines = new ArrayList<>(List.of("define void @probe() {", "entry:"));
        lines.addAll(List.of(body));lines.addAll(List.of("ret void", "}"));
        return new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe", "void", "", lines), Set.of("_DATA", "_data"), Map.of());
    }
    public static void main(String[] args) {
        for (String[] pair : List.of(new String[]{"add i8 255, 1","0"},new String[]{"sub i16 0, 1","65535"},
                new String[]{"mul i32 65536, 65536","0"},new String[]{"ashr i8 -128, 3","240"},
                new String[]{"lshr i8 -128, 3","16"},new String[]{"and i16 4095, 255","255"})) {
            var ft=fixture("%v = "+pair[0],"store i8 %v, ptr @output");ft.rematerializeConstants();
            require(ft.func.body().contains("store i8 "+pair[1]+", ptr @output"),"fold "+pair[0]);
            require(ft.func.body().stream().noneMatch(s->s.startsWith("%v =")),"no allocated constant");
        }
        var chain=fixture("%a = add i16 1, 2","%b = mul i16 %a, 7","store i16 %b, ptr @output");
        chain.rematerializeConstants();require(chain.func.body().contains("store i16 21, ptr @output"),"constant chain");
        var prefix=fixture("%a = add i8 1, 2","%abcd = load i8, ptr @input","store i8 %abcd, ptr @output");
        prefix.rematerializeConstants();require(prefix.func.body().contains("store i8 %abcd, ptr @output"),"exact SSA token");
        for(String hazard:List.of("%v = load volatile i8, ptr @input","%v = shl i8 1, 8","%v = call i8 @opaque()")) {
            var ft=fixture(hazard,"store i8 %v, ptr @output");var before=List.copyOf(ft.func.body());ft.rematerializeConstants();
            require(ft.func.body().equals(before),"non-rematerializable "+hazard);
        }
        var symbols=fixture("%p = getelementptr i8, ptr @_DATA, i32 4","%q = getelementptr i8, ptr @_data, i32 -1",
            "store i8 7, ptr %p","store i8 8, ptr %q");symbols.rematerializeConstants();
        require(symbols.func.body().contains("store i8 7, ptr getelementptr (i8, ptr @_DATA, i32 4)"),"uppercase symbol");
        require(symbols.func.body().contains("store i8 8, ptr getelementptr (i8, ptr @_data, i32 -1)"),"lowercase symbol");
        var phi=fixture("br label %join","join:","%p = phi i16 [ %constant, %later ]","br label %later",
            "later:","%constant = add i16 4, 5","br label %join");phi.rematerializeConstants();
        require(phi.func.body().contains("%p = phi i16 [ 9, %later ]"),"later textual PHI constant");
        System.out.println("Ir2Tlcs900RematerializationTest: PASS ("+checks+" checks)");
    }
}