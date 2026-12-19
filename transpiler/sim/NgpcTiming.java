package sim;

/** Hardware timing constants shared by the simulator and its benchmark harnesses. */
public final class NgpcTiming {
    public static final long CPU_HZ = 6_144_000L;
    public static final int CYCLES_PER_SCANLINE = 515;
    public static final int SCANLINES_PER_FRAME = 199; // RAS.V is measured to run 0..198.
    public static final int VISIBLE_SCANLINES = 152;
    public static final long CYCLES_PER_FRAME =
        (long) CYCLES_PER_SCANLINE * SCANLINES_PER_FRAME;
    public static final long VISIBLE_CYCLES =
        (long) CYCLES_PER_SCANLINE * VISIBLE_SCANLINES;

    /** Toshiba instruction-list values are states; one state is two CPU clocks. */
    public static final int INSTRUCTION_STATE_SCALE = 2;

    /** K2GE bus throttle during the active picture, per access (v3/v20/v23 silicon). */
    public static final int VRAM_WRITE_WAIT = 4;
    public static final int VRAM_READ_WAIT = 4;
    /** Interrupt acceptance: 18 states with stack and vector on 16-bit paths. */
    public static final int IRQ_ENTRY_CYCLES = 18 * INSTRUCTION_STATE_SCALE;
    /**
     * The BIOS dispatch stub between acceptance and the cartridge handler (push, push, ret:
     * 8 + 8 + 9 states). The simulator jumps straight to the handler, so it bills the stub here;
     * with the handler's own RETI (12 states) the whole path is the 110 clocks of Toshiba's
     * list, against 111.5 measured on the console.
     */
    public static final int IRQ_BIOS_STUB_CYCLES = (8 + 8 + 9) * INSTRUCTION_STATE_SCALE;
    /** LDIR/LDDR cost per iteration (byte and word) and cartridge-source surcharge per byte. */
    public static final int BLOCK_COPY_ITERATION = 14;
    public static final int BLOCK_CART_SOURCE_PER_BYTE = 2;

    private NgpcTiming() {}

    public static boolean isInVBlank(long totalCycles) {
        return Math.floorMod(totalCycles, CYCLES_PER_FRAME) >= VISIBLE_CYCLES;
    }
}
