import sim.*;
import java.nio.file.*;
import java.util.*;

/** Regression checks ensuring deferred zext/sext indices keep their source SSA
 *  value live until the consuming GEP across stack compaction, bank-chain
 *  coalescing, and PHI coalescing (fixes MIX Gems/Vexed _*_printl clobber). */
public final class Ir2Tlcs900DeferredExtLivenessTest {
    private static int checks;

    private static void require(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    private static String translate(Path dir, String name, String ir) throws Exception {
        Path sub = Files.createDirectories(dir.resolve(name));
        Path in = sub.resolve(name + ".ll"), out = sub.resolve(name + ".asm");
        Files.writeString(in, ir);
        String cp = Path.of("").toAbsolutePath().toString();
        Process p = new ProcessBuilder("java", "-cp", cp, "Ir2Tlcs900", in.toString(), "-o", out.toString())
            .redirectErrorStream(true).redirectOutput(sub.resolve("ir.log").toFile()).start();
        require(p.waitFor(180, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0,
            "Ir2Tlcs900 failed (" + name + "): " + Files.readString(sub.resolve("ir.log")));
        Process o = new ProcessBuilder("java", "-cp", cp, "AsmOptimizer", out.toString())
            .redirectErrorStream(true).redirectOutput(sub.resolve("opt.log").toFile()).start();
        require(o.waitFor() == 0, "AsmOptimizer failed (" + name + "): " + Files.readString(sub.resolve("opt.log")));
        return Files.readString(out);
    }

    private static Memory runFn(Path dir, String name, String asm, int[] argBytes, int... args) throws Exception {
        var lines = new ArrayList<>(Arrays.asList(asm.split("\\R")));
        lines.removeIf(s -> s.strip().startsWith("include") || s.strip().equals("end") || s.strip().startsWith("org")
            || s.strip().startsWith("START_OF_RAM") || s.strip().startsWith("RAMDB") || s.strip().startsWith("RAMDW")
            || s.strip().startsWith("RAMBUF") || s.strip().startsWith("RAMDD") || s.strip().startsWith("cpu\t") || s.strip().startsWith("maxmode"));
        var wrapped = new ArrayList<String>();
        wrapped.add("    org 0200000h");
        wrapped.add("_start:");
        wrapped.add("    ld xsp, 06b00h");
        int totalPush = 0;
        for (int i = args.length - 1; i >= 0; i--) {
            if (argBytes[i] == 4) {
                wrapped.add("    ld xwa, " + Integer.toUnsignedLong(args[i]));
                wrapped.add("    push xwa");
                totalPush += 4;
            } else {
                wrapped.add("    pushw " + (args[i] & 0xffff));
                totalPush += 2;
            }
        }
        wrapped.add("    call _" + name);
        if (totalPush > 0) wrapped.add("    add xsp, " + totalPush);
        wrapped.add("    ld (04000h), xhl");
        wrapped.add("    halt");
        wrapped.addAll(lines);
        String tag = name + "_" + checks;
        byte[] bin = AsmOptimizerOldIndexTest.assemble(dir, tag, wrapped);
        Memory mem = new Memory(bin);
        Registers reg = new Registers();
        reg.setPC(0x200000);
        reg.setSR(0x0800);
        Cpu cpu = new Cpu(mem, reg);
        int steps = 0;
        while (!cpu.isHalted() && steps++ < 100000) cpu.step();
        require(cpu.isHalted(), name + " did not halt");
        return mem;
    }

    /** Exact MIX _gems_printl / _vexed_printl shape: %x is spilled to a stack slot
     *  (high register pressure), feeds a deferred zext %zx, then %row = shl %zy, 6
     *  is computed and spilled before the GEP consumes %zx. */
    private static void testStackCompactionAcrossDeferredZext(Path dir) throws Exception {
        String ir = """
            define dso_local void @plot_tile(i16 noundef zeroext %0, i16 noundef zeroext %1, i8 noundef zeroext %2, i16 noundef zeroext %3) {
              %5 = icmp eq i8 %2, 0
              br label %6

            6:
              %7 = phi i16 [ 0, %4 ], [ %27, %18 ]
              %8 = phi i16 [ %3, %4 ], [ %28, %18 ]
              %9 = phi i16 [ 1, %4 ], [ %29, %18 ]
              %10 = phi i16 [ 2, %4 ], [ %30, %18 ]
              %11 = phi i16 [ 3, %4 ], [ %31, %18 ]
              %12 = phi i16 [ 4, %4 ], [ %32, %18 ]
              %13 = phi i16 [ 5, %4 ], [ %33, %18 ]
              %14 = select i1 %5, i16 %7, i16 0
              %15 = add i16 %14, %0
              %16 = select i1 %5, i16 0, i16 %7
              %17 = add i16 %16, %1
              br label %18

            18:
              %19 = phi i16 [ %8, %6 ]
              %20 = zext i16 %17 to i32
              %21 = zext i16 %15 to i32
              %22 = shl nuw nsw i32 %20, 6
              %23 = getelementptr inbounds nuw i8, ptr inttoptr (i32 36864 to ptr), i32 %22
              %24 = getelementptr inbounds nuw i16, ptr %23, i32 %21
              store i16 %19, ptr %24, align 2
              %25 = add i16 %9, %10
              %26 = add i16 %11, %12
              %27 = add i16 %7, 1
              %28 = add i16 %19, 1
              %29 = add i16 %25, %13
              %30 = add i16 %26, 1
              %31 = add i16 %11, 1
              %32 = add i16 %12, 1
              %33 = add i16 %13, 1
              %34 = icmp eq i16 %27, 4
              br i1 %34, label %35, label %6

            35:
              ret void
            }
            """;
        String asm = translate(dir, "plot_tile", ir);
        // Horizontal: (x=13, y=17, dir=0, tile=0x144F) -> writes 4 cells at (13..16, 17)
        Memory mh = runFn(dir, "plot_tile", asm, new int[]{2, 2, 2, 2}, 13, 17, 0, 0x144F);
        for (int i = 0; i < 4; i++) {
            int addr = 0x9000 + (17 * 32 + 13 + i) * 2;
            require(mh.readWord(addr) == 0x144F + i,
                String.format("horiz cell %d at 0x%04X: got 0x%04X", i, addr, mh.readWord(addr)));
        }
        // Vertical: (x=3, y=5, dir=1, tile=0x2200) -> writes 4 cells at (3, 5..8)
        Memory mv = runFn(dir, "plot_tile", asm, new int[]{2, 2, 2, 2}, 3, 5, 1, 0x2200);
        for (int i = 0; i < 4; i++) {
            int addr = 0x9000 + ((5 + i) * 32 + 3) * 2;
            require(mv.readWord(addr) == 0x2200 + i,
                String.format("vert cell %d at 0x%04X: got 0x%04X", i, addr, mv.readWord(addr)));
        }
    }

    /** Loop PHI feeding a deferred zext whose next-iteration value is computed
     *  before the consuming GEP: PHI coalescing must see %idx live until the GEP. */
    private static void testPhiCoalescingAcrossDeferredZext(Path dir) throws Exception {
        String ir = """
            define dso_local void @fill_seq(i16 noundef zeroext %0) {
              br label %2

            2:
              %3 = phi i16 [ 0, %1 ], [ %5, %2 ]
              %4 = zext i16 %3 to i32
              %5 = add nuw nsw i16 %3, 1
              %6 = add i16 %0, %5
              %7 = getelementptr inbounds nuw i16, ptr inttoptr (i32 36864 to ptr), i32 %4
              store i16 %6, ptr %7, align 2
              %8 = icmp eq i16 %5, 6
              br i1 %8, label %9, label %2

            9:
              ret void
            }
            """;
        String asm = translate(dir, "fill_seq", ir);
        Memory m = runFn(dir, "fill_seq", asm, new int[]{2}, 100);
        for (int i = 0; i < 6; i++) {
            int got = m.readWord(0x9000 + i * 2);
            require(got == 100 + i + 1, "fill_seq[" + i + "]: expected " + (101 + i) + " got " + got);
        }
        require(m.readWord(0x9000 + 6 * 2) == 0, "fill_seq must not write past index 5");
    }

    /** Direct unit check of PhiSpillCoalescer.interference with refAliases:
     *  %src must interfere with %mid defined between deferred %ext and GEP use. */
    private static void testPhiSpillCoalescerRefAliases() {
        var bb = new Ir2Tlcs900.FuncTranslator.BasicBlock("entry", List.of(
            "%src = add i16 %0, 1",
            "%ext = zext i16 %src to i32",
            "%mid = add i16 %0, 2",
            "%ptr = getelementptr i16, ptr @buf, i32 %ext",
            "store i16 %mid, ptr %ptr, align 2",
            "ret void"
        ));
        var g = PhiSpillCoalescer.interference(
            List.of(bb),
            new LinkedHashSet<>(List.of("src", "mid")),
            Map.of("ext", "src"));
        require(g.get("src").contains("mid") && g.get("mid").contains("src"),
            "PhiSpillCoalescer must mark src/mid interfering across deferred ext: " + g);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("deferred-ext-liveness");
        testStackCompactionAcrossDeferredZext(dir);
        testPhiCoalescingAcrossDeferredZext(dir);
        testPhiSpillCoalescerRefAliases();
        System.out.println("Ir2Tlcs900DeferredExtLivenessTest: PASS (" + checks + " checks)");
    }
}
