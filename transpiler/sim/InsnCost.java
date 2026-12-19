package sim;

/**
 * Execution states of one TLCS-900/H instruction, as billed by the ngpcraft C++ core
 * (Toshiba 900/L1 instruction lists). The tables were produced by sweeping every encoding
 * through that core ({@link InsnCostTables}); this class only decodes which row applies.
 *
 * <p>Register forms: row by operand size and sub-opcode. Memory forms: row by prefix size group
 * and sub-opcode, plus the addressing-mode adder of list (10). Conditional forms have a
 * taken and a not-taken value. Register shifts cost {@code 3 + n/4} states.
 */
final class InsnCost {
    private InsnCost() {}

    private static final byte[] SINGLE = decode(InsnCostTables.SINGLE);
    private static final byte[] SINGLE_TAKEN = decode(InsnCostTables.SINGLE_TAKEN);
    private static final byte[] REG = decode(InsnCostTables.REG);
    private static final byte[] REG_TAKEN = decode(InsnCostTables.REG_TAKEN);
    private static final byte[] MEM = decode(InsnCostTables.MEM);
    private static final byte[] MEM_TAKEN = decode(InsnCostTables.MEM_TAKEN);

    /** States for an encoding the C++ core does not know; a plain register operation. */
    private static final int UNKNOWN = 4;

    private static byte[] decode(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private static int pick(byte[] normal, byte[] takenTable, int index, boolean taken) {
        int v = (taken ? takenTable : normal)[index] & 0xFF;
        return v == 0 ? UNKNOWN : v;
    }

    /** Addressing-mode adder, list (10), and the length of the prefix + address bytes. */
    private static int modeExtra(int mode, int dataByte) {
        if (mode <= 7) return 0;
        if (mode <= 16 || mode == 20 || mode == 21) return 1;
        if (mode == 17) return 2;
        if (mode == 18) return 3;
        // 19: secondary byte
        if (dataByte == 0x03 || dataByte == 0x07 || dataByte == 0x13) return 3;
        return (dataByte & 3) == 1 ? 3 : 1;
    }

    private static int modeLength(int mode, int dataByte) {
        if (mode <= 7) return 1;
        if (mode <= 16 || mode == 20 || mode == 21) return 2;
        if (mode == 17) return 3;
        if (mode == 18) return 4;
        if (dataByte == 0x03 || dataByte == 0x07 || dataByte == 0x13) return 4;
        return (dataByte & 3) == 1 ? 4 : 2;
    }

    /**
     * @param taken      the control transfer was taken (conditional and branch forms)
     * @param shiftCount count used by a register shift, for {@code 3 + n/4}
     */
    static int states(Memory mem, int pc, int len, boolean taken, int shiftCount) {
        int b0 = mem.peekByte(pc);
        int reg = -1;
        int op2 = 0;
        if (b0 == 0xC7 || b0 == 0xD7 || b0 == 0xE7) {
            reg = (b0 >> 4) - 0xC;
            op2 = mem.peekByte(pc + 2);
        } else if ((b0 >= 0xC8 && b0 <= 0xCF) || (b0 >= 0xD8 && b0 <= 0xDF) || (b0 >= 0xE8 && b0 <= 0xEF)) {
            reg = (b0 >> 4) - 0xC;
            op2 = mem.peekByte(pc + 1);
        }
        if (reg >= 0) {
            if ((op2 & 0xF8) == 0xE8 || (op2 & 0xF8) == 0xF8) return 3 + shiftCount / 4;
            return pick(REG, REG_TAKEN, reg * 256 + op2, taken);
        }
        boolean memoryPrefix = (b0 >= 0x80 && b0 <= 0xBF) || (b0 >= 0xC0 && b0 <= 0xC5)
            || (b0 >= 0xD0 && b0 <= 0xD5) || (b0 >= 0xE0 && b0 <= 0xE5) || (b0 >= 0xF0 && b0 <= 0xF5);
        if (memoryPrefix) {
            int mode = ((b0 & 0x40) >> 2) | (b0 & 0x0F);
            int zz = ((b0 >= 0xB0 && b0 <= 0xBF) || b0 >= 0xF0) ? 3 : (b0 >> 4) & 3;
            int data = mode == 19 ? mem.peekByte(pc + 1) : 0;
            op2 = mem.peekByte(pc + modeLength(mode, data));
            int base = pick(MEM, MEM_TAKEN, zz * 256 + op2, taken);
            return base + modeExtra(mode, data);
        }
        return pick(SINGLE, SINGLE_TAKEN, b0, taken);
    }
}
