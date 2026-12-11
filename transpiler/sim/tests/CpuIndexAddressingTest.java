package sim.tests;

import sim.*;

/** Regression checks for register-indexed addressing: (R32 + r8) and (R32 + r16). */
public final class CpuIndexAddressingTest {
    private CpuIndexAddressingTest() {}

    private static final int TABLE = 0x40;

    private static int load(int xbc, int xwa, int mode, int indexCode) {
        byte[] rom = new byte[0x100];
        // LD A,(XBC + index): C3 <03 = r8 | 07 = r16> E4 <index register code> 21
        rom[0] = (byte) 0xC3; rom[1] = (byte) mode; rom[2] = (byte) 0xE4; rom[3] = (byte) indexCode; rom[4] = 0x21;
        for (int i = 0; i < 16; i++) rom[TABLE + i] = (byte) (0xA0 + i);
        Memory memory = new Memory(rom);
        Registers registers = new Registers();
        registers.setPC(NgpLoader.ROM_BASE);
        registers.setXBC(xbc);
        registers.setXWA(xwa);
        new Cpu(memory, registers).step();
        require(registers.getPC() == NgpLoader.ROM_BASE + 5, "indexed load must consume five bytes");
        return registers.getA();
    }

    public static void main(String[] args) {
        int base = NgpLoader.ROM_BASE + TABLE;
        // Byte index codes are byte 0..3 of the 32-bit register: E0 = A, E1 = W, E2 = QA, E3 = QW.
        require(load(base + 4, 0x000000FF, 0x03, 0xE0) == 0xA3, "A = 0xFF is -1 (sign-extended)");
        require(load(base, 0x00000200, 0x03, 0xE1) == 0xA2, "E1 selects W");
        require(load(base, 0x00050000, 0x03, 0xE2) == 0xA5, "E2 selects QA");
        require(load(base, 0x07000000, 0x03, 0xE3) == 0xA7, "E3 selects QW");
        require(load(base + 4, 0x00000002, 0x03, 0xE0) == 0xA6, "A = 2");
        // Word index codes: E0 = WA, E2 = QWA.
        require(load(base + 4, 0x0000FFFE, 0x07, 0xE0) == 0xA2, "WA = 0xFFFE is -2 (sign-extended)");
        require(load(base, 0x00030001, 0x07, 0xE2) == 0xA3, "E2 selects QWA");
        System.out.println("CpuIndexAddressingTest: PASS");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
