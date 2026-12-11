import sim.*;
import java.nio.file.*;
import java.util.*;

/** Packed shl/and/or byte lanes, sunk constant-offset GEP stores and byte ALU
 * operands: translate, optimize, assemble and execute against a Java model. */
public final class Ir2Tlcs900LocalFoldsTest {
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
        require(p.waitFor() == 0, "Ir2Tlcs900 failed: " + Files.readString(sub.resolve("ir.log")));
        Process o = new ProcessBuilder("java", "-cp", cp, "AsmOptimizer", out.toString())
            .redirectErrorStream(true).redirectOutput(sub.resolve("opt.log").toFile()).start();
        require(o.waitFor() == 0, "AsmOptimizer failed: " + Files.readString(sub.resolve("opt.log")));
        return Files.readString(out);
    }
    private static Memory run(Path dir, String name, String asm, int arg0, int arg1) throws Exception {
        return runN(dir, name, asm, arg0, arg1);
    }
    private static Memory runN(Path dir, String name, String asm, int... args) throws Exception {
        var lines = new ArrayList<>(Arrays.asList(asm.split("\\R")));
        lines.removeIf(s -> s.strip().startsWith("include") || s.strip().equals("end")
            || s.strip().startsWith("START_OF_RAM") || s.strip().startsWith("RAMDB") || s.strip().startsWith("RAMDW")
            || s.strip().startsWith("RAMBUF") || s.strip().startsWith("RAMDD") || s.strip().startsWith("cpu\t") || s.strip().startsWith("maxmode"));
        var wrapped = new ArrayList<String>(List.of("    org 0200000h", "_out equ 04010h", "_tab equ 04100h", "_gptr equ 04020h",
            "_start:", "    ld xsp, 06b00h"));
        for (int i = args.length - 1; i >= 0; i--) wrapped.add("    pushw " + (args[i] & 0xffff));
        wrapped.addAll(List.of("    call _" + name, "    add xsp, " + 2 * args.length, "    ld (04000h), l", "    halt"));
        wrapped.addAll(lines);
        byte[] bin = AsmOptimizerOldIndexTest.assemble(dir, name + "_" + Arrays.toString(args).replaceAll("[^0-9a-z]+", "_"), wrapped);
        Memory mem = new Memory(bin);
        Registers reg = new Registers(); reg.setPC(0x200000); reg.setSR(0x0800);
        Cpu cpu = new Cpu(mem, reg);
        int steps = 0;
        while (!cpu.isHalted() && steps++ < 50000) cpu.step();
        require(cpu.isHalted(), name + " did not halt");
        return mem;
    }
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("ir-local-folds-");
        String ir = """
            @out = dso_local global [8 x i8] zeroinitializer, align 2
            define dso_local zeroext i8 @packed(i8 noundef zeroext %0, i8 noundef zeroext %1) {
              %3 = zext i8 %0 to i16
              %4 = add i16 %3, 3
              %5 = zext i8 %1 to i16
              %6 = mul i16 %5, 5
              %7 = and i8 %0, 1
              %8 = zext i8 %7 to i32
              %9 = shl nuw nsw i32 %8, 2
              %10 = getelementptr inbounds nuw i8, ptr @out, i32 %9
              %11 = getelementptr inbounds nuw i8, ptr %10, i32 2
              %12 = or i16 %4, 6144
              store i16 %12, ptr %10, align 2
              %13 = shl i16 %6, 8
              %14 = and i16 %4, 255
              %15 = or disjoint i16 %13, %14
              store i16 %15, ptr %11, align 2
              %16 = load i8, ptr %10, align 1
              %17 = add i8 %16, %1
              %18 = xor i8 %17, %0
              ret i8 %18
            }
            """;
        String asm = translate(dir, "packed", ir);
        require(asm.contains("ld w, ") || asm.contains("\tld w,"), "byte lane select emitted:\n" + asm);
        for (int a : new int[]{0, 1, 2, 3, 127, 128, 200, 254, 255})
            for (int b : new int[]{0, 1, 51, 52, 100, 255}) {
                Memory m = run(dir, "packed", asm, a, b);
                int x = (a + 3) & 0xffff, y = (b * 5) & 0xffff;
                int base = 0x4010 + ((a & 1) << 2);
                int first = (x | 6144) & 0xffff, second = ((y << 8) | (x & 0xff)) & 0xffff;
                require(m.readWord(base) == first, "first word a=" + a + " b=" + b);
                require(m.readWord(base + 2) == second, "packed word a=" + a + " b=" + b + ": "
                    + Integer.toHexString(m.readWord(base + 2)) + " vs " + Integer.toHexString(second));
                int ret = (((first & 0xff) + b) ^ a) & 0xff;
                require((m.readByte(0x4000) & 0xff) == ret, "return a=" + a + " b=" + b);
            }
        String chains = """
            define dso_local zeroext i8 @chain(i8 noundef zeroext %0, i8 noundef zeroext %1) {
              %3 = zext i8 %0 to i16
              %4 = icmp ugt i16 %3, 10
              %5 = zext i8 %1 to i16
              %6 = add nuw nsw i16 %5, 8
              %7 = icmp ult i16 %6, 200
              %8 = select i1 %4, i1 %7, i1 false
              %9 = icmp ne i8 %0, %1
              %10 = select i1 %8, i1 %9, i1 false
              br i1 %10, label %11, label %12
            11:
              br label %12
            12:
              %13 = phi i8 [ 7, %11 ], [ 3, %2 ]
              ret i8 %13
            }
            define dso_local zeroext i8 @orchain(i8 noundef zeroext %0, i8 noundef zeroext %1) {
              %3 = icmp eq i8 %0, 0
              %4 = icmp ugt i8 %1, 100
              %5 = or i1 %3, %4
              %6 = icmp eq i8 %0, %1
              %7 = select i1 %6, i1 true, i1 %5
              br i1 %7, label %8, label %9
            8:
              ret i8 1
            9:
              ret i8 2
            }
            define dso_local zeroext i8 @nested(i8 noundef zeroext %0, i8 noundef zeroext %1) {
              %3 = icmp ult i8 %0, 200
              %4 = icmp ugt i8 %1, 3
              %5 = icmp ne i8 %0, 17
              %6 = and i1 %4, %5
              %7 = icmp slt i8 %1, 90
              %8 = select i1 %6, i1 %7, i1 false
              %9 = select i1 %3, i1 %8, i1 false
              br i1 %9, label %10, label %11
            10:
              ret i8 5
            11:
              ret i8 9
            }
            """;
        String chainAsm = translate(dir, "chains", chains);
        for (String f : List.of("chain", "orchain", "nested")) {
            String body = chainAsm.substring(chainAsm.indexOf("_" + f + ":"));
            body = body.substring(0, body.indexOf("\tret") + 4);
            require(!body.contains("scc"), f + " materialized a boolean:\n" + body);
        }
        for (int a : new int[]{0, 1, 3, 4, 10, 11, 17, 89, 90, 100, 101, 191, 192, 199, 200, 255})
            for (int b : new int[]{0, 1, 3, 4, 10, 17, 89, 90, 100, 101, 191, 192, 200, 255}) {
                int chain = a > 10 && b + 8 < 200 && a != b ? 7 : 3;
                int orchain = a == b || a == 0 || b > 100 ? 1 : 2;
                int nested = a < 200 && b > 3 && a != 17 && (byte) b < 90 ? 5 : 9;
                require((run(dir, "chain", chainAsm, a, b).readByte(0x4000) & 0xff) == chain, "chain " + a + "," + b);
                require((run(dir, "orchain", chainAsm, a, b).readByte(0x4000) & 0xff) == orchain, "orchain " + a + "," + b);
                require((run(dir, "nested", chainAsm, a, b).readByte(0x4000) & 0xff) == nested, "nested " + a + "," + b);
            }
        String strideIr = """
            @tab = dso_local global [4 x [290 x i16]] zeroinitializer, align 2
            @gptr = dso_local global ptr null, align 4
            define dso_local void @sel(i8 noundef zeroext %0, i8 noundef zeroext %1) {
              %3 = zext i8 %0 to i32
              %4 = getelementptr inbounds nuw [290 x i16], ptr @tab, i32 %3
              store ptr %4, ptr @gptr, align 4
              ret void
            }
            """;
        String strideAsm = translate(dir, "stride", strideIr);
        require(strideAsm.contains("_C9H_mul32"), "large non-reducible stride uses the 32-bit multiply helper");
        for (int i = 0; i < 4; i++) {
            int got = run(dir, "sel", strideAsm, i, 0).readDword(0x4020);
            require(got == 0x4100 + i * 580, "GEP base survives the multiply helper, index " + i + ": " + Integer.toHexString(got));
        }
        String attrIr = """
            define internal fastcc zeroext i8 @attrs(i8 noundef zeroext %0, i8 noundef zeroext range(i8 0, 2) %1, i8 noundef zeroext range(i8 0, 2) %2, i16 noundef signext range(i16 -3, 5) %3, ptr noundef writeonly initializes((0, 4)) captures(none) %4) {
              %6 = zext i8 %1 to i16
              %7 = shl i16 %6, 1
              %8 = zext i8 %2 to i16
              %9 = shl i16 %8, 2
              %10 = add i16 %7, %9
              %11 = zext i8 %0 to i16
              %12 = add i16 %10, %11
              %13 = shl i16 %3, 3
              %14 = add i16 %12, %13
              %15 = trunc i16 %14 to i8
              ret i8 %15
            }
            """;
        String attrAsm = translate(dir, "attrs", attrIr);
        for (int a0 : new int[]{0, 1, 9})
            for (int b : new int[]{0, 1})
                for (int c : new int[]{0, 1})
                    for (int d : new int[]{-3, 0, 4}) {
                        int got = runN(dir, "attrs", attrAsm, a0, b, c, d, 0).readByte(0x4000) & 0xff;
                        int want = (a0 + 2 * b + 4 * c + 8 * d) & 0xff;
                        require(got == want, "range-attributed parameters " + a0 + "," + b + "," + c + "," + d + ": " + got + " vs " + want);
                    }
        System.out.println("Ir2Tlcs900LocalFoldsTest: PASS (" + checks + " checks)");
    }
}
