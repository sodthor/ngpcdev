import sim.*;
import java.nio.file.*;
import java.util.*;

public final class Ir2Tlcs900PhiWebAndBitTestTest {
    private static void require(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static String translateAndOpt(Path dir, String name, String ir) throws Exception {
        Path in = dir.resolve(name + ".ll"), out = dir.resolve(name + ".asm");
        Files.writeString(in, ir);
        Process p = new ProcessBuilder("java", "-cp", Path.of("").toAbsolutePath().toString(),
            "Ir2Tlcs900", in.toString(), "-o", out.toString())
            .redirectErrorStream(true).redirectOutput(dir.resolve(name + ".log").toFile()).start();
        require(p.waitFor() == 0, "Ir2Tlcs900 failed: " + Files.readString(dir.resolve(name + ".log")));
        Process o = new ProcessBuilder("java", "-cp", Path.of("").toAbsolutePath().toString(),
            "AsmOptimizer", out.toString())
            .redirectErrorStream(true).redirectOutput(dir.resolve(name + ".opt.log").toFile()).start();
        require(o.waitFor() == 0, "AsmOptimizer failed: " + Files.readString(dir.resolve(name + ".opt.log")));
        return Files.readString(out);
    }

    private static int runFn(Path dir, String name, String asmText, int arg0, int arg1) throws Exception {
        var lines = new ArrayList<>(Arrays.asList(asmText.split("\\R")));
        lines.removeIf(s -> s.strip().startsWith("include") || s.strip().equals("end")
            || s.strip().startsWith("START_OF_RAM") || s.strip().startsWith("RAMDB")
            || s.strip().startsWith("cpu\t") || s.strip().startsWith("maxmode"));
        var wrapped = new ArrayList<String>();
        wrapped.add("    org 0200000h");
        wrapped.add("_g0 equ 04010h");
        wrapped.add("_g1 equ 04011h");
        wrapped.add("_start:");
        wrapped.add("    ld xsp, 06b00h");
        wrapped.add("    pushw " + (arg1 & 0xffff));
        wrapped.add("    pushw " + (arg0 & 0xffff));
        wrapped.add("    call _" + name);
        wrapped.add("    add xsp, 4");
        wrapped.add("    ld (04000h), l");
        wrapped.add("    halt");
        wrapped.addAll(lines);
        wrapped.add("    end");
        byte[] bin = AsmOptimizerOldIndexTest.assemble(dir, name + "_" + arg0 + "_" + arg1, wrapped);
        Memory mem = new Memory(bin);
        Registers reg = new Registers();
        reg.setPC(0x200000); reg.setSR(0x0800);
        Cpu cpu = new Cpu(mem, reg);
        int steps = 0;
        while (!cpu.isHalted() && steps++ < 50000) cpu.step();
        require(cpu.isHalted(), name + " did not halt");
        return mem.readByte(0x4000) & 0xff;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("phiweb-bittest-");
        String bitIr = """
            @g0 = dso_local global i8 0, align 1
            @g1 = dso_local global i8 0, align 1
            define dso_local zeroext i8 @bittest(i8 noundef zeroext %0, i8 noundef zeroext %1) {
              %3 = zext i8 %0 to i32
              %4 = and i32 %3, 4
              %5 = icmp ne i32 %4, 0
              %6 = icmp ugt i8 %1, 12
              %7 = select i1 %5, i1 %6, i1 false
              %8 = load i8, ptr @g1, align 1
              br i1 %7, label %9, label %11
            9:
              %10 = add i8 %1, 10
              br label %11
            11:
              %12 = phi i8 [ %10, %9 ], [ %1, %2 ]
              %13 = and i32 %3, 8
              %14 = icmp ne i32 %13, 0
              %15 = icmp ult i8 %12, 240
              %16 = select i1 %14, i1 %15, i1 false
              br i1 %16, label %17, label %19
            17:
              %18 = add i8 %12, 20
              br label %19
            19:
              %20 = phi i8 [ %18, %17 ], [ %12, %11 ]
              %21 = add i8 %20, %8
              ret i8 %21
            }
            """;
        String bitAsm = translateAndOpt(dir, "bittest", bitIr);
        require(bitAsm.contains("cmp_false_0"), "expected non-empty PHI edge label:\n" + bitAsm);
        require(!bitAsm.contains("cmp_false_1") && bitAsm.contains("Z, .Lbb_bittest_19"),
            "expected no empty-PHI cmp_false_1 trampoline:\n" + bitAsm);
        require(!bitAsm.contains("and xwa,"), "expected narrowed byte bit tests:\n" + bitAsm);
        for (int mask : new int[]{0, 4, 8, 12, 0xff}) {
            for (int x : new int[]{0, 12, 13, 235, 245}) {
                int expected = x;
                if ((mask & 4) != 0 && expected > 12) expected = (expected + 10) & 0xff;
                if ((mask & 8) != 0 && expected < 240) expected = (expected + 20) & 0xff;
                int actual = runFn(dir, "bittest", bitAsm, mask, x);
                require(actual == expected, "bittest mismatch mask=" + mask + " x=" + x + ": " + actual + " vs " + expected);
            }
        }
        String phiIr = """
            define dso_local zeroext i8 @phiweb(i8 noundef zeroext %0, i8 noundef zeroext %1) {
              %3 = icmp eq i8 %0, 0
              br i1 %3, label %19, label %4
            4:
              br label %5
            5:
              %6 = phi i8 [ 0, %4 ], [ %17, %14 ]
              %7 = phi i8 [ %1, %4 ], [ %15, %14 ]
              %8 = phi i8 [ 1, %4 ], [ %16, %14 ]
              %9 = and i8 %6, 1
              %10 = icmp eq i8 %9, 0
              br i1 %10, label %11, label %14
            11:
              %12 = add i8 %7, %8
              %13 = add i8 %8, 2
              br label %14
            14:
              %15 = phi i8 [ %7, %5 ], [ %12, %11 ]
              %16 = phi i8 [ %8, %5 ], [ %13, %11 ]
              %17 = add i8 %6, 1
              %18 = icmp eq i8 %17, %0
              br i1 %18, label %19, label %5
            19:
              %20 = phi i8 [ %1, %2 ], [ %15, %14 ]
              ret i8 %20
            }
            """;
        String phiAsm = translateAndOpt(dir, "phiweb", phiIr);
        require(!phiAsm.contains("phi_edge_"), "expected header/latch PHI coalescing with no backedge copies:\n" + phiAsm);
        for (int n : new int[]{0, 1, 2, 5, 10}) {
            for (int init : new int[]{0, 7, 250}) {
                int acc = init, step = 1;
                for (int i = 0; i < n; i++) {
                    if ((i & 1) == 0) { acc = (acc + step) & 0xff; step = (step + 2) & 0xff; }
                }
                int actual = runFn(dir, "phiweb", phiAsm, n, init);
                require(actual == acc, "phiweb mismatch n=" + n + " init=" + init + ": " + actual + " vs " + acc);
            }
        }
        String swapIr = """
            define dso_local zeroext i8 @phiswap(i8 noundef zeroext %0, i8 noundef zeroext %1) {
              %3 = icmp eq i8 %0, 0
              br i1 %3, label %12, label %4
            4:
              br label %5
            5:
              %6 = phi i8 [ 0, %4 ], [ %10, %5 ]
              %7 = phi i8 [ %1, %4 ], [ %8, %5 ]
              %8 = phi i8 [ 3, %4 ], [ %9, %5 ]
              %9 = add i8 %7, %8
              %10 = add i8 %6, 1
              %11 = icmp eq i8 %10, %0
              br i1 %11, label %12, label %5
            12:
              %13 = phi i8 [ %1, %2 ], [ %7, %5 ]
              ret i8 %13
            }
            """;
        String swapAsm = translateAndOpt(dir, "phiswap", swapIr);
        for (int n : new int[]{0, 1, 2, 3, 6, 9}) {
            for (int init : new int[]{1, 5, 200}) {
                int a = init, b = 3;
                for (int i = 0; i < n; i++) {
                    int next = (a + b) & 0xff;
                    a = b;
                    b = next;
                }
                int expected = n == 0 ? init : a;
                if (n > 0) {
                    a = init; b = 3;
                    for (int i = 0; i < n - 1; i++) {
                        int next = (a + b) & 0xff;
                        a = b;
                        b = next;
                    }
                    expected = a;
                }
                int actual = runFn(dir, "phiswap", swapAsm, n, init);
                require(actual == expected, "phiswap mismatch n=" + n + " init=" + init + ": " + actual + " vs " + expected);
            }
        }
        System.out.println("Ir2Tlcs900PhiWebAndBitTestTest: PASS");
    }
}
