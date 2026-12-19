import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerBankCopySourceTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String source, String bank, String dest) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld " + bank + ", " + source, "\tld " + dest + ", " + bank + " ; consume", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String source : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz"))
            for (String bank : List.of("xbc1", "xde2", "xhl3"))
                for (String dest : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz")) {
                    var input = fixture(source, bank, dest);
                    var output = AsmPatterns.forwardOrdinaryBankCopySources(input);
                    require(output.contains("\tld " + dest + ", " + source + " ; consume"), "ordinary source");
                    require(output.get(2).equals(input.get(2)), "bank save retained");
                    require(AsmPatterns.forwardOrdinaryBankCopySources(output).equals(output), "idempotence");
                    for (String hazard : List.of("\tld " + source + ", 1", "\tinc 1, " + source,
                            "\tld " + source.substring(1) + ", 1", "\tpop " + source,
                            "\tld " + bank + ", 1", "\tld r" + bank.substring(1) + ", 1",
                            ".Lentry:", "\tcall _opaque", "\tunknown", "\tld sr, 0", "\tincf", "\texx")) {
                        var blocked = new ArrayList<>(input); blocked.add(3, hazard);
                        require(AsmPatterns.forwardOrdinaryBankCopySources(blocked).equals(blocked), "barrier " + hazard);
                    }
                }
        var input = fixture("xwa", "xde2", "xde");
        input.add(2, "\tld xwa, xiz");
        require(AsmOptimizer.runPasses(input, false).stream().anyMatch(s -> s.equals("\tld xde, xwa ; consume")), "pipeline");
        var noAbi = new ArrayList<>(input); noAbi.remove(0);
        require(AsmPatterns.forwardOrdinaryBankCopySources(noAbi).equals(noAbi), "ABI required");
        var switched = new ArrayList<>(input); switched.add(2, "\tincf");
        require(AsmPatterns.forwardOrdinaryBankCopySources(switched).equals(switched), "earlier switch");
        var laterSwitch = new ArrayList<>(input); laterSwitch.add("\tldf 2");
        require(AsmPatterns.forwardOrdinaryBankCopySources(laterSwitch).equals(laterSwitch), "function bank stability");
        var partial = fixture("xwa", "xde2", "xde"); partial.add(3, "\tld a, 1");
        require(AsmPatterns.forwardOrdinaryBankCopySources(partial).equals(partial), "byte alias write");
        var auto = fixture("xwa", "xde2", "xde"); auto.add(3, "\tld a, (xwa+)");
        require(AsmPatterns.forwardOrdinaryBankCopySources(auto).equals(auto), "auto-update");
        var unrelated = fixture("xwa", "xde2", "xde"); unrelated.add(3, "\tcp ix, 4");
        unrelated.add(4, "\tld xiy, 123");
        require(AsmPatterns.forwardOrdinaryBankCopySources(unrelated).contains("\tld xde, xwa ; consume"), "unrelated instructions");
        var changed = fixture("xwa", "xde2", "xde"); changed.add(4, "\tld xwa, 1");
        changed.add(5, "\tld xbc, xde2 ; later");
        require(AsmPatterns.forwardOrdinaryBankCopySources(changed).contains("\tld xbc, xde2 ; later"), "bank value survives source write");

        // Q-word / Q-byte / banked-byte forwarding in CP, ALU, PUSH (Ideas 1 & 4).
        var qCmp = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_qcmp:",
            "\tld qiz, wa", "\tcp iz, qiz", "\tpush qiz", "\tret"));
        var qCmpOut = AsmPatterns.forwardOrdinaryBankCopySources(qCmp);
        require(qCmpOut.contains("\tcp iz, wa") && qCmpOut.contains("\tpush wa"), "Q-word forwarded in cp/push: " + qCmpOut);
        var qByte = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_qb:",
            "\tld qixl, a", "\tldb (_flag), 0", "\tcp qixl, 8", "\tor l, qixl", "\tret"));
        var qByteOut = AsmPatterns.forwardOrdinaryBankCopySources(qByte);
        require(qByteOut.contains("\tcp a, 8") && qByteOut.contains("\tor l, a"), "Q-byte forwarded across ldb: " + qByteOut);
        var copyBack = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_cb:",
            "\tld ix, wa", "\tld l, (_g)", "\tld wa, ix", "\tcp a, l", "\tret"));
        require(!AsmPatterns.eliminateAvailableRegisterCopies(copyBack).contains("\tld wa, ix"), "redundant copy-back removed");

        // Idea 2: foldDeadRegisterCopyIntoUses ((xhl+wa)->(xhl+bc), add xhl,xwa->xbc, live-w guard).
        var idxFold = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_idx:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tld wa, bc", "\tlda xhl, _tbl", "\tld l, (xhl+wa)", "\tld wa, iy",
            "\tld wa, bc", "\tlda xhl, _tbl", "\tldb (xhl+wa), 0",
            "\tld xwa, xbc", "\tcp xwa, 01ah", "\tjrl C, .Lout", "\tlda xhl, _tbl", "\tadd xhl, xwa",
            ".Lout:", "\tret"));
        var idxOut = AsmPatterns.foldDeadRegisterCopyIntoUses(idxFold);
        require(idxOut.contains("\tld l, (xhl+bc)") && idxOut.contains("\tldb (xhl+bc), 0")
                && idxOut.contains("\tcp xbc, 01ah") && idxOut.contains("\tadd xhl, xbc")
                && !idxOut.contains("\tld wa, bc") && !idxOut.contains("\tld xwa, xbc"),
            "dead copy forwarded into indexed/add/cp uses: " + idxOut);
        // Live high byte w after `ld a, (xhl+wa)` must NOT drop `ld wa, bc`.
        var liveW = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_livew:", AsmPatterns.WORD_RETURN_ABI,
            "\tld wa, bc", "\tlda xhl, _tbl", "\tld a, (xhl+wa)", "\tld hl, wa", "\tret"));
        require(AsmPatterns.foldDeadRegisterCopyIntoUses(liveW).equals(liveW), "live high byte w blocks ld wa, bc removal");

        // Idea 3: CFG eliminateKnownZeroExtensions -> unlocks push ix / push iy across preserving callees.
        var zextMod = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,
            "_helper:", "\tpush xix", "\tld l, 1", "\tpop xix", "\tret",
            "_caller:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tld a, c", "\textz wa", "\tld ix, wa", "\tldb (_flag), 0",
            "\tcall _helper", "\tld wa, ix", "\textz wa", "\tpush wa", "\tcall _helper", "\tinc 2, xsp", "\tret"));
        var zextOut = AsmPatterns.foldPushRegistersAndStack(AsmPatterns.eliminateKnownZeroExtensions(zextMod));
        require(zextOut.contains("\tpush ix") && !zextOut.contains("\tld wa, ix"), "known zero-ext unlocks push ix: " + zextOut);
        // Safety: if one CFG path defines ix without zero-extension, extz wa MUST be kept.
        var zextUnsafe = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,
            "_u:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tjr Z, .L2", "\textz wa", "\tld ix, wa", "\tjr .Lj",
            ".L2:", "\tld ix, hl",
            ".Lj:", "\tld wa, ix", "\textz wa", "\tpush wa", "\tinc 2, xsp", "\tret"));
        require(AsmPatterns.eliminateKnownZeroExtensions(zextUnsafe).contains("\textz wa"), "non-zero-ext join keeps extz wa");

        // Idea 5a & 5b: byte foldInPlaceCounterIncrements + foldSingleUseSymbolOffsets CFG flags.
        var incStore = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_incst:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tjr NZ, .Ldone", "\tld a, b", "\tinc 1, a", "\tld b, a",
            "\tlda xhl, _g_player", "\tadd xhl, 1", "\tld (xhl+0), a",
            ".Ldone:", "\tcp b, 0", "\tret"));
        var incOut = AsmPatterns.foldSingleUseSymbolOffsets(AsmPatterns.foldInPlaceCounterIncrements(incStore));
        require(incOut.contains("\tinc 1, b") && incOut.contains("\tld (_g_player+1), b")
                && !incOut.contains("\tadd xhl, 1"),
            "byte in-place inc + CFG symbol offset store: " + incOut);

        // Next 4 ideas:
        // 1) foldAddSubToIncDec[final] folds `add xsp, 6` before a flag-killing callee and `add xsp, 4 ; ret` when callers kill flags.
        var incXspMod = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,
            "_callee:", "\tcp a, 0", "\tret",
            "_sub:", "\tadd xsp, -4", "\tld a, 1", "\tcall _callee", "\tadd xsp, 4", "\tret",
            "_top:", "\tcall _sub", "\tadd xsp, 6", "\tcall _callee", "\tret"));
        var incXspOut = AsmOptimizer.foldAddSubToIncDec(incXspMod, true, true);
        require(incXspOut.contains("\tdec 4, xsp") && incXspOut.contains("\tinc 4, xsp") && incXspOut.contains("\tinc 6, xsp"),
            "whole-module add xsp -> inc/dec xsp: " + incXspOut);
        // 2) foldDirectAndSwappedCompares flag-exact fallback: `ld l, a ; ld a, (xsp+56) ; cp a, l` -> `ld l, (xsp+56) ; cp l, a`.
        var cmpSwap = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_cs:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tld l, a", "\tld a, (xsp+56)", "\tcp a, l", "\tjr UGT, .L1", "\tjr Z, .L2",
            ".L1:", ".L2:", "\tret"));
        var cmpOut = AsmPatterns.foldDirectAndSwappedCompares(cmpSwap);
        require(cmpOut.contains("\tld l, (xsp+56)") && cmpOut.contains("\tcp l, a") && !cmpOut.contains("\tld l, a"),
            "flag-exact compare shuffle removal: " + cmpOut);
        // 3) foldSingleUseSymbolOffsets across `add xhl, xwa`: `lda xhl, _g ; add xhl, xwa ; inc 8, xhl` -> `lda xhl, _g+8 ; add xhl, xwa`.
        var symAdd = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_sa:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tlda xhl, _g_wpx_oam", "\tadd xhl, xwa", "\tinc 8, xhl", "\tld a, (xhl+0)", "\tcp a, 0", "\tret"));
        var symAddOut = AsmPatterns.foldSingleUseSymbolOffsets(symAdd);
        require(symAddOut.contains("\tlda xhl, _g_wpx_oam+8") && !symAddOut.contains("\tinc 8, xhl"),
            "symbolic offset folded across register add: " + symAddOut);
        // 4) narrowDeadUpperImmediateLoads + eliminateReturnSlotSpill + foldJumpToBareRet + foldDeadLoadRegisterCopy `(xhl+wa)`.
        var retSpill = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,
            "_alloc:", AsmPatterns.BYTE_RETURN_ABI, "\tld l, 1", "\tret",
            "_alloc_p:", AsmPatterns.BYTE_RETURN_ABI,
            "\tdec 2, xsp", "\tld xwa, 0", "\tld a, (xsp+6)", "\tlda xhl, _prio", "\tld a, (xhl+wa)", "\tld l, a",
            "\tcp l, 0", "\tjr UGT, .Lcall",
            "\tldb (xsp+0), 0ffh", "\tjr .Lret",
            ".Lcall:", "\tcall _alloc", "\tld (xsp+0), l",
            ".Lret:", "\tld l, (xsp+0)", "\tinc 2, xsp", "\tret"));
        var r1 = AsmPatterns.narrowDeadUpperImmediateLoads(retSpill);
        var r2 = AsmPatterns.eliminateReturnSlotSpill(r1);
        var r3 = AsmPatterns.foldJumpToBareRet(r2);
        var r4 = AsmPatterns.foldDeadLoadRegisterCopy(r3);
        require(r4.contains("\tld wa, 0") && r4.contains("\tld a, (xsp+4)") && r4.contains("\tld l, (xhl+wa)")
                && r4.contains("\tld l, 0ffh") && !r4.contains("\tdec 2, xsp") && !r4.contains(".Lret:"),
            "return slot spill + narrow xwa + bare ret: " + r4);

        // Single-predecessor branch forwarding in forwardAvailableStackStores + multi-ret callee dead private stack store removal.
        var branchFwd = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,
            "_alloc_multi:", AsmPatterns.BYTE_RETURN_ABI, "\tcp a, 0", "\tjr Z, .Lm1", "\tld l, 1", "\tret", ".Lm1:", "\tld l, 0ffh", "\tret",
            "_beam_probe:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tadd xsp, -4 ; frame: 4 bytes",
            "\tcall _alloc_multi", "\tld (xsp+2), l", "\tcp l, 0ffh", "\tjr NZ, .Luse",
            "\tldb (xsp+0), 2", "\tjr .Ldone",
            ".Luse:", "\tld a, (xsp+2)", "\tld (_g_beam+3), a",
            ".Ldone:", "\tadd xsp, 4", "\tret"));
        var bf1 = AsmPatterns.forwardAvailableStackStores(branchFwd);
        var bf2 = AsmPatterns.foldDeadRegisterCopyIntoUses(bf1);
        var bf3 = AsmPatterns.eliminateDeadPrivateStackStores(bf2);
        require(bf3.contains("\tld (_g_beam+3), l") && !bf3.contains("\tld (xsp+2), l") && !bf3.contains("\tld a, (xsp+2)"),
            "single-pred branch stack forwarding + dead store removal: " + bf3);
        // Safety: if .Luse has a second predecessor (fallthrough or second jump), must NOT forward `l`.
        var multiPred = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_mp:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tld (xsp+2), l", "\tcp l, 0ffh", "\tjr NZ, .Luse", "\tld l, 0",
            ".Luse:", "\tld a, (xsp+2)", "\tret"));
        require(AsmPatterns.forwardAvailableStackStores(multiPred).contains("\tld a, (xsp+2)"),
            "fallthrough join blocks single-pred branch forwarding");

        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerBankCopySourceTest: PASS (" + checks + " checks)");
    }
    private static long cycles(byte[] binary, int seed) {
        var memory = new Memory(binary); var r = new Registers(); r.setSR(0x800 | (seed & 255));
        var random = new Random(seed);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        var cpu = new Cpu(memory, r);
        for (int steps = 0; steps < 100; steps++) {
            if (r.getPC() == 0x123456) return cpu.getCycles();
            cpu.step();
        }
        throw new AssertionError("return");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("bank-copy-source-"); int executions = 0;
        for (String source : List.of("xwa", "xbc", "xiz")) for (String bank : List.of("xbc1", "xde2", "xhl3")) {
            var input = fixture(source, bank, "xde");
            input.add(2, "\tld " + source + ", 012345678h");
            input.add(5, "\tld " + source + ", 0");
            input.add(6, "\tld xhl, " + bank); // bank copy must remain available
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : AsmPatterns.forwardOrdinaryBankCopySources(input)); code.add("\tend");
                String name = source + bank + v; Files.write(dir.resolve(name + ".asm"), code);
                Tlcs900Assembler.assembleBin(dir, name);
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            for (int seed = 0; seed < 256; seed++) {
                require(AsmOptimizerFrameCompactionTest.execute(binary[0], seed).equals(
                    AsmOptimizerFrameCompactionTest.execute(binary[1], seed)), "full register/SR/stack state");
                long saved = cycles(binary[0], seed) - cycles(binary[1], seed);
                require(saved > 0, "modeled cycles saved " + source + "/" + bank + ": " + saved);
                executions += 2;
            }
        }
        System.out.println("Bank source forwarding assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}