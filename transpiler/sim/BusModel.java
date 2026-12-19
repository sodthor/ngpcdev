package sim;

/**
 * Event-driven bus model of the ngpcraft C++ core ({@code bus_sim}, machine.hpp).
 *
 * One bus serves instruction prefetch and data. Every bus cycle costs 4 clocks. RAM, K2GE and
 * BIOS are 16-bit (an aligned word is one cycle); the cartridge is 8-bit (one cycle per byte).
 * The prefetch queue holds 3 bytes for cartridge code and 6 for RAM/BIOS code. An instruction
 * takes {@code max(stall + execution, bus time)} clocks; the bus prefetches in whatever is left.
 * A taken branch lets the bus prefetch sequentially for 4 clocks, then redirects to the target.
 * An interrupt entry prefetches the vector for 12 clocks, and RETI returns the queue the
 * interrupted code had.
 */
final class BusModel {
    static final int CAP_CART = 3;
    static final int CAP_16 = 6;
    static final int REDIRECT = 4;
    static final int IRQ_PREFILL = 12;
    static final int CYCLE = 4;

    private int queue;
    private int inflightLeft;
    private int inflightBytes;
    private int fetchAddress;
    private final int[][] saved = new int[8][3];
    private final int[] savedFetchAddress = new int[8];
    private int savedDepth;
    /** Queue state (bytes * 100 + clocks in flight) seen by the last settled instruction. */
    int debugQueueIn;

    // data traffic of the instruction being executed
    private boolean active;
    private int fetchWindow;
    private int dataClocks;
    private int lastKey = -1;

    static boolean is8Bit(int a) {
        a &= 0xFFFFFF;
        return (a >= 0x200000 && a <= 0x3FFFFF) || (a >= 0x800000 && a <= 0x9FFFFF);
    }

    private static int unitBytes(int a) {
        return is8Bit(a) ? 1 : ((a & 1) != 0 ? 1 : 2);
    }

    void begin(int pc) {
        active = true;
        fetchWindow = pc & 0xFFFFFF;
        dataClocks = 0;
        lastKey = -1;
    }

    void end() { active = false; }
    boolean active() { return active; }
    int dataClocks() { return dataClocks; }
    void addDataClocks(int n) { dataClocks += n; }

    /** One data byte on the bus: a new bus cycle unless it shares a 16-bit word and direction. */
    void note(int a, boolean write) {
        a &= 0xFFFFFF;
        if (!active || Integer.compareUnsigned(a - fetchWindow, 8) < 0) return;
        boolean w16 = (a >= 0x4000 && a < 0xC000) || a >= 0xFF0000;
        int key = (w16 ? ((a >> 1) | 0x40000000) : a) | (write ? 0x80000000 : 0);
        if (key == lastKey) return;
        lastKey = key;
        dataClocks += CYCLE;
    }

    private void startFetch() {
        int b = unitBytes(fetchAddress);
        inflightLeft = CYCLE;
        inflightBytes = b;
        fetchAddress = (fetchAddress + b) & 0xFFFFFF;
    }

    private void prefetch(int avail) {
        for (;;) {
            if (inflightLeft != 0 || inflightBytes != 0) {
                if (inflightLeft <= avail) {
                    avail -= inflightLeft;
                    queue += inflightBytes;
                    inflightLeft = 0;
                    inflightBytes = 0;
                } else {
                    inflightLeft -= avail;
                    return;
                }
            }
            int b = unitBytes(fetchAddress);
            int cap = is8Bit(fetchAddress) ? CAP_CART : CAP_16;
            if (cap - queue < b) return;
            startFetch();
        }
    }

    void flush() {
        queue = 0;
        inflightLeft = 0;
        inflightBytes = 0;
    }

    /**
     * Settle one instruction of {@code n} bytes: {@code e} clocks of execution, {@code d} clocks
     * of data bus. Returns its duration in clocks.
     */
    int settle(int pc0, int n, int e, int d, boolean taken, int npc) {
        debugQueueIn = queue * 100 + inflightLeft;
        pc0 &= 0xFFFFFF;
        if (((pc0 + queue + inflightBytes) & 0xFFFFFF) != fetchAddress) {
            queue = 0; inflightLeft = 0; inflightBytes = 0; fetchAddress = pc0;
        }
        int t = 0;
        int take = Math.min(queue, n);
        queue -= take;
        n -= take;
        while (n > 0) {
            if (inflightLeft == 0 && inflightBytes == 0) startFetch();
            t += inflightLeft;
            inflightLeft = 0;
            int got = inflightBytes;
            inflightBytes = 0;
            take = Math.min(got, n);
            n -= take;
            queue += got - take;
        }
        int bt = t;
        if (taken) {
            prefetch(REDIRECT);
            bt += REDIRECT;
            flush();
            fetchAddress = npc & 0xFFFFFF;
        }
        if (d > 0) {
            if (inflightLeft != 0 || inflightBytes != 0) {
                bt += inflightLeft;
                queue += inflightBytes;
                inflightLeft = 0;
                inflightBytes = 0;
            }
            bt += d;
        }
        int total = Math.max(t + e, bt);
        prefetch(total - bt);
        return total;
    }

    /** An interrupt is accepted: save the interrupted queue, prefetch the handler. */
    void interruptEntry(int target) {
        if (savedDepth < 8) {
            saved[savedDepth][0] = queue;
            saved[savedDepth][1] = inflightLeft;
            saved[savedDepth][2] = inflightBytes;
            savedFetchAddress[savedDepth] = fetchAddress;
            savedDepth++;
        }
        flush();
        fetchAddress = target & 0xFFFFFF;
        prefetch(IRQ_PREFILL);
    }

    /** RETI hands the interrupted code its queue back. */
    void returnFromInterrupt() {
        if (savedDepth == 0) return;
        savedDepth--;
        queue = saved[savedDepth][0];
        inflightLeft = saved[savedDepth][1];
        inflightBytes = saved[savedDepth][2];
        fetchAddress = savedFetchAddress[savedDepth];
    }
}
