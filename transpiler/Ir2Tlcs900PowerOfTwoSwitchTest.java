import java.nio.file.*;
import java.util.*;

public final class Ir2Tlcs900PowerOfTwoSwitchTest {
    private static int checks;
    private static void require(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. Power-of-two switch folded into direct i8 switch, eliminating ctpop/cttz/dispatch block and updating PHIs.
        var fn = new Ir2Tlcs900.IrFunction("probe", "i8", "i8 %v", new ArrayList<>(List.of(
            "define i8 @probe(i8 %v) {",
            "entry:",
            "  %z = zext i8 %v to i32",
            "  %pop = tail call range(i32 0, 9) i32 @llvm.ctpop.i32(i32 %z)",
            "  %is1 = icmp eq i32 %pop, 1",
            "  br i1 %is1, label %disp, label %def",
            "disp:",
            "  %tz = tail call range(i32 0, 33) i32 @llvm.cttz.i32(i32 %z, i1 true)",
            "  switch i32 %tz, label %def [",
            "    i32 0, label %c1",
            "    i32 1, label %c2",
            "    i32 2, label %c4",
            "    i32 3, label %c8",
            "  ]",
            "c1:", "  br label %done",
            "c2:", "  br label %done",
            "c4:", "  br label %done",
            "c8:", "  br label %done",
            "def:", "  %d = phi i8 [ 99, %entry ], [ 99, %disp ]", "  br label %done",
            "done:", "  %r = phi i8 [ 10, %c1 ], [ 20, %c2 ], [ 30, %c4 ], [ 40, %c8 ], [ %d, %def ]", "  ret i8 %r",
            "}"
        )));
        var tr = new Ir2Tlcs900.FuncTranslator(fn, Set.of(), Map.of());
        var bbs = tr.parseBody();
        require(bbs.stream().noneMatch(b -> b.label().equals("disp")), "dispatch block removed");
        String entryText = String.join("\n", bbs.get(0).instrs());
        require(entryText.contains("switch i8 %v, label %def [")
            && entryText.contains("i8 1, label %c1")
            && entryText.contains("i8 8, label %c8")
            && !entryText.contains("ctpop") && !entryText.contains("cttz"), "folded to direct i8 switch: " + entryText);

        // 2. Negative control: mismatched PHI values in default block must NOT fold.
        var mismatch = new Ir2Tlcs900.IrFunction("probe", "i8", "i8 %v", new ArrayList<>(List.of(
            "define i8 @probe(i8 %v) {",
            "entry:",
            "  %z = zext i8 %v to i32",
            "  %pop = tail call i32 @llvm.ctpop.i32(i32 %z)",
            "  %is1 = icmp eq i32 %pop, 1",
            "  br i1 %is1, label %disp, label %def",
            "disp:",
            "  %tz = tail call i32 @llvm.cttz.i32(i32 %z, i1 true)",
            "  switch i32 %tz, label %def [",
            "    i32 0, label %c1",
            "  ]",
            "c1:", "  ret i8 1",
            "def:", "  %d = phi i8 [ 1, %entry ], [ 2, %disp ]", "  ret i8 %d",
            "}"
        )));
        var trMis = new Ir2Tlcs900.FuncTranslator(mismatch, Set.of(), Map.of());
        require(trMis.parseBody().stream().anyMatch(b -> b.label().equals("disp")), "mismatched def PHI rejected");

        // 3. Assembled end-to-end verification: power-of-two switch + ctpop (including > 0xFFFF) + cttz(0, false) + disjunction.
        if (Arrays.asList(args).contains("--assemble")) {
            Path dir = Files.createTempDirectory("pow2-switch-");
            String ir = """
                declare i32 @llvm.ctpop.i32(i32)
                declare i32 @llvm.cttz.i32(i32, i1 immarg)
                define void @probe() {
                entry:
                  %x = load volatile i32, ptr inttoptr (i32 16384 to ptr)
                  %b = trunc i32 %x to i8
                  %z = zext i8 %b to i32
                  %pop = tail call i32 @llvm.ctpop.i32(i32 %z)
                  %is1 = icmp eq i32 %pop, 1
                  br i1 %is1, label %disp, label %def
                disp:
                  %tz = tail call i32 @llvm.cttz.i32(i32 %z, i1 true)
                  switch i32 %tz, label %def [
                    i32 0, label %c1
                    i32 1, label %c2
                    i32 2, label %c4
                    i32 3, label %c8
                  ]
                c1:
                  br label %done
                c2:
                  br label %done
                c4:
                  br label %done
                c8:
                  br label %done
                def:
                  br label %done
                done:
                  %sw = phi i16 [ 11, %c1 ], [ 22, %c2 ], [ 33, %c4 ], [ 44, %c8 ], [ 99, %def ]
                  store volatile i16 %sw, ptr inttoptr (i32 34816 to ptr)
                  %p32 = tail call i32 @llvm.ctpop.i32(i32 %x)
                  %p16 = trunc i32 %p32 to i16
                  store volatile i16 %p16, ptr inttoptr (i32 34818 to ptr)
                  %t32 = tail call i32 @llvm.cttz.i32(i32 %x, i1 false)
                  %t16 = trunc i32 %t32 to i16
                  store volatile i16 %t16, ptr inttoptr (i32 34820 to ptr)
                  %cA = icmp eq i8 %b, 3
                  %m = and i8 %b, 2
                  %cB = icmp ne i8 %m, 0
                  %or = select i1 %cA, i1 true, i1 %cB
                  br i1 %or, label %oy, label %on
                oy:
                  store volatile i16 1, ptr inttoptr (i32 34822 to ptr)
                  ret void
                on:
                  store volatile i16 0, ptr inttoptr (i32 34822 to ptr)
                  ret void
                }
                """;
            Path input = dir.resolve("input.ll");
            Path asm = dir.resolve("out.asm");
            Files.writeString(input, ir);
            Process p = new ProcessBuilder("java", "-cp",
                Path.of("").toAbsolutePath().toString(), "Ir2Tlcs900", input.toString(), "-o", asm.toString())
                .redirectErrorStream(true).redirectOutput(dir.resolve("compile.log").toFile()).start();
            require(p.waitFor() == 0, "Ir2Tlcs900 failed: " + Files.readString(dir.resolve("compile.log")));
            var lines = new ArrayList<>(Files.readAllLines(asm));
            lines.removeIf(s -> s.strip().startsWith("include") || s.strip().equals("end"));
            int[] tests = {0, 1, 2, 3, 4, 5, 8, 16, 0x80, 0x10000, 0x10004, 0x80000000, 0x12345678, -1};
            for (int v : tests) {
                var body = new ArrayList<>(lines);
                int idx = body.indexOf("_probe:");
                body.add(idx + 1, "\tld xwa, " + Integer.toUnsignedString(v) + "\n\tld (04000h), xwa");
                byte[] bin = AsmOptimizerOldIndexTest.assemble(dir, "case_" + Integer.toHexString(v), body);
                var res = AsmOptimizerOldIndexTest.execute(bin, 0);
                int low = v & 0xFF;
                int expSw = switch (low) { case 1 -> 11; case 2 -> 22; case 4 -> 33; case 8 -> 44; default -> 99; };
                int expPop = Integer.bitCount(v);
                int expTz = v == 0 ? 32 : Integer.numberOfTrailingZeros(v);
                int expOr = (low == 3 || (low & 2) != 0) ? 1 : 0;
                List<String> expected = List.of(
                    "34816:2:" + expSw, "34818:2:" + expPop, "34820:2:" + expTz, "34822:2:" + expOr);
                require(res.writes().equals(expected),
                    String.format("v=0x%x got=%s exp=%s", v, res.writes(), expected));
            }
        }
        System.out.println("Ir2Tlcs900PowerOfTwoSwitchTest: PASS (" + checks + " checks)");
    }
}
