import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerPeepholesTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. (xreg+0), ld r,r, lda+0, lda xR+k
        var local = List.of(
                "\tld w, (xiz+0)", "\tld w, (xiz-0)", "\tld w, (xiz+0x10)",
                "\tld d, d", "\tld d, e",
                "\tlda xiz, xix+0", "\tlda xiz, xiz+0",
                "\tlda xsp, xsp+4", "\tlda xsp, xsp-4", "\tlda xsp, xsp+9",
                "\tret");
        var localOut = AsmOptimizerPeepholes.fold(local);
        check(localOut.equals(List.of(
                "\tld w, (xiz)", "\tld w, (xiz)", "\tld w, (xiz+0x10)",
                "\tld d, e",
                "\tld xiz, xix",
                "\tinc 4, xsp", "\tdec 4, xsp", "\tlda xsp, xsp+9",
                "\tret")), "local peepholes: " + localOut);

        // 2. Redundant extz before lda xR, xR+r16; extz xR (across label)
        var extz = List.of("\tlda xhl, xhl+hl", "\textz xhl", "Z2:", "\tlda xhl, xhl+hl", "\textz xhl", "\tret");
        var extzOut = AsmOptimizerPeepholes.fold(extz);
        check(extzOut.equals(List.of("\tlda xhl, xhl+hl", "Z2:", "\tlda xhl, xhl+hl", "\textz xhl", "\tret")),
                "redundant extz: " + extzOut);

        // 3. Flag-dead and r16, 0xFF -> extz r16, ld+extz+extz -> ld xdst,0; ld dstl,srcl, sll32 -> sll16
        var idx = List.of("\tld iz, hl", "\tand iz, 0xFF", "\textz xiz", "\tsll 2, xiz", "\tadd xiz, 0x200000", "\tpop sr", "\tret");
        var idxOut = AsmOptimizerPeepholes.fold(idx);
        check(idxOut.equals(List.of("\tld xiz, 0", "\tld izl, l", "\tsll 2, iz", "\tadd xiz, 0x200000", "\tpop sr", "\tret")),
                "table index fold: " + idxOut);

        // 4. Index reg source (ix) must NOT emit illegal `ld izl, ixl`; uses extz iz + extz xiz + sll 2, iz
        var idxIx = List.of("\tld iz, ix", "\tand iz, 0xFF", "\textz xiz", "\tsll 2, xiz", "\tpop sr", "\tret");
        var idxIxOut = AsmOptimizerPeepholes.fold(idxIx);
        check(idxIxOut.equals(List.of("\tld iz, ix", "\textz iz", "\textz xiz", "\tsll 2, iz", "\tpop sr", "\tret")),
                "ix source safe fold: " + idxIxOut);

        // 5. Live flags prevent `and iz, 0xFF` -> `extz iz`
        var liveAnd = List.of("\tand iz, 0xFF", "\tjr z, done", "done:", "\tret");
        check(AsmOptimizerPeepholes.fold(liveAnd).equals(liveAnd), "live flags keep and");

        // 6. Flag-dead push sr carry diamond collapses to single `<op>`, even when C is live!
        var diamC = List.of("\tpush sr", "\tadd hl, bc", "\tjr c, lc", "\tpop sr", "rv0", "\tjr le",
                "lc:", "\tpop sr", "rv1", "le:", "\tjr nc, skip", "\tld a, 1", "skip:", "\tadd a, 1", "\tret");
        Map<String, String> verb = new HashMap<>(Map.of("rv0", "\trcf", "rv1", "\tscf"));
        var diamCOut = AsmOptimizerPeepholes.fold(diamC, verb);
        check(diamCOut.equals(List.of("\tadd hl, bc", "\tjr nc, skip", "\tld a, 1", "skip:", "\tadd a, 1", "\tret")),
                "carry diamond with live C: " + diamCOut);
        check(verb.isEmpty(), "verbatim rcf/scf removed cleanly: " + verb);

        // 7. Carry diamond with live Z must NOT collapse
        var diamZ = List.of("\tpush sr", "\tadd hl, bc", "\tjr c, lc", "\tpop sr", "\trcf", "\tjr le",
                "lc:", "\tpop sr", "\tscf", "le:", "\tjr z, skip", "skip:", "\tret");
        check(AsmOptimizerPeepholes.fold(diamZ).equals(diamZ), "live Z keeps diamond");

        // 8. Carry diamond with external reference to lc must NOT collapse
        var diamRef = List.of("\tjr lc", "\tpush sr", "\tadd hl, bc", "\tjr c, lc", "\tpop sr", "\trcf", "\tjr le",
                "lc:", "\tpop sr", "\tscf", "le:", "\tadd a, 1", "\tret");
        check(AsmOptimizerPeepholes.fold(diamRef).equals(diamRef), "extra ref keeps diamond");

        // 9. Dead pop runs -> lda xsp, xsp+N / inc N, xsp
        var pop6 = List.of("\tpop xwa", "\tpop xwa", "\tpop xwa", "\tpop xwa", "\tpop xwa", "\tpop xwa",
                "\tpop xix", "\tpop xhl", "\tpop xde", "\tpop xbc", "\tpop xwa", "\tret");
        check(AsmOptimizerPeepholes.fold(pop6).equals(List.of(
                "\tlda xsp, xsp+24", "\tpop xix", "\tpop xhl", "\tpop xde", "\tpop xbc", "\tpop xwa", "\tret")),
                "6x dead pop xwa: " + AsmOptimizerPeepholes.fold(pop6));
        var pop8Ret = List.of("\tpop xwa", "\tpop xwa", "\tpop xwa", "\tpop xwa",
                "\tpop xwa", "\tpop xwa", "\tpop xwa", "\tpop xwa", "\tret");
        check(AsmOptimizerPeepholes.fold(pop8Ret).equals(List.of("\tlda xsp, xsp+28", "\tpop xwa", "\tret")),
                "8x pop xwa before ret keeps last: " + AsmOptimizerPeepholes.fold(pop8Ret));
        var pop2Dead = List.of("\tpop xwa", "\tpop xbc", "\tld xwa, 0", "\tld xbc, 0", "\tret");
        check(AsmOptimizerPeepholes.fold(pop2Dead).equals(List.of("\tinc 8, xsp", "\tld xwa, 0", "\tld xbc, 0", "\tret")),
                "2x dead pop -> inc 8, xsp: " + AsmOptimizerPeepholes.fold(pop2Dead));
        var popSr = List.of("\tpop sr", "\tpop sr", "\tret");
        check(AsmOptimizerPeepholes.fold(popSr).equals(popSr), "pop sr must not fold");

        // 10. Flag-driven peepholes: dead bit/cp, cp xreg,0 -> or, sll 1 -> add, add/sub 1..8 -> inc/dec
        var fd = List.of(
                "\tbit 6, a", "\tcp a, 5",
                "\tcp xiy, 0", "\tjr z, done",
                "\tsll 1, xde", "\tor xde, xbc",
                "\tadd a, 3", "\tand a, 0x3C",
                "\tadd hl, 4", "\tadd a, 1",
                "done:", "\tadd a, 1", "\tret");
        var fdOut = AsmOptimizerPeepholes.fold(fd);
        check(fdOut.equals(List.of(
                "\tor xiy, xiy", "\tjr z, done",
                "\tadd xde, xde", "\tor xde, xbc",
                "\tinc 3, a", "\tand a, 0x3C",
                "\tinc 4, hl", "\tinc 1, a",
                "done:", "\tadd a, 1", "\tret")), "flag-driven peepholes: " + fdOut);

        // Guard: cp xiy, 0 before jr ov must NOT become or xiy, xiy (V differs)
        var cpOv = List.of("\tcp xiy, 0", "\tjr ov, done", "done:", "\tret");
        check(AsmOptimizerPeepholes.fold(cpOv).equals(cpOv), "live V keeps cp xiy, 0");
        // Guard: add a, 3 before jr c must NOT become inc 3, a (C differs)
        var addC = List.of("\tadd a, 3", "\tjr c, done", "done:", "\tret");
        check(AsmOptimizerPeepholes.fold(addC).equals(addC), "live C keeps add a, 3");

        // 11. Memory RMW / bit / cpb / cpw / ldb folding (when temp reg dead)
        var memCases = List.of(
                "\tld a, (0x5000)", "\tdec 1, a", "\tld (0x5000), a",
                "\tld a, (0x5001)", "\tset 3, a", "\tld (0x5001), a",
                "\tld a, (0x5002)", "\tbit 5, a", "\tjr z, done",
                "\tld a, (0x5003)", "\tcp a, 0xFF", "\tjr nz, done",
                "\tld hl, (0x5004)", "\tcp hl, 0x1234", "\tjr z, done",
                "\tld a, 0x40", "\tld (0x5006), a",
                "done:", "\tld a, 0", "\tld hl, 0", "\tret");
        var memOut = AsmOptimizerPeepholes.fold(memCases);
        check(memOut.equals(List.of(
                "\tdecb 1, (0x5000)",
                "\tset 3, (0x5001)",
                "\tbit 5, (0x5002)", "\tjr z, done",
                "\tcpb (0x5003), 255", "\tjr nz, done",
                "\tcpw (0x5004), 4660", "\tjr z, done",
                "\tldb (0x5006), 64",
                "done:", "\tld a, 0", "\tld hl, 0", "\tret")), "memory op folds: " + memOut);

        // 12. Dead temp copy folding (`ld a,(mem); srl 4,a; ld w,a; ld a,...`)
        var tmpCopy = List.of(
                "\tld a, (xiy+4)", "\tsrl 4, a", "\tld w, a", "\tld a, (xiy+5)",
                "\tld bc, (xiz)", "\tld hl, bc", "\tld bc, 0", "\tret");
        var tmpCopyOut = AsmOptimizerPeepholes.fold(tmpCopy);
        check(tmpCopyOut.equals(List.of(
                "\tld w, (xiy+4)", "\tsrl 4, w", "\tld a, (xiy+5)",
                "\tld hl, (xiz)", "\tld bc, 0", "\tret")), "dead temp copy: " + tmpCopyOut);

        // 13. Narrow flag-dead 16/32-bit logical immediates (including across branches!)
        var maskNarrow = List.of(
                "\tand de, 0xFFF",
                "\tand wa, 0x3FFF",
                "\tand wa, 0xFFC0",
                "\tor wa, 0x4000",
                "\txor hl, 0x8000",
                "\tand xwa, 0xFFFFFF",
                "\tand xde, 0xFFFF",
                "\tand xbc, 0xFF0FFFFF",
                "\tor xhl, 0xFF000000",
                "\tadd a, 1", "\tret");
        var maskOut = AsmOptimizerPeepholes.fold(maskNarrow);
        check(maskOut.equals(List.of(
                "\tand d, 15",
                "\tand w, 63",
                "\tand a, 192",
                "\tor w, 64",
                "\txor h, 128",
                "\tld qw, 0",
                "\textz xde",
                "\tand qc, 15",
                "\tld qh, 255",
                "\tadd a, 1", "\tret")), "narrow logical immediates: " + maskOut);
        var maskLive = List.of("\tand de, 0xFFF", "\tjr z, done", "done:", "\tret");
        check(AsmOptimizerPeepholes.fold(maskLive).equals(maskLive), "live flags keep and de, 0xFFF");
        // When only C is live (decb kills S/Z/H/V/N), `and xwa, 0xFFFFFF` narrows to `and qw, 0` (preserving C=0!)
        var maskLiveC = List.of("\tand xwa, 0xFFFFFF", "\tdecb 4, (0x5000)", "\tincw 4, (0x5002)", "\tret");
        check(AsmOptimizerPeepholes.fold(maskLiveC).get(0).equals("\tand qw, 0"),
                "live C keeps and qw, 0: " + AsmOptimizerPeepholes.fold(maskLiveC));

        // 13. Conditional `ret cc` + `incw` killing S/Z/H/V/N enables `or de, 0x2000` -> `or d, 0x20`
        var b11 = List.of(
                "\tpublic top",
                "top:", "\tcalr helper", "\tincw 1, (0x5000)", "\tret",
                "helper:", "\tor de, 0x2000", "\tbit 5, (xiz+1)", "\tret nz", "\tincw 1, (0x5002)", "\tret");
        var b11Out = AsmOptimizerPeepholes.fold(b11);
        check(b11Out.contains("\tor d, 32"), "ret nz + incw narrows or de, 0x2000: " + b11Out);
        // Guard: if `or de, 0x2000` is followed by `jr pe` (reads V/parity), must NOT narrow!
        var b11LiveV = List.of("\tor de, 0x2000", "\tjr pe, done", "done:", "\tret");
        check(AsmOptimizerPeepholes.fold(b11LiveV).equals(b11LiveV), "live V blocks or de, 0x2000 -> or d, 32");
        // Exact diffFlags: `or de, 0x2000` followed by `jr m` (reads S) + `add a, 1` (kills V) CAN narrow!
        var b11LiveS = List.of("\tor de, 0x2000", "\tjr m, done", "done:", "\tadd a, 1", "\tret");
        check(AsmOptimizerPeepholes.fold(b11LiveS).get(0).equals("\tor d, 32"),
                "or de, 0x2000 preserves exact S/Z/H/N/C: " + AsmOptimizerPeepholes.fold(b11LiveS));

        // 14. Commutative immediate ALU + register copy folding & 8-bit CART ROM ld xR, imm16 split
        var comm = List.of(
                "caller:", "\tpush xwa", "\tcalr work", "\tpop xwa", "\tret",
                "work:",
                "\tadd xwa, 0x9000", "\tld xhl, xwa",
                "\tld a, c", "\textz wa", "\tsll 6, wa", "\textz xwa",
                "\tld xix, xwa", "\tadd xix, 0x9800",
                "\tadd xwa, 0x9000", "\tld xde, xwa",
                "\tldirw", "\tret");
        var commFold = AsmOptimizerPeepholes.fold(comm);
        check(commFold.contains("\tld xhl, 0x9000") && commFold.contains("\tadd xhl, xwa"),
                "add xwa,0x9000; ld xhl,xwa (dead via ld+extz): " + commFold);
        check(commFold.contains("\tld xde, 0x9000") && commFold.contains("\tadd xde, xwa"),
                "add xwa,0x9000; ld xde,xwa (dead via ldirw+ret+pop xwa): " + commFold);
        check(commFold.contains("\tld xix, 0x9800") && commFold.contains("\tadd xix, xwa"),
                "ld xix,xwa; add xix,0x9800: " + commFold);
        var commLive = List.of("f:", "\tadd xwa, 0x9000", "\tld xhl, xwa", "\tpush xwa", "\tret");
        check(AsmOptimizerPeepholes.fold(commLive).equals(commLive), "live xwa blocks add+ld rewrite");
        // Zero-upper-word invariance + 1-use copy forwarding + 16-bit lda dst16, xsrc+d8 (`bw_z` shape!)
        var bwz = List.of(
                "bw_z:", "\textz wa", "\tsll 6, wa", "\textz xwa",
                "\tadd xwa, 0x9000", "\tld xiy, xwa", "\tld iz, wa", "\tadd iz, 0x40",
                "bw_l:", "\tld wa, (xiy+)", "\tand w, 1", "\tret");
        var bwzOut = AsmOptimizerPeepholes.splitLoad32Imm16(AsmOptimizerPeepholes.fold(bwz), Map.of());
        check(bwzOut.contains("\tld iy, 0x9000") && bwzOut.contains("\textz xiy")
                && bwzOut.contains("\tadd xiy, xwa") && bwzOut.contains("\tlda iz, xiy+64"),
                "bw_z fold: " + bwzOut);
        // Symbolic `equ` < 32768 folds `add xwa, sym; ld xhl, xwa` -> `lda xhl, xwa+sym` (guard >= 32768!)
        AsmOptimizerRuntime.RESTRICTED.set(true);
        AsmOptimizerSmallAddressOps.EQU_VALUES.set(Map.of("gg_cram", 0x6033L, "vram_hi", 0x9000L));
        try {
            var pal = List.of("pal_satz:", "\tld a, c", "\textz wa", "\textz xwa",
                    "\tadd xwa, gg_cram", "\tld xhl, xwa", "\tcp c, 0", "\tld wa, 0", "\tret");
            check(AsmOptimizerPeepholes.fold(pal).contains("\tlda xhl, xwa+gg_cram"),
                    "equ < 32768 lda: " + AsmOptimizerPeepholes.fold(pal));
            var hi = List.of("hi:", "\tld a, c", "\textz wa", "\textz xwa",
                    "\tadd xwa, vram_hi", "\tld xhl, xwa", "\tcp c, 0", "\tld wa, 0", "\tret");
            check(!AsmOptimizerPeepholes.fold(hi).contains("\tlda xhl, xwa+vram_hi"),
                    "equ >= 32768 must NOT become lda: " + AsmOptimizerPeepholes.fold(hi));
            var stand = List.of("s:", "\tadd xwa, gg_cram", "\tcp c, 0", "\tret");
            check(AsmOptimizerSmallAddressOps.fold(stand).contains("\tlda xwa, xwa+gg_cram"),
                    "standalone equ < 32768 lda: " + AsmOptimizerSmallAddressOps.fold(stand));
            // Constant-offset pointer rebasing (`fu_z` shape: `ld xiy, xhl; add xiy, xiz; 3x (xiy+1)` -> `lda xiy, xhl+1; ... 3x (xiy)`)
            var fuz = List.of(
                    "fu_z:", "\tld xiy, xhl", "\tadd xiy, xiz",
                    "\tld a, (xiy+1)", "\tand a, 0x1E", "\tcp a, d", "\tjr nz, fu_zw",
                    "\tld a, (xiy+1)", "\tand a, 0xE1", "\tor a, e", "\tld (xiy+1), a",
                    "fu_zw:", "\tinc 2, xhl", "\tcp xhl, 0x9800", "\tjr nz, fu_z", "\tpop xiy", "\tret");
            var fuzOut = AsmOptimizerPeepholes.fold(fuz);
            check(fuzOut.contains("\tlda xiy, xhl+1") && !fuzOut.stream().anyMatch(s -> s.contains("(xiy+1)")),
                    "fu_z pointer rebasing: " + fuzOut);
            var fuzLive = new ArrayList<>(fuz); fuzLive.set(fuzLive.size() - 2, "\tpush xiy");
            check(!AsmOptimizerPeepholes.fold(fuzLive).contains("\tlda xiy, xhl+1"),
                    "live xiy after span must block pointer rebasing");
            // Canceling pointer delta + displacement (`dec 1, xix; ld a, (xix+1)` -> `ld a, (xix); dec 1, xix`)
            var cancel = List.of("fkk_t:", "\tdec 1, xix", "\tld a, (xix+1)", "\tret");
            check(AsmOptimizerPeepholes.fold(cancel).equals(List.of("fkk_t:", "\tld a, (xix)", "\tdec 1, xix", "\tret")),
                    "canceling dec+disp: " + AsmOptimizerPeepholes.fold(cancel));
            var cancelInc = List.of("f:", "\tinc 4, xhl", "\tcp wa, (xhl-4)", "\tjr z, f", "\tret");
            check(AsmOptimizerPeepholes.fold(cancelInc).equals(List.of("f:", "\tcp wa, (xhl)", "\tinc 4, xhl", "\tjr z, f", "\tret")),
                    "canceling inc+disp preserves flags: " + AsmOptimizerPeepholes.fold(cancelInc));
            var cancelOverlap = List.of("bad:", "\tdec 1, xix", "\tld ix, (xix+1)", "\tret");
            check(AsmOptimizerPeepholes.fold(cancelOverlap).equals(cancelOverlap),
                    "overlapping dst blocks canceling delta swap");
            // `ld xix, xhl; dec 1, xix; ld a, (xix+1)` -> `lda xix, xhl-1; ld a, (xhl)` (5 B vs 7 B, -6 cyc!)
            var fkkt = List.of("fkk_t:", "\tld xix, xhl", "\tdec 1, xix", "\tld a, (xix+1)", "\tret");
            check(AsmOptimizerPeepholes.fold(fkkt).equals(List.of("fkk_t:", "\tlda xix, xhl-1", "\tld a, (xhl)", "\tret")),
                    "fkk_t lda+base fold: " + AsmOptimizerPeepholes.fold(fkkt));
        } finally {
            AsmOptimizerRuntime.RESTRICTED.remove();
            AsmOptimizerSmallAddressOps.EQU_VALUES.remove();
        }
        // Non-runtime (LLVM 32-bit mode) tests:
        // 1. Constant-offset pointer rebasing works in 32-bit mode (xiy only dereferenced and dead after)
        var llvmFuz = List.of(
                "_f:", "\tld xiy, xhl", "\tadd xiy, xiz",
                "\tld a, (xiy+1)", "\tand a, 0x1E", "\tjr nz, .Lout",
                "\tld (xiy+1), a",
                ".Lout:", "\tpop xiy", "\tret");
        check(AsmOptimizerPeepholes.fold(llvmFuz).contains("\tlda xiy, xhl+1"),
                "LLVM 32-bit pointer rebasing: " + AsmOptimizerPeepholes.fold(llvmFuz));
        // 2. 24-bit-proven `ld xix, xhl; dec 1, xix; ld a, (xix+1)` -> `lda xix, xhl-1; ld a, (xhl)` in LLVM mode
        var llvmFkkt = List.of("_g:", "\tld xix, xhl", "\tdec 1, xix", "\tld a, (xix+1)", "\tld (xix), a", "\tpop xix", "\tret");
        check(AsmOptimizerPeepholes.foldCancelingPtrDeltaMem(llvmFkkt, Map.of())
                .equals(List.of("_g:", "\tlda xix, xhl-1", "\tld a, (xhl)", "\tld (xix), a", "\tpop xix", "\tret")),
                "LLVM 24-bit-proven ld+dec->lda: " + AsmOptimizerPeepholes.foldCancelingPtrDeltaMem(llvmFkkt, Map.of()));
        // Guard: when upper byte of xix IS observed (32-bit store/return), must NOT use lda in LLVM mode!
        var llvmHighLive = List.of("_h:", "\tld xix, xhl", "\tdec 1, xix", "\tld (0x5000), xix", "\tret");
        check(AsmOptimizerPeepholes.foldCancelingPtrDeltaMem(llvmHighLive, Map.of()).equals(llvmHighLive),
                "LLVM live high byte blocks ld+dec->lda");
        // 3. 24-bit-proven `ld xhl, xwa; add xhl, 16` -> `lda xhl, xwa+16` in LLVM mode
        var llvmAddLda = List.of("_k:", "\textz xwa", "\tld xhl, xwa", "\tadd xhl, 16", "\tcp a, 0", "\tret");
        check(AsmOptimizerPeepholes.fold(llvmAddLda).contains("\tlda xhl, xwa+16"),
                "LLVM 24-bit-proven ld+add->lda: " + AsmOptimizerPeepholes.fold(llvmAddLda));
        // 4. Adjacent register inc/dec merging & cancellation
        var inc4 = List.of("f:", "\tinc 1, de", "\tinc 1, de", "\tinc 1, de", "\tinc 1, de", "\tdec 1, bc", "\tinc 1, bc", "\tret");
        check(AsmOptimizerPeepholes.mergeAdjacentIncDec(inc4, Map.of()).equals(List.of("f:", "\tinc 4, de", "\tret")),
                "merge 4x inc 1,de and cancel dec/inc bc: " + AsmOptimizerPeepholes.mergeAdjacentIncDec(inc4, Map.of()));
        // 5. Exact-carry 8-bit add/sub -> inc/dec even with live C at ret
        var exactSub = List.of("f:", "\tcp a, 0xCF", "\tret c", "\tsub a, 7", "\tret");
        check(AsmOptimizerPeepholes.fold(exactSub).contains("\tdec 7, a"),
                "cp a,0xCF; ret c; sub a,7 -> dec 7,a: " + AsmOptimizerPeepholes.fold(exactSub));
        var badSub = List.of("f:", "\tcp a, 5", "\tret c", "\tsub a, 7", "\tret");
        check(AsmOptimizerPeepholes.fold(badSub).contains("\tsub a, 7"),
                "cp a,5; ret c; sub a,7 can borrow so must stay sub: " + AsmOptimizerPeepholes.fold(badSub));
        var exactAdd = List.of("f:", "\tld a, 0xF0", "\tand a, b", "\trrc 4, a", "\tadd a, 3", "\tret");
        check(AsmOptimizerPeepholes.fold(exactAdd).contains("\tinc 3, a"),
                "ld a,0xF0; and a,b; rrc 4,a; add a,3 -> inc 3,a: " + AsmOptimizerPeepholes.fold(exactAdd));
        var badAdd = List.of("f:", "\tld a, 0xF0", "\tand a, b", "\trrc 5, a", "\tadd a, 3", "\tret");
        check(AsmOptimizerPeepholes.fold(badAdd).contains("\tadd a, 3"),
                "rrc 5,a shifts unknown bit 4 into C so must stay add: " + AsmOptimizerPeepholes.fold(badAdd));
        var splitIn = List.of(
                "\tld xhl, 0x9000", "\tld xwa, 0xFFFFFFFF", "\tld xbc, -3", "\tld xde, 12",
                "\tld xwa, 0", "\tld xbc, 7", "\tld xde, 0x10000",
                "\tld xix, PAL1", "\tld xsp, 0x6000");
        var splitOut = AsmOptimizerPeepholes.splitLoad32Imm16(splitIn, Map.of());
        check(splitOut.equals(List.of(
                "\tld hl, 0x9000", "\textz xhl",
                "\tld xwa, 0", "\tdec 1, xwa",
                "\tld xbc, 0", "\tdec 3, xbc",
                "\tld xde, 7", "\tinc 5, xde",
                "\tld xwa, 0", "\tld xbc, 7", "\tld xde, 0x10000",
                "\tld xix, PAL1", "\tld xsp, 0x6000")), "splitLoad32Imm16: " + splitOut);

        var deadUpperMask=List.of("\tand xwa, 01ffh", "\tld rhl1, wa",
                "\tsla 1, wa", "\tld wa, (xhl+wa)", "\texts xwa", "\tret");
        check(AsmOptimizerPeepholes.fold(deadUpperMask).get(0).equals("\tand w, 1"),
                "dead upper word enables byte AND: "+AsmOptimizerPeepholes.fold(deadUpperMask));
        var deadUpperNoop=List.of("\tand xwa, 0xffff", "\tld bc, wa", "\tcp a, 0", "\tld xwa, 0", "\tret");
        check(AsmOptimizerPeepholes.fold(deadUpperNoop).get(0).equals("\tld bc, wa"),
                "dead upper word AND 0xFFFF deletes no-op: "+AsmOptimizerPeepholes.fold(deadUpperNoop));
        check(AsmOptimizerPeepholes.narrowDeadUpperWordMasks(deadUpperNoop).get(0).equals("\tld bc, wa"),
                "narrowDeadUpperWordMasks deletes 0xFFFF no-op");
        var deadUpperZero=List.of("\tand xwa, 0", "\tld bc, wa", "\tcp a, 0", "\tld xwa, 0", "\tret");
        check(AsmOptimizerPeepholes.fold(deadUpperZero).get(0).equals("\tld wa, 0"),
                "dead upper word AND 0 becomes ld wa, 0: "+AsmOptimizerPeepholes.fold(deadUpperZero));
        var liveUpperMask=List.of("\tand xwa, 01ffh", "\tld xhl, xwa", "\tcp a, 0", "\tret");
        check(AsmOptimizerPeepholes.fold(liveUpperMask).get(0).equals(liveUpperMask.get(0)),
                "live upper word must retain full mask");
        var liveMaskFlags=List.of("\tand xwa, 01ffh", "\tjr z, done", "done:", "\texts xwa", "\tret");
        check(AsmOptimizerPeepholes.fold(liveMaskFlags).get(0).equals(liveMaskFlags.get(0)),
                "live full-width Z must retain full mask");

        if (Arrays.asList(args).contains("--assemble")) {
            Path dir = Files.createTempDirectory("peepholes-");
            var sample = List.of(
                    "_probe:",
                    "\tpush sr",
                    "\tadd hl, bc",
                    "\tjr c, .Ldc",
                    "\tpop sr",
                    "\trcf",
                    "\tjr .Lde",
                    ".Ldc:",
                    "\tpop sr",
                    "\tscf",
                    ".Lde:",
                    "\tjr nc, .Lskip",
                    "\tlda xhl, xhl+hl",
                    "\textz xhl",
                    ".Lmid:",
                    "\tlda xhl, xhl+hl",
                    "\textz xhl",
                    ".Lskip:",
                    "\tld iz, hl",
                    "\tand iz, 0xFF",
                    "\textz xiz",
                    "\tsll 2, xiz",
                    "\tlda xiy, xix+0",
                    "\tld d, d",
                    "\tadd a, 1",
                    "\tret");
            byte[][] roms = new byte[2][];
            for (int v = 0; v < 2; v++) {
                Path src = dir.resolve("case" + v + ".asm");
                List<String> body = v == 0 ? sample : AsmOptimizerPeepholes.fold(sample);
                Files.writeString(src, "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n"
                        + String.join("\n", body) + "\n\tend\n");
                roms[v] = Tlcs900Assembler.assemble(src, src.getFileName().toString(), false, List.of(dir), false).rom();
            }
            check(roms[1].length < roms[0].length, "optimized ROM must be smaller");
            for (int seed = 0; seed < 64; seed++) {
                List<Integer> before = null; long beforeCycles = 0;
                for (int v = 0; v < 2; v++) {
                    Memory mem = new Memory(roms[v]); Registers reg = new Registers(); Cpu cpu = new Cpu(mem, reg);
                    reg.setSR(0x0800 | (seed & 0xFF));
                    reg.setDword32(0, 0x10 + seed);
                    reg.setDword32(1, (seed & 1) == 0 ? 0x1234 : 0x9234);
                    reg.setDword32(3, 0x8100 + seed * 17);
                    reg.setDword32(4, 0x00201234);
                    reg.setDword32(6, 0xDEAD0000);
                    reg.setXSP(0x6b00); mem.writeDword(0x6b00, 0x20fff0); reg.setPC(0x200000);
                    int steps = 0; while (reg.getPC() != 0x20fff0 && steps++ < 200) cpu.step();
                    check(reg.getPC() == 0x20fff0, "return seed=" + seed);
                    List<Integer> state = new ArrayList<>();
                    for (int r = 0; r < 8; r++) state.add(reg.getDword32(r));
                    state.add(reg.getSR());
                    if (v == 0) { before = state; beforeCycles = cpu.getCycles(); }
                    else {
                        check(state.equals(before), "state mismatch seed=" + seed + " before=" + before + " after=" + state);
                        check(cpu.getCycles() < beforeCycles, "cycles did not improve seed=" + seed);
                    }
                }
            }
            // Differential execution of flag-driven, memory RMW/cpb/bit/ldb, and dead-temp-copy folds
            var sample2 = List.of(
                    "_probe:",
                    "\tld a, (0x5000)", "\tdec 1, a", "\tld (0x5000), a",
                    "\tld a, (0x5001)", "\tset 3, a", "\tld (0x5001), a",
                    "\tld a, (0x5002)", "\tbit 5, a", "\tjr z, .L1",
                    "\tld a, (0x5003)", "\tcp a, 0x20", "\tjr nz, .L1",
                    "\tld a, 0x40", "\tld (0x5004), a",
                    ".L1:",
                    "\tld a, (xiy+4)", "\tsrl 4, a", "\tld w, a", "\tld a, (xiy+5)",
                    "\tsll 1, xde", "\tor xde, xbc",
                    "\tadd a, 3", "\tand a, 0x3C",
                    "\tadd hl, 4",
                    "\tcp xiy, 0", "\tjr z, .Ldone",
                    "\tadd a, 1",
                    ".Ldone:", "\tadd a, 1", "\tret");
            byte[][] roms2 = new byte[2][];
            for (int v = 0; v < 2; v++) {
                Path src = dir.resolve("case2_" + v + ".asm");
                List<String> body = v == 0 ? sample2 : AsmOptimizerPeepholes.fold(sample2);
                Files.writeString(src, "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n"
                        + String.join("\n", body) + "\n\tend\n");
                roms2[v] = Tlcs900Assembler.assemble(src, src.getFileName().toString(), false, List.of(dir), false).rom();
            }
            check(roms2[1].length < roms2[0].length, "sample2 optimized ROM must be smaller");
            for (int seed = 0; seed < 64; seed++) {
                List<Integer> before = null; long beforeCycles = 0;
                for (int v = 0; v < 2; v++) {
                    Memory mem2 = new Memory(roms2[v]); Registers reg2 = new Registers(); Cpu cpu2 = new Cpu(mem2, reg2);
                    for (int k = 0; k < 16; k++) mem2.writeByte(0x5000 + k, (seed * 11 + k * 23) & 0xFF);
                    if ((seed & 3) == 0) { mem2.writeByte(0x5002, 0x20); mem2.writeByte(0x5003, 0x20); }
                    reg2.setSR(0x0800 | (seed & 0xFF));
                    reg2.setDword32(0, 0x100 + seed); reg2.setDword32(1, 0x200 + seed);
                    reg2.setDword32(2, 0x12340000 + seed); reg2.setDword32(3, 0x800 + seed);
                    reg2.setDword32(5, 0x5000);
                    reg2.setXSP(0x6b00); mem2.writeDword(0x6b00, 0x20fff0); reg2.setPC(0x200000);
                    int steps = 0; while (reg2.getPC() != 0x20fff0 && steps++ < 200) cpu2.step();
                    check(reg2.getPC() == 0x20fff0, "sample2 return seed=" + seed);
                    List<Integer> state = new ArrayList<>();
                    for (int r = 0; r < 8; r++) state.add(reg2.getDword32(r));
                    state.add(reg2.getSR());
                    for (int k = 0; k < 16; k++) state.add(mem2.readByte(0x5000 + k));
                    if (v == 0) { before = state; beforeCycles = cpu2.getCycles(); }
                    else {
                        check(state.equals(before), "sample2 state mismatch seed=" + seed);
                        check(cpu2.getCycles() < beforeCycles, "sample2 cycles did not improve seed=" + seed);
                    }
                }
            }
            // Differential execution of commutative add+copy + splitLoad32Imm16 (exact flags + faster CART cycles)
            var sample3 = List.of(
                    "_probe3:",
                    "\textz wa", "\tsll 6, wa", "\textz xwa",
                    "\tadd xwa, 0x9000", "\tld xhl, xwa",
                    "\tld a, c", "\textz wa", "\tsll 6, wa", "\textz xwa",
                    "\tld xix, xwa", "\tadd xix, 0x9800",
                    "\tor de, 0x2000", "\tbit 5, (0x5000)", "\tincw 1, (0x5002)",
                    "\tret");
            byte[][] roms3 = new byte[2][];
            for (int v = 0; v < 2; v++) {
                Path src = dir.resolve("case3_" + v + ".asm");
                List<String> body = v == 0 ? sample3
                        : AsmOptimizerPeepholes.splitLoad32Imm16(AsmOptimizerPeepholes.fold(sample3), Map.of());
                Files.writeString(src, "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n"
                        + String.join("\n", body) + "\n\tend\n");
                roms3[v] = Tlcs900Assembler.assemble(src, src.getFileName().toString(), false, List.of(dir), false).rom();
            }
            check(roms3[1].length < roms3[0].length, "sample3 optimized ROM must be smaller");
            for (int seed = 0; seed < 32; seed++) {
                List<Integer> before = null; long beforeCycles = 0;
                for (int v = 0; v < 2; v++) {
                    Memory mem3 = new Memory(roms3[v]); Registers reg3 = new Registers(); Cpu cpu3 = new Cpu(mem3, reg3);
                    mem3.writeByte(0x5000, seed * 7);
                    mem3.writeWord(0x5002, 0xFFFC + (seed & 7));
                    reg3.setSR(0x0800 | (seed & 0xFF));
                    reg3.setDword32(0, 0x12340000 | (seed & 0x1F));
                    reg3.setDword32(1, (seed * 3) & 0x1F);
                    reg3.setDword32(2, 0xABCD0000 | (seed * 257));
                    reg3.setXSP(0x6b00); mem3.writeDword(0x6b00, 0x20fff0); reg3.setPC(0x200000);
                    int steps = 0; while (reg3.getPC() != 0x20fff0 && steps++ < 200) cpu3.step();
                    check(reg3.getPC() == 0x20fff0, "sample3 return seed=" + seed);
                    List<Integer> state = new ArrayList<>();
                    for (int r = 0; r < 8; r++) state.add(reg3.getDword32(r));
                    state.add(reg3.getSR());
                    state.add(mem3.readWord(0x5002));
                    if (v == 0) { before = state; beforeCycles = cpu3.getCycles(); }
                    else {
                        check(state.equals(before), "sample3 state mismatch seed=" + seed + " before=" + before + " after=" + state);
                        check(cpu3.getCycles() < beforeCycles, "sample3 cycles did not improve seed=" + seed
                                + " before=" + beforeCycles + " after=" + cpu3.getCycles());
                    }
                }
            }
        }
        System.out.println("AsmOptimizerPeepholesTest: PASS");
    }
}
