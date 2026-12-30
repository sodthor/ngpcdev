import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerAutoIncrementTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // 0. Stack-relative clusters are not symbols: hoisting them used to emit `ld xiz, xsp+86`,
        //    which is not an address load (Xenon wcrawls_draw).
        var stackCluster = new ArrayList<String>();
        for (int k = 0; k < 8; k++) { stackCluster.add("\tlda xhl, xsp+" + (44 + k)); stackCluster.add("\tld (xsp+" + (86 + 4 * k) + "), xhl"); }
        stackCluster.add("\tret");
        var stackOut = AsmOptimizerAutoIncrement.fold(stackCluster);
        check(stackOut.stream().noneMatch(l -> l.matches("\\tld x\\w+, xsp[+-].*")), "stack cluster hoisted: " + stackOut);

        // 1. Interleaved 32-bit strided copy + two trailing `add`s -> both `add`s eliminated!
        var dual = List.of(
                "\tld xix, (xiy)", "\tld (xde), xix",
                "\tld xix, (xiy+4)", "\tld (xde+4), xix",
                "\tld xix, (xiy+8)", "\tld (xde+8), xix",
                "\tld xix, (xiy+0xC)", "\tld (xde+0xC), xix",
                "\tadd xde, 0x10", "\tadd xiy, 0x10",
                "next:", "\tsll 1, a", "\tret");
        var dualOut = AsmOptimizerAutoIncrement.fold(dual);
        check(dualOut.equals(List.of(
                "\tld xix, (xiy+)", "\tld (xde+), xix",
                "\tld xix, (xiy+)", "\tld (xde+), xix",
                "\tld xix, (xiy+)", "\tld (xde+), xix",
                "\tld xix, (xiy+)", "\tld (xde+), xix",
                "next:", "\tsll 1, a", "\tret")), "dual strided: " + dualOut);

        // 2. Mixed byte stores + ldb + inc 4, xiy (flag-neutral, no flag kill needed!)
        var bytes = List.of(
                "\tld (xiy), a", "\tldb (xiy+1), 0x19", "\tld (xiy+2), a", "\tld (xiy+3), a",
                "\tinc 4, xiy", "\tret");
        var bytesOut = AsmOptimizerAutoIncrement.fold(bytes);
        check(bytesOut.equals(List.of(
                "\tld (xiy+), a", "\tldb (xiy+), 0x19", "\tld (xiy+), a", "\tld (xiy+), a",
                "\tret")), "byte+ldb+inc: " + bytesOut);

        // 3. Mixed widths (1 + 1 + 2 = 4)
        var mixed = List.of("\tld (xiy), a", "\tld (xiy+1), b", "\tld (xiy+2), de", "\tinc 4, xiy", "\tret");
        check(AsmOptimizerAutoIncrement.fold(mixed).equals(
                List.of("\tld (xiy+), a", "\tld (xiy+), b", "\tld (xiy+), de", "\tret")), "mixed widths");

        // 4. Safety guards: reverse order, gap, live flags on add, pointer-as-value, label in middle
        var reverse = List.of("\tld a, (xix+3)", "\tld a, (xix+2)", "\tld a, (xix+1)", "\tld a, (xix)", "\tinc 4, xix", "\tret");
        check(AsmOptimizerAutoIncrement.fold(reverse).equals(reverse), "reverse order must not fold");
        var gap = List.of("\tld a, (xix)", "\tld w, (xix+2)", "\tinc 3, xix", "\tret");
        check(AsmOptimizerAutoIncrement.fold(gap).equals(gap), "gapped offsets must not fold");
        var liveAdd = List.of("\tld xix, (xiy)", "\tld xix, (xiy+4)", "\tadd xiy, 8", "\tjr z, done", "done:", "\tret");
        check(AsmOptimizerAutoIncrement.fold(liveAdd).equals(liveAdd), "live flags keep add");
        var ptrVal = List.of("\tld (xiy), de", "\tld (xiy+2), iy", "\tinc 4, xiy", "\tret");
        check(AsmOptimizerAutoIncrement.fold(ptrVal).equals(ptrVal), "ptr as value must not fold");
        var midLbl = List.of("\tld a, (xix)", "mid:", "\tld a, (xix+1)", "\tinc 2, xix", "\tret");
        check(AsmOptimizerAutoIncrement.fold(midLbl).equals(midLbl), "label barrier must not fold");

        // 5. Unrolled 16-bit (xhl+)->(xde+) -> ldirw (bc dead vs bc live)
        var copyDeadBc = List.of(
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, 0", "\tld bc, 0", "\tadd a, 1", "\tret");
        check(AsmOptimizerAutoIncrement.fold(copyDeadBc).equals(
                List.of("\tld bc, 4", "\tldirw", "\tld wa, 0", "\tld bc, 0", "\tadd a, 1", "\tret")),
                "ldirw dead bc: " + AsmOptimizerAutoIncrement.fold(copyDeadBc));

        var copyLiveBc = List.of(
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tpop xwa", "\tadd c, 1", "\tret");
        check(AsmOptimizerAutoIncrement.fold(copyLiveBc).equals(
                List.of("\tpush bc", "\tld bc, 3", "\tldirw", "\tpop bc", "\tpop xwa", "\tadd c, 1", "\tret")),
                "ldirw live bc: " + AsmOptimizerAutoIncrement.fold(copyLiveBc));

        // 6. Unrolled 8-bit (xiy+)->(xix+) -> ldir (xix+), (xiy+)
        var copyIxIy = List.of(
                "\tld a, (xiy+)", "\tld (xix+), a",
                "\tld a, (xiy+)", "\tld (xix+), a",
                "\tld a, (xiy+)", "\tld (xix+), a",
                "\tld a, 7", "\tld bc, 9", "\tadd a, 1", "\tret");
        check(AsmOptimizerAutoIncrement.fold(copyIxIy).equals(
                List.of("\tld bc, 3", "\tldir (xix+), (xiy+)", "\tld a, 7", "\tld bc, 9", "\tadd a, 1", "\tret")),
                "ldir ix/iy: " + AsmOptimizerAutoIncrement.fold(copyIxIy));

        // 7. Safety guards for ldirw: tmp live at ret, V flag live, count < 3
        var liveTmp = List.of(
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tadd b, 1", "\tret");
        check(AsmOptimizerAutoIncrement.fold(liveTmp).equals(liveTmp), "live tmp keeps unrolled");
        var liveV = List.of(
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, 0", "\tjr ov, done", "done:", "\tret");
        check(AsmOptimizerAutoIncrement.fold(liveV).equals(liveV), "live V keeps unrolled");
        var tooShort = List.of(
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, (xhl+)", "\tld (xde+), wa",
                "\tld wa, 0", "\tld bc, 0", "\tadd a, 1", "\tret");
        check(AsmOptimizerAutoIncrement.fold(tooShort).equals(tooShort), "2 pairs stays unrolled");

        // 8. Clustered symbol base hoisting: 24x contiguous (enc_a+k) uses (xhl+) post-increments + final (xhl)
        var enc = new ArrayList<String>(List.of("\tld xwa, 0"));
        for (int k = 0; k < 24; k++) enc.add("\tld (enc_a+" + (k * 4) + "), xwa");
        enc.add("\tret");
        var encOut = AsmOptimizerAutoIncrement.fold(enc);
        check(encOut.get(1).equals("\tpush xhl") && encOut.get(2).equals("\tld xhl, enc_a")
                && encOut.get(3).equals("\tld (xhl+), xwa") && encOut.get(25).equals("\tld (xhl+), xwa")
                && encOut.get(26).equals("\tld (xhl), xwa") && encOut.get(27).equals("\tpop xhl"),
                "clustered 24x save: " + encOut);

        // 9. Clustered 6x with dead xhl -> (xhl+) with no push/pop!
        var deadPtr = new ArrayList<String>(List.of("\tld xwa, 0"));
        for (int k = 0; k < 6; k++) deadPtr.add("\tld (buf+" + (k * 4) + "), xwa");
        deadPtr.addAll(List.of("\tld xhl, 0", "\tret"));
        var deadPtrOut = AsmOptimizerAutoIncrement.fold(deadPtr);
        check(deadPtrOut.get(1).equals("\tld xhl, buf") && deadPtrOut.get(2).equals("\tld (xhl+), xwa")
                && deadPtrOut.get(7).equals("\tld (xhl), xwa") && !deadPtrOut.contains("\tpush xhl"),
                "clustered 6x no-save: " + deadPtrOut);

        // 9b. Callee surviving-bytes + callee-save summary: helper saves/restores xbc without reading caller's xbc,
        //     followed by `pop xbc` -> xbc dead! Whereas helper reading caller's xbc before overwriting MUST stay live.
        var ks4101 = new ArrayList<String>(List.of("f:", "\tld xwa, 0"));
        for (int k = 0; k < 8; k++) ks4101.add("\tld (zeilen+" + (k * 4) + "), xwa");
        ks4101.addAll(List.of("\tcalr helper", "\tpop xbc", "\tret",
                "helper:", "\tpush xbc", "\tld xbc, xwa", "\tpop xbc", "\tret"));
        var ksOut = AsmOptimizerAutoIncrement.fold(ks4101);
        check(ksOut.contains("\tld xbc, zeilen") && ksOut.contains("\tld (xbc+), xwa")
                && ksOut.contains("\tld (xbc), xwa") && !ksOut.subList(0, 12).contains("\tpush xbc"),
                "KS4101 callee-save dead xbc: " + ksOut);
        var ksReads = new ArrayList<String>(List.of("f:", "\tld xwa, 0"));
        for (int k = 0; k < 8; k++) ksReads.add("\tld (zeilen+" + (k * 4) + "), xwa");
        ksReads.addAll(List.of("\tcalr reader", "\tpop xbc", "\tret",
                "reader:", "\tpush xbc", "\tadd xwa, xbc", "\tpop xbc", "\tret"));
        check(AsmOptimizerAutoIncrement.fold(ksReads).equals(ksReads),
                "callee reading saved reg before overwrite must NOT be treated as dead");

        // 10. Wide 200-byte window uses base+128 and negative displacements (-128..+72)
        var wide = new ArrayList<String>(List.of("\tld xwa, 0"));
        for (int k = 0; k < 10; k++) wide.add("\tld (big+" + (k * 20) + "), xwa");
        wide.add("\tret");
        var wideOut = AsmOptimizerAutoIncrement.fold(wide);
        check(wideOut.contains("\tld xhl, big+128") && wideOut.contains("\tld (xhl-128), xwa")
                && wideOut.contains("\tld (xhl+52), xwa"), "wide window base+128: " + wideOut);

        // 11. Guards: direct-page EQU (< 0x100), SP access inside span, and K < 10 without dead reg
        var dp = new ArrayList<String>(List.of("io_reg equ 0x40", "\tld xwa, 0"));
        for (int k = 0; k < 12; k++) dp.add("\tld (io_reg+" + (k * 4) + "), xwa");
        dp.add("\tret");
        check(AsmOptimizerAutoIncrement.fold(dp).equals(dp), "direct-page must not hoist");

        var spHaz = new ArrayList<String>(List.of("\tld xwa, 0"));
        for (int k = 0; k < 5; k++) spHaz.add("\tld (buf+" + (k * 4) + "), xwa");
        spHaz.add("\tld a, (xsp+4)");
        for (int k = 5; k < 10; k++) spHaz.add("\tld (buf+" + (k * 4) + "), xwa");
        spHaz.add("\tret");
        check(AsmOptimizerAutoIncrement.fold(spHaz).equals(spHaz), "SP hazard blocks push/pop hoist");

        var shortLive = new ArrayList<String>(List.of("\tld xwa, 0"));
        for (int k = 0; k < 8; k++) shortLive.add("\tld (buf+" + (k * 4) + "), xwa");
        shortLive.add("\tret");
        check(AsmOptimizerAutoIncrement.fold(shortLive).equals(shortLive), "K=8 live stays unrolled");

        if (Arrays.asList(args).contains("--assemble")) {
            Path dir = Files.createTempDirectory("auto-inc-");
            // Case A: strided dual-pointer copy + adds
            verifySim(dir, "strided", dual, 0x5000, 0x5100, 16);
            // Case B: unrolled 16-bit (xhl+)->(xde+) with live bc (both disjoint AND overlapping dst=src+2!)
            var unrolled8 = new ArrayList<String>();
            for (int k = 0; k < 8; k++) { unrolled8.add("\tld wa, (xhl+)"); unrolled8.add("\tld (xde+), wa"); }
            unrolled8.addAll(List.of("\tld wa, 0x1234", "\tadd c, 1", "\tret"));
            verifySim(dir, "ldirw_disjoint", unrolled8, 0x5000, 0x5100, 16);
            verifySim(dir, "ldirw_overlap", unrolled8, 0x5000, 0x5002, 18);
            // Case C: 24x (enc_a+k) clustered base hoisting
            var encSim = new ArrayList<String>(List.of("enc_a equ 05100h"));
            encSim.addAll(enc);
            verifySim(dir, "clustered_24x", encSim, 0x5000, 0x5100, 96);
        }
        System.out.println("AsmOptimizerAutoIncrementTest: PASS");
    }

    private static void verifySim(Path dir, String tag, List<String> sample, int srcAddr, int dstAddr, int memLen) throws Exception {
        byte[][] roms = new byte[2][];
        for (int v = 0; v < 2; v++) {
            Path src = dir.resolve(tag + "_" + v + ".asm");
            List<String> body = v == 0 ? sample : AsmOptimizerAutoIncrement.fold(sample);
            Files.writeString(src, "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n_probe:\n"
                    + String.join("\n", body) + "\n\tend\n");
            roms[v] = Tlcs900Assembler.assemble(src, src.getFileName().toString(), false, List.of(dir), false).rom();
        }
        check(roms[1].length < roms[0].length, tag + ": optimized ROM must be smaller");
        for (int seed = 0; seed < 32; seed++) {
            List<Integer> before = null; long beforeCycles = 0;
            for (int v = 0; v < 2; v++) {
                Memory mem = new Memory(roms[v]); Registers reg = new Registers(); Cpu cpu = new Cpu(mem, reg);
                for (int i = 0; i < memLen; i++) mem.writeByte(srcAddr + i, (seed * 13 + i * 7 + 1) & 0xFF);
                for (int i = 0; i < memLen; i++) if (dstAddr + i >= srcAddr + memLen) mem.writeByte(dstAddr + i, 0xAA);
                reg.setSR(0x0800 | (seed & 0xFF));
                reg.setDword32(0, 0x1100 + seed);
                reg.setDword32(1, 0x2200 + seed);
                reg.setDword32(2, dstAddr);
                reg.setDword32(3, srcAddr);
                reg.setDword32(4, 0x5200);
                reg.setDword32(5, srcAddr);
                reg.setXSP(0x6b00); mem.writeDword(0x6b00, 0x20fff0); reg.setPC(0x200000);
                int steps = 0; while (reg.getPC() != 0x20fff0 && steps++ < 200) cpu.step();
                check(reg.getPC() == 0x20fff0, tag + " return seed=" + seed);
                List<Integer> state = new ArrayList<>();
                for (int r = 0; r < 8; r++) state.add(reg.getDword32(r));
                state.add(reg.getSR());
                for (int i = 0; i < memLen; i++) state.add(mem.readByte(dstAddr + i));
                if (v == 0) { before = state; beforeCycles = cpu.getCycles(); }
                else {
                    check(state.equals(before), tag + " state mismatch seed=" + seed);
                    check(cpu.getCycles() < beforeCycles, tag + " cycles did not improve: " + beforeCycles + " -> " + cpu.getCycles());
                }
            }
        }
    }
}
