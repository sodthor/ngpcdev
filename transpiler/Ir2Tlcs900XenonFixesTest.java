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
        String cp = Path.of("").toAbsolutePath().toString();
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
        String cp = Path.of("").toAbsolutePath().toString();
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
        for (int v : new int[]{0x00, 0x01, 0x80, 0x0f, 0xa5, 0xc3, 0xff}) {
            int want = Integer.reverse(v) >>> 24;
            int got = runFn(dir, "brev", asm, "", new int[]{2}, v) & 0xff;
            require(got == want, "bitreverse " + v + ": " + got + " vs " + want);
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
        String cp = Path.of("").toAbsolutePath().toString();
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
        String cp = Path.of("").toAbsolutePath().toString();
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
        require(fn.contains("ld w, a") && fn.contains("or a, w"),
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
        System.out.println("Ir2Tlcs900XenonFixesTest: PASS (" + checks + " checks)");
    }
}
