/** -O0 style allocas: a loop-carried value copied from another promoted slot must not lose its source. */
public final class Mem2regPhiForwardTest {
    public static void main(String[] args) {
        String ir = String.join("\n",
            "target datalayout = \"e-m:e-p:32:32-Fi8-i64:64-v128:64:128-a:0:32-n32-S64\"",
            "declare void @sink(i16 noundef signext)",
            "define void @loopy(i16 noundef signext %p) {",
            "  %1 = alloca i16, align 2",
            "  %2 = alloca i16, align 2",
            "  %3 = alloca i16, align 2",
            "  store i16 %p, ptr %1, align 2",
            "  store i16 0, ptr %3, align 2",
            "  br label %4",
            "4:",
            "  %5 = load i16, ptr %3, align 2",
            "  %6 = icmp slt i16 %5, 8",
            "  br i1 %6, label %7, label %14",
            "7:",
            "  %8 = load i16, ptr %1, align 2",
            "  %9 = add i16 %8, 3",
            "  store i16 %9, ptr %2, align 2",
            "  %10 = load i16, ptr %1, align 2",
            "  call void @sink(i16 noundef signext %10)",
            "  %11 = load i16, ptr %2, align 2",
            "  store i16 %11, ptr %1, align 2",
            "  %12 = load i16, ptr %3, align 2",
            "  %13 = add i16 %12, 1",
            "  store i16 %13, ptr %3, align 2",
            "  br label %4",
            "14:",
            "  ret void",
            "}");
        String asm = new Ir2Tlcs900.Translator(ir, "m").translate();
        if (asm.contains("unresolved val")) throw new AssertionError("phi operand lost its promoted source load\n" + asm);
        System.out.println("Mem2regPhiForwardTest: PASS");
    }
}
