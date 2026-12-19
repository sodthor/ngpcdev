package sim;

/**
 * NGPC memory map (24-bit address space):
 *   0x000000-0x0000FF  TLCS-900/H on-chip I/O
 *   0x004000-0x006FFF  Work RAM + system RAM/vector page
 *   0x007000-0x007FFF  Shared Z80 RAM
 *   0x008000-0x008FFF  K2GE registers, sprite RAM and palette RAM
 *   0x009000-0x009FFF  SCR1/SCR2 scroll-plane RAM
 *   0x00A000-0x00BFFF  Character/tile RAM
 *   0x200000-0x3FFFFF  Cartridge ROM/flash
 *   0xFF0000-0xFFFFFF  Internal BIOS ROM (not backed here)
 */
public class Memory {

    public enum Region { IO_PAGE, RAM, K2GE, VRAM, CART_ROM, BIOS, UNMAPPED }

    private final byte[] workRam  = new byte[0x2F80]; // 0x4000-0x6F7F  (12 KB safe work RAM)
    private final byte[] ioRegs   = new byte[0x0080]; // 0x6F80-0x6FFF  (I/O registers, separate)
    private final byte[] soundRam = new byte[0x1000];
    private final byte[] videoRam = new byte[0x4000]; // 0x8000-0xBFFF
    private final byte[] cartRom;

    private IoDevice io;

    // Timing is accumulated only while Cpu.step() executes. Debug/tool reads therefore
    // do not perturb the emulated clock. Data traffic is billed to the shared bus model
    // (BusModel), which also owns instruction prefetch, as in the C++ core's bus_sim.
    private final BusModel bus = new BusModel();
    private boolean timingEnabled;
    private boolean timingSuppressed;
    private boolean inVBlank;
    private boolean inBlockCopy;

    // RAM consumption tracking
    private int minStackAddrSeen = 0x006F80;  // will be set by setStackBase(); conservative upper bound
    private int maxDataAddrSeen  = 0x004000;  // data starts here

    public Memory(byte[] romData) { this.cartRom = romData; }
    public void setIoDevice(IoDevice d) { this.io = d; }

    public static Region regionOf(int address) {
        int addr = address & 0xFFFFFF;
        if (addr <= 0x0000FF) return Region.IO_PAGE;
        if (addr >= 0x004000 && addr <= 0x007FFF) return Region.RAM;
        if (addr >= 0x008000 && addr <= 0x008FFF) return Region.K2GE;
        if (addr >= 0x009000 && addr <= 0x00BFFF) return Region.VRAM;
        if ((addr >= 0x200000 && addr <= 0x3FFFFF)
                || (addr >= 0x800000 && addr <= 0x9FFFFF)) return Region.CART_ROM;
        if (addr >= 0xFF0000) return Region.BIOS;
        return Region.UNMAPPED;
    }

    BusModel bus() { return bus; }

    void beginInstruction(long totalCycles, int pc) {
        timingEnabled = true;
        timingSuppressed = false;
        inBlockCopy = false;
        inVBlank = NgpcTiming.isInVBlank(totalCycles);
        bus.begin(pc);
    }

    boolean suppressTiming(boolean suppress) {
        boolean old = timingSuppressed;
        timingSuppressed = suppress;
        return old;
    }

    void setBlockCopy(boolean on) { inBlockCopy = on; }

    /** Data-bus clocks of the instruction just executed; closes the instruction. */
    int endInstruction() {
        timingEnabled = false;
        timingSuppressed = false;
        inBlockCopy = false;
        int d = bus.dataClocks();
        bus.end();
        return d;
    }

    private static boolean writable(int addr) {
        Region r = regionOf(addr);
        return r == Region.IO_PAGE || r == Region.RAM || r == Region.K2GE || r == Region.VRAM;
    }

    private void noteRead(int addr, int size) {
        if (!timingEnabled || timingSuppressed) return;
        for (int i = 0; i < size; i++) bus.note(addr + i, false);
        int a = addr & 0xFFFFFF;
        if (a >= 0x9000 && a <= 0xBFFF && !inVBlank) bus.addDataClocks(NgpcTiming.VRAM_READ_WAIT);
    }

    private void noteWrite(int addr, int size) {
        if (!timingEnabled || timingSuppressed) return;
        for (int i = 0; i < size; i++) {
            if (writable(addr + i)) bus.note(addr + i, true);
        }
        int a = addr & 0xFFFFFF;
        if (!inBlockCopy && !inVBlank && a >= 0x8200 && a <= 0xBFFF)
            bus.addDataClocks(NgpcTiming.VRAM_WRITE_WAIT);
    }

    /** Instruction fetch: billed by the bus model as prefetch, never as data. */
    public int readFetchByte(int addr) {
        boolean old = timingSuppressed;
        timingSuppressed = true;
        try { return readByte(addr); }
        finally { timingSuppressed = old; }
    }

    /** Side-effect-free read of code bytes for timing classification. */
    int peekByte(int addr) {
        addr &= 0xFFFFFF;
        if (addr >= 0x200000) {
            int off = addr - 0x200000;
            return off < cartRom.length ? cartRom[off] & 0xFF : 0xFF;
        }
        if (addr >= 0x4000 && addr <= 0x6F7F) return workRam[addr - 0x4000] & 0xFF;
        if (addr >= 0x7000 && addr <= 0x7FFF) return soundRam[addr - 0x7000] & 0xFF;
        if (addr >= 0x8000 && addr <= 0xBFFF) return videoRam[addr - 0x8000] & 0xFF;
        return 0xFF;
    }

    // ---- read ----

    public int readByte(int addr) {
        addr &= 0xFFFFFF;
        noteRead(addr, 1);
        if (addr >= 0x200000) {
            int off = addr - 0x200000;
            return off < cartRom.length ? cartRom[off] & 0xFF : 0xFF;
        }
        if (addr >= 0xFF0000) return 0xFF;          // BIOS not modelled
        if (addr < 0x100) {
            // Direct-page I/O registers (0x0000-0x00FF). Route through the io
            // device so the harness can model e.g. the Z80 handshake byte at
            // 0x00BC; fall back to 0xFF when unhandled.
            if (io != null) { int v = io.read(addr); if (v >= 0) return v; }
            return 0xFF;
        }
        if (addr >= 0x8000 && addr <= 0xBFFF) {
            if (io != null) { int v = io.read(addr); if (v >= 0) return v; }
            return videoRam[addr - 0x8000] & 0xFF;
        }
        if (addr >= 0x4000 && addr <= 0x7FFF) {
            if (addr >= 0x6F80 && addr <= 0x6FFF) {
                // I/O registers – separate from work RAM
                if (io != null) { int v = io.read(addr); if (v >= 0) return v; }
                return ioRegs[addr - 0x6F80] & 0xFF;
            }
            if (addr <= 0x6F7F) {
                if (io != null) { int v = io.read(addr); if (v >= 0) return v; }
                return workRam[addr - 0x4000] & 0xFF;
            }
            if (io != null) { int v = io.read(addr); if (v >= 0) return v; }
            return soundRam[addr - 0x7000] & 0xFF;
        }
        return 0xFF;
    }

    public int readWord(int addr) {
        noteRead(addr, 2);
        boolean old = timingSuppressed;
        timingSuppressed = true;
        try { return readByte(addr) | (readByte(addr + 1) << 8); }
        finally { timingSuppressed = old; }
    }

    public int readDword(int addr) {
        noteRead(addr, 4);
        boolean old = timingSuppressed;
        timingSuppressed = true;
        try { return readWord(addr) | (readWord(addr + 2) << 16); }
        finally { timingSuppressed = old; }
    }

    // ---- write ----

    public void writeByte(int addr, int v) {
        addr &= 0xFFFFFF; v &= 0xFF;
        noteWrite(addr, 1);
        if (addr >= 0x200000) return;               // ROM write-protected
        if (addr < 0x100) {
            if (io != null) io.write(addr, v);
            return;
        }
        if (addr >= 0x8000 && addr <= 0xBFFF) {
            if (io != null) io.write(addr, v);
            videoRam[addr - 0x8000] = (byte) v;
            return;
        }
        if (addr >= 0x4000 && addr <= 0x7FFF) {
            if (addr >= 0x6F80 && addr <= 0x6FFF) {
                if (io != null) io.write(addr, v);
                ioRegs[addr - 0x6F80] = (byte) v;
                return;
            }
            if (addr <= 0x6F7F) {
                if (io != null) io.write(addr, v);
                workRam[addr - 0x4000] = (byte) v;
            }
            if (addr >= 0x7000) {
                if (io != null) io.write(addr, v);
                soundRam[addr - 0x7000] = (byte) v;
            }
        }
    }

    public void writeWord(int addr, int v) {
        noteWrite(addr, 2);
        boolean old = timingSuppressed;
        timingSuppressed = true;
        try { writeByte(addr, v & 0xFF); writeByte(addr + 1, (v >> 8) & 0xFF); }
        finally { timingSuppressed = old; }
    }

    public void writeDword(int addr, int v) {
        noteWrite(addr, 4);
        boolean old = timingSuppressed;
        timingSuppressed = true;
        try { writeWord(addr, v & 0xFFFF); writeWord(addr + 2, (v >>> 16) & 0xFFFF); }
        finally { timingSuppressed = old; }
    }

    public byte[] getWorkRam() { return workRam; }
    public byte[] getCartRom() { return cartRom; }

    // ---- RAM consumption tracking ----

    /** Track the lowest address the stack has reached (stack grows downward). */
    public void trackStackAccess(int xspValue) {
        int sp = xspValue & 0xFFFFFF;
        if (sp >= 0x4000 && sp < minStackAddrSeen) {
            minStackAddrSeen = sp;
            if (maxDataAddrSeen > 0x004000) checkRamCollision();
        }
    }

    /** Set the initial stack base so the report reflects the true headroom. */
    public void setStackBase(int xspValue) {
        minStackAddrSeen = xspValue & 0xFFFFFF;
    }

    /** Set the known end of BSS/data so collision detection has a ground truth.
     *  Must be called after loading a map file if collision detection is desired. */
    public void setDataEnd(int addr) {
        maxDataAddrSeen = addr & 0xFFFFFF;
    }

    /** Check if stack has grown into the data/BSS region. */
    private void checkRamCollision() {
        int gap = minStackAddrSeen - maxDataAddrSeen;
        if (gap <= 0) {
            System.err.printf("[RAM CRITICAL] Stack (0x%06X) has collided with data (0x%06X)! Gap=%d bytes%n",
                minStackAddrSeen, maxDataAddrSeen, gap);
            throw new RuntimeException("RAM exhausted: stack overwrote data");
        } else if (gap < 256) {
            System.out.printf("[RAM WARNING] Stack (0x%06X) approaching data (0x%06X). Gap=%d bytes%n",
                minStackAddrSeen, maxDataAddrSeen, gap);
        }
    }

    /** Get current RAM usage report. */
    public String getRamReport() {
        int stackBase = NgpLoader.STACK_INIT;
        int stackUsed = stackBase - minStackAddrSeen;
        int dataUsed = maxDataAddrSeen - 0x004000 + 1;
        int totalUsed = stackUsed + dataUsed;
        int totalRam = 0x6F80 - 0x4000;
        int gap = minStackAddrSeen - maxDataAddrSeen;
        return String.format(
            "[RAM Report] Stack: 0x%06X->0x%06X (%d bytes used)\n" +
            "             Data:  0x%06X->0x%06X (%d bytes used)\n" +
            "             Total: %d/%d bytes (%.1f%%), Gap: %d bytes",
            stackBase, minStackAddrSeen, stackUsed,
            0x004000, maxDataAddrSeen, dataUsed,
            totalUsed, totalRam, (totalUsed * 100.0 / totalRam), gap
        );
    }

    public interface IoDevice {
        /** Return >= 0 to override; -1 to use backing RAM. */
        int read(int addr);
        void write(int addr, int val);
    }
}
