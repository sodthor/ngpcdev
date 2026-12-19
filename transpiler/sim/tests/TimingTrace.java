package sim.tests;

import sim.*;
import java.io.*;
import java.nio.*;
import java.nio.file.*;

/**
 * Replays a machine snapshot taken from the ngpcraft C++ core and prints one line per executed
 * instruction ("pc len cycles"), for comparison against that core's own trace.
 *
 * usage: TimingTrace rom.ngp snapshot.bin instructions out.txt
 * Snapshot layout (little endian): regs[8] banks[4][4] pc flags rfp phase RAM[0x4000] VRAM[0x4000].
 */
public final class TimingTrace {
    private TimingTrace() {}

    public static void main(String[] args) throws Exception {
        byte[] rom = Files.readAllBytes(Path.of(args[0]));
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(Path.of(args[1]))).order(ByteOrder.LITTLE_ENDIAN);
        int count = Integer.parseInt(args[2]);
        Memory mem = new Memory(rom);
        Registers reg = new Registers();
        int[] regs = new int[8];
        for (int i = 0; i < 8; i++) regs[i] = b.getInt();
        int[][] banks = new int[4][4];
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) banks[i][j] = b.getInt();
        int pc = b.getInt();
        int flags = b.get() & 0xFF, rfp = b.get() & 3;
        long phase = b.getLong();
        for (int a = 0; a < 0x4000; a++) mem.writeByte(0x4000 + a, b.get());
        for (int a = 0; a < 0x4000; a++) mem.writeByte(0x8000 + a, b.get());
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) reg.setBankGP32(i, j, banks[i][j]);
        reg.setSR(flags | (rfp << 8));
        for (int j = 0; j < 4; j++) reg.setBankGP32(rfp, j, regs[j]);
        reg.setXIX(regs[4]); reg.setXIY(regs[5]); reg.setXIZ(regs[6]); reg.setXSP(regs[7]);
        reg.setPC(pc);
        Cpu cpu = new Cpu(mem, reg);
        cpu.setSwiHandler((n, r, m) -> true);
        cpu.setCycles(phase);
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[3])))) {
            for (int i = 0; i < count; i++) {
                int at = reg.getPC();
                if (at >= 0xFF0000) { out.println("STOP bios"); break; }
                long before = cpu.getCycles();
                try {
                    cpu.step();
                } catch (RuntimeException e) {
                    out.println("STOP " + e.getMessage());
                    break;
                }
                out.printf("%06x %d %s%n", at, cpu.getCycles() - before, cpu.lastTimingDebug());
                if (cpu.isHalted()) { out.println("STOP halted"); break; }
            }
        }
    }
}
