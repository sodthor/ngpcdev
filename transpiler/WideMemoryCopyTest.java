import java.util.*;

/** Admission/order regression coverage for Clang scalarized eight-byte copies. */
public final class WideMemoryCopyTest {
    static List<String> lower(String... lines) {
        var function = new Ir2Tlcs900.IrFunction("wide_probe", "void", "", new ArrayList<>(List.of(lines)));
        Ir2Tlcs900.Translator.lowerWideMemoryCopies(function);
        return function.body();
    }
    static void require(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
    public static void main(String[] args) {
        List<String> copy = lower("  %v = load i64, ptr %src, align 1",
            "  store i64 %v, ptr %dst, align 1");
        require(copy.size() == 6, "two loads/two stores and pointers");
        require(copy.get(2).contains("wide_hi = load i32") && copy.get(4).startsWith("  store i32"),
            "both halves captured before any destination store (overlap safe)");
        require(String.join("\n", copy).contains("i32 4"), "upper-half offset");
        List<String> constant = lower("  store i64 -1, ptr @x, align 8");
        require(constant.stream().filter(s -> s.contains("store i32 4294967295")).count() == 2, "constant high bits");
        List<String> zero = lower("  store i64 0, ptr @x, align 8");
        require(zero.stream().filter(s -> s.contains("store i32 0")).count() == 2, "clear all eight bytes");
        List<String> composite = lower("  %v = load i64, ptr getelementptr inbounds nuw (i8, ptr @buf, i32 3), align 1, !tbaa !7",
            "  store i64 %v, ptr @out, align 8, !tbaa !7");
        require(composite.get(0).contains("ptr @buf, i32 3)"), "preserve composite source pointer");
        List<String> narrow = lower("  %v = load i64, ptr %src, align 1", "  store i64 %v, ptr %dst, align 1",
            "  %b = trunc i64 %v to i8", "  %w = trunc i64 %v to i32");
        require(narrow.contains("  %b = trunc i32 %v.wide_lo to i8"), "low-byte consumer");
        require(narrow.contains("  %w = or i32 %v.wide_lo, 0"), "low-dword consumer");
        List<String> bytes = lower("  %v = load i64, ptr %src, align 1", "  store i64 %v, ptr %dst, align 1",
            "  %s = lshr i64 %v, 8", "  %b1 = trunc i64 %s to i8",
            "  %h = lshr i64 %v, 32", "  %b4 = trunc nuw i64 %h to i8",
            "  %t = lshr i64 %v, 56", "  %b7 = trunc nuw i64 %t to i8");
        require(bytes.contains("  %b1.sh = lshr i32 %v.wide_lo, 8") && bytes.contains("  %b1 = trunc i32 %b1.sh to i8"), "byte 1");
        require(bytes.contains("  %b4 = trunc i32 %v.wide_hi to i8"), "byte 4 comes from the high dword");
        require(bytes.contains("  %b7.sh = lshr i32 %t.wide_hi, 24".replace("%t", "%v")), "byte 7");
        require(bytes.stream().noneMatch(s -> s.contains("i64")), "no wide values remain");
        for (String[] bad : new String[][] {
            {"  %v = load i64, ptr %src, align 1", "  store i64 %v, ptr %dst, align 1",
             "  %s = lshr i64 %v, 24", "  %w = trunc i64 %s to i16"},
            {"  %v = load volatile i64, ptr %src, align 1", "  store i64 %v, ptr %dst, align 1"},
            {"  %v = load i64, ptr %src, align 1", "  %w = add i64 %v, 1", "  store i64 %w, ptr %dst, align 1"}
        }) {
            boolean rejected = false;
            try { lower(bad); } catch (IllegalArgumentException expected) { rejected = true; }
            require(rejected, "unsupported wide arithmetic/volatile memory fails closed");
        }
        System.out.println("WideMemoryCopyTest: PASS");
    }
}