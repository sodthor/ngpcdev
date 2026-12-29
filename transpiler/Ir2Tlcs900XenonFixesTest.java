import sim.*;
import java.nio.file.*;
import java.util.*;

/** End-to-end regression checks for the generic backend/optimizer/simulator fixes
 *  exposed by the Xenon LLVM port and its soundness audit. */
public final class Ir2Tlcs900XenonFixesTest {
    private static int checks;

    private static void require(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    private static String translate(Path dir, String name, String ir) throws Exception {
        Path sub = Files.createDirectories(dir.resolve(name));
        Path in = sub.resolve(name + ".ll"), out = sub.resolve(name + ".asm");
        Files.writeString(in, ir);
        String cp = System.getProperty("java.class.path", Path.of("").toAbsolutePath().toString());
        Process p = new ProcessBuilder("java", "-cp", cp, "Ir2Tlcs900", in.toString(), "-o", out.toString())
            .redirectErrorStream(true).redirectOutput(sub.resolve("ir.log").toFile()).start();
        require(p.waitFor(180, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0,
            "Ir2Tlcs900 failed or hung (" + name + "): " + Files.readString(sub.resolve("ir.log")));
        Process o = new ProcessBuilder("java", "-cp", cp, "AsmOptimizer", out.toString())
            .redirectErrorStream(true).redirectOutput(sub.resolve("opt.log").toFile()).start();
        require(o.waitFor() == 0, "AsmOptimizer failed (" + name + "): " + Files.readString(sub.resolve("opt.log")));
        return Files.readString(out);
    }

    private static int runFn(Path dir, String name, String asm, String extraEqus, int[] argBytes, int... args) throws Exception {
        var lines = new ArrayList<>(Arrays.asList(asm.split("\\R")));
        lines.removeIf(s -> s.strip().startsWith("include") || s.strip().equals("end") || s.strip().startsWith("org")
            || s.strip().startsWith("START_OF_RAM") || s.strip().startsWith("RAMDB") || s.strip().startsWith("RAMDW")
            || s.strip().startsWith("RAMBUF") || s.strip().startsWith("RAMDD") || s.strip().startsWith("cpu\t") || s.strip().startsWith("maxmode"));
        var wrapped = new ArrayList<String>();
        wrapped.add("    org 0200000h");
        if (extraEqus != null && !extraEqus.isBlank()) wrapped.addAll(Arrays.asList(extraEqus.split("\\R")));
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
        while (!cpu.isHalted() && steps++ < 50000) cpu.step();
        require(cpu.isHalted(), name + " did not halt");
        return mem.readDword(0x4000);
    }

    private static void testSelectPtr(Path dir) throws Exception {
        String ir = """
            @a = dso_local constant [2 x i16] [i16 4660, i16 22136], align 2
            @b = dso_local constant [2 x i16] [i16 39612, i16 57005], align 2
            define dso_local zeroext i16 @selptr(i8 noundef zeroext %0) {
              %2 = icmp eq i8 %0, 0
              %3 = select i1 %2, ptr @a, ptr @b
              %4 = load i16, ptr %3, align 2
              ret i16 %4
            }
            """;
        String asm = translate(dir, "selptr", ir);
        require((runFn(dir, "selptr", asm, "", new int[]{2}, 0) & 0xffff) == 0x1234, "select ptr true arm");
        require((runFn(dir, "selptr", asm, "", new int[]{2}, 1) & 0xffff) == 0x9abc, "select ptr false arm");
    }

    private static void testFastccAndUnsupportedThrows(Path dir) throws Exception {
        String ir = """
            define internal fastcc zeroext i16 @helper(i16 noundef zeroext %0) {
              %2 = add i16 %0, 7
              ret i16 %2
            }
            define dso_local zeroext i16 @caller(i16 noundef zeroext %0) {
              %2 = tail call fastcc zeroext i16 @helper(i16 noundef zeroext %0)
              ret i16 %2
            }
            """;
        String asm = translate(dir, "fastcc", ir);
        require(!asm.contains("; TODO"), "fastcc call must not emit TODO");
        require((runFn(dir, "caller", asm, "", new int[]{2}, 100) & 0xffff) == 107, "fastcc call result");

        Path sub = Files.createDirectories(dir.resolve("unsupported"));
        Path in = sub.resolve("bad.ll"), out = sub.resolve("bad.asm");
        Files.writeString(in, """
            define dso_local i32 @bad(ptr %0) {
              %2 = atomicrmw add ptr %0, i32 1 monotonic
              ret i32 %2
            }
            """);
        String cp = System.getProperty("java.class.path", Path.of("").toAbsolutePath().toString());
        Process p = new ProcessBuilder("java", "-cp", cp, "Ir2Tlcs900", in.toString(), "-o", out.toString())
            .redirectErrorStream(true).redirectOutput(sub.resolve("bad.log").toFile()).start();
        require(p.waitFor() != 0, "unsupported instruction must fail instead of emitting TODO");
    }

    private static void testBitreverseAndRotates(Path dir) throws Exception {
        String ir = """
            declare i8 @llvm.bitreverse.i8(i8)
            declare i8 @llvm.fshl.i8(i8, i8, i8)
            declare i16 @llvm.fshr.i16(i16, i16, i16)
            declare i32 @llvm.fshl.i32(i32, i32, i32)
            define dso_local zeroext i8 @brev(i8 noundef zeroext %0) {
              %2 = call i8 @llvm.bitreverse.i8(i8 %0)
              ret i8 %2
            }
            define dso_local zeroext i8 @brev2(i8 noundef zeroext %0) {
              %2 = and i8 %0, 3
              %3 = call i8 @llvm.bitreverse.i8(i8 %2)
              ret i8 %3
            }
            define dso_local zeroext i8 @brev2_or24(i8 noundef zeroext %0) {
              %2 = and i8 %0, 3
              %3 = or disjoint i8 %2, 24
              %4 = call i8 @llvm.bitreverse.i8(i8 %3)
              ret i8 %4
            }
            define dso_local zeroext i8 @brev1(i8 noundef zeroext %0) {
              %2 = and i8 %0, 1
              %3 = call i8 @llvm.bitreverse.i8(i8 %2)
              ret i8 %3
            }
            define dso_local zeroext i8 @rot8(i8 noundef zeroext %0) {
              %2 = call i8 @llvm.fshl.i8(i8 %0, i8 %0, i8 5)
              ret i8 %2
            }
            define dso_local zeroext i16 @rot16(i16 noundef zeroext %0) {
              %2 = call i16 @llvm.fshr.i16(i16 %0, i16 %0, i16 11)
              ret i16 %2
            }
            define dso_local i32 @rot32_16(i32 noundef %0) {
              %2 = call i32 @llvm.fshl.i32(i32 %0, i32 %0, i32 16)
              ret i32 %2
            }
            define dso_local i32 @rot32_25(i32 noundef %0) {
              %2 = call i32 @llvm.fshl.i32(i32 %0, i32 %0, i32 25)
              ret i32 %2
            }
            """;
        String asm = translate(dir, "bitops", ir);
        require(!asm.contains("rl 1, w"), "bitreverse uses SWAR/known-bits instead of 8x shift loop:\n" + asm);
        for (int v : new int[]{0x00, 0x01, 0x02, 0x03, 0x1b, 0x80, 0x0f, 0xa5, 0xc3, 0xff}) {
            int want = Integer.reverse(v) >>> 24;
            int got = runFn(dir, "brev", asm, "", new int[]{2}, v) & 0xff;
            require(got == want, "bitreverse " + v + ": " + got + " vs " + want);
            int want2 = Integer.reverse(v & 3) >>> 24;
            require((runFn(dir, "brev2", asm, "", new int[]{2}, v) & 0xff) == want2, "brev2 " + v);
            int want24 = Integer.reverse((v & 3) | 24) >>> 24;
            require((runFn(dir, "brev2_or24", asm, "", new int[]{2}, v) & 0xff) == want24, "brev2_or24 " + v);
            int want1 = Integer.reverse(v & 1) >>> 24;
            require((runFn(dir, "brev1", asm, "", new int[]{2}, v) & 0xff) == want1, "brev1 " + v);
            int wantR8 = ((v << 5) | (v >>> 3)) & 0xff;
            int gotR8 = runFn(dir, "rot8", asm, "", new int[]{2}, v) & 0xff;
            require(gotR8 == wantR8, "rot8 " + v + ": " + gotR8 + " vs " + wantR8);
        }
        for (int v : new int[]{0x0000, 0x1234, 0x8001, 0xabcd, 0xffff}) {
            int want = ((v >>> 11) | (v << 5)) & 0xffff;
            int got = runFn(dir, "rot16", asm, "", new int[]{2}, v) & 0xffff;
            require(got == want, "rot16 " + Integer.toHexString(v));
        }
        for (int v : new int[]{0x12345678, 0x80000001, 0xdeadbeef}) {
            require(runFn(dir, "rot32_16", asm, "", new int[]{4}, v) == Integer.rotateLeft(v, 16), "rot32_16");
            require(runFn(dir, "rot32_25", asm, "", new int[]{4}, v) == Integer.rotateLeft(v, 25), "rot32_25");
        }
    }

    private static void testStructArrayZeroInitializer(Path dir) throws Exception {
        String ir = """
            %struct.Rec = type { i16, i8, i8 }
            @recs = dso_local constant [4 x %struct.Rec] [
              %struct.Rec { i16 111, i8 1, i8 2 },
              %struct.Rec zeroinitializer,
              %struct.Rec zeroinitializer,
              %struct.Rec { i16 444, i8 7, i8 8 }
            ], align 2
            define dso_local zeroext i16 @readrec(i8 noundef zeroext %0) {
              %2 = zext i8 %0 to i32
              %3 = getelementptr inbounds [4 x %struct.Rec], ptr @recs, i32 0, i32 %2, i32 0
              %4 = load i16, ptr %3, align 2
              ret i16 %4
            }
            """;
        String asm = translate(dir, "structzero", ir);
        int[] want = {111, 0, 0, 444};
        for (int i = 0; i < want.length; i++) {
            int got = runFn(dir, "readrec", asm, "", new int[]{2}, i) & 0xffff;
            require(got == want[i], "struct array zeroinitializer index " + i + ": " + got + " vs " + want[i]);
        }
    }

    private static void testSigned16MulAndLshrBound(Path dir) throws Exception {
        String ir = """
            define dso_local i32 @smul(i16 noundef signext %0, i8 noundef zeroext %1) {
              %3 = sext i16 %0 to i32
              %4 = zext i8 %1 to i32
              %5 = mul nsw i32 %3, %4
              ret i32 %5
            }
            define dso_local i32 @lshr_mul(i32 noundef %0, i16 noundef signext %1) {
              %3 = lshr i32 %0, 2
              %4 = sext i16 %1 to i32
              %5 = mul i32 %3, %4
              ret i32 %5
            }
            """;
        String asm = translate(dir, "mulbounds", ir);
        String smulBody = asm.substring(asm.indexOf("_smul:"), asm.indexOf("_lshr_mul:"));
        require(smulBody.contains("muls xwa, hl"), "sext i16 * zext i8 should use muls xwa, hl:\n" + smulBody);
        for (int a : new int[]{-32768, -123, -1, 0, 1, 123, 32767})
            for (int b : new int[]{0, 1, 127, 255}) {
                int got = runFn(dir, "smul", asm, "", new int[]{2, 2}, a, b);
                require(got == a * b, "smul " + a + "*" + b + ": " + got);
            }
        // Unbounded i32 lshr by 2 can be 0x3FFFFFFF (> 0x7FFF); must NOT use muls xwa, hl.
        int big = 0x80000004;
        int got = runFn(dir, "lshr_mul", asm, "", new int[]{4, 2}, big, 3);
        int want = (big >>> 2) * 3;
        require(got == want, "lshr_mul unbounded i32: " + Integer.toHexString(got) + " vs " + Integer.toHexString(want));
    }

    private static void testSigned16IndexBound(Path dir) throws Exception {
        // Index in [0, 0x5000], stride 2 -> byte offset up to 0xA000 (> 0x7FFF, <= 0xFFFF).
        // TLCS-900 (xhl+wa) sign-extends WA, so offsets > 0x7FFF MUST NOT use (xhl+wa).
        String ir = """
            @big = external dso_local global [30000 x i16], align 2
            define dso_local zeroext i16 @bigload(i16 noundef zeroext %0) {
              %2 = and i16 %0, 20479
              %3 = zext i16 %2 to i32
              %4 = getelementptr inbounds i16, ptr @big, i32 %3
              %5 = load i16, ptr %4, align 2
              ret i16 %5
            }
            """;
        String asm = translate(dir, "bigidx", ir);
        require(!asm.contains("(xhl+wa)"), "offset > 0x7FFF must not use signed (xhl+wa):\n" + asm);
        // Place _big at 0x200000 - 0x4000? Even simpler: point _big to 0x200000 and verify a
        // ROM/RAM word or point _big to 0x200000 - 0x8000? No, let's check address directly with a GEP returning ptr:
        String irAddr = """
            @big = external dso_local global [30000 x i16], align 2
            define dso_local ptr @bigaddr(i16 noundef zeroext %0) {
              %2 = and i16 %0, 20479
              %3 = zext i16 %2 to i32
              %4 = getelementptr inbounds i16, ptr @big, i32 %3
              ret ptr %4
            }
            """;
        String asmAddr = translate(dir, "bigaddr", irAddr);
        int idx = 0x4800; // byte offset = 0x9000 (would sign-extend to -0x7000 if (xhl+wa) were used)
        int got = runFn(dir, "bigaddr", asmAddr, "_big equ 0210000h", new int[]{2}, idx);
        require(got == 0x210000 + idx * 2, "bigaddr offset 0x9000: " + Integer.toHexString(got));
    }

    private static void testMixedWidthBankChain(Path dir) throws Exception {
        // Force enough live values to occupy all bank-0 regs (BC, DE, IX, IY, IZ) plus a
        // mixed-width bank-1 chain where an i16 value (%k16) is defined in entry, an i8 value
        // (%n8) is defined and consumed in a middle block (live range disjoint from %k16 on
        // the middle path or after), and %k16 is read in a later block emitted AFTER %n8.
        // Every value is used >= 3 times so assignBankChains promotes them into bank registers.
        String ir = """
            @sink = dso_local global [8 x i16] zeroinitializer, align 2
            declare void @barrier()
            define dso_local zeroext i16 @mixedbank(i16 noundef zeroext %0, i16 noundef zeroext %1, i16 noundef zeroext %2, i16 noundef zeroext %3, i16 noundef zeroext %4, i16 noundef zeroext %5, i8 noundef zeroext %6) {
            entry:
              %a = add i16 %0, 1
              %b = add i16 %1, 2
              %c = add i16 %2, 3
              %d = add i16 %3, 4
              %e = add i16 %4, 5
              %f = add i16 %5, 6
              %cond = icmp eq i8 %6, 0
              br i1 %cond, label %left, label %right
            left:
              %k16 = xor i16 %5, 49152
              %k1 = add i16 %k16, %a
              store i16 %k1, ptr @sink, align 2
              %k2 = add i16 %k16, %b
              store i16 %k2, ptr getelementptr inbounds ([8 x i16], ptr @sink, i32 0, i32 1), align 2
              %k3 = add i16 %k16, %c
              store i16 %k3, ptr getelementptr inbounds ([8 x i16], ptr @sink, i32 0, i32 2), align 2
              br label %after_left
            right:
              %n8 = xor i8 %6, 85
              %z1 = zext i8 %n8 to i16
              %r1 = add i16 %z1, %a
              store i16 %r1, ptr @sink, align 2
              %z2 = zext i8 %n8 to i16
              %r2 = add i16 %z2, %b
              store i16 %r2, ptr getelementptr inbounds ([8 x i16], ptr @sink, i32 0, i32 1), align 2
              %z3 = zext i8 %n8 to i16
              %r3 = add i16 %z3, %c
              store i16 %r3, ptr getelementptr inbounds ([8 x i16], ptr @sink, i32 0, i32 2), align 2
              %z4 = zext i8 %n8 to i16
              %r4 = add i16 %z4, %d
              %r5 = add i16 %r4, %e
              %r6 = add i16 %r5, %f
              ret i16 %r6
            after_left:
              ; Emitted AFTER `right` (which wrote the i8 %n8 into the shared bank reg),
              ; but reached ONLY from `left` (which wrote the i16 %k16 with high bits 0xC000).
              %s1 = add i16 %k16, %d
              %s2 = add i16 %s1, %e
              %s3 = add i16 %s2, %f
              ret i16 %s3
            }
            """;
        String asm = translate(dir, "mixedbank", ir);
        // Confirm bank register allocation actually triggered in this function.
        require(asm.contains("bc1") || asm.contains("de1") || asm.contains("hl1") || asm.contains("wa1")
            || asm.contains("rc1") || asm.contains("re1") || asm.contains("rl1") || asm.contains("ra1"),
            "test must exercise bank registers:\n" + asm);
        int gotLeft = runFn(dir, "mixedbank", asm, "_sink equ 04200h",
            new int[]{2, 2, 2, 2, 2, 2, 2}, 10, 20, 30, 40, 50, 0x0064, 0) & 0xffff;
        int wantLeft = ((0x0064 ^ 0xC000) + (40 + 4) + (50 + 5) + (0x0064 + 6)) & 0xffff;
        require(gotLeft == wantLeft, "mixed-width bank chain high byte preserved: "
            + Integer.toHexString(gotLeft) + " vs " + Integer.toHexString(wantLeft));
        int gotRight = runFn(dir, "mixedbank", asm, "_sink equ 04200h",
            new int[]{2, 2, 2, 2, 2, 2, 2}, 10, 20, 30, 40, 50, 0x0064, 3) & 0xffff;
        int wantRight = ((3 ^ 85) + (40 + 4) + (50 + 5) + (0x0064 + 6)) & 0xffff;
        require(gotRight == wantRight, "mixed-width bank chain byte path: "
            + Integer.toHexString(gotRight) + " vs " + Integer.toHexString(wantRight));
    }

    private static void testThreeCompareSelect(Path dir) throws Exception {
        // Three single-use comparisons feeding one select + br used to make
        // sinkSingleUseComparisons swap them back and forth forever.
        String ir = """
            define dso_local zeroext i8 @three(i8 noundef zeroext %0, i8 noundef zeroext %1) {
            entry:
              %a = icmp eq i8 %1, 0
              %b = icmp ne i8 %0, 0
              %c = icmp uge i8 %0, %1
              %s = select i1 %a, i1 %b, i1 %c
              br i1 %s, label %yes, label %no
            yes:
              ret i8 7
            no:
              ret i8 9
            }
            """;
        String asm = translate(dir, "three", ir);
        for (int x : new int[]{0, 1, 5, 200})
            for (int y : new int[]{0, 1, 5, 200}) {
                boolean a = y == 0, b = x != 0, c = x >= y;
                int want = (a ? b : c) ? 7 : 9;
                int got = runFn(dir, "three", asm, "", new int[]{2, 2}, x, y) & 0xff;
                require(got == want, "three compares x=" + x + " y=" + y + ": " + got + " vs " + want);
            }
    }

    private static void testInlineAsmXspGuard(Path dir) throws Exception {
        // Inline asm referencing xsp inside a framed C function (e.g. an accidentally
        // inlined raw-asm wrapper) must fail loudly instead of silently reading the
        // caller's frame. A standalone raw-asm wrapper must still succeed.
        String okIr = """
            define dso_local void @raw_ok(i32 %0) {
              call void asm sideeffect "ld xwa, (xsp+4)", ""()
              ret void
            }
            """;
        String okAsm = translate(dir, "rawok", okIr);
        require(okAsm.contains("ld xwa, (xsp+4)"), "standalone raw-asm wrapper keeps xsp read");

        Path sub = Files.createDirectories(dir.resolve("badxsp"));
        Path in = sub.resolve("badxsp.ll"), out = sub.resolve("badxsp.asm");
        Files.writeString(in, """
            define dso_local i16 @framed_bad(i16 %0) {
              %2 = add i16 %0, 1
              call void asm sideeffect "ld xwa, (xsp+4)", ""()
              ret i16 %2
            }
            """);
        String cp = System.getProperty("java.class.path", Path.of("").toAbsolutePath().toString());
        Process p = new ProcessBuilder("java", "-cp", cp, "Ir2Tlcs900", in.toString(), "-o", out.toString())
            .redirectErrorStream(true).redirectOutput(sub.resolve("badxsp.log").toFile()).start();
        require(p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() != 0,
            "xsp in framed inline asm must fail");
        require(Files.readString(sub.resolve("badxsp.log")).contains("references xsp inside framed function"),
            "diagnostic should explain xsp in framed function");
    }

    private static void testCpuLdcAndByteMulDiv(Path dir) throws Exception {
        // Test LDC write/readback and byte MUL/MULS/DIV/DIVS immediate and register forms.
        List<String> asm = List.of(
            "    org 0200000h",
            "_start:",
            "    ld xsp, 06b00h",
            "    ld xwa, 0123456h",
            "    ldc dmas0, xwa",
            "    ld xbc, 0",
            "    ldc xbc, dmas0",
            "    ld (04000h), xbc",
            // byte MUL immediate: WA = A * 13 = 17 * 13 = 221
            "    ld wa, 0ff11h",
            "    mul wa, 13",
            "    ld (04004h), wa",
            // byte MULS immediate: HL = (byte)L * -5 = -7 * -5 = 35
            "    ld hl, 012f9h",
            "    muls hl, 0fbh",
            "    ld (04006h), hl",
            // byte DIV immediate: BC = 100 / 7 -> quot=14 (C), rem=2 (B) -> 0x020E
            "    ld bc, 100",
            "    div bc, 7",
            "    ld (04008h), bc",
            // byte DIVS register: DE = -100 / 7 -> quot=-14 (0xF2), rem=-2 (0xFE) -> 0xFEF2
            "    ld de, 0ff9ch",
            "    ld a, 7",
            "    divs de, a",
            "    ld (0400ah), de",
            // word MULS negative immediate: XWA = -100 * -5 = 500
            "    ld wa, 0ff9ch",
            "    muls xwa, 0fffbh",
            "    ld (0400ch), xwa",
            "    halt"
        );
        byte[] bin = AsmOptimizerOldIndexTest.assemble(dir, "cpuldc", asm);
        Memory mem = new Memory(bin);
        Registers reg = new Registers();
        reg.setPC(0x200000);
        reg.setSR(0x0800);
        Cpu cpu = new Cpu(mem, reg);
        int steps = 0;
        while (!cpu.isHalted() && steps++ < 1000) cpu.step();
        require(cpu.isHalted(), "cpuldc halted");
        require(mem.readDword(0x4000) == 0x123456, "LDC DMAS0 roundtrip");
        require(mem.readWord(0x4004) == 221, "byte MUL imm: " + mem.readWord(0x4004));
        require(mem.readWord(0x4006) == 35, "byte MULS imm: " + mem.readWord(0x4006));
        require(mem.readWord(0x4008) == 0x020e, "byte DIV imm: " + Integer.toHexString(mem.readWord(0x4008)));
        require(mem.readWord(0x400a) == 0xfef2, "byte DIVS reg: " + Integer.toHexString(mem.readWord(0x400a)));
        require(mem.readDword(0x400c) == 500, "word MULS neg imm: " + mem.readDword(0x400c));
    }

    private static void testPtrToIntAndRawAsmLdcClobbers(Path dir) throws Exception {
        // 1) ptrtoint constant expression in both store and call arguments, plus
        //    raw-asm DMA helper using ldc dmas0..dmam0 with xwa only -> zero caller saves.
        // 2) raw-asm helper using ldc dmas0,xbc -> must still save/restore xbc.
        String ir = """
            @pad = dso_local global i8 0, align 1
            @tbl = dso_local global [4 x i16] zeroinitializer, align 16
            @saved_ptr = dso_local global i32 0, align 4

            define dso_local void @dma_wa(i32 %0, i32 %1, i32 %2) {
              tail call void asm sideeffect "", "r,r,r"(i32 %0, i32 %1, i32 %2)
              tail call void asm sideeffect "ld xwa,(xsp+4)", ""()
              tail call void asm sideeffect "ldc dmas0,xwa", ""()
              tail call void asm sideeffect "ld xwa,(xsp+8)", ""()
              tail call void asm sideeffect "ldc dmad0,xwa", ""()
              tail call void asm sideeffect "ld xwa,(xsp+12)", ""()
              tail call void asm sideeffect "ldc dmac0,wa", ""()
              tail call void asm sideeffect "ld a,9", ""()
              tail call void asm sideeffect "ldc dmam0,a", ""()
              ret void
            }

            define dso_local void @dma_bc(i32 %0) {
              tail call void asm sideeffect "", "r"(i32 %0)
              tail call void asm sideeffect "ld xbc,(xsp+4)", ""()
              tail call void asm sideeffect "ldc dmas1,xbc", ""()
              ret void
            }

            define dso_local void @trigger_dma() {
              store i32 ptrtoint (ptr @tbl to i32), ptr @saved_ptr, align 4
              tail call void @dma_wa(i32 ptrtoint (ptr @tbl to i32), i32 32818, i32 152)
              ret void
            }

            define dso_local void @trigger_bc() {
              tail call void @dma_bc(i32 ptrtoint (ptr @tbl to i32))
              ret void
            }
            """;
        String asm = translate(dir, "dma_ldc", ir);
        require(!asm.contains("unresolved val"), "ptrtoint constant expressions must resolve cleanly");
        require(asm.contains("START_OF_RAM\tEVAL\tSTART_OF_RAM+15"), "align 16 RAM global must pad START_OF_RAM");
        int waStart = asm.indexOf("_trigger_dma:");
        int waEnd   = asm.indexOf("_trigger_bc:");
        String waFn = asm.substring(waStart, waEnd);
        require(waFn.contains("lda xwa, _tbl"), "trigger_dma must load _tbl via lda");
        require(!waFn.contains("push xbc") && !waFn.contains("push xwa1") && !waFn.contains("push xde"),
            "dma_wa touches only xwa -> zero callee-save pushes around call:\n" + waFn);
        String bcFn = asm.substring(waEnd);
        require(bcFn.contains("push xbc") && bcFn.contains("pop xbc"),
            "dma_bc touches xbc -> caller must save/restore xbc:\n" + bcFn);
        require(!bcFn.contains("push xde") && !bcFn.contains("push xwa1"),
            "dma_bc touches only xbc -> must not save untouched registers:\n" + bcFn);
    }

    private static void testRawAsmPoisonArgGuard(Path dir) throws Exception {
        Path sub = Files.createDirectories(dir.resolve("badpoison"));
        Path in = sub.resolve("badpoison.ll"), out = sub.resolve("badpoison.asm");
        Files.writeString(in, """
            define dso_local void @raw_helper(i32 %0) {
              tail call void asm sideeffect "ld xwa,(xsp+4)", ""()
              ret void
            }
            define dso_local void @caller() {
              tail call void @raw_helper(i32 poison)
              ret void
            }
            """);
        String cp = System.getProperty("java.class.path", Path.of("").toAbsolutePath().toString());
        Process p = new ProcessBuilder("java", "-cp", cp, "Ir2Tlcs900", in.toString(), "-o", out.toString())
            .redirectErrorStream(true).redirectOutput(sub.resolve("badpoison.log").toFile()).start();
        require(p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() != 0,
            "poison argument to raw-asm callee must fail");
        require(Files.readString(sub.resolve("badpoison.log")).contains("Dead Argument Elimination"),
            "diagnostic should explain LLVM Dead Argument Elimination on raw-asm callee");
    }

    private static void testByteAluPreservesXhlAndPromotesSpillToW(Path dir) throws Exception {
        // Exact SpriteControl shape: load byte via pointer, mask, combine two stack-arg bytes,
        // OR together, and store back via the same pointer.
        // Must keep xhl live (no push xbc / save-restore of xhl), promote the intermediate
        // byte spill to w, and eliminate the stack frame completely.
        String ir = """
            define dso_local void @sprite_ctrl_like(i8 noundef zeroext %0, i8 noundef zeroext %1, i8 noundef zeroext %2) {
              %4 = zext i8 %0 to i32
              %5 = shl nuw nsw i32 %4, 2
              %6 = getelementptr inbounds nuw i8, ptr inttoptr (i32 34816 to ptr), i32 %5
              %7 = getelementptr inbounds nuw i8, ptr %6, i32 1
              %8 = load i8, ptr %7, align 1
              %9 = and i8 %8, 39
              %10 = or i8 %2, %1
              %11 = or i8 %10, %9
              store i8 %11, ptr %7, align 1
              ret void
            }

            define dso_local void @run_sprite_ctrl() {
              call void @sprite_ctrl_like(i8 zeroext 3, i8 zeroext 24, i8 zeroext 64)
              ret void
            }
            """;
        String asm = translate(dir, "sprite_ctrl_like", ir);
        int fnStart = asm.indexOf("_sprite_ctrl_like:");
        int fnEnd = asm.indexOf("_run_sprite_ctrl:");
        String fn = asm.substring(fnStart, fnEnd);
        require(!fn.contains("push ") && !fn.contains("pop "),
            "sprite_ctrl_like must preserve xhl without pushing any register:\n" + fn);
        require(!fn.contains("add xsp,") && !fn.contains("dec ") && !fn.contains("inc 2, xsp"),
            "sprite_ctrl_like must eliminate its stack frame:\n" + fn);
        require((fn.contains("ld w, a") || fn.contains("and w, a")) && fn.contains("or a, w"),
            "sprite_ctrl_like must keep masked byte in w:\n" + fn);

        // Execute in simulator and verify exact byte update at 0x8800 + idx*4 + 1.
        List<String> lines = new ArrayList<>(Arrays.asList(asm.split("\\R")));
        lines.removeIf(s -> s.strip().startsWith("include") || s.strip().equals("end") || s.strip().startsWith("org")
            || s.strip().startsWith("START_OF_RAM") || s.strip().startsWith("cpu\t") || s.strip().startsWith("maxmode"));
        List<String> wrapped = new ArrayList<>();
        wrapped.add("    org 0200000h");
        wrapped.add("_start:");
        wrapped.add("    ld xsp, 06b00h");
        wrapped.add("    ldb (0880dh), 0d5h"); // idx=3 -> 0x880C + 1 = 0x880D; 0xD5 & 0x27 = 0x05
        wrapped.add("    pushw 040h");         // %2 = 0x40
        wrapped.add("    pushw 018h");         // %1 = 0x18
        wrapped.add("    pushw 3");            // %0 = 3
        wrapped.add("    call _sprite_ctrl_like");
        wrapped.add("    add xsp, 6");
        wrapped.add("    halt");
        wrapped.addAll(lines);
        byte[] bin = AsmOptimizerOldIndexTest.assemble(dir, "sprite_ctrl_like_run", wrapped);
        Memory mem = new Memory(bin);
        Registers reg = new Registers();
        reg.setPC(0x200000);
        reg.setSR(0x0800);
        Cpu cpu = new Cpu(mem, reg);
        int steps = 0;
        while (!cpu.isHalted() && steps++ < 1000) cpu.step();
        require(cpu.isHalted(), "sprite_ctrl_like halted");
        int got = mem.readByte(0x880D) & 0xFF;
        int want = (0xD5 & 0x27) | 0x40 | 0x18; // 0x05 | 0x58 = 0x5D
        require(got == want, String.format("sprite_ctrl_like result: got 0x%02X want 0x%02X", got, want));
    }

    private static void testSetSpritePositionShape(Path dir) throws Exception {
        // Exact SetSpritePosition shape: pack (y<<8)|x directly into bc, keep shadow pointer
        // in xhl without saving/restoring xix, store bc directly to (xhl+0), and fold
        // 0x8800 + idx*4 + 2 into 0x8802.
        String ir = """
            @shadow = dso_local global [16 x i16] zeroinitializer, align 2

            define dso_local void @set_spr_pos_like(i16 noundef zeroext %0, i16 noundef zeroext %1, i16 noundef zeroext %2) {
              %4 = shl i16 %2, 8
              %5 = or i16 %4, %1
              %6 = zext i16 %0 to i32
              %7 = getelementptr inbounds nuw i16, ptr @shadow, i32 %6
              %8 = load i16, ptr %7, align 2
              %9 = icmp eq i16 %8, %5
              br i1 %9, label %14, label %10

            10:
              store i16 %5, ptr %7, align 2
              %11 = shl nuw nsw i32 %6, 2
              %12 = getelementptr inbounds nuw i8, ptr inttoptr (i32 34816 to ptr), i32 %11
              %13 = getelementptr inbounds nuw i8, ptr %12, i32 2
              store i16 %5, ptr %13, align 2
              br label %14

            14:
              ret void
            }

            define dso_local void @run_set_spr_pos() {
              call void @set_spr_pos_like(i16 zeroext 3, i16 zeroext 40, i16 zeroext 90)
              ret void
            }
            """;
        String asm = translate(dir, "set_spr_pos_like", ir);
        int fnStart = asm.indexOf("_set_spr_pos_like:");
        int fnEnd = asm.indexOf("_run_set_spr_pos:");
        String fn = asm.substring(fnStart, fnEnd);
        require(!fn.contains("xix"), "set_spr_pos_like must keep pointer in xhl without xix:\n" + fn);
        require(fn.contains("ld bc, (xsp+") && fn.contains("or b, (xsp+"),
            "set_spr_pos_like must pack (y<<8)|x directly into bc:\n" + fn);
        require(fn.contains("08802h") && !fn.contains("add xhl, 2"),
            "set_spr_pos_like must fold 0x8800+2 into 0x8802:\n" + fn);
        require(fn.contains("ld (xhl+0), bc"),
            "set_spr_pos_like must store bc directly without wa roundtrip:\n" + fn);

        List<String> lines = new ArrayList<>(Arrays.asList(asm.split("\\R")));
        lines.removeIf(s -> s.strip().startsWith("include") || s.strip().equals("end") || s.strip().startsWith("org")
            || s.strip().startsWith("START_OF_RAM") || s.strip().startsWith("RAMBUF")
            || s.strip().startsWith("cpu\t") || s.strip().startsWith("maxmode"));
        List<String> wrapped = new ArrayList<>();
        wrapped.add("    org 0200000h");
        wrapped.add("_shadow equ 04100h");
        wrapped.add("_start:");
        wrapped.add("    ld xsp, 06b00h");
        wrapped.add("    ldw (04106h), 0");
        wrapped.add("    ldw (0880eh), 0");
        wrapped.add("    pushw 90");           // y = 0x5A
        wrapped.add("    pushw 40");           // x = 0x28
        wrapped.add("    pushw 3");            // idx = 3 -> shadow+6=0x4106, oam+14=0x880E
        wrapped.add("    call _set_spr_pos_like");
        wrapped.add("    add xsp, 6");
        wrapped.add("    halt");
        wrapped.addAll(lines);
        byte[] bin = AsmOptimizerOldIndexTest.assemble(dir, "set_spr_pos_like_run", wrapped);
        Memory mem = new Memory(bin);
        Registers reg = new Registers();
        reg.setPC(0x200000);
        reg.setSR(0x0800);
        Cpu cpu = new Cpu(mem, reg);
        int steps = 0;
        while (!cpu.isHalted() && steps++ < 1000) cpu.step();
        require(cpu.isHalted(), "set_spr_pos_like halted");
        int want = (90 << 8) | 40;
        require(mem.readWord(0x4106) == want, "shadow updated: " + Integer.toHexString(mem.readWord(0x4106)));
        require(mem.readWord(0x880E) == want, "OAM pos updated: " + Integer.toHexString(mem.readWord(0x880E)));
    }

    private static void testDisjointPathShrinkWrapping(Path dir) throws Exception {
        // Function with a straight-line entry prefix branching into two disjoint paths:
        //   - Path B (mode == 0): tiny loop using only 1 callee-saved reg + local frame/arg
        //   - Path A (mode != 0): heavy computation using many callee-saved regs
        // shrinkWrapDisjointPaths must push only Path B's minimal register set on Path B,
        // while keeping both paths bit-exact and stack-balanced (including incoming args).
        String ir = """
            @buf = dso_local global [8 x i16] zeroinitializer, align 2
            @res = dso_local global i16 0, align 2

            define dso_local void @disjoint_sw(i16 noundef zeroext %0, i16 noundef zeroext %1, i16 noundef zeroext %2) {
              %4 = shl i16 %1, 1
              %5 = icmp eq i16 %0, 0
              br i1 %5, label %6, label %14

            6:
              %7 = phi i32 [ 0, %3 ], [ %10, %6 ]
              %8 = getelementptr inbounds nuw i16, ptr @buf, i32 %7
              store i16 %4, ptr %8, align 2
              %10 = add nuw nsw i32 %7, 1
              %11 = icmp eq i32 %10, 4
              br i1 %11, label %12, label %6

            12:
              store i16 %4, ptr @res, align 2
              br label %27

            14:
              %15 = phi i32 [ 0, %3 ], [ %25, %14 ]
              %16 = phi i16 [ %1, %3 ], [ %21, %14 ]
              %17 = phi i16 [ %2, %3 ], [ %22, %14 ]
              %18 = phi i16 [ 3, %3 ], [ %23, %14 ]
              %19 = phi i16 [ 5, %3 ], [ %24, %14 ]
              %20 = add i16 %16, %17
              %21 = add i16 %20, %18
              %22 = xor i16 %17, %19
              %23 = add i16 %18, %4
              %24 = add i16 %19, %2
              %25 = add nuw nsw i32 %15, 1
              %26 = icmp eq i32 %25, 4
              br i1 %26, label %260, label %14

            260:
              store i16 %21, ptr @res, align 2
              br label %27

            27:
              ret void
            }
            """;
        String asm = translate(dir, "disjoint_sw", ir);
        int fnStart = asm.indexOf("_disjoint_sw:");
        String fn = asm.substring(fnStart);
        require(fn.contains(".Lsw_e"), "disjoint_sw should be split by shrinkWrapDisjointPaths:\n" + fn);

        // Count prologue pushes before the first non-push instruction: should be strictly fewer
        // than the heavy path's pushes.
        int entryPushes = 0;
        for (String line : fn.split("\\R")) {
            String t = line.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (t.isEmpty() || t.equals("_disjoint_sw:")) continue;
            if (t.startsWith("push ")) entryPushes++;
            else break;
        }
        int totalPushes = 0;
        for (String line : fn.split("\\R")) {
            String t = line.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (t.startsWith("push ")) totalPushes++;
        }
        require(entryPushes < totalPushes,
            "entry pushes (" + entryPushes + ") must be fewer than total pushes (" + totalPushes + "):\n" + fn);

        // Simulate BOTH Path B (mode=0) and Path A (mode=1) and verify exact return values,
        // buffer writes, and callee-saved register preservation!
        List<String> lines = new ArrayList<>(Arrays.asList(asm.split("\\R")));
        lines.removeIf(s -> s.strip().startsWith("include") || s.strip().equals("end") || s.strip().startsWith("org")
            || s.strip().startsWith("START_OF_RAM") || s.strip().startsWith("RAMBUF") || s.strip().startsWith("RAMDW")
            || s.strip().startsWith("cpu\t") || s.strip().startsWith("maxmode"));
        List<String> wrapped = new ArrayList<>();
        wrapped.add("    org 0200000h");
        wrapped.add("_buf equ 04200h");
        wrapped.add("_res equ 04240h");
        wrapped.add("_start:");
        wrapped.add("    ld xsp, 06b00h");
        wrapped.add("    ld xbc, 011223344h");
        wrapped.add("    ld xde, 055667788h");
        wrapped.add("    ld xix, 099aabbcdh");
        wrapped.add("    ld xiy, 013572468h");
        wrapped.add("    ld xiz, 024681357h");
        // Call Path B: disjoint_sw(0, 7, 11) -> stores 14 into buf[0..3] and _res
        wrapped.add("    pushw 11");
        wrapped.add("    pushw 7");
        wrapped.add("    pushw 0");
        wrapped.add("    call _disjoint_sw");
        wrapped.add("    add xsp, 6");
        wrapped.add("    ld wa, (_res)");
        wrapped.add("    ld (04000h), wa");
        wrapped.add("    ld (04010h), xbc");
        wrapped.add("    ld (04014h), xde");
        wrapped.add("    ld (04018h), xix");
        wrapped.add("    ld (0401ch), xiy");
        wrapped.add("    ld (04020h), xiz");
        // Call Path A: disjoint_sw(1, 7, 11)
        wrapped.add("    pushw 11");
        wrapped.add("    pushw 7");
        wrapped.add("    pushw 1");
        wrapped.add("    call _disjoint_sw");
        wrapped.add("    add xsp, 6");
        wrapped.add("    ld wa, (_res)");
        wrapped.add("    ld (04002h), wa");
        wrapped.add("    ld (04030h), xbc");
        wrapped.add("    ld (04034h), xde");
        wrapped.add("    ld (04038h), xix");
        wrapped.add("    ld (0403ch), xiy");
        wrapped.add("    ld (04040h), xiz");
        wrapped.add("    halt");
        wrapped.addAll(lines);
        byte[] bin = AsmOptimizerOldIndexTest.assemble(dir, "disjoint_sw_run", wrapped);
        Memory mem = new Memory(bin);
        Registers reg = new Registers();
        reg.setPC(0x200000);
        reg.setSR(0x0800);
        Cpu cpu = new Cpu(mem, reg);
        int steps = 0;
        while (!cpu.isHalted() && steps++ < 5000) cpu.step();
        require(cpu.isHalted(), "disjoint_sw halted");
        require(reg.getXSP() == 0x6b00, "SP balanced: " + Integer.toHexString(reg.getXSP()));
        require(mem.readWord(0x4000) == 14, "Path B return: " + mem.readWord(0x4000));
        for (int k = 0; k < 4; k++)
            require(mem.readWord(0x4200 + k * 2) == 14, "Path B buf[" + k + "]=" + mem.readWord(0x4200 + k * 2));
        // Compute expected Path A return in Java:
        int v16 = 7, v17 = 11, v18 = 3, v19 = 5, v4 = 14, v2 = 11;
        for (int k = 0; k < 4; k++) {
            int n21 = (v16 + v17 + v18) & 0xFFFF;
            int n22 = (v17 ^ v19) & 0xFFFF;
            int n23 = (v18 + v4) & 0xFFFF;
            int n24 = (v19 + v2) & 0xFFFF;
            v16 = n21; v17 = n22; v18 = n23; v19 = n24;
        }
        require(mem.readWord(0x4002) == v16, "Path A return: got " + mem.readWord(0x4002) + " want " + v16);
        int[] expectedRegs = {0x11223344, 0x55667788, 0x99aabbcd, 0x13572468, 0x24681357};
        for (int k = 0; k < expectedRegs.length; k++) {
            require(mem.readDword(0x4010 + k * 4) == expectedRegs[k], "Path B preserved reg " + k);
            require(mem.readDword(0x4030 + k * 4) == expectedRegs[k], "Path A preserved reg " + k);
        }
    }

    private static void testForwardAvailableStackStoreToCompare() {
        List<String> asm = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_fn:",
            "\tadd xsp, -8",
            "\tcall _alloc",
            "\tld (xsp+4), l",
            "\tcpb (xsp+4), 0ffh",
            "\tjr Z, .Lexit",
            "\tld (xsp+2), a",
            "\tcpb (xsp+0), 0",
            "\tjr Z, .Lexit",
            "\tcpb (xsp+2), 0ffh",
            "\tjr NZ, .Lexit",
            "\tld l, 7",
            "\tcpb (xsp+4), 0ffh", // l was overwritten -> must NOT rewrite to cp l, 0ffh!
            ".Lexit:",
            "\tadd xsp, 8",
            "\tret"
        );
        List<String> opt = AsmPatterns.forwardAvailableStackStores(asm);
        String joined = String.join("\n", opt);
        require(joined.contains("cp l, 0ffh"), "immediate cpb after ld (xsp+4), l must become cp l, 0ffh:\n" + joined);
        require(joined.contains("cp a, 0ffh"), "cpb after conditional jr fallthrough must become cp a, 0ffh:\n" + joined);
        require(joined.contains("cpb (xsp+4), 0ffh"), "cpb after l clobber must stay cpb (xsp+4), 0ffh:\n" + joined);

        // Self-test `or a, a` / `and a, a` must not break availability of `a`.
        List<String> selfTest = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_fn2:",
            "\tadd xsp, -4",
            "\tld a, (_g_dir)",
            "\tld (xsp+0), a",
            "\tor a, a",
            "\tjr Z, .Lexit",
            "\tcpb (xsp+0), 2",
            ".Lexit:",
            "\tadd xsp, 4",
            "\tret"
        );
        String stJoined = String.join("\n", AsmPatterns.forwardAvailableStackStores(selfTest));
        require(stJoined.contains("cp a, 2"), "cpb after `or a, a` self-test must become `cp a, 2`:\n" + stJoined);
    }

    private static void testCallArgDeferredLoadsAndPartialFramePrivacy(Path dir) throws Exception {
        String ir = """
            @g_a = dso_local global i8 0, align 1
            @g_b = dso_local global i8 0, align 1
            @g_arr = dso_local global [8 x i8] zeroinitializer, align 1
            @g_idx = dso_local global i8 0, align 1
            declare dso_local void @sink2(i8 noundef zeroext, i8 noundef zeroext)
            declare dso_local void @use_buf(ptr noundef)

            define dso_local void @caller_with_alloca() {
              %buf = alloca [4 x i8], align 1
              %a = load i8, ptr @g_a, align 1
              %b = load i8, ptr @g_b, align 1
              call void @sink2(i8 noundef zeroext %a, i8 noundef zeroext %b)
              %i = load i8, ptr @g_idx, align 1
              %ix = sext i8 %i to i32
              %p1 = getelementptr i8, ptr @g_arr, i32 %ix
              %p2 = getelementptr i8, ptr %p1, i32 2
              %v = load i8, ptr %p2, align 1
              store i8 %v, ptr %buf, align 1
              call void @use_buf(ptr noundef %buf)
              ret void
            }
            """;
        String asm = translate(dir, "call_defer_privacy", ir);
        int fnStart = asm.indexOf("_caller_with_alloca:");
        require(fnStart >= 0, "expected _caller_with_alloca:\n" + asm);
        String fn = asm.substring(fnStart);
        require(fn.contains("escaped: 4"), "escaping alloca must emit escaped prefix metadata:\n" + fn);
        // Neither %a nor %b should spill to stack before calling _sink2; %ix and %p1 should stay regOnly/xhlOnly.
        int sinkCall = fn.indexOf("call _sink2");
        require(sinkCall > 0, "expected call _sink2:\n" + fn);
        String beforeSink = fn.substring(0, sinkCall);
        require(!beforeSink.contains("(xsp+"), "deferred call-arg loads + last-arg regOnly must not spill to stack:\n" + fn);
        require(fn.contains("ld a, (xhl+2)"), "chained const-GEP must fold into (xhl+2) without spilling %p1:\n" + fn);
        require(!fn.contains("xhl\n\tld a, (xhl+2)"), "must not spill xhl before (xhl+2):\n" + fn);

        // Partial-frame privacy must keep stores to [0..escaped) alive while removing dead stores in [escaped..frame).
        List<String> partial = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_partial:",
            "\tadd xsp, -12\t; frame: 12 bytes, escaped: 4",
            "\tld (xsp+0), a",
            "\tld (xsp+8), a",
            "\tlda xwa, xsp+0",
            "\tpush xwa",
            "\tcall _leaf",
            "\tadd xsp, 4",
            "\tadd xsp, 12",
            "\tret",
            "_leaf:",
            "\tret"
        );
        String pOut = String.join("\n", AsmPatterns.eliminateDeadPrivateStackStores(partial));
        require(pOut.contains("ld (xsp+0), a"), "store inside escaped prefix [0..4) must be preserved:\n" + pOut);
        require(!pOut.contains("ld (xsp+8), a"), "dead store in private tail [4..12) must be removed:\n" + pOut);
    }

    private static void testIncDecDisplacementFoldAndInternalFastccAbi(Path dir) throws Exception {
        // 1) inc/dec n, xhl followed by ldb/ldw/cpb/cpw or intervening non-xhl ops folds into (xhl+d)/(xhl-d).
        List<String> asm = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_fn_inc_fold:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tinc 3, xhl",
            "\tldb (xhl+0), 0",
            "\tret",
            "_fn_dec_word:",
            AsmPatterns.WORD_RETURN_ABI,
            "\tdec 2, xhl",
            "\t; intervening op not touching xhl",
            "\tld wa, 7",
            "\tcpw (xhl+0), 0ffffh",
            "\tld hl, wa",
            "\tret",
            "_fn_live_copy:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tinc 3, xhl",
            "\tld xbc, xhl",
            "\tld a, (xhl+0)",
            "\tret"
        );
        String opt = String.join("\n", AsmPatterns.foldImmediateAddIntoDisplacement(asm));
        require(opt.contains("ldb (xhl+3), 0") && !opt.contains("inc 3, xhl\n\tldb"),
            "inc 3, xhl + ldb (xhl+0), 0 must fold into ldb (xhl+3), 0:\n" + opt);
        require(opt.contains("cpw (xhl-2), 0ffffh") && !opt.contains("dec 2, xhl"),
            "dec 2, xhl + ld wa, 7 + cpw (xhl+0), 0ffffh must fold under WORD_RETURN_ABI:\n" + opt);
        require(opt.contains("inc 3, xhl\n\tld xbc, xhl"),
            "inc 3, xhl copied to live xbc must NOT be folded:\n" + opt);

        // 2) `internal fastcc void` and `internal fastcc zeroext i8` must receive function-abi tags.
        String ir = """
            @g = dso_local global [8 x i8] zeroinitializer, align 1
            define internal fastcc void @sv_fn(i8 noundef zeroext %v) {
              %p = getelementptr inbounds nuw i8, ptr @g, i32 4
              store i8 %v, ptr %p, align 1
              ret void
            }
            define internal fastcc zeroext i8 @sb_fn() {
              %v = load i8, ptr @g, align 1
              ret i8 %v
            }
            define dso_local void @entry() {
              %v = call fastcc zeroext i8 @sb_fn()
              call fastcc void @sv_fn(i8 noundef zeroext %v)
              ret void
            }
            """;
        String out = translate(dir, "internal_fastcc_abi", ir);
        require(out.contains("_sv_fn:\n" + AsmPatterns.VOID_SCRATCH_ABI),
            "internal fastcc void must get VOID_SCRATCH_ABI:\n" + out);
        require(out.contains("_sb_fn:\n" + AsmPatterns.BYTE_RETURN_ABI),
            "internal fastcc zeroext i8 must get BYTE_RETURN_ABI:\n" + out);
    }

    private static void testKnownExtzDeadLoadCopyIndirectAluAndShift16(Path dir) throws Exception {
        // 1) Redundant extz when upper half is already known zero, plus `and wa, 0ffh` before call killing flags.
        List<String> knownAsm = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_fn_known:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tld xwa, 0",
            "\tld a, l",
            "\tlda xhl, _arr",
            "\tld a, (xhl+wa)",
            "\tand wa, 0ffh",
            "\tpush wa",
            "\tcall _flag_killer",
            "\tinc 2, xsp",
            "\tld wa, iz",
            "\textz wa",
            "\textz xwa",
            "\tld xbc, xwa",
            "\tld wa, de",
            "\textz xwa",
            "\tsub xwa, xbc",
            "\tret",
            "_flag_killer:",
            "\tcp wa, 0",
            "\tret"
        );
        String kOut = String.join("\n", AsmPatterns.eliminateKnownRegisterAssignments(knownAsm));
        require(!kOut.contains("and wa, 0ffh"), "redundant and wa, 0ffh before flag-killing call must be removed:\n" + kOut);
        require(kOut.indexOf("extz xwa") == kOut.lastIndexOf("extz xwa"),
            "second redundant extz xwa must be removed:\n" + kOut);

        // 2) foldDeadLoadRegisterCopy: ld a, (xhl+12) ; ld w, a ; ld a, (xhl+10) -> ld w, (xhl+12) ; ld a, (xhl+10)
        List<String> loadCopyAsm = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_fn_lc:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tld a, (xhl+12)",
            "\tld w, a",
            "\tld a, (xhl+10)",
            "\tcp a, w",
            "\tret"
        );
        String lcOut = String.join("\n", AsmPatterns.foldDeadLoadRegisterCopy(loadCopyAsm));
        require(lcOut.contains("ld w, (xhl+12)") && !lcOut.contains("ld w, a"),
            "dead load+copy must fold to direct ld w, (xhl+12):\n" + lcOut);

        // 3) foldIndirectAluOperand: ld l, (xhl+0) ; ld a, (xsp+4) ; add a, l -> ld a, (xsp+4) ; add a, (xhl+0)
        List<String> aluAsm = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_fn_alu:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tld l, (xhl+0)",
            "\tld a, (xsp+4)",
            "\tadd a, l",
            "\tret"
        );
        String aluOut = String.join("\n", AsmPatterns.foldIndirectAluOperand(aluAsm));
        require(aluOut.contains("add a, (xhl+0)") && !aluOut.contains("ld l, (xhl+0)"),
            "indirect load + alu must fold to add a, (xhl+0):\n" + aluOut);

        // 4) Single-instruction shift up to 16 (shl i16 %x, 9 -> sla 9, wa).
        String ir = """
            define dso_local zeroext i16 @shl9(i8 noundef zeroext %0) {
              %2 = zext i8 %0 to i16
              %3 = shl nuw nsw i16 %2, 9
              ret i16 %3
            }
            """;
        String shOut = translate(dir, "shl9_single", ir);
        require(shOut.contains("sla 9, wa") && !shOut.contains("sla 7, wa"),
            "shl i16 by 9 must emit a single sla 9, wa:\n" + shOut);
    }

    private static void testHoistCompareFillLoopUminAndPhiBankUnits(Path dir) throws Exception {
        // 1) Task 0: hoist cpb (xsp+N), imm across flag-neutral ld into cp a, imm, then fold to cpb (_g_a), 0.
        List<String> hoistAsm = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_fn_hoist:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tadd xsp, -4",
            "\tld a, (_g_a)",
            "\tld (xsp+0), a",
            "\tld a, (_g_b)",
            "\tcpb (xsp+0), 0",
            "\tjr Z, .Lexit",
            "\tcp a, 0ffh",
            "\tjr NZ, .Lexit",
            "\tldb (_g_c), 1",
            ".Lexit:",
            "\tadd xsp, 4",
            "\tret"
        );
        List<String> h1 = AsmPatterns.forwardAvailableStackStores(hoistAsm);
        List<String> h2 = AsmPatterns.eliminateDeadPrivateStackStores(h1);
        List<String> h3 = AsmPatterns.foldLoadIntoImmediateCompare(h2);
        String hOut = String.join("\n", h3);
        require(!hOut.contains("(xsp+0)"), "hoisted compare must eliminate stack slot (xsp+0):\n" + hOut);
        require(hOut.contains("cpb (_g_a), 0"), "hoisted compare should fold to cpb (_g_a), 0:\n" + hOut);

        // 2) Task 1: contiguous word fill loop strength-reduction (unrolled 4x for count >= 16).
        List<String> fillAsm = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_fn_fill:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush xwa1",
            "\tadd xsp, -4",
            "\tld wa, 01234h",
            "\tld (xsp+0), wa",
            "\tld xwa1, 0",
            ".Lloop:",
            "\tld xwa, xwa1",
            "\tsla 1, xwa",
            "\tlda xhl, _buf",
            "\tadd xhl, xwa",
            "\tld wa, (xsp+0)",
            "\tld (xhl+0), wa",
            "\tinc 1, xwa1",
            "\tcp xwa1, 20",
            "\tjr NZ, .Lloop",
            "\tadd xsp, 4",
            "\tpop xwa1",
            "\tret",
            "_caller:",
            "\tcall _fn_fill",
            "\tret"
        );
        String fOut = String.join("\n", AsmPatterns.strengthReduceContiguousFillLoops(fillAsm));
        require(fOut.contains("inc 8, xhl") && fOut.contains("cp xhl, _buf+40") && !fOut.contains("cp xwa1"),
            "contiguous word fill loop must strength-reduce to 4x-unrolled pointer loop without xwa1:\n" + fOut);

        // 3) Task 2: immediate llvm.umin, GEP mul without push xhl, and exts+cp->bit 7, a.
        String ir = """
            @grid = dso_local global [32 x [20 x i8]] zeroinitializer, align 1
            declare i16 @llvm.umin.i16(i16, i16)

            define dso_local zeroext i16 @umin_and_gep(i16 noundef zeroext %x, i32 noundef %row, i32 noundef %col) {
              %clamped = call i16 @llvm.umin.i16(i16 %x, i16 255)
              %p = getelementptr inbounds [32 x [20 x i8]], ptr @grid, i32 0, i32 %row, i32 %col
              %b = load i8, ptr %p, align 1
              %se = sext i8 %b to i16
              %neg = icmp sle i16 %se, -1
              br i1 %neg, label %hit, label %done
            hit:
              ret i16 0
            done:
              ret i16 %clamped
            }
            """;
        String uOut = translate(dir, "umin_gep_exts", ir);
        require(uOut.contains("cp wa, 0ffh") && !uOut.contains("ld hl, 0ffh"),
            "llvm.umin with immediate must compare directly with immediate:\n" + uOut);
        require(!uOut.contains("push xhl"), "global-base GEP mul-by-20 must not push xhl:\n" + uOut);
        require(uOut.contains("bit 7, a"), "exts wa ; cp wa, -1 ; jr LE must fold to bit 7, a:\n" + uOut);

        // 4) switch i8 must compare on 8-bit `a`, and Rule 2 must not drop `ld wa, 0` while `w` is live.
        String swIr = """
            declare zeroext i8 @menu()
            define dso_local zeroext i16 @dispatch() {
              %m = call zeroext i8 @menu()
              switch i8 %m, label %def [
                i8 0, label %c0
                i8 1, label %c1
                i8 2, label %c2
              ]
            c0:
              ret i16 10
            c1:
              ret i16 20
            c2:
              ret i16 30
            def:
              ret i16 99
            }
            """;
        String swOut = translate(dir, "switch_i8_byte_cmp", swIr);
        require(swOut.contains("cp a, 1") && swOut.contains("cp a, 2") && !swOut.contains("cp wa, 1"),
            "switch i8 must compare on 8-bit `a` (not `wa`):\n" + swOut);
        List<String> rule2Live = List.of(
            "_fn_r2:",
            "\tld wa, 0",
            "\tld a, (xsp+6)",
            "\tcp wa, 0",
            "\tjrl Z, .Lzero",
            "\tcp wa, 1",
            "\tjrl Z, .Lone",
            "\tret",
            ".Lzero:",
            "\tld wa, 0",
            "\tret",
            ".Lone:",
            "\tld wa, 1",
            "\tret"
        );
        String r2Out = String.join("\n", Ir2Tlcs900.simplifyBoolBranchPatterns(rule2Live));
        require(r2Out.contains("ld wa, 0") && r2Out.contains("cp wa, 0"),
            "simplifyBoolBranchPatterns Rule 2 must not drop `ld wa, 0` when `w` is live on fallthrough:\n" + r2Out);

        // 5) Direct 16-bit div/rem in xwa (no push xbc), multi-save frame compaction + non-leaf frame removal,
        //    and scope-aware local label check in removeUnusedRegisterSaves.
        String divIr = """
            define dso_local zeroext i16 @divrem16(i16 noundef zeroext %a, i16 noundef zeroext %b) {
              %q = udiv i16 %a, %b
              %r = urem i16 %a, %b
              %s = add i16 %q, %r
              ret i16 %s
            }
            """;
        String divOut = translate(dir, "divrem16_xwa", divIr);
        require(divOut.contains("div xwa, hl") && divOut.contains("srl 16, xwa") && !divOut.contains("div xbc"),
            "16-bit udiv/urem must use div xwa, hl + srl 16, xwa directly without xbc:\n" + divOut);

        List<String> multiSaveCompact = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_caller:",
            "\tpushw 20",
            "\tcall _callee",
            "\tadd xsp, 2",
            "\tret",
            "_callee:",
            "\tpush bc",
            "\tpush de",
            "\tpush iy",
            "\tdec 8, xsp",
            "\tcpb (xsp+18), 20",
            "\tjr Z, .Lsel_f_3",
            "\tld a, 1",
            "\tjr .Lsel_d_3",
            ".Lsel_f_3:",
            "\tld a, 2",
            ".Lsel_d_3:",
            "\tld (xsp+4), a",
            "\tld b, a",
            "\tld e, a",
            "\tld a, (xsp+4)",
            "\tld (_g_out), a",
            "\tadd xsp, 8",
            "\tpop iy",
            "\tpop de",
            "\tpop bc",
            "\tret",
            "_other:",
            "\tjr Z, .Lsel_f_3",
            ".Lsel_f_3:",
            "\tjr .Lsel_d_3",
            ".Lsel_d_3:",
            "\tret"
        );
        List<String> ms1 = AsmPatterns.removeUnusedRegisterSaves(multiSaveCompact);
        List<String> ms2 = AsmPatterns.compactPrivateLeafFrames(ms1);
        String msOut = String.join("\n", ms2);
        require(!msOut.contains("push iy") && !msOut.contains("pop iy"),
            "removeUnusedRegisterSaves must ignore reused local .L labels in other functions:\n" + msOut);
        require(msOut.contains("dec 2, xsp") && msOut.contains("ld (xsp+0), a") && msOut.contains("cpb (xsp+10), 20"),
            "compactPrivateLeafFrames must handle >=2 saves and cpb (xsp+N), imm:\n" + msOut);

        List<String> nonLeafEmpty = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_caller:",
            "\tcall _seed",
            "\tadd xsp, 2",
            "\tret",
            "_seed:",
            "\tdec 4, xsp",
            "\tpushw 100",
            "\tcalr _wrap",
            "\tinc 2, xsp",
            "\tadd xsp, 4",
            "\tret",
            "_wrap:",
            "\tjp _impl",
            "_impl:",
            "\tld wa, (xsp+4)",
            "\tld hl, wa",
            "\tret"
        );
        String nlOut = String.join("\n", AsmPatterns.compactPrivateLeafFrames(nonLeafEmpty));
        require(!nlOut.contains("dec 4, xsp") && !nlOut.contains("add xsp, 4"),
            "compactPrivateLeafFrames must remove unused frame in non-leaf caller of known/tail-jump callee:\n" + nlOut);

        // 6) promoteShortByteTempToW with memory def/use (_input_update shape) and across
        //    conditional branch to dead target (_oam_pool_free shape).
        List<String> memTemp = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_input_like:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush bc",
            "\tld a, (_g_pad)",
            "\tld b, (06f82h)",
            "\tld (_g_pad), b",
            "\txor a, 0ffh",
            "\tand a, b",
            "\tld (_g_pad_pressed), a",
            "\tpop bc",
            "\tret"
        );
        List<String> memTempOut = AsmPatterns.removeUnusedRegisterSaves(AsmPatterns.promoteShortByteTempToW(memTemp));
        String mtStr = String.join("\n", memTempOut);
        require(!mtStr.contains("push bc") && !mtStr.contains("pop bc")
                && mtStr.contains("ld w, (06f82h)") && mtStr.contains("ld (_g_pad), w") && mtStr.contains("and a, w"),
            "promoteShortByteTempToW must promote memory-loaded/stored byte temp to w and drop push/pop bc:\n" + mtStr);

        List<String> branchTemp = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_pool_like:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush bc",
            "\tld a, (_g_n)",
            "\tld b, a",
            "\tcp a, 038h",
            "\tjr NC, .Ldone",
            "\tinc 1, a",
            "\tld (_g_n), a",
            "\tld a, b",
            "\textz wa",
            "\tld (_g_last), wa",
            ".Ldone:",
            "\tpop bc",
            "\tret"
        );
        List<String> branchTempOut = AsmPatterns.removeUnusedRegisterSaves(AsmPatterns.promoteShortByteTempToW(branchTemp));
        String btStr = String.join("\n", branchTempOut);
        require(!btStr.contains("push bc") && !btStr.contains("pop bc")
                && btStr.contains("ld w, a") && btStr.contains("ld a, w"),
            "promoteShortByteTempToW must cross conditional branch when both R and w are dead at target:\n" + btStr);

        // 7) removeUnusedRegisterSaves with calleePreservesBytes + escapedFrameBytes, and
        //    multi-stage shrinkWrapDisjointPaths with call prefix + escaped frame + shared exit tail.
        List<String> multiStage = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_caller:",
            "\tpushw 1",
            "\tcall _probe_caller",
            "\tinc 2, xsp",
            "\tor l, l",
            "\tret",
            "_probe_callee:",
            "\tpush xbc",
            "\tpush iz",
            "\tld xhl, (xsp+12)",
            "\tldb (xhl+0), 1",
            "\tld iz, 0",
            "\tcp wa, 0",
            "\tpop iz",
            "\tpop xbc",
            "\tret",
            "_probe_caller:",
            AsmPatterns.BYTE_RETURN_ABI,
            "\tpush xbc",
            "\tpush xde",
            "\tpush ix",
            "\tpush iz",
            "\tpush rwa1",
            "\tpush xbc2",
            "\tpush rde2",
            "\tadd xsp, -16\t; frame: 16 bytes, escaped: 8",
            "\tlda xwa, xsp+0",
            "\tpush xwa",
            "\tcalr _probe_callee",
            "\tinc 4, xsp",
            "\tld a, (xsp+0)",
            "\tld ra1, a",
            "\tor a, a",
            "\tjr NZ, .Lstage1",
            "\tldb (xsp+8), 0",
            "\tjrl .Lexit",
            ".Lstage1:",
            "\tld a, (_g_vrow)",
            "\tld re2, a",
            "\tld a, (xsp+2)",
            "\tld rc2, a",
            "\tor a, a",
            "\tjr NZ, .Lstage2",
            "\tldb (xsp+8), 0",
            "\tjrl .Lexit",
            ".Lstage2:",
            "\tlda xhl, xsp+0",
            "\tld xbc, 0",
            "\tld xde, 0",
            "\tld ix, 0",
            "\tld a, ra1",
            "\tadd a, rc2",
            "\tadd a, re2",
            "\tadd a, (xhl+0)",
            "\tld (xsp+8), a",
            ".Lexit:",
            "\tld l, (xsp+8)",
            "\tadd xsp, 16",
            "\tpop rde2",
            "\tpop xbc2",
            "\tpop rwa1",
            "\tpop iz",
            "\tpop ix",
            "\tpop xde",
            "\tpop xbc",
            "\tret"
        );
        List<String> msOpt1 = AsmPatterns.removeUnusedRegisterSaves(multiStage);
        String msOpt1Str = String.join("\n", msOpt1);
        require(!msOpt1Str.contains("push iz\n\tpush rwa1"),
            "removeUnusedRegisterSaves must drop dead save iz across preserving callee with escaped local frame:\n" + msOpt1Str);
        List<String> msOpt2 = AsmOptimizer.shrinkWrapDisjointPaths(msOpt1);
        String msOpt2Str = String.join("\n", msOpt2);
        String pcFn = msOpt2Str.substring(msOpt2Str.indexOf("_probe_caller:"));
        require(pcFn.contains("_probe_caller:\n; function-abi: return=i8 clobbers=xwa,xhl\n\tpush rwa1\n\tadd xsp, -16")
                && pcFn.contains(".Lstage1:\n\tpush rbc2\n\tpush rde2")
                && pcFn.contains(".Lstage2:\n\tpush xbc\n\tpush xde\n\tpush ix")
                && pcFn.contains("lda xhl, xsp+14")
                && pcFn.contains(".Lsw_ep1_") && pcFn.contains(".Lsw_ep0_"),
            "shrinkWrapDisjointPaths must cascade 3 save tiers with escaped-frame lda rebasing and shared pop-chain epilogue:\n" + pcFn);

        // 8) Memoized callee summaries: preserve / clobber / nested / recursive, and invalidation after edits.
        var sumMod = new ArrayList<>(List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_leaf_pres:", "\tpush bc", "\tld b, 1", "\tpop bc", "\tret",
            "_leaf_clob:", "\tld b, 1", "\tret",
            "_nested:", "\tcall _leaf_clob", "\tret",
            "_rec:", "\tcall _rec", "\tret",
            "_wrap:", "\tjp _leaf_pres"));
        Set<String> bcLanes = AsmPatterns.registerBytes("bc"), deLanes = AsmPatterns.registerBytes("de");
        Set<String> xbcLanes = AsmOptimizerQAllocation.lanes("xbc");
        for (boolean packed : new boolean[]{false, true}) {
            java.util.function.BiPredicate<String, Set<String>> pres = (fn, lanes) -> packed
                ? AsmOptimizerBytePacking.preserves(sumMod, fn, lanes, new HashSet<>())
                : AsmPatterns.calleePreservesBytes(sumMod, fn, lanes, new HashSet<>());
            Set<String> bc = packed ? xbcLanes : bcLanes;
            require(pres.test("_leaf_pres", bc), "callee saving/restoring bc preserves it (packed=" + packed + ")");
            require(pres.test("_leaf_pres", deLanes), "callee never touching de preserves it (packed=" + packed + ")");
            require(!pres.test("_leaf_clob", bc), "callee overwriting b clobbers bc (packed=" + packed + ")");
            require(!pres.test("_nested", bc), "nested clobber propagates to caller (packed=" + packed + ")");
            require(!pres.test("_rec", bc), "recursive callee is conservative (packed=" + packed + ")");
            require(!pres.test("_missing", bc), "unknown callee is conservative (packed=" + packed + ")");
        }
        require(AsmPatterns.calleePreservesBytes(sumMod, "_wrap", bcLanes, new HashSet<>()),
            "single-jp trampoline forwards to its target summary");
        sumMod.set(sumMod.indexOf("\tpop bc"), "\tpop de");
        require(!AsmPatterns.calleePreservesBytes(sumMod, "_leaf_pres", bcLanes, new HashSet<>())
                && !AsmOptimizerBytePacking.preserves(sumMod, "_leaf_pres", xbcLanes, new HashSet<>()),
            "editing a callee invalidates memoized summaries (unmirrored restore)");
        sumMod.set(sumMod.indexOf("\tpop de"), "\tpop bc");
        require(AsmPatterns.calleePreservesBytes(sumMod, "_leaf_pres", bcLanes, new HashSet<>()),
            "restoring the callee re-validates the summary");

        // 9) Inline hardware variable shifts + hardware _C9H_sll32/_srl32/_sra32 helpers.
        String vshiftIr = """
            define dso_local i32 @vsh32(i32 noundef %x, i32 noundef %n) {
              %a = shl i32 1, %n
              %b = lshr i32 %x, %n
              %c = ashr i32 %x, %n
              %d = add i32 %a, %b
              %e = add i32 %d, %c
              ret i32 %e
            }
            define dso_local zeroext i16 @vsh16(i16 noundef zeroext %x, i16 noundef zeroext %n) {
              %r = lshr i16 %x, %n
              ret i16 %r
            }
            """;
        String vshOut = translate(dir, "vshift_hw", vshiftIr);
        require(!vshOut.contains("call _C9H_sll32") && !vshOut.contains("call _C9H_srl")
                && vshOut.contains("sla a, xhl") && vshOut.contains("srl a, xhl")
                && vshOut.contains("sra a, xhl") && vshOut.contains("srl a, hl"),
            "variable 16/32-bit shifts must inline hardware variable shifts:\n" + vshOut);

        // 10) Short-circuit comparison chain across non-volatile loads, but never across volatile loads.
        String scIr = """
            @g_arr = external global [32 x i8], align 1
            define dso_local zeroext i8 @sc_nonvol() {
            entry:
              %a = load i8, ptr getelementptr inbounds nuw (i8, ptr @g_arr, i32 8), align 1
              %c1 = icmp ne i8 %a, 0
              %b = load i8, ptr getelementptr inbounds nuw (i8, ptr @g_arr, i32 15), align 1
              %c2 = icmp ne i8 %b, -1
              %s1 = select i1 %c1, i1 %c2, i1 false
              %c = load i8, ptr getelementptr inbounds nuw (i8, ptr @g_arr, i32 16), align 1
              %c3 = icmp eq i8 %c, -1
              %s2 = select i1 %s1, i1 %c3, i1 false
              br i1 %s2, label %yes, label %no
            yes:
              ret i8 1
            no:
              ret i8 0
            }
            define dso_local zeroext i8 @sc_vol() {
            entry:
              %a = load i8, ptr getelementptr inbounds nuw (i8, ptr @g_arr, i32 8), align 1
              %c1 = icmp ne i8 %a, 0
              %b = load volatile i8, ptr getelementptr inbounds nuw (i8, ptr @g_arr, i32 15), align 1
              %c2 = icmp ne i8 %b, -1
              %s1 = select i1 %c1, i1 %c2, i1 false
              br i1 %s1, label %yes, label %no
            yes:
              ret i8 1
            no:
              ret i8 0
            }
            """;
        String scOut = translate(dir, "sc_loads", scIr);
        String scNonVol = scOut.substring(scOut.indexOf("_sc_nonvol:"), scOut.indexOf("_sc_vol:"));
        String scVol = scOut.substring(scOut.indexOf("_sc_vol:"));
        require(!scNonVol.contains("scc "),
            "non-volatile load comparison chain must short-circuit without scc:\n" + scNonVol);
        require(scVol.contains("scc "),
            "volatile load must NOT be skipped by short-circuit comparison lowering:\n" + scVol);

        // 11) selectTier2Instructions: shift-pair -> exts/extz, and dead-flag mask -> extz.
        List<String> t2In = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_t2_test:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tsla 16, xwa",
            "\tsra 16, xwa",
            "\tadd xwa, 1",
            "\tsla 8, wa",
            "\tsrl 8, wa",
            "\tadd wa, 1",
            "\tand wa, 0ffh",
            "\tadd wa, 2",
            "\tsla 16, xbc",
            "\tsra 16, xbc",
            "\tjr Z, .Lflag_live",
            ".Lflag_live:",
            "\tret"
        );
        String t2Out = String.join("\n", AsmPatterns.selectTier2Instructions(t2In));
        require(t2Out.contains("\texts xwa") && t2Out.contains("\textz wa\n\tadd wa, 1")
                && t2Out.contains("\textz wa\n\tadd wa, 2")
                && t2Out.contains("\tsla 16, xbc\n\tsra 16, xbc"),
            "selectTier2Instructions must fold dead-flag shift-pair to exts/extz and mask to extz while preserving live flags:\n" + t2Out);

        // 12) narrowDeadHighByteStackLoads, compactPrivateLeafFrames with global lda,
        //     eliminateUnsignedAddOverflowCompare, and direct indexed (xhl+wa) stores.
        List<String> narrowLoad = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_nl:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tld hl, (xsp+16)",
            "\tcp a, l",
            "\tret"
        );
        String nlStr = String.join("\n", AsmPatterns.narrowDeadHighByteStackLoads(narrowLoad));
        require(nlStr.contains("\tld l, (xsp+16)") && !nlStr.contains("ld hl, (xsp+16)"),
            "narrowDeadHighByteStackLoads must narrow 16-bit stack load with dead high byte:\n" + nlStr);

        List<String> ldaCompact = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_caller:",
            "\tcall _global_lda",
            "\tcp wa, 0",
            "\tret",
            "_global_lda:",
            "\tpush xbc",
            "\tadd xsp, -12",
            "\tld wa, (xsp+20)",
            "\tld (xsp+8), wa",
            "\tlda xhl, _g_table",
            "\tld (xhl+0), wa",
            "\tld wa, (xsp+8)",
            "\tld (xhl+2), wa",
            "\tadd xsp, 12",
            "\tpop xbc",
            "\tret"
        );
        String lcStr = String.join("\n", AsmPatterns.compactPrivateLeafFrames(ldaCompact));
        require(lcStr.contains("add xsp, -2") || lcStr.contains("dec 2, xsp"),
            "compactPrivateLeafFrames must allow global-symbol lda (not referencing xsp):\n" + lcStr);

        List<String> ovfCmp = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_ovf:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tld a, (xhl+0)",
            "\tld w, a",
            "\tadd a, e",
            "\tld (xhl+0), a",
            "\tcp a, w",
            "\tjr NC, .Lskip",
            "\tld a, 1",
            "\tadd a, 2",
            "\tret",
            ".Lskip:",
            "\tadd a, 3",
            "\tret"
        );
        String ovfStr = String.join("\n", AsmPatterns.eliminateUnsignedAddOverflowCompare(ovfCmp));
        require(!ovfStr.contains("cp a, w") && !ovfStr.contains("ld w, a") && ovfStr.contains("jr NC, .Lskip"),
            "eliminateUnsignedAddOverflowCompare must remove redundant wraparound cp + dead save:\n" + ovfStr);

        String idxStoreIr = """
            @g_buf = external global [32 x i8], align 1
            define dso_local void @idx_stores(i8 noundef zeroext %v) {
            entry:
              br label %loop
            loop:
              %i = phi i32 [ 0, %entry ], [ %ni, %loop ]
              %p = getelementptr inbounds nuw i8, ptr @g_buf, i32 %i
              store i8 0, ptr %p, align 1
              %ni = add nuw nsw i32 %i, 1
              %done = icmp eq i32 %ni, 32
              br i1 %done, label %exit, label %loop
            exit:
              ret void
            }
            """;
        String isOut = translate(dir, "idx_store", idxStoreIr);
        require(isOut.contains("ldb (xhl+bc), 0") || isOut.contains("ldb (xhl+wa), 0"),
            "bounded single-use GEP immediate store must emit ldb (xhl+r16), 0 directly:\n" + isOut);

        // 13) foldMemoryAluRmw: reg RHS, immediate RHS, inc/dec, and liveness/alias guards.
        List<String> rmwIn = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_rmw:",
            AsmPatterns.VOID_SCRATCH_ABI,
            "\tld a, (xhl+0)",
            "\tadd a, e",
            "\tld (xhl+0), a",
            "\tld wa, (_g_w)",
            "\tor wa, 0100h",
            "\tld (_g_w), wa",
            "\tld a, (xde+3)",
            "\tinc 1, a",
            "\tld (xde+3), a",
            "\tld a, (_g_live)",
            "\tadd a, 2",
            "\tld (_g_live), a",
            "\tld (_g_copy), a",
            "\tld l, (xhl+0)",
            "\tadd l, l",
            "\tld (xhl+0), l",
            "\tret"
        );
        String rmwOut = String.join("\n", AsmPatterns.foldMemoryAluRmw(rmwIn));
        require(rmwOut.contains("\tadd (xhl+0), e") && rmwOut.contains("\torw (_g_w), 0100h")
                && rmwOut.contains("\tincb 1, (xde+3)")
                && rmwOut.contains("\tld a, (_g_live)\n\tadd a, 2\n\tld (_g_live), a")
                && rmwOut.contains("\tld l, (xhl+0)"),
            "foldMemoryAluRmw must fold dead-temp RMWs and keep live/aliasing ones:\n" + rmwOut);

        // 14) removeCallerDeadRegisterSaves: drop callee save when dead at every direct call site.
        var prevExt = AsmPatterns.EXTERNAL_SYMBOLS.get();
        try {
            AsmPatterns.EXTERNAL_SYMBOLS.set(new HashSet<>());
            List<String> cdBase = new ArrayList<>(List.of(
                AsmPatterns.BANK_ZERO_ABI,
                "_caller:",
                AsmPatterns.VOID_SCRATCH_ABI,
                "\tpush xbc",
                "\tld bc, 5",
                "\tpushw 7",
                "\tcall _leaf",
                "\tinc 2, xsp",
                "\tld bc, 9",
                "\tld (_g_out), bc",
                "\tpop xbc",
                "\tret",
                "_leaf:",
                AsmPatterns.VOID_SCRATCH_ABI,
                "\tpush bc",
                "\tld bc, (xsp+6)",
                "\tld (_g_out), bc",
                "\tpop bc",
                "\tret"));
            String cdOut = String.join("\n", AsmPatterns.removeCallerDeadRegisterSaves(cdBase));
            require(cdOut.contains("_leaf:\n; function-abi: return=void clobbers=xwa,xhl,bc\n\tld bc, (xsp+4)"),
                "caller-dead callee save must be removed, incoming args rebased, ABI clobbers extended:\n" + cdOut);
            var liveCaller = new ArrayList<>(cdBase);
            liveCaller.set(liveCaller.indexOf("\tld bc, 9"), "\tinc 1, bc");
            require(String.join("\n", AsmPatterns.removeCallerDeadRegisterSaves(liveCaller)).contains("\tpush bc"),
                "callee save must stay when a caller reads the register after the call");
            var tailRef = new ArrayList<>(cdBase);
            tailRef.add("_tramp:");
            tailRef.add("\tjp _leaf");
            require(String.join("\n", AsmPatterns.removeCallerDeadRegisterSaves(tailRef)).contains("\tpush bc"),
                "callee save must stay when the callee is referenced other than by direct call");
            AsmPatterns.EXTERNAL_SYMBOLS.set(new HashSet<>(Set.of("_leaf")));
            require(String.join("\n", AsmPatterns.removeCallerDeadRegisterSaves(cdBase)).contains("\tpush bc"),
                "callee save must stay when an included file references the callee");
            AsmPatterns.EXTERNAL_SYMBOLS.set(null);
            require(String.join("\n", AsmPatterns.removeCallerDeadRegisterSaves(cdBase)).contains("\tpush bc"),
                "pass must be disabled when included symbols are unknown");
        } finally {
            AsmPatterns.EXTERNAL_SYMBOLS.set(prevExt);
        }

        // 15) foldSelectOfConditionalOp: select c, x, (x | K) -> x | select c, 0, K.
        String selOrIr = """
            @g_o = external global i16, align 2
            define dso_local void @sel_or(i16 noundef zeroext %x, i16 noundef zeroext %c) {
              %z = icmp eq i16 %c, 0
              %s = shl i16 %x, 8
              %o = or i16 %s, 1536
              %r = select i1 %z, i16 %s, i16 %o
              store i16 %r, ptr @g_o, align 2
              ret void
            }
            """;
        String soOut = translate(dir, "sel_or", selOrIr);
        require(soOut.contains("0600h") && !soOut.contains("or wa, 0600h"),
            "select of x / (x|K) must become x | select(0, K):\n" + soOut);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("ir-xenon-fixes-");
        testSelectPtr(dir);
        testFastccAndUnsupportedThrows(dir);
        testBitreverseAndRotates(dir);
        testStructArrayZeroInitializer(dir);
        testSigned16MulAndLshrBound(dir);
        testSigned16IndexBound(dir);
        testMixedWidthBankChain(dir);
        testThreeCompareSelect(dir);
        testInlineAsmXspGuard(dir);
        testCpuLdcAndByteMulDiv(dir);
        testPtrToIntAndRawAsmLdcClobbers(dir);
        testRawAsmPoisonArgGuard(dir);
        testByteAluPreservesXhlAndPromotesSpillToW(dir);
        testSetSpritePositionShape(dir);
        testDisjointPathShrinkWrapping(dir);
        testForwardAvailableStackStoreToCompare();
        testCallArgDeferredLoadsAndPartialFramePrivacy(dir);
        testIncDecDisplacementFoldAndInternalFastccAbi(dir);
        testKnownExtzDeadLoadCopyIndirectAluAndShift16(dir);
        testHoistCompareFillLoopUminAndPhiBankUnits(dir);
        System.out.println("Ir2Tlcs900XenonFixesTest: PASS (" + checks + " checks)");
    }
}
