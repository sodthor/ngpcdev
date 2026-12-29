import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerWordAddressHelpersTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        AsmOptimizerSmallAddressOps.EQU_VALUES.set(Map.of("gg_basis1", 0x6004L, "blind", 0x607FL));
        try {
            // 1. Generic folding for adr_hl, adr_bc, adr_de, adr_iz (forward + reverse) and adrs_hl/bc/de/iz
            List<String> input = List.of(
                    "\textern large adr_hl, adr_bc, adr_de, adr_iz, adrs_hl, adrs_bc, adrs_de, adrs_iz",
                    "f:",
                    "\tcall adr_hl", "\tld e, (xiz)", "\tinc 1, hl", "\tcall adr_hl", "\tld d, (xiz)", "\tinc 1, hl",
                    "\tcall adr_bc", "\tld l, (xiz)", "\tinc 1, bc", "\tcall adr_bc", "\tld h, (xiz)",
                    "\tcall adr_de", "\tld b, (xiz)", "\tdec 1, de", "\tcall adr_de", "\tld c, (xiz)", "\tdec 1, de",
                    "\tlda xiz, xix+25", "\tcall adr_iz", "\tld e, (xiz)", "\tlda xiz, xix+26", "\tcall adr_iz", "\tld d, (xiz)",
                    "\tlda xiz, xix+18", "\tcall adr_iz", "\tld h, (xiz)", "\tlda xiz, xix+17", "\tcall adr_iz", "\tld l, (xiz)",
                    "\tcall adrs_hl", "\tld (xiz), e", "\tinc 1, hl", "\tcall adrs_hl", "\tld (xiz), d", "\tinc 1, hl",
                    "\tlda xiz, xix+4", "\tcall adrs_iz", "\tld (xiz), e", "\tlda xiz, xix+5", "\tcall adrs_iz", "\tld (xiz), d",
                    "\tlda xiz, xiy+17", "\tcall adrs_iz", "\tld (xiz), d", "\tlda xiz, xiy+16", "\tcall adrs_iz", "\tld (xiz), e",
                    "\tret",
                    "\tend");
            List<String> out = AsmOptimizerWordAddressHelpers.fold(input, Map.of());
            check(out.contains("\tcall adr_hl_w") && out.contains("\tinc 2, hl"), "adr_hl fold: " + out);
            check(out.contains("\tcall adr_bc_w") && out.contains("\tinc 1, bc"), "adr_bc fold: " + out);
            check(out.contains("\tcall adr_de_w") && out.contains("\tdec 1, de"), "adr_de reverse fold: " + out);
            check(out.contains("\tcall adr_iz_w") && out.contains("\tlda xiz, xix+17"), "adr_iz reverse fold: " + out);
            check(out.contains("\tcall adrs_hl_w_de") && out.contains("\tcall adrs_iz_w_de"), "adrs fold: " + out);
            check(out.contains("adr_iz_w:") && out.contains("adr_hl_w:") && out.contains("adr_bc_w:")
                    && out.contains("adr_de_w:") && out.contains("adrs_iz_w_de:") && out.contains("adrs_hl_w_de:"),
                    "emitted helpers: " + out);
            // Idempotence: folding again must produce identical output (no duplicate helpers!)
            check(AsmOptimizerWordAddressHelpers.fold(out, Map.of()).equals(out), "idempotence");

            // 2. Guard: live xiz after sequence blocks folding
            List<String> liveXiz = List.of(
                    "\textern large adr_iz",
                    "g:",
                    "\tlda xiz, xix+4", "\tcall adr_iz", "\tld e, (xiz)",
                    "\tlda xiz, xix+5", "\tcall adr_iz", "\tld d, (xiz)",
                    "\tld a, (xiz)", "\tret", "\tend");
            check(AsmOptimizerWordAddressHelpers.fold(liveXiz, Map.of()).equals(liveXiz),
                    "live xiz must block fold");

            // 3. Pre-declared external adr_hl_w is reused directly even for 1 site without emitting a local copy
            List<String> preDeclared = List.of(
                    "\textern large adr_hl, adr_hl_w",
                    "h:",
                    "\tcall adr_hl", "\tld e, (xiz)", "\tinc 1, hl",
                    "\tcall adr_hl", "\tld d, (xiz)", "\tinc 1, hl",
                    "\tret", "\tend");
            List<String> preOut = AsmOptimizerWordAddressHelpers.fold(preDeclared, Map.of());
            check(preOut.contains("\tcall adr_hl_w") && !preOut.contains("adr_hl_w:"),
                    "reuse pre-declared helper: " + preOut);

            // 4. Exhaustive sim.Cpu verification across all 15 Z80 bank/mirror boundary & interior addresses!
            Path dir = Files.createTempDirectory("word-adr-sim-");
            List<String> asm = new ArrayList<>();
            asm.add("\tcpu 93C141");
            asm.add("\tmaxmode on");
            asm.add("\torg 0200000h");
            asm.add("\tjp entry_load");
            asm.add("\tjp entry_store");
            asm.add("entry_load:");
            asm.add("\tcall adr_hl_w");
            asm.add("\tld de, iz");
            asm.add("\tinc 2, hl");
            asm.add("\tret");
            asm.add("entry_store:");
            asm.add("\tcall adrs_hl_w_de");
            asm.add("\tinc 2, hl");
            asm.add("\tret");
            // Reference adr_iz matching all 7 GG runtimes (RAM 0xC000..0xFFFF -> 0x4000..0x5FFF;
            // ROM slots 0/1/2 mapped to distinct ROM pages 0x201000 / 0x205000 / 0x209000).
            asm.add("adr_iz:");
            asm.add("\tpush sr");
            asm.add("\textz xiz");
            asm.add("\tcp iz, 0xC000");
            asm.add("\tjr c, liz_rom");
            asm.add("\tand iz, 0x1FFF");
            asm.add("\tset 14, iz");
            asm.add("\tpop sr");
            asm.add("\tret");
            asm.add("liz_rom:");
            asm.add("\tcp iz, 0x4000");
            asm.add("\tjr c, liz_s0");
            asm.add("\tcp iz, 0x8000");
            asm.add("\tjr c, liz_s1");
            asm.add("\tadd xiz, 0x209000");
            asm.add("\tsub xiz, 0x8000");
            asm.add("\tpop sr");
            asm.add("\tret");
            asm.add("liz_s1:");
            asm.add("\tadd xiz, 0x205000");
            asm.add("\tsub xiz, 0x4000");
            asm.add("\tpop sr");
            asm.add("\tret");
            asm.add("liz_s0:");
            asm.add("\tadd xiz, 0x201000");
            asm.add("\tpop sr");
            asm.add("\tret");
            // Append optimizer-emitted helpers via fold()
            List<String> helperCarrier = AsmOptimizerWordAddressHelpers.fold(List.of(
                    "\textern large adr_hl, adr_iz, adrs_hl, adrs_iz",
                    "dummy:",
                    "\tcall adr_hl", "\tld e, (xiz)", "\tinc 1, hl", "\tcall adr_hl", "\tld d, (xiz)", "\tinc 1, hl",
                    "\tcall adr_hl", "\tld e, (xiz)", "\tinc 1, hl", "\tcall adr_hl", "\tld d, (xiz)", "\tinc 1, hl",
                    "\tcall adr_hl", "\tld e, (xiz)", "\tinc 1, hl", "\tcall adr_hl", "\tld d, (xiz)", "\tinc 1, hl",
                    "\tcall adrs_hl", "\tld (xiz), e", "\tinc 1, hl", "\tcall adrs_hl", "\tld (xiz), d", "\tinc 1, hl",
                    "\tcall adrs_hl", "\tld (xiz), e", "\tinc 1, hl", "\tcall adrs_hl", "\tld (xiz), d", "\tinc 1, hl",
                    "\tcall adrs_hl", "\tld (xiz), e", "\tinc 1, hl", "\tcall adrs_hl", "\tld (xiz), d", "\tinc 1, hl",
                    "\tret", "\tend"), Map.of());
            int hStart = helperCarrier.indexOf("adr_hl_w:");
            check(hStart >= 0, "adr_hl_w emitted");
            for (int k = hStart; k < helperCarrier.size(); k++) {
                if (!helperCarrier.get(k).strip().equals("end")) asm.add(helperCarrier.get(k));
            }
            asm.add("\tend");
            Path src = dir.resolve("sim_word_adr.asm");
            Files.writeString(src, String.join("\n", asm) + "\n");
            var res = Tlcs900Assembler.assemble(src, src.getFileName().toString(), false, List.of(dir), false);
            int loadPc = 0x200000;
            int storePc = 0x200004;

            // Expand ROM image to cover 0x200000..0x20FFFF with distinct bytes at every ROM slot boundary.
            byte[] rom = Arrays.copyOf(res.rom(), 0x10000);
            int[] testAddrs = {0x0000, 0x12FF, 0x3FFE, 0x3FFF, 0x4000, 0x52FF, 0x7FFE, 0x7FFF, 0x8000,
                               0xBFFE, 0xBFFF, 0xC000, 0xC1FF, 0xDFFE, 0xDFFF, 0xE000, 0xE2FF, 0xFFFE, 0xFFFF};
            // Helper to map Z80 address -> NGPC address
            java.util.function.IntUnaryOperator mapAddr = z -> {
                z &= 0xFFFF;
                if (z >= 0xC000) return 0x4000 | (z & 0x1FFF);
                if (z < 0x4000) return 0x201000 + z;
                if (z < 0x8000) return 0x205000 + (z - 0x4000);
                return 0x209000 + (z - 0x8000);
            };
            // Seed distinct ROM bytes
            for (int z : testAddrs) {
                for (int off = 0; off <= 1; off++) {
                    int za = (z + off) & 0xFFFF;
                    int na = mapAddr.applyAsInt(za);
                    if (na >= 0x200000) rom[na - 0x200000] = (byte) (((za * 37) ^ (za >> 8) ^ 0x5A) & 0xFF);
                }
            }
            // Test LOADS at all 15 addresses (including bank/mirror boundaries!) and verify SR & WA preserved!
            for (int z : testAddrs) {
                Memory mem = new Memory(rom);
                // Seed distinct RAM bytes
                for (int r = 0x4000; r <= 0x5FFF; r++) mem.writeByte(r, ((r * 19) ^ 0xA3) & 0xFF);
                int expLo = mem.readByte(mapAddr.applyAsInt(z));
                int expHi = mem.readByte(mapAddr.applyAsInt((z + 1) & 0xFFFF));
                int expWord = (expHi << 8) | expLo;
                Registers reg = new Registers();
                Cpu cpu = new Cpu(mem, reg);
                reg.setXSP(0x6B00);
                mem.writeDword(0x6B00, 0x20FFF0); // sentinel return PC
                reg.setXHL(z);
                reg.setXWA(0x12345678);
                reg.setXBC(0xCAFEBABE);
                reg.setSR(0x08D5); // specific flags pattern S=1,Z=1,H=1,V=0,N=1,C=1
                reg.setPC(loadPc);
                for (int step = 0; step < 64 && reg.getPC() != 0x20FFF0; step++) cpu.step();
                check(reg.getPC() == 0x20FFF0, "load returned at 0x" + Integer.toHexString(z));
                check((reg.getXDE() & 0xFFFF) == expWord,
                        String.format("load @0x%04X: got 0x%04X expected 0x%04X", z, reg.getXDE() & 0xFFFF, expWord));
                check((reg.getXHL() & 0xFFFF) == ((z + 2) & 0xFFFF), "hl incremented by 2");
                check(reg.getSR() == 0x08D5, "SR preserved on load @0x" + Integer.toHexString(z));
                check(reg.getXWA() == 0x12345678 && reg.getXBC() == 0xCAFEBABE, "WA/BC preserved on load");
            }
            // Test STORES at all 15 addresses (including 0xBFFF, 0xDFFF, 0xFFFF) and verify aus_zahl (0x6080) untouched!
            for (int z : testAddrs) {
                Memory mem = new Memory(rom);
                mem.writeByte(0x607F, 0x11); // blind
                mem.writeByte(0x6080, 0x77); // aus_zahl sentinel: MUST NEVER BE OVERWRITTEN!
                Registers reg = new Registers();
                Cpu cpu = new Cpu(mem, reg);
                reg.setXSP(0x6B00);
                mem.writeDword(0x6B00, 0x20FFF0);
                reg.setXHL(z);
                reg.setXDE(0xBEEF);
                reg.setSR(0x08C1);
                reg.setPC(storePc);
                for (int step = 0; step < 64 && reg.getPC() != 0x20FFF0; step++) cpu.step();
                check(reg.getPC() == 0x20FFF0, "store returned at 0x" + Integer.toHexString(z));
                check(mem.readByte(0x6080) == 0x77, "aus_zahl (0x6080) corrupted at 0x" + Integer.toHexString(z));
                check(reg.getSR() == 0x08C1, "SR preserved on store @0x" + Integer.toHexString(z));
                check((reg.getXHL() & 0xFFFF) == ((z + 2) & 0xFFFF), "hl incremented by 2 on store");
                int z0 = z, z1 = (z + 1) & 0xFFFF;
                if (z0 >= 0xC000) check(mem.readByte(0x4000 | (z0 & 0x1FFF)) == 0xEF, "lo byte stored @0x" + Integer.toHexString(z));
                if (z1 >= 0xC000) check(mem.readByte(0x4000 | (z1 & 0x1FFF)) == 0xBE, "hi byte stored @0x" + Integer.toHexString(z));
            }
        } finally {
            AsmOptimizerSmallAddressOps.EQU_VALUES.remove();
        }
        System.out.println("AsmOptimizerWordAddressHelpersTest: PASS");
    }
}
